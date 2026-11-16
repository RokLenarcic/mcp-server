(ns org.clojars.roklenarcic.mcp-server.request-state-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is are testing]]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.request-state :as rs]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization.nippy :as nippy])
  (:import (java.util Base64)))

(def hmac-k (rs/hmac-key "0123456789abcdef0123456789abcdef"))
(def ed-kp (rs/ed25519-key-pair))
(def aes-k (rs/generate-aes-key))

(defn providers
  "Providers under test, keyed by name."
  ([] (providers nil))
  ([opts]
   (let [o (merge {:serializer (edn/serde)} opts)]
     {:hmac (rs/hmac-provider hmac-k o)
      :ed25519 (rs/ed25519-provider (.getPrivate ed-kp) (.getPublic ed-kp) o)
      :aes-gcm (rs/aes-gcm-provider aes-k o)
      :kv (rs/kv-provider (rs/memory-store) o)})))

(def binding* {:principal "alice" :operation ["tools/call" "ask"]})

(defn reason [f]
  (try (f) ::no-error
       (catch clojure.lang.ExceptionInfo e
         (when (= ::rs/invalid-state (:type (ex-data e))) (:reason (ex-data e))))))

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

(deftest expiry-test
  (doseq [[k p] (providers {:ttl-ms -1})]
    (testing k
      ;; the memory store does not return expired entries
      (is (= (if (= k :kv) :not-found :expired)
             (reason #(rs/recall-state p binding* (rs/emit-state p binding* 1))))))))

(deftest wrong-key-test
  (let [o {:serializer (edn/serde)}
        other-ed (rs/ed25519-key-pair)]
    (are [emitter recaller]
         (= :verification-failed (reason #(rs/recall-state recaller binding* (rs/emit-state emitter binding* 1))))
      (rs/hmac-provider hmac-k o) (rs/hmac-provider (rs/hmac-key (apply str (repeat 32 "z"))) o)
      (rs/aes-gcm-provider aes-k o) (rs/aes-gcm-provider (rs/generate-aes-key) o)
      (rs/ed25519-provider (.getPrivate ed-kp) (.getPublic ed-kp) o)
      (rs/ed25519-provider nil (.getPublic other-ed) o))))

(deftest signed-payload-tamper-test
  (testing "a re-encoded payload with a valid structure but no matching signature is rejected"
    (let [p (rs/hmac-provider hmac-k {:serializer (edn/serde)})
          [prefix _ sig] (str/split (rs/emit-state p binding* {:admin false}) #"\.")
          forged (.encodeToString (.withoutPadding (Base64/getUrlEncoder))
                                  (.getBytes (pr-str {:v 1 :d {:admin true} :e Long/MAX_VALUE :b binding*}) "UTF-8"))]
      (is (= :verification-failed (reason #(rs/recall-state p binding* (str prefix "." forged "." sig))))))))

(deftest ed25519-verify-only-test
  (let [verifier (rs/ed25519-provider nil (.getPublic ed-kp) {:serializer (edn/serde)})
        signer (rs/ed25519-provider (.getPrivate ed-kp) (.getPublic ed-kp) {:serializer (edn/serde)})]
    (is (= 1 (rs/recall-state verifier binding* (rs/emit-state signer binding* 1))))
    (is (thrown? clojure.lang.ExceptionInfo (rs/emit-state verifier binding* 1)))))

(deftest key-validation-test
  (are [f] (thrown? clojure.lang.ExceptionInfo (f))
    #(rs/hmac-key "short")
    #(rs/aes-key (byte-array 32))))

(deftest memory-store-test
  (let [store (rs/memory-store {:max-entries 2})
        now (System/currentTimeMillis)]
    (rs/store! store "expired" {:v 1} (dec now))
    (rs/store! store "live" {:v 2} (+ now 60000))
    (is (= {:expired nil :live {:v 2}}
           {:expired (rs/lookup store "expired") :live (rs/lookup store "live")}))
    (testing "full store cleans up expired entries before storing"
      (rs/store! store "new" {:v 3} (+ now 60000))
      (is (= {:v 3} (rs/lookup store "new"))))
    (testing "throws when full of live entries"
      (is (= ::rs/store-full
             (try (rs/store! store "more" {:v 4} (+ now 60000))
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (rs/delete! store "live")
    (is (nil? (rs/lookup store "live")))
    (rs/store! store "expired2" {:v 5} (dec now))
    (is (= 1 (rs/cleanup! store)))))

(deftest kv-token-test
  (let [store (rs/memory-store)
        t (rs/emit-state (rs/kv-provider store nil) binding* {:secret 1})]
    (is (re-matches #"k1\.[A-Za-z0-9_-]{43}" t))
    (is (not (str/includes? t "secret")))))

(deftest params-digest-test
  (is (= (rs/params-digest (edn/serde) {:a 1}) (rs/params-digest (edn/serde) {:a 1})))
  (is (not= (rs/params-digest (edn/serde) {:a 1}) (rs/params-digest (edn/serde) {:a 2}))))
