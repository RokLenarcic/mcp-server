(ns org.clojars.roklenarcic.mcp-server.request-state-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is are testing]]
            [equibytes.core :as eb]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.json.jsonista :as jsonista]
            [org.clojars.roklenarcic.mcp-server.request-state :as rs]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization.nippy :as nippy])
  (:import (java.nio.charset StandardCharsets)
           (java.security KeyPair KeyPairGenerator)
           (java.util Base64)
           (javax.crypto Mac SecretKey)
           (javax.crypto.spec SecretKeySpec)))

(def hmac-k (rs/hmac-key "0123456789abcdef0123456789abcdef"))
(def ed-kp (rs/ed25519-key-pair))
(def aes-k (rs/generate-aes-key))

(defn providers
  "Providers under test, keyed by name."
  ([] (providers nil))
  ([opts]
   (let [o (merge {:serializer (edn/serde)} opts)]
     {:hmac (rs/hmac-provider hmac-k o)
      :ed25519 (rs/ed25519-provider ed-kp o)
      :aes-gcm (rs/aes-gcm-provider aes-k o)
      :kv (rs/kv-provider (rs/memory-store) o)})))

(def binding* {:principal "alice" :operation ["tools/call" "ask"]})

(defn invalid-error [f]
  (try (f) ::no-error
       (catch clojure.lang.ExceptionInfo e
         {:message (ex-message e)
          :data (ex-data e)})))

(defn reason [f]
  (let [err (invalid-error f)]
    (when (and (map? err)
               (= "Invalid request state" (:message err))
               (= ::rs/invalid-state (:type (:data err))))
      (:reason (:data err)))))

(defn flip-char
  "Changes a character in the middle of the token's last part (the final
   base64 character may only carry unused bits)."
  [^String token]
  (let [start (inc (.lastIndexOf token "."))
        i (+ start (quot (- (count token) start) 2))
        c (.charAt token i)]
    (str (subs token 0 i) (if (= c \A) \B \A) (subs token (inc i)))))

(deftest round-trip-test
  (doseq [[k p] (providers)
          v [{:step 2 :ids #{1 2}} nil false "s"]]
    (testing (str k " " (pr-str v))
      (is (= v (rs/recall-state p binding* (rs/emit-state p binding* v))))
      (testing "repeatable"
        (let [t (rs/emit-state p binding* v)]
          (is (= [v v] [(rs/recall-state p binding* t) (rs/recall-state p binding* t)])))))))

(deftest serializers-test
  (are [serializer binding]
       (let [p (rs/aes-gcm-provider aes-k {:serializer serializer})]
         (= {:step 1} (rs/recall-state p binding (rs/emit-state p binding {:step 1}))))
    (nippy/serde) binding*
    (charred/serde {}) binding*
    (charred/serde {}) {:principal :alice}))

(deftest invalid-state-test
  (doseq [[k p] (providers)]
    (testing k
      (let [t (rs/emit-state p binding* {:step 1})]
        (is (= {:missing :missing
                :garbage :malformed
                :wrong-prefix :malformed
                :binding :binding-mismatch
                :principal :binding-mismatch
                :tampered (if (= k :kv) :not-found :verification-failed)}
               {:missing (reason #(rs/recall-state p binding* nil))
                :garbage (reason #(rs/recall-state p binding* "garbage"))
                :wrong-prefix (reason #(rs/recall-state p binding* (str "x9" (subs t 2))))
                :binding (reason #(rs/recall-state p (assoc binding* :operation ["tools/call" "other"]) t))
                :principal (reason #(rs/recall-state p (assoc binding* :principal "bob") t))
                :tampered (reason #(rs/recall-state p binding* (flip-char t)))}))))))

(deftest canonical-base64url-test
  (let [alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"]
    (doseq [[name p] (providers)]
      (testing name
        (let [[value token segment]
              (first (for [value ["a" "ab" "abc"]
                           :let [token (rs/emit-state p binding* value)
                                 segment (last (str/split token #"\."))]
                           :when (not (zero? (mod (count segment) 4)))]
                       [value token segment]))
              padded (str token (apply str (repeat (- 4 (mod (count segment) 4)) "=")))
              ;; The last digit of a canonical partial group has zero unused bits.
              alternate-digit (nth alphabet (inc (str/index-of alphabet (last segment))))
              alternate (str (subs token 0 (dec (count token))) alternate-digit)]
          (is (= [value :malformed :malformed]
                 [(rs/recall-state p binding* token)
                  (reason #(rs/recall-state p binding* padded))
                  (reason #(rs/recall-state p binding* alternate))]))))))
  (testing "the signed payload must also be canonical"
    (let [p (rs/hmac-provider hmac-k {:serializer (edn/serde)})
          parts (str/split (rs/emit-state p binding* :state) #"\." -1)
          padded-payload (str/join "." (update parts 2 str "="))
          sign-b64 (fn [raw-b64]
                     (let [signed (str "h1.default." raw-b64)
                           mac (doto (Mac/getInstance "HmacSHA256") (.init hmac-k))
                           sig (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                                (.doFinal mac (.getBytes signed StandardCharsets/UTF_8)))]
                       (str signed "." sig)))]
      (are [token expected] (= expected (reason #(rs/recall-state p binding* token)))
        padded-payload :malformed
        (sign-b64 "YQ==") :malformed
        (sign-b64 "YB") :malformed
        (sign-b64 "AB+C") :malformed
        (sign-b64 "A") :malformed
        (sign-b64 "Y=AA") :malformed
        (str "h1.default.AAAA.BBBB." (nth parts 3)) :malformed
        "h1.default.AAAA.A" :malformed
        "h1.default.AAAA.Y=AA" :malformed)))
  (testing "AES token format edge cases"
    (let [p (rs/aes-gcm-provider aes-k {:serializer (edn/serde)})
          a36 (apply str (repeat 36 "A"))
          a40 (apply str (repeat 40 "A"))]
      (are [token expected] (= expected (reason #(rs/recall-state p binding* token)))
        (str "e1.default." a36) :malformed
        (str "e1.default." a40 "." a40) :malformed
        (str "e1.default." a40 "A") :malformed
        (str "e1.default." (subs a40 0 38) "=A") :malformed))))

(deftest binding-normalization-fast-path-test
  (let [counting-serde (fn [delegate]
                         (let [counts (atom {:serialize 0 :deserialize 0})]
                           {:counts counts
                            :serde (reify ser/Serializer
                                     (serialize [_ v]
                                       (swap! counts update :serialize inc)
                                       (ser/serialize delegate v))
                                     (deserialize [_ s]
                                       (swap! counts update :deserialize inc)
                                       (ser/deserialize delegate s)))}))]
    (are [delegate binding expected-val expected-counts]
         (let [{:keys [counts serde]} (counting-serde delegate)
               p (rs/hmac-provider hmac-k {:serializer serde})
               token (rs/emit-state p binding {:step 1})]
           (reset! counts {:serialize 0 :deserialize 0})
           (= {:value expected-val :counts expected-counts}
              {:value (rs/recall-state p binding token)
               :counts @counts}))
      (edn/serde) binding* {:step 1} {:serialize 0 :deserialize 1}
      (charred/serde {}) binding* {:step 1} {:serialize 0 :deserialize 1}
      (charred/serde {}) {:principal :alice} {:step 1} {:serialize 1 :deserialize 2}
      (charred/serde {:key-fn identity}) {:principal "alice"} {"step" 1} {:serialize 1 :deserialize 2})))

(deftest expiry-test
  (doseq [[k p] (providers)]
    (testing k
      (let [t (rs/emit-state p binding* 1)
            wrong-binding (assoc binding* :principal "bob")]
        (is (= {:live-wrong-binding {:message "Invalid request state"
                                     :data {:type ::rs/invalid-state :reason :binding-mismatch}}
                :expired-wrong-binding {:message "Invalid request state"
                                        :data {:type ::rs/invalid-state :reason :binding-mismatch}}
                :expired-matching-binding {:message "Invalid request state"
                                           :data {:type ::rs/invalid-state :reason :expired}}}
               {:live-wrong-binding (invalid-error #(rs/recall-state p wrong-binding t))
                :expired-wrong-binding
                (with-redefs [rs/now #(+ (System/currentTimeMillis) (* 2 rs/default-ttl-ms))]
                  (invalid-error #(rs/recall-state p wrong-binding t)))
                :expired-matching-binding
                (let [t2 (rs/emit-state p binding* 2)]
                  (with-redefs [rs/now #(+ (System/currentTimeMillis) (* 2 rs/default-ttl-ms))]
                    (invalid-error #(rs/recall-state p binding* t2))))}))))))

(deftest kv-expiry-and-eviction-test
  (let [future-now #(+ (System/currentTimeMillis) (* 2 rs/default-ttl-ms))]
    (testing "memory-store reports :expired when found, then :not-found after eviction"
      (let [store (rs/memory-store)
            p (rs/kv-provider store nil)
            t1 (rs/emit-state p binding* :v1)
            t2 (rs/emit-state p binding* :v2)
            t3 (rs/emit-state p binding* :v3)]
        (with-redefs [rs/now future-now]
          (is (= {:first-recall :expired
                  :after-lazy-evict :not-found
                  :wrong-binding-expired :binding-mismatch
                  :after-wrong-binding-evict :not-found
                  :cleaned 1
                  :after-cleanup :not-found}
                 {:first-recall (reason #(rs/recall-state p binding* t1))
                  :after-lazy-evict (reason #(rs/recall-state p binding* t1))
                  :wrong-binding-expired (reason #(rs/recall-state p (assoc binding* :principal "bob") t2))
                  :after-wrong-binding-evict (reason #(rs/recall-state p binding* t2))
                  :cleaned (rs/cleanup! store)
                  :after-cleanup (reason #(rs/recall-state p binding* t3))})))))
    (testing "external store TTL eviction reports :not-found"
      (let [external (reify rs/KVStore
                       (store! [_ _ _ _] nil)
                       (lookup [_ _] nil)
                       (delete! [_ _] nil))
            p (rs/kv-provider external nil)
            t (rs/emit-state p binding* :v)]
        (is (= :not-found (reason #(rs/recall-state p binding* t))))))))

(deftest kv-malformed-expiry-test
  (are [expiry-fields]
       (let [store (reify rs/KVStore
                     (store! [_ _ _ _] nil)
                     (lookup [_ _] (merge {:binding binding* :value :v} expiry-fields))
                     (delete! [_ _] nil))
             p (rs/kv-provider store nil)
             token (rs/emit-state p binding* :v)]
         (= :malformed (reason #(rs/recall-state p binding* token))))
    {}
    {:expires-at nil}
    {:expires-at "tomorrow"}
    {:expires-at ##Inf}))

(deftest serialized-flag-test
  (let [ps (providers)]
    (is (= {:hmac true :ed25519 true :aes-gcm true :kv false :kv-1arity false :kv-serialized true}
           {:hmac (rs/serialized? (:hmac ps))
            :ed25519 (rs/serialized? (:ed25519 ps))
            :aes-gcm (rs/serialized? (:aes-gcm ps))
            :kv (rs/serialized? (:kv ps))
            :kv-1arity (rs/serialized? (rs/kv-provider (rs/memory-store)))
            :kv-serialized (rs/serialized? (rs/kv-provider (rs/memory-store) {:serialized? true}))}))))

(deftest wrong-key-test
  (let [o {:serializer (edn/serde)}
        other-ed (rs/ed25519-key-pair)]
    (are [emitter recaller]
         (= :verification-failed (reason #(rs/recall-state recaller binding* (rs/emit-state emitter binding* 1))))
      (rs/hmac-provider hmac-k o) (rs/hmac-provider (rs/hmac-key (apply str (repeat 32 "z"))) o)
      (rs/aes-gcm-provider aes-k o) (rs/aes-gcm-provider (rs/generate-aes-key) o)
      (rs/ed25519-provider ed-kp o) (rs/ed25519-provider other-ed o))))

(deftest signed-payload-tamper-test
  (testing "a re-encoded payload with a valid structure but no matching signature is rejected"
    (let [p (rs/hmac-provider hmac-k {:serializer (edn/serde)})
          [prefix kid _ sig] (str/split (rs/emit-state p binding* {:admin false}) #"\." -1)
          forged (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                  (.getBytes (pr-str {:v 1 :d {:admin true} :e Long/MAX_VALUE :b binding*}) "UTF-8"))]
      (is (= :verification-failed (reason #(rs/recall-state p binding* (str prefix "." kid "." forged "." sig))))))))

(deftest aes-key-sizes-test
  (let [opts {:serializer (edn/serde)}]
    (are [n make-key]
         (let [^SecretKey key (make-key)
               key-bytes (.getEncoded key)
               emitter (rs/aes-gcm-provider key opts)
               recaller (rs/aes-gcm-provider (rs/aes-key key-bytes) opts)
               token (rs/emit-state emitter binding* :state)]
           (= [n true :state]
              [(alength key-bytes) (str/starts-with? token "e1.default.")
               (rs/recall-state recaller binding* token)]))
      16 rs/generate-aes-key
      16 #(rs/generate-aes-key 128)
      32 #(rs/generate-aes-key 256))))

(deftest auto-key-and-provider-test
  (let [opts {:serializer (edn/serde)}]
    (testing "auto key helpers and generate-hmac-key produce distinct random keys of expected sizes"
      (let [^SecretKey h1 (rs/generate-hmac-key)
            ^SecretKey h2 (rs/hmac-key :auto)
            ^SecretKey a1 (rs/aes-key :auto)
            ^SecretKey a2 (rs/aes-key :auto)]
        (is (= {:h1-len 32 :h1-alg "HmacSHA256"
                :h2-len 32 :h2-alg "HmacSHA256"
                :hmac-distinct? true
                :a1-len 16 :a1-alg "AES"
                :a2-len 16 :a2-alg "AES"
                :aes-distinct? true}
               {:h1-len (alength (.getEncoded h1)) :h1-alg (.getAlgorithm h1)
                :h2-len (alength (.getEncoded h2)) :h2-alg (.getAlgorithm h2)
                :hmac-distinct? (not= (vec (.getEncoded h1)) (vec (.getEncoded h2)))
                :a1-len (alength (.getEncoded a1)) :a1-alg (.getAlgorithm a1)
                :a2-len (alength (.getEncoded a2)) :a2-alg (.getAlgorithm a2)
                :aes-distinct? (not= (vec (.getEncoded a1)) (vec (.getEncoded a2)))}))))
    (testing ":auto providers recall their own tokens, use default key ID, and reject other instances' tokens"
      (are [prefix make-provider]
           (let [p1 (make-provider)
                 p2 (make-provider)
                 t1 (rs/emit-state p1 binding* {:instance 1})
                 t2 (rs/emit-state p2 binding* {:instance 2})]
             (= {:t1-prefix true
                 :t2-prefix true
                 :p1-own {:instance 1}
                 :p2-own {:instance 2}
                 :p1-other :verification-failed
                 :p2-other :verification-failed}
                {:t1-prefix (str/starts-with? t1 (str prefix ".default."))
                 :t2-prefix (str/starts-with? t2 (str prefix ".default."))
                 :p1-own (rs/recall-state p1 binding* t1)
                 :p2-own (rs/recall-state p2 binding* t2)
                 :p1-other (reason #(rs/recall-state p1 binding* t2))
                 :p2-other (reason #(rs/recall-state p2 binding* t1))}))
        "h1" #(rs/hmac-provider :auto opts)
        "e1" #(rs/aes-gcm-provider :auto opts)
        "s1" #(rs/ed25519-provider :auto opts)))))

(deftest key-ring-rotation-test
  (let [opts {:serializer (edn/serde)}]
    (testing "HMAC zero-downtime rotation from single-key default kid and retirement"
      (let [k1 (rs/generate-hmac-key)
            k2 (rs/generate-hmac-key)
            single (rs/hmac-provider k1 opts)
            r2 (rs/hmac-provider {:kid "k2" :keys {"default" k1 "k2" k2}} opts)
            r3 (rs/hmac-provider {:kid "k2" :keys {"k2" k2}} opts)
            t-single (rs/emit-state single binding* :single)
            t2 (rs/emit-state r2 binding* :v2)]
        (is (= {:t-single-prefix true
                :t2-prefix true
                :r2-recalls-single :single
                :r2-recalls-t2 :v2
                :r3-recalls-t2 :v2
                :r3-rejects-retired-single :verification-failed
                :single-rejects-k2 :verification-failed}
               {:t-single-prefix (str/starts-with? t-single "h1.default.")
                :t2-prefix (str/starts-with? t2 "h1.k2.")
                :r2-recalls-single (rs/recall-state r2 binding* t-single)
                :r2-recalls-t2 (rs/recall-state r2 binding* t2)
                :r3-recalls-t2 (rs/recall-state r3 binding* t2)
                :r3-rejects-retired-single (reason #(rs/recall-state r3 binding* t-single))
                :single-rejects-k2 (reason #(rs/recall-state single binding* t2))}))))
    (testing "AES-GCM zero-downtime rotation from single-key default kid, mixed AES-128/AES-256, and retirement"
      (let [k128 (rs/generate-aes-key 128)
            k256 (rs/generate-aes-key 256)
            single (rs/aes-gcm-provider k128 opts)
            r2 (rs/aes-gcm-provider {:kid "k256" :keys {"default" k128 "k256" k256}} opts)
            r3 (rs/aes-gcm-provider {:kid "k256" :keys {"k256" k256}} opts)
            t-single (rs/emit-state single binding* :from-128)
            t2 (rs/emit-state r2 binding* :from-256)]
        (is (= {:t-single-prefix true
                :t2-prefix true
                :r2-recalls-128 :from-128
                :r2-recalls-256 :from-256
                :r3-recalls-256 :from-256
                :r3-rejects-retired-128 :verification-failed
                :single-rejects-k256 :verification-failed}
               {:t-single-prefix (str/starts-with? t-single "e1.default.")
                :t2-prefix (str/starts-with? t2 "e1.k256.")
                :r2-recalls-128 (rs/recall-state r2 binding* t-single)
                :r2-recalls-256 (rs/recall-state r2 binding* t2)
                :r3-recalls-256 (rs/recall-state r3 binding* t2)
                :r3-rejects-retired-128 (reason #(rs/recall-state r3 binding* t-single))
                :single-rejects-k256 (reason #(rs/recall-state single binding* t2))}))))
    (testing "Ed25519 zero-downtime rotation from single-key default kid and retirement"
      (let [kp1 (rs/ed25519-key-pair)
            kp2 (rs/ed25519-key-pair)
            single (rs/ed25519-provider kp1 opts)
            r2 (rs/ed25519-provider {:kid "k2"
                                     :private-key (.getPrivate kp2)
                                     :public-keys {"default" (.getPublic kp1) "k2" (.getPublic kp2)}}
                                    opts)
            r3 (rs/ed25519-provider {:kid "k2"
                                     :private-key (.getPrivate kp2)
                                     :public-keys {"k2" (.getPublic kp2)}}
                                    opts)
            t-single (rs/emit-state single binding* :single)
            t2 (rs/emit-state r2 binding* :v2)]
        (is (= {:t-single-prefix true
                :t2-prefix true
                :r2-recalls-single :single
                :r2-recalls-t2 :v2
                :r3-recalls-t2 :v2
                :r3-rejects-retired-single :verification-failed
                :single-rejects-k2 :verification-failed}
               {:t-single-prefix (str/starts-with? t-single "s1.default.")
                :t2-prefix (str/starts-with? t2 "s1.k2.")
                :r2-recalls-single (rs/recall-state r2 binding* t-single)
                :r2-recalls-t2 (rs/recall-state r2 binding* t2)
                :r3-recalls-t2 (rs/recall-state r3 binding* t2)
                :r3-rejects-retired-single (reason #(rs/recall-state r3 binding* t-single))
                :single-rejects-k2 (reason #(rs/recall-state single binding* t2))}))))))

(deftest key-id-authentication-and-format-test
  (let [opts {:serializer (edn/serde)}
        kid-64 (apply str (repeat 64 "a"))
        kid-65 (apply str (repeat 65 "a"))
        swap-kid (fn [token new-kid]
                   (let [parts (str/split token #"\." -1)]
                     (str/join "." (assoc parts 1 new-kid))))
        drop-kid (fn [token]
                   (let [parts (str/split token #"\." -1)]
                     (str/join "." (cons (first parts) (subvec parts 2)))))]
    (testing "changing a token's kid to another ID pointing to the same key still fails authentication"
      (are [p]
           (let [t (rs/emit-state p binding* :ok)]
             (= {:original :ok
                 :aliased-kid :verification-failed
                 :unknown-kid :verification-failed
                 :unknown-max-len-kid :verification-failed
                 :empty-kid :malformed
                 :invalid-char-kid :malformed
                 :overlong-kid :malformed
                 :missing-kid-segment :malformed}
                {:original (rs/recall-state p binding* t)
                 :aliased-kid (reason #(rs/recall-state p binding* (swap-kid t "k1")))
                 :unknown-kid (reason #(rs/recall-state p binding* (swap-kid t "unknown_key-9")))
                 :unknown-max-len-kid (reason #(rs/recall-state p binding* (swap-kid t kid-64)))
                 :empty-kid (reason #(rs/recall-state p binding* (swap-kid t "")))
                 :invalid-char-kid (reason #(rs/recall-state p binding* (swap-kid t "bad/id")))
                 :overlong-kid (reason #(rs/recall-state p binding* (swap-kid t kid-65)))
                 :missing-kid-segment (reason #(rs/recall-state p binding* (drop-kid t)))}))
        (rs/hmac-provider {:kid "k2" :keys {"k1" hmac-k "k2" hmac-k}} opts)
        (rs/aes-gcm-provider {:kid "k2" :keys {"k1" aes-k "k2" aes-k}} opts)
        (rs/ed25519-provider {:kid "k2"
                              :private-key (.getPrivate ed-kp)
                              :public-keys {"k1" (.getPublic ed-kp) "k2" (.getPublic ed-kp)}}
                             opts)))
    (testing "boundary 64-char ASCII key IDs with underscores and hyphens work"
      (let [boundary-kid (str "A_0-" (apply str (repeat 60 "z")))
            p (rs/aes-gcm-provider {:kid boundary-kid :keys {boundary-kid aes-k}} opts)
            t (rs/emit-state p binding* :ok)]
        (is (= :ok (rs/recall-state p binding* t)))))))

(deftest key-validation-test
  (are [f] (thrown? clojure.lang.ExceptionInfo (f))
    #(rs/hmac-key "short")
    #(rs/hmac-key nil)
    #(rs/hmac-key :invalid)
    #(rs/aes-key (byte-array 24))
    #(rs/aes-key nil)
    #(rs/aes-key :invalid)
    #(rs/generate-aes-key 192)
    #(rs/generate-aes-key "256")))

(deftest provider-key-validation-test
  (let [opts {:serializer (edn/serde)}
        hmac-short (SecretKeySpec. (byte-array 31) "HmacSHA256")
        aes-192 (SecretKeySpec. (byte-array 24) "AES")
        opaque-hmac (reify SecretKey
                      (getAlgorithm [_] "HmacSHA256")
                      (getEncoded [_] nil)
                      (getFormat [_] nil))
        other-ed25519 (rs/ed25519-key-pair)
        ed448 (.generateKeyPair (KeyPairGenerator/getInstance "Ed448"))]
    (are [construct] (thrown? clojure.lang.ExceptionInfo (construct))
      #(rs/hmac-provider hmac-short opts)
      #(rs/hmac-provider opaque-hmac opts)
      #(rs/hmac-provider (rs/generate-aes-key 256) opts)
      #(rs/hmac-provider {:kid "active" :keys {"active" hmac-k "old" hmac-short}} opts)
      #(rs/aes-gcm-provider aes-192 opts)
      #(rs/aes-gcm-provider {:kid "active" :keys {"active" aes-k "old" aes-192}} opts)
      #(rs/ed25519-provider ed448 opts)
      #(rs/ed25519-provider (KeyPair. (.getPublic other-ed25519) (.getPrivate ed-kp)) opts)
      #(rs/ed25519-provider (KeyPair. nil (.getPrivate ed-kp)) opts)
      #(rs/ed25519-provider (KeyPair. (.getPublic ed-kp) nil) opts)
      #(rs/ed25519-provider {:kid "active" :private-key (.getPrivate ed-kp)
                             :public-keys {"active" (.getPublic ed-kp) "old" (.getPublic ed448)}}
                            opts)
      #(rs/ed25519-provider {:kid "active" :private-key (.getPrivate ed-kp)
                             :public-keys {"active" (.getPublic other-ed25519) "old" (.getPublic ed-kp)}}
                            opts))))

(deftest constructor-validation-test
  (let [o {:serializer (edn/serde)}
        kid-65 (apply str (repeat 65 "a"))]
    (are [f] (thrown? clojure.lang.ExceptionInfo (f))
      #(rs/hmac-provider hmac-k {})
      #(rs/hmac-provider nil o)
      #(rs/hmac-provider "not-a-key" o)
      #(rs/hmac-provider {:kid "k1" :keys {}} o)
      #(rs/hmac-provider {:kid "k1" :keys nil} o)
      #(rs/hmac-provider {:kid "missing" :keys {"k1" hmac-k}} o)
      #(rs/hmac-provider {:kid "" :keys {"" hmac-k}} o)
      #(rs/hmac-provider {:kid "bad/id" :keys {"bad/id" hmac-k}} o)
      #(rs/hmac-provider {:kid kid-65 :keys {kid-65 hmac-k}} o)
      #(rs/hmac-provider {:kid "k1" :keys {"k1" hmac-k "bad id" hmac-k}} o)
      #(rs/hmac-provider {:kid "k1" :keys {"k1" :auto}} o)
      #(rs/hmac-provider {:kid "k1" :keys {"k1" nil}} o)
      #(rs/hmac-provider hmac-k (assoc o :ttl-ms 0))
      #(rs/hmac-provider hmac-k (assoc o :ttl-ms 1.5))
      #(rs/hmac-provider hmac-k (assoc o :ttl-ms ##Inf))
      #(rs/hmac-provider hmac-k (assoc o :ttl-ms ##NaN))
      #(rs/hmac-provider hmac-k (assoc o :ttl-ms "1000"))
      #(rs/hmac-provider hmac-k (assoc o :max-token-bytes 0))
      #(rs/hmac-provider hmac-k (assoc o :max-token-bytes -1))
      #(rs/hmac-provider hmac-k (assoc o :max-token-bytes 1.5))
      #(rs/hmac-provider hmac-k (assoc o :max-token-bytes "100"))
      #(rs/hmac-provider hmac-k (assoc o :max-token-bytes false))
      #(rs/hmac-provider hmac-k (assoc o :max-token-bytes (inc Integer/MAX_VALUE)))
      #(rs/ed25519-provider nil o)
      #(rs/ed25519-provider (.getPublic ed-kp) o)
      #(rs/ed25519-provider (.getPrivate ed-kp) o)
      #(rs/ed25519-provider {} o)
      #(rs/ed25519-provider {:public-keys {}} o)
      #(rs/ed25519-provider {:public-keys {"k1" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:public-keys {"" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:public-keys {"bad/id" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:public-keys {kid-65 (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:public-keys {"k1" (.getPrivate ed-kp)}} o)
      #(rs/ed25519-provider {:kid "k1" :public-keys {"k1" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:private-key (.getPrivate ed-kp) :public-keys {"k1" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:kid "k2" :private-key (.getPrivate ed-kp) :public-keys {"k1" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider {:kid "k1" :private-key (.getPublic ed-kp) :public-keys {"k1" (.getPublic ed-kp)}} o)
      #(rs/ed25519-provider ed-kp {:serializer nil})
      #(rs/ed25519-provider ed-kp (assoc o :max-token-bytes 0))
      #(rs/ed25519-provider ed-kp (assoc o :max-token-bytes -5))
      #(rs/aes-gcm-provider nil o)
      #(rs/aes-gcm-provider hmac-k o)
      #(rs/aes-gcm-provider {:kid "k1" :keys {}} o)
      #(rs/aes-gcm-provider {:kid "missing" :keys {"k1" aes-k}} o)
      #(rs/aes-gcm-provider {:kid "" :keys {"" aes-k}} o)
      #(rs/aes-gcm-provider {:kid "bad/id" :keys {"bad/id" aes-k}} o)
      #(rs/aes-gcm-provider {:kid kid-65 :keys {kid-65 aes-k}} o)
      #(rs/aes-gcm-provider {:kid "k1" :keys {"k1" hmac-k}} o)
      #(rs/aes-gcm-provider {:kid "k1" :keys {"k1" :auto}} o)
      #(rs/aes-gcm-provider aes-k (assoc o :max-token-bytes 0))
      #(rs/aes-gcm-provider aes-k (assoc o :max-token-bytes "512"))
      #(rs/kv-provider nil {:ttl-ms -1})
      #(rs/kv-provider (rs/memory-store) {:serialized? "yes"})
      #(rs/memory-store {:max-entries 0})
      #(rs/memory-store {:max-entries -1})
      #(rs/memory-store {:max-entries "10"})
      #(rs/memory-store {:cleanup-interval-ms 0})
      #(rs/memory-store {:cleanup-interval-ms -1})
      #(rs/memory-store {:cleanup-interval-ms 1.5})
      #(rs/memory-store {:cleanup-interval-ms "100"}))))

(defn- store-full? [f]
  (try (f) false
       (catch clojure.lang.ExceptionInfo e
         (= ::rs/store-full (:type (ex-data e))))))

(deftest memory-store-test
  (let [t (atom 0)
        now (atom 1000)]
    (with-redefs [rs/mono-ns #(deref t)
                  rs/now #(deref now)]
      (let [store (rs/memory-store {:max-entries 2 :cleanup-interval-ms 1000})]
        (rs/store! store "expired" {:v 1} 999)
        (rs/store! store "live" {:v 2} 60000)
        (testing "overwrites of live and expired entries succeed at capacity"
          (rs/store! store "live" {:v 22} 60000)
          (rs/store! store "expired" {:v 11} 999)
          (is (= {:full? true
                  :live {:v 22}}
                 {:full? (store-full? #(rs/store! store "extra" {:v 9} 60000))
                  :live (rs/lookup store "live")})))
        (testing "lookup returns observed expired entry, evicts it, and frees capacity"
          (let [first-read (rs/lookup store "expired")
                second-read (rs/lookup store "expired")]
            (rs/store! store "new" {:v 3} 60000)
            (is (= {:first-read {:v 11}
                    :second-read nil
                    :new {:v 3}
                    :full-again? true}
                   {:first-read first-read
                    :second-read second-read
                    :new (rs/lookup store "new")
                    :full-again? (store-full? #(rs/store! store "more" {:v 4} 60000))}))))
        (testing "delete frees capacity and cleanup! counts removals"
          (rs/delete! store "live")
          (rs/store! store "expired2" {:v 5} 999)
          (is (= {:deleted nil
                  :cleaned 1
                  :after-cleanup nil}
                 {:deleted (rs/lookup store "live")
                  :cleaned (rs/cleanup! store)
                  :after-cleanup (rs/lookup store "expired2")})))))))

(deftest memory-store-concurrent-overwrite-eviction-test
  (testing "cleanup! does not remove a replacement installed after observing an expired entry"
    (doseq [[label replacement] [[:identical-contents [{:v 1} 100]]
                                 [:live-replacement [{:v 2} 500]]]]
      (testing (name label)
        (let [mono (atom 0)
              now (atom 200)
              pause? (atom true)
              observed (promise)
              release (promise)]
          (with-redefs [rs/mono-ns #(deref mono)
                        rs/now (fn []
                                 (when (compare-and-set! pause? true false)
                                   (deliver observed true)
                                   (deref release 2000 nil))
                                 @now)]
            (let [store (rs/memory-store {:max-entries 2 :cleanup-interval-ms 60000})]
              (rs/store! store "k" {:v 1} 100)
              (let [cleanup-fut (future (rs/cleanup! store))]
                (is (true? (deref observed 2000 :timeout)))
                (apply rs/store! store "k" replacement)
                (deliver release true)
                (let [removed (deref cleanup-fut 2000 :timeout)]
                  (reset! now 50)
                  (is (= {:removed 0
                          :stored (first replacement)}
                         {:removed removed
                          :stored (rs/lookup store "k")}))))))))))
  (testing "lookup lazy eviction does not remove a concurrent replacement"
    (let [mono (atom 0)
          pause? (atom true)
          observed (promise)
          release (promise)]
      (with-redefs [rs/mono-ns #(deref mono)
                    rs/now (fn []
                             (when (compare-and-set! pause? true false)
                               (deliver observed true)
                               (deref release 2000 nil))
                             200)]
        (let [store (rs/memory-store {:max-entries 2 :cleanup-interval-ms 60000})]
          (rs/store! store "k" {:v :old} 100)
          (let [lookup-fut (future (rs/lookup store "k"))]
            (is (true? (deref observed 2000 :timeout)))
            (rs/store! store "k" {:v :new} 500)
            (deliver release true)
            (is (= {:observed {:v :old}
                    :current {:v :new}}
                   {:observed (deref lookup-fut 2000 :timeout)
                    :current (rs/lookup store "k")}))))))))

(deftest memory-store-throttled-cleanup-test
  (let [ms->ns #(* % 1000000)
        orig-sweep @#'rs/sweep!]
    (testing "repeated full-store writes are throttled, explicit cleanup! bypasses throttle, and writes recover after interval"
      (let [mono (atom 0)
            now (atom 1000)
            cleanups (atom 0)]
        (with-redefs [rs/mono-ns #(deref mono)
                      rs/now #(deref now)
                      rs/sweep! (fn [m] (swap! cleanups inc) (orig-sweep m))]
          (let [store (rs/memory-store {:max-entries 2 :cleanup-interval-ms 1000})]
            (rs/store! store "a" {:v 1} 1500)
            (rs/store! store "b" {:v 2} 5000)
            (reset! now 2000)
            (reset! mono (ms->ns 500))
            (let [full-before-interval (store-full? #(rs/store! store "c" {:v 3} 5000))
                  cleanups-before-interval @cleanups
                  _ (reset! mono (ms->ns 1000))
                  _ (rs/store! store "c" {:v 3} 5000)
                  cleanups-after-interval @cleanups
                  c-val (rs/lookup store "c")
                  ;; expire "b" and "c" while inside next interval: throttled store! rejects without scanning
                  _ (reset! now 6000)
                  _ (reset! mono (ms->ns 1500))
                  full-during-throttle (store-full? #(rs/store! store "d" {:v 4} 9000))
                  cleanups-during-throttle @cleanups
                  ;; explicit cleanup! bypasses interval throttle immediately
                  explicit-cleaned (rs/cleanup! store)]
              (rs/store! store "d" {:v 4} 9000)
              (is (= {:full-before-interval true
                      :cleanups-before-interval 0
                      :cleanups-after-interval 1
                      :c {:v 3}
                      :full-during-throttle true
                      :cleanups-during-throttle 1
                      :explicit-cleaned 2
                      :d {:v 4}}
                     {:full-before-interval full-before-interval
                      :cleanups-before-interval cleanups-before-interval
                      :cleanups-after-interval cleanups-after-interval
                      :c c-val
                      :full-during-throttle full-during-throttle
                      :cleanups-during-throttle cleanups-during-throttle
                      :explicit-cleaned explicit-cleaned
                      :d (rs/lookup store "d")})))))))
    (testing "automatic cleanup reclaims expired entries on store! even below capacity"
      (let [mono (atom 0)
            now (atom 1000)]
        (with-redefs [rs/mono-ns #(deref mono)
                      rs/now #(deref now)]
          (let [store (rs/memory-store {:max-entries 10 :cleanup-interval-ms 1000})]
            (rs/store! store "exp" {:v 1} 1500)
            (reset! now 2000)
            (reset! mono (ms->ns 1000))
            (rs/store! store "live" {:v 2} 5000)
            (is (= {:exp nil :live {:v 2}}
                   {:exp (rs/lookup store "exp") :live (rs/lookup store "live")}))))))
    (testing ":cleanup-interval-ms nil disables the interval throttle and :max-entries nil disables the cap"
      (let [mono (atom 0)
            now (atom 1000)]
        (with-redefs [rs/mono-ns #(deref mono)
                      rs/now #(deref now)]
          (let [store (rs/memory-store {:max-entries 1 :cleanup-interval-ms nil})
                unbounded (rs/memory-store {:max-entries nil})]
            (rs/store! store "a" {:v 1} 999)
            (rs/store! store "b" {:v 2} 999)
            (rs/store! store "c" {:v 3} 5000)
            (rs/store! unbounded "u1" {:v 1} 5000)
            (rs/store! unbounded "u2" {:v 2} 5000)
            (is (= {:a nil :b nil :c {:v 3} :u1 {:v 1} :u2 {:v 2}}
                   {:a (rs/lookup store "a")
                    :b (rs/lookup store "b")
                    :c (rs/lookup store "c")
                    :u1 (rs/lookup unbounded "u1")
                    :u2 (rs/lookup unbounded "u2")}))))))
    (testing "concurrent writers await an in-flight automatic cleanup without starting a second scan"
      (let [mono (atom 0)
            now (atom 2000)
            scan-started (promise)
            release-scan (promise)
            cleanups (atom 0)]
        (with-redefs [rs/mono-ns #(deref mono)
                      rs/now #(deref now)
                      rs/sweep! (fn [m]
                                  (swap! cleanups inc)
                                  (deliver scan-started true)
                                  (deref release-scan 2000 nil)
                                  (orig-sweep m))]
          (let [store (rs/memory-store {:max-entries 3 :cleanup-interval-ms 1000})]
            (rs/store! store "e1" {:v 1} 1000)
            (rs/store! store "e2" {:v 2} 1000)
            (rs/store! store "live" {:v 3} 9000)
            (reset! mono (ms->ns 1000))
            (let [writer-a (future (rs/store! store "a" {:v 4} 9000))
                  _ (is (true? (deref scan-started 2000 :timeout)))
                  writer-b-thread (promise)
                  writer-b (future
                             (deliver writer-b-thread (Thread/currentThread))
                             (rs/store! store "b" {:v 5} 9000))
                  ^Thread t (deref writer-b-thread 2000 nil)
                  start (System/nanoTime)
                  timeout-ns (ms->ns 2000)]
              (while (and t
                          (not= Thread$State/WAITING (.getState t))
                          (< (unchecked-subtract (System/nanoTime) start) timeout-ns))
                (Thread/yield))
              (let [b-waiting? (= Thread$State/WAITING (.getState t))]
                (deliver release-scan true)
                (deref writer-a 2000 :timeout)
                (deref writer-b 2000 :timeout)
                (is (= {:b-waiting? true
                        :cleanups 1
                        :e1 nil
                        :e2 nil
                        :live {:v 3}
                        :a {:v 4}
                        :b {:v 5}}
                       {:b-waiting? b-waiting?
                        :cleanups @cleanups
                        :e1 (rs/lookup store "e1")
                        :e2 (rs/lookup store "e2")
                        :live (rs/lookup store "live")
                        :a (rs/lookup store "a")
                        :b (rs/lookup store "b")}))))))))
    (testing "concurrent writers below capacity proceed without stalling on an in-flight sweep"
      (let [mono (atom 0)
            now (atom 2000)
            scan-started (promise)
            release-scan (promise)
            cleanups (atom 0)]
        (with-redefs [rs/mono-ns #(deref mono)
                      rs/now #(deref now)
                      rs/sweep! (fn [m]
                                  (swap! cleanups inc)
                                  (deliver scan-started true)
                                  (deref release-scan 2000 nil)
                                  (orig-sweep m))]
          (let [store (rs/memory-store {:max-entries 4 :cleanup-interval-ms 1000})]
            (rs/store! store "e1" {:v 1} 1000)
            (rs/store! store "e2" {:v 2} 1000)
            (rs/store! store "live" {:v 3} 9000)
            (reset! mono (ms->ns 1000))
            (let [writer-a (future (rs/store! store "a" {:v 4} 9000))
                  _ (is (true? (deref scan-started 2000 :timeout)))
                  ;; Store is below capacity (3 < 4), so writer-b completes immediately without waiting.
                  writer-b (future (rs/store! store "b" {:v 5} 9000))
                  b-before-release (deref writer-b 1000 :blocked)
                  ;; Store is now at capacity (4 == 4), so writer-c awaits the in-flight sweep.
                  writer-c-thread (promise)
                  writer-c (future
                             (deliver writer-c-thread (Thread/currentThread))
                             (rs/store! store "c" {:v 6} 9000))
                  ^Thread t (deref writer-c-thread 2000 nil)
                  start (System/nanoTime)
                  timeout-ns (ms->ns 2000)]
              (while (and t
                          (not= Thread$State/WAITING (.getState t))
                          (< (unchecked-subtract (System/nanoTime) start) timeout-ns))
                (Thread/yield))
              (let [c-waiting? (= Thread$State/WAITING (.getState t))
                    b-visible-during-scan (rs/lookup store "b")]
                (deliver release-scan true)
                (deref writer-a 2000 :timeout)
                (deref writer-c 2000 :timeout)
                (is (= {:b-before-release nil
                        :b-visible-during-scan {:v 5}
                        :c-waiting? true
                        :cleanups 1
                        :e1 nil
                        :e2 nil
                        :live {:v 3}
                        :a {:v 4}
                        :b {:v 5}
                        :c {:v 6}}
                       {:b-before-release b-before-release
                        :b-visible-during-scan b-visible-during-scan
                        :c-waiting? c-waiting?
                        :cleanups @cleanups
                        :e1 (rs/lookup store "e1")
                        :e2 (rs/lookup store "e2")
                        :live (rs/lookup store "live")
                        :a (rs/lookup store "a")
                        :b (rs/lookup store "b")
                        :c (rs/lookup store "c")}))))))))
    (testing "cleanup interval survives monotonic clock wraparound across Long/MAX_VALUE"
      (let [start (- Long/MAX_VALUE (ms->ns 500))
            mono (atom start)
            now (atom 1000)]
        (with-redefs [rs/mono-ns #(deref mono)
                      rs/now #(deref now)]
          (let [store (rs/memory-store {:max-entries 2 :cleanup-interval-ms 1000})]
            (rs/store! store "exp" {:v 1} 1500)
            (reset! now 2000)
            ;; 999ms later (wrapped past Long/MAX_VALUE into negative longs): still throttled
            (reset! mono (unchecked-add start (ms->ns 999)))
            (rs/store! store "a" {:v 2} 5000)
            (let [full-before-interval (store-full? #(rs/store! store "b" {:v 3} 5000))]
              ;; 1000ms later (wrapped): cleanup runs and reclaims "exp"
              (reset! mono (unchecked-add start (ms->ns 1000)))
              (rs/store! store "b" {:v 3} 5000)
              (is (= {:full-before-interval true
                      :exp nil
                      :a {:v 2}
                      :b {:v 3}}
                     {:full-before-interval full-before-interval
                      :exp (rs/lookup store "exp")
                      :a (rs/lookup store "a")
                      :b (rs/lookup store "b")})))))))))

(deftest kv-token-test
  (let [store (rs/memory-store)
        t (rs/emit-state (rs/kv-provider store nil) binding* {:secret 1})]
    (is (re-matches #"k1\.[A-Za-z0-9_-]{43}" t))
    (is (not (str/includes? t "secret")))))

(deftest kv-format-check-before-storage-test
  (let [lookups (atom [])
        store (reify rs/KVStore
                (store! [_ _ _ _] nil)
                (lookup [_ k] (swap! lookups conj k) nil)
                (delete! [_ _] nil))
        p (rs/kv-provider store nil)
        valid-handle (apply str (repeat 43 "A"))]
    (testing "malformed and missing tokens never reach KVStore/lookup"
      (are [token expected]
           (= {:reason expected :lookups []}
              (do (reset! lookups [])
                  {:reason (reason #(rs/recall-state p binding* token))
                   :lookups @lookups}))
        nil :missing
        123 :missing
        "" :malformed
        "garbage" :malformed
        "k1." :malformed
        "k1.short" :malformed
        (str "x9." valid-handle) :malformed
        (str "k1." (subs valid-handle 0 42) "=") :malformed
        (str "k1." (subs valid-handle 0 42) "+") :malformed
        (str "k1." (subs valid-handle 0 42) "/") :malformed
        (str "k1." (subs valid-handle 0 42) "B") :malformed
        (str "k1." valid-handle "A") :malformed
        (str "k1." valid-handle "\n") :malformed
        (str "k1." (apply str (repeat 10000 "A"))) :malformed))
    (testing "a well-formed unknown handle reaches storage and reports :not-found"
      (reset! lookups [])
      (is (= {:reason :not-found :lookups [valid-handle]}
             {:reason (reason #(rs/recall-state p binding* (str "k1." valid-handle)))
              :lookups @lookups})))))

(deftest max-token-bytes-test
  (is (= (* 512 1024) rs/default-max-token-bytes))
  (let [crypto-providers (fn [opts] (dissoc (providers opts) :kv))]
    (with-redefs [rs/now (constantly 1000000)]
      (testing "exact limit succeeds and one byte over fails on both emit and recall"
        (doseq [[k default-p] (crypto-providers nil)]
          (testing k
            (let [sample (rs/emit-state default-p binding* {:step 1})
                  exact-len (count sample)
                  exact-p (get (crypto-providers {:max-token-bytes exact-len}) k)
                  smaller-p (get (crypto-providers {:max-token-bytes (dec exact-len)}) k)
                  emitted (rs/emit-state exact-p binding* {:step 1})]
              (is (= {:exact-length exact-len
                      :exact-recall {:step 1}
                      :over-emit {:type ::rs/token-too-large
                                  :token-bytes exact-len
                                  :max-token-bytes (dec exact-len)}
                      :over-recall {:message "Invalid request state"
                                    :data {:type ::rs/invalid-state :reason :malformed}}}
                     {:exact-length (count emitted)
                      :exact-recall (rs/recall-state exact-p binding* emitted)
                      :over-emit (:data (invalid-error #(rs/emit-state smaller-p binding* {:step 1})))
                      :over-recall (invalid-error #(rs/recall-state smaller-p binding* emitted))}))))))
      (testing "oversized recall rejects as :malformed before crypto verification"
        (let [p (rs/ed25519-provider ed-kp {:serializer (edn/serde) :max-token-bytes 10})]
          (is (= {:message "Invalid request state"
                  :data {:type ::rs/invalid-state :reason :malformed}}
                 (invalid-error #(rs/recall-state p binding* "s1.default.AAA.AAA"))))))
      (testing "default 512 KiB limit rejects oversized tokens while explicit nil opts out"
        (let [large-value {:blob (apply str (repeat (* 400 1024) "a"))}]
          (doseq [[k default-p] (crypto-providers nil)]
            (testing k
              (let [unbounded-p (get (crypto-providers {:max-token-bytes nil}) k)
                    large-token (rs/emit-state unbounded-p binding* large-value)]
                (is (= {:exceeds-default? true
                        :unbounded-recall large-value
                        :default-emit-type ::rs/token-too-large
                        :default-recall-reason :malformed}
                       {:exceeds-default? (> (count large-token) rs/default-max-token-bytes)
                        :unbounded-recall (rs/recall-state unbounded-p binding* large-token)
                        :default-emit-type (:type (:data (invalid-error #(rs/emit-state default-p binding* large-value))))
                        :default-recall-reason (reason #(rs/recall-state default-p binding* large-token))}))))))))))

(defn- sign-raw-hmac-payload
  "Builds a validly signed h1 token with an arbitrary raw UTF-8 envelope payload."
  [^SecretKey key ^String payload-str]
  (let [enc (.withoutPadding (Base64/getUrlEncoder))
        signed (str "h1.default." (.encodeToString enc (.getBytes payload-str StandardCharsets/UTF_8)))
        mac (doto (Mac/getInstance "HmacSHA256") (.init key))
        sig (.doFinal mac (.getBytes signed StandardCharsets/UTF_8))]
    (str signed "." (.encodeToString enc sig))))

(deftest string-keyed-envelopes-test
  (let [serializers {:edn (edn/serde)
                     :nippy (nippy/serde)
                     :charred-str (charred/serde {:key-fn identity})
                     :jsonista-str (jsonista/serde {:decode-key-fn false})}]
    (testing "round-trips values and bindings (including nil and false) across providers and serializers"
      (doseq [[sname serde] serializers
              [pname p] (dissoc (providers {:serializer serde}) :kv)
              [b v] [[binding* {"step" 1 "ok" true}]
                     [nil nil]
                     [nil false]
                     [false nil]
                     [false false]
                     [{:principal "alice"} false]]]
        (testing (str sname " " pname " binding=" (pr-str b) " value=" (pr-str v))
          (is (= v (rs/recall-state p b (rs/emit-state p b v)))))))
    (testing "binding mismatch and expiry work with string-keyed serializers"
      (doseq [[sname serde] (select-keys serializers [:edn :charred-str :jsonista-str])]
        (testing sname
          (let [p (rs/hmac-provider hmac-k {:serializer serde :ttl-ms 1000})
                t (rs/emit-state p binding* false)
                wrong-b (assoc binding* :principal "bob")]
            (is (= {:live false
                    :wrong-binding :binding-mismatch
                    :expired-wrong-binding :binding-mismatch
                    :expired-right-binding :expired}
                   {:live (rs/recall-state p binding* t)
                    :wrong-binding (reason #(rs/recall-state p wrong-b t))
                    :expired-wrong-binding (with-redefs [rs/now #(+ (System/currentTimeMillis) 5000)]
                                             (reason #(rs/recall-state p wrong-b t)))
                    :expired-right-binding (with-redefs [rs/now #(+ (System/currentTimeMillis) 5000)]
                                             (reason #(rs/recall-state p binding* t)))}))))))
    (testing "authenticated malformed envelopes are rejected as :malformed"
      (let [future-exp (+ (System/currentTimeMillis) 60000)
            json-p (rs/hmac-provider hmac-k {:serializer (charred/serde {:key-fn identity})})
            edn-p (rs/hmac-provider hmac-k {:serializer (edn/serde)})]
        (are [provider payload]
             (= :malformed (reason #(rs/recall-state provider nil (sign-raw-hmac-payload hmac-k payload))))
          json-p "{not-json"
          json-p "[1,2,3]"
          json-p (str "{\"v\":2,\"e\":" future-exp ",\"b\":null,\"d\":1}")
          json-p (str "{\"v\":1,\"e\":" future-exp ",\"b\":null}")
          json-p (str "{\"v\":1,\"e\":" future-exp ",\"d\":1}")
          json-p "{\"v\":1,\"b\":null,\"d\":1}"
          json-p "{\"v\":1,\"e\":\"soon\",\"b\":null,\"d\":1}"
          json-p (str "{\"v\":1,\"e\":" (+ future-exp 0.5) ",\"b\":null,\"d\":1}")
          edn-p "{:v 1 :e ##Inf :b nil :d 1}"
          edn-p "{:v 1 :e 1.5 :b nil :d 1}"
          edn-p "{:v 1 :e 1 :b nil}"
          edn-p "{:v 1 :e 1 :d nil}")))))

(defrecord DigestRecA [a b])
(defrecord DigestRecB [a b])

(deftest params-digest-test
  (let [m-abc (array-map :a 1 :b 2 :c 3)
        m-cba (array-map :c 3 :b 2 :a 1)
        m-sorted (sorted-map :a 1 :b 2 :c 3)
        m-hash (hash-map :a 1 :b 2 :c 3)
        s-asc (sorted-set-by compare 1 2 3)
        s-desc (sorted-set-by #(compare %2 %1) 1 2 3)
        s-hash (hash-set 1 2 3)
        nested-1 (array-map :users (sorted-set-by #(compare (:id %1) (:id %2))
                                                  (array-map :id 1 :tags (sorted-set-by compare "a" "b"))
                                                  (array-map :id 2 :tags (sorted-set-by compare "c" "d")))
                            :items [(array-map :x 1 :y 2) (array-map :y 4 :x 3)])
        nested-2 (array-map :items [(array-map :y 2 :x 1) (array-map :x 3 :y 4)]
                            :users (sorted-set-by #(compare (:id %2) (:id %1))
                                                  (array-map :tags (sorted-set-by #(compare %2 %1) "d" "c") :id 2)
                                                  (array-map :tags (sorted-set-by #(compare %2 %1) "b" "a") :id 1)))
        rec-1 (assoc (->DigestRecA 1 2) :x 10 :y 20)
        rec-2 (assoc (->DigestRecA 1 2) :y 20 :x 10)
        d rs/params-digest]
    (is (= {:map-orders-differ? true
            :set-orders-differ? true
            :rec-orders-differ? true}
           {:map-orders-differ? (not= (seq m-abc) (seq m-cba))
            :set-orders-differ? (not= (seq s-asc) (seq s-desc))
            :rec-orders-differ? (not= (seq rec-1) (seq rec-2))}))
    (is (= {:maps-equal? true
            :sets-equal? true
            :nested-equal? true
            :mixed-keys-order-independent? true
            :seq-types-equal? true
            :record-extra-keys-equal? true
            :seq-order-distinct? true
            :mixed-key-values-distinct? true
            :kw-vs-str-map-distinct? true
            :set-vs-vec-distinct? true
            :map-vs-entries-distinct? true
            :boundary-strings-distinct? true
            :boundary-nested-seqs-distinct? true
            :record-vs-map-distinct? true
            :record-classes-distinct? true
            :distinct-leaf-kinds-count 8
            :clojure-ints-equal? true
            :clojure-decimals-equal? true
            :clojure-signed-zero-equal? true
            :clojure-numeric-categories-distinct? true
            :nil-opts-uses-default? true
            :nil-numbers-uses-default? true
            :value-policy-equates-long-double? true
            :compiled-value-policy-equates-long-double? true
            :strict-policy-separates-int-long? true
            :include-meta-preserves-clojure-numbers? true
            :include-meta-distinguishes-meta? true}
           {:maps-equal? (apply = (map d [m-abc m-cba m-sorted m-hash]))
            :sets-equal? (apply = (map d [s-asc s-desc s-hash]))
            :nested-equal? (= (d nested-1) (d nested-2))
            :mixed-keys-order-independent? (= (d (array-map :a 1 "a" 2 1 :one))
                                              (d (array-map 1 :one "a" 2 :a 1)))
            :seq-types-equal? (apply = (map d [[1 2 3] '(1 2 3) (lazy-seq [1 2 3])]))
            :record-extra-keys-equal? (= (d rec-1) (d rec-2))
            :seq-order-distinct? (not= (d [1 2]) (d [2 1]))
            :mixed-key-values-distinct? (not= (d {:a 1 "a" 2}) (d {:a 2 "a" 1}))
            :kw-vs-str-map-distinct? (not= (d {:a 1}) (d {"a" 1}))
            :set-vs-vec-distinct? (not= (d #{1 2}) (d [1 2]))
            :map-vs-entries-distinct? (not= (d {:a 1}) (d [[:a 1]]))
            :boundary-strings-distinct? (not= (d ["ab" "c"]) (d ["a" "bc"]))
            :boundary-nested-seqs-distinct? (not= (d [[1] [2 3]]) (d [[1 2] [3]]))
            :record-vs-map-distinct? (not= (d (->DigestRecA 1 2)) (d {:a 1 :b 2}))
            :record-classes-distinct? (not= (d (->DigestRecA 1 2)) (d (->DigestRecB 1 2)))
            :distinct-leaf-kinds-count (count (set (map d [nil false true "true" :a "a" 'a 1])))
            :clojure-ints-equal? (apply = (map d [1 (int 1) 1N]))
            :clojure-decimals-equal? (= (d 1.0M) (d 1.00M))
            :clojure-signed-zero-equal? (= (d 0.0) (d -0.0))
            :clojure-numeric-categories-distinct? (= 3 (count (set (map d [1 1.0 1M]))))
            :nil-opts-uses-default? (= (d {:a 1}) (d {:a 1} nil))
            :nil-numbers-uses-default? (not= (d 1 {:numbers nil}) (d 1.0 {:numbers nil}))
            :value-policy-equates-long-double? (= (d 1 {:numbers :value}) (d 1.0 {:numbers :value}))
            :compiled-value-policy-equates-long-double?
            (let [opts (eb/options {:numbers :value})]
              (= (d 1 opts) (d 1.0 opts)))
            :strict-policy-separates-int-long? (not= (d 1 {:numbers :strict}) (d (int 1) {:numbers :strict}))
            :include-meta-preserves-clojure-numbers? (not= (d 1 {:include-meta? true}) (d 1.0 {:include-meta? true}))
            :include-meta-distinguishes-meta?
            (not= (d (with-meta [1] {:a 1}) {:include-meta? true})
                  (d (with-meta [1] {:a 2}) {:include-meta? true}))}))
    (are [opts] (thrown? IllegalArgumentException (rs/params-digest {:a 1} opts))
      :bad
      {:unknown true}
      {:numbers :unknown})))
