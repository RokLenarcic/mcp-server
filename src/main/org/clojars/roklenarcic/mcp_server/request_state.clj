(ns org.clojars.roklenarcic.mcp-server.request-state
  "Providers for MRTR requestState values.

  The requestState returned in an input-required result passes through the
  client and comes back on retry, so it is attacker-controlled input. A
  StateProvider turns a value into an opaque requestState string and back,
  verifying it on the way in:

  - hmac-provider    - serialized value + HMAC-SHA256 (readable by the client)
  - ed25519-provider - serialized value + Ed25519 signature (readable by the client)
  - aes-gcm-provider - AES-GCM encrypted value (not readable by the client)
  - kv-provider      - random 256-bit handle, the value is kept in a KVStore

  Every state carries an expiry (provider :ttl in seconds) and a binding, which
  identifies who and what the state was issued for, e.g.
  {:principal \"alice\" :operation [\"tools/call\" \"book-flight\"]}. The
  binding given to recall-state must equal the one given to emit-state.

  States can be recalled any number of times until they expire. Neither
  signing nor encryption prevents replay within the expiry window.

  Example:

    (def states (request-state/hmac-provider
                  (request-state/hmac-key (System/getenv \"MCP_STATE_KEY\"))
                  {:serializer (edn/serde) :ttl 600}))

    ;; Single-process ephemeral key (construct once and reuse; restarting
    ;; invalidates in-flight tokens):
    (def ephemeral-states (request-state/aes-gcm-provider :auto {:serializer (edn/serde)}))

    ;; Key ring for zero-downtime key rotation:
    (def rotating-states
      (request-state/aes-gcm-provider
        {:kid \"k2\" :keys {\"k1\" old-key \"k2\" new-key}}
        {:serializer (edn/serde)}))

    ;; in a tool handler
    (let [binding {:principal user :operation [\"tools/call\" \"book-flight\"]}]
      (if-let [token (core/request-state request)]
        (let [state (request-state/recall-state states binding token)]
          ...continue with state...)
        (core/input-required {\"confirm\" (core/elicitation-input ...)}
                             (request-state/emit-state states binding {:step 1}))))

  recall-state throws ex-info with message \"Invalid request state\", :type
  ::invalid-state, and a :reason (:missing, :malformed, :verification-failed,
  :expired, :binding-mismatch or :not-found) in ex-data for server-side
  diagnostics. Signed and encrypted providers bound encoded token length with
  :max-token-bytes (default 512 KiB; pass nil to opt out) and throw ex-info
  with :type ::token-too-large when emit-state would exceed it."
  (:require [equibytes.core :as eb]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.nio.charset StandardCharsets)
           (java.security InvalidKeyException KeyPair KeyPairGenerator MessageDigest PrivateKey PublicKey SecureRandom Signature SignatureException)
           (java.util Arrays Base64 Base64$Decoder Base64$Encoder Iterator Map$Entry)
           (java.util.concurrent ConcurrentHashMap CountDownLatch)
           (javax.crypto BadPaddingException Cipher Mac SecretKey)
           (javax.crypto.spec GCMParameterSpec SecretKeySpec)))

(defprotocol StateProvider
  (emit-state [provider binding value]
    "Returns an opaque requestState string carrying value, bound to binding.
     Throws ex-info with :type ::token-too-large if a provider's :max-token-bytes
     limit is exceeded.")
  (recall-state [provider binding token]
    "Returns the value of a requestState string created with emit-state with an
     equal binding. Throws ex-info with message \"Invalid request state\", :type
     ::invalid-state, and :reason in ex-data otherwise."))

(defprotocol KVStore
  "Storage for kv-provider. Implementations are responsible for physically
   removing expired entries (e.g. with a TTL in the backing store); the
   provider checks expiry on recall regardless."
  (store! [store key entry expires-at]
    "Stores entry (a map) under the string key, expires-at is epoch millis.")
  (lookup [store key]
    "Returns the stored map with :binding, :value and :expires-at, or nil if
     absent. Preserve :binding and :value even when their values are nil.")
  (delete! [store key] "Removes the entry."))

;; --- helpers ---------------------------------------------------------------------

(def default-ttl (* 15 60))

(def default-max-token-bytes (* 512 1024))

(def default-kid
  "Default key ID used by single-key and :auto providers, enabling zero-downtime
   rotation by upgrading to a key ring containing {\"default\" old-key \"k2\" new-key}."
  "default")

(def ^:private random (delay (SecureRandom.)))

(def ^:private ^Base64$Encoder url-encoder (.withoutPadding (Base64/getUrlEncoder)))
(def ^:private ^Base64$Decoder url-decoder (Base64/getUrlDecoder))

(def ^:private ^bytes b64url-values
  (let [table (byte-array 128 (byte -1))
        alphabet "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"]
    (dotimes [i (.length alphabet)]
      (aset table (int (.charAt alphabet i)) (byte i)))
    table))

(defn- b64url-val ^long [^long ch]
  (if (and (>= ch 0) (< ch 128))
    (long (aget ^bytes b64url-values (int ch)))
    -1))

(defn- b64 ^String [^bytes b] (.encodeToString url-encoder b))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- random-bytes ^bytes [n]
  (let [b (byte-array n)] (.nextBytes ^SecureRandom @random b) b))

(defn- invalid [reason]
  (throw (ex-info "Invalid request state" {:type ::invalid-state :reason reason})))

(defn- now [] (System/currentTimeMillis))

(defn- mono-ns [] (System/nanoTime))

(defn- expires-at [ttl-ms]
  (try
    (Math/addExact (long (now)) (long ttl-ms))
    (catch ArithmeticException e
      (throw (ex-info ":ttl exceeds the timestamp range" {:ttl (quot ttl-ms 1000)} e)))))

(defn- check!
  ([ok? msg] (check! ok? msg {}))
  ([ok? msg data]
   (when-not ok? (throw (ex-info msg data)))))

(defn- provider-ttl-ms [opts]
  ;; Tokens and KV stores use absolute epoch milliseconds, even for whole-second TTLs.
  (let [ttl (or (util/seconds-opt opts :ttl nil) default-ttl)]
    (check! (<= ttl (quot Long/MAX_VALUE 1000)) ":ttl exceeds the timestamp range" {:ttl ttl})
    (let [ttl-ms (* ttl 1000)]
      (expires-at ttl-ms)
      ttl-ms)))

(defn- validate-serialized-opts [{:keys [serializer] :as opts}]
  (util/check-unknown-keys! opts #{:serializer :ttl :max-token-bytes} "serialized state provider")
  (check! (satisfies? ser/Serializer serializer) ":serializer must satisfy serialization/Serializer")
  {:serializer serializer
   :ttl-ms (provider-ttl-ms opts)
   :max-token-bytes (bounded/validate-limit :max-token-bytes (get opts :max-token-bytes default-max-token-bytes))})

(defn- check-emitted-token ^String [^String token max-token-bytes]
  (when (and max-token-bytes (> (.length token) (long max-token-bytes)))
    (throw (ex-info "Request state token exceeds :max-token-bytes"
                    {:type ::token-too-large
                     :token-bytes (.length token)
                     :max-token-bytes max-token-bytes})))
  token)

(defn- normalize
  "Round-trips a value through the serializer, so a binding compares equal to
   one read back from a state (e.g. JSON turns keywords into strings)."
  [serializer v]
  (ser/deserialize serializer (ser/serialize serializer v)))

(defn- envelope ^String [serializer ttl-ms binding value]
  (ser/serialize serializer {:v 1 :d value :e (expires-at ttl-ms) :b binding}))

(def ^:private missing (Object.))

(defn- envelope-field [m kw str-k]
  (let [v (get m kw missing)]
    (if (identical? v missing)
      (get m str-k missing)
      v)))

(defn- open-envelope
  "Deserializes and checks a verified envelope string, returns the value."
  [serializer binding ^String s]
  (let [m (try (ser/deserialize serializer s)
               (catch Exception _ (invalid :malformed)))]
    (when-not (map? m)
      (invalid :malformed))
    (let [v (envelope-field m :v "v")
          e (envelope-field m :e "e")
          b (envelope-field m :b "b")
          d (envelope-field m :d "d")]
      (when-not (and (= 1 v)
                     (integer? e)
                     (<= Long/MIN_VALUE e Long/MAX_VALUE)
                     (not (identical? b missing))
                     (not (identical? d missing)))
        (invalid :malformed))
      (when-not (or (= b binding)
                    (= b (try (normalize serializer binding)
                              (catch Exception _ (invalid :binding-mismatch)))))
        (invalid :binding-mismatch))
      (when-not (< (now) e)
        (invalid :expired))
      d)))

(defn- b64url-chars? [^String s ^long start ^long end]
  (loop [i start]
    (if (< i end)
      (if (>= (b64url-val (int (.charAt s (int i)))) 0)
        (recur (unchecked-inc i))
        false)
      true)))

(defn- valid-kid-range? [^String s ^long start ^long end]
  (let [len (- end start)]
    (and (>= len 1)
         (<= len 64)
         (b64url-chars? s start end))))

(defn- valid-kid? [k]
  (and (string? k) (valid-kid-range? k 0 (.length ^String k))))

(defn- check-kid [k what]
  (check! (valid-kid? k)
          (str what " must be 1-64 ASCII letters, digits, underscores, or hyphens")
          {:kid k}))

(defn- validate-key-map [m key-pred key-desc opt-name]
  (check! (and (map? m) (seq m))
          (str opt-name " must be a non-empty map of key ID to " key-desc))
  (reduce-kv (fn [acc k v]
               (check-kid k (str opt-name " key ID"))
               (check! (key-pred v) (str "Invalid " key-desc " for key ID " (pr-str k)) {:kid k})
               (assoc acc k v))
             {} m))

(defn- validate-key-ring [ring allowed keys-opt key-pred key-desc]
  (util/check-unknown-keys! ring allowed "key ring")
  (let [opt-name (str keys-opt)
        keys (validate-key-map (get ring keys-opt) key-pred key-desc opt-name)
        kid (:kid ring)]
    (check-kid kid ":kid")
    (check! (contains? keys kid) (str ":kid must be present in " opt-name) {:kid kid})
    {:kid kid :keys keys}))

(defn- resolve-symmetric-keys [key-or-config auto-fn key-pred key-desc]
  (cond
    (= :auto key-or-config) {:kid default-kid :keys {default-kid (auto-fn)}}
    (key-pred key-or-config) {:kid default-kid :keys {default-kid key-or-config}}
    (map? key-or-config) (validate-key-ring key-or-config #{:kid :keys} :keys key-pred key-desc)
    :else (throw (ex-info (str key-desc ", :auto, or key-ring map is required") {}))))

(defn- secret-key? [key ^String algorithm valid-size?]
  (and (instance? SecretKey key)
       (.equalsIgnoreCase algorithm (.getAlgorithm ^SecretKey key))
       (when-let [encoded (.getEncoded ^SecretKey key)]
         (valid-size? (alength encoded)))))

(defn- canonical-b64url-tail? [^String s ^long start ^long end]
  (let [len (- end start)]
    (if (zero? len)
      true
      (let [rem (bit-and len 3)]
        (if (== rem 1)
          false
          (let [v (b64url-val (int (.charAt s (int (unchecked-dec end)))))]
            (cond
              (neg? v) false
              (== rem 2) (zero? (bit-and v 0x0F))
              (== rem 3) (zero? (bit-and v 0x03))
              :else true)))))))

(defn- canonical-b64url-range? [^String s ^long start ^long end]
  (and (canonical-b64url-tail? s start end)
       (b64url-chars? s start end)))

(defn- check-token-prefix ^long [token ^String prefix-dot max-token-bytes]
  (when-not (string? token) (invalid :missing))
  (let [^String token token
        len (.length token)]
    (when (or (and max-token-bytes (> len (long max-token-bytes)))
              (not (.startsWith token prefix-dot)))
      (invalid :malformed))
    (let [kid-start (.length prefix-dot)
          d2 (.indexOf token (int \.) kid-start)]
      (when-not (valid-kid-range? token kid-start d2)
        (invalid :malformed))
      d2)))

(defn- decode ^bytes [^String s]
  (when-not (canonical-b64url-tail? s 0 (.length s))
    (invalid :malformed))
  (try (.decode url-decoder s)
       (catch IllegalArgumentException _ (invalid :malformed))))

(defn- signed-provider
  "Provider for tokens of the form prefix.kid.payload.signature, where
   signature covers \"prefix.kid.payload\"."
  [{:keys [^String prefix active-kid keys sign verify serializer ttl-ms max-token-bytes]}]
  (let [prefix-dot (str prefix ".")
        kid-start (.length prefix-dot)
        emit-prefix (str prefix-dot active-kid ".")]
    (reify StateProvider
      (emit-state [_ binding value]
        (let [signed (str emit-prefix (b64 (utf8 (envelope serializer ttl-ms binding value))))]
          (check-emitted-token (str signed "." (b64 (sign (utf8 signed)))) max-token-bytes)))
      (recall-state [_ binding token]
        (let [d2 (check-token-prefix token prefix-dot max-token-bytes)
              ^String token token
              len (.length token)
              payload-start (unchecked-inc d2)
              d3 (.indexOf token (int \.) (int payload-start))]
          (when (or (<= d3 payload-start)
                    (>= d3 (unchecked-dec len))
                    (not (== -1 (.indexOf token (int \.) (int (unchecked-inc d3)))))
                    (not (canonical-b64url-tail? token payload-start d3)))
            (invalid :malformed))
          (let [kid (.substring token kid-start (int d2))
                sig-bytes (decode (.substring token (int (unchecked-inc d3))))
                k (get keys kid)]
            (when-not (and k (verify k (utf8 (.substring token 0 (int d3))) sig-bytes))
              (invalid :verification-failed))
            (let [payload-bytes (decode (.substring token (int payload-start) (int d3)))]
              (open-envelope serializer binding (String. payload-bytes StandardCharsets/UTF_8)))))))))

;; --- HMAC-SHA256 -----------------------------------------------------------------

(defn generate-hmac-key
  "Generates a random 256-bit HMAC-SHA256 key."
  ^SecretKey []
  (SecretKeySpec. (random-bytes 32) "HmacSHA256"))

(defn hmac-key
  "Creates an HMAC-SHA256 key from a string or byte array of at least 32 bytes,
   or generates a random 256-bit key when passed :auto."
  ^SecretKey [k]
  (if (= :auto k)
    (generate-hmac-key)
    (let [^bytes b (cond
                     (string? k) (utf8 k)
                     (bytes? k) k
                     :else (throw (ex-info "HMAC key must be a string, byte array, or :auto" {})))]
      (check! (>= (alength b) 32) "HMAC key must be at least 32 bytes")
      (SecretKeySpec. b "HmacSHA256"))))

(defn- hmac ^bytes [^SecretKey key ^bytes data]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac key)
    (.doFinal mac data)))

(defn hmac-provider
  "State provider that signs the serialized state with HMAC-SHA256. The state
   is readable by the client; do not put secrets in it.

   key-or-config can be:
   - an HmacSHA256 SecretKey with at least 32 encoded bytes (single-key mode,
     tokens use key ID \"default\": h1.default.<payload>.<sig>)
   - :auto (generates a random 256-bit key once for this provider instance;
     construct once and reuse; restarting or another process invalidates tokens)
   - a key-ring map {:kid \"k2\" :keys {\"default\" old-key \"k2\" new-key}} for
     zero-downtime rotation (tokens use h1.<kid>.<payload>.<sig>; key IDs must
     be 1-64 ASCII letters, digits, underscores, or hyphens). Distribute a new
     key to all readers before activating its :kid, and keep retired keys until
     their tokens expire (remove compromised keys immediately).

   Options:
   - :serializer - a serialization/Serializer (required)
   - :ttl - validity period in seconds (default 900; nil uses the default)
   - :max-token-bytes - maximum encoded token length in bytes, default 512 KiB
     (524288); pass nil to opt out"
  [key-or-config opts]
  (let [{:keys [kid keys]} (resolve-symmetric-keys key-or-config generate-hmac-key
                                                   #(secret-key? % "HmacSHA256" (fn [size] (>= size 32)))
                                                   "HmacSHA256 SecretKey with at least 32 encoded bytes")
        ^SecretKey active-key (get keys kid)]
    (signed-provider (assoc (validate-serialized-opts opts)
                            :prefix "h1"
                            :active-kid kid
                            :keys keys
                            :sign #(hmac active-key %)
                            :verify (fn [^SecretKey k ^bytes data ^bytes sig]
                                      (MessageDigest/isEqual (hmac k data) sig))))))

;; --- Ed25519 ---------------------------------------------------------------------

(defn ed25519-key-pair
  "Generates a new Ed25519 KeyPair."
  ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn- ed25519-signer ^Signature [^PrivateKey key]
  (doto (Signature/getInstance "Ed25519") (.initSign key)))

(defn- ed25519-verifier ^Signature [^PublicKey key]
  (doto (Signature/getInstance "Ed25519") (.initVerify key)))

(defn- ed25519-public-key? [key]
  (and (instance? PublicKey key)
       (try
         (ed25519-verifier key)
         true
         (catch InvalidKeyException _ false))))

(defn- verify-ed25519-sig [^PublicKey public-key ^bytes data ^bytes sig]
  (let [s (ed25519-verifier public-key)]
    (.update s data)
    (try (.verify s sig)
         (catch SignatureException _ false))))

(defn- ed25519-provider*
  [active-kid ^PrivateKey private-key public-keys opts]
  (let [validated (validate-serialized-opts opts)
        ^Signature signer (try
                            (ed25519-signer private-key)
                            (catch InvalidKeyException e
                              (throw (ex-info "Invalid Ed25519 private key" {:kid active-kid} e))))]
    ;; Sign and verify an empty message to check the pair at construction.
    (check! (.verify (ed25519-verifier (get public-keys active-kid)) (.sign signer))
            "Ed25519 private key does not match the active public key"
            {:kid active-kid})
    (signed-provider (assoc validated
                            :prefix "s1"
                            :active-kid active-kid
                            :keys public-keys
                            :sign (fn [^bytes data]
                                    (let [s (ed25519-signer private-key)]
                                      (.update s data)
                                      (.sign s)))
                            :verify verify-ed25519-sig))))

(defn- resolve-ed25519-ring [{:keys [private-key] :as ring} opts]
  (let [{:keys [kid keys]} (validate-key-ring ring #{:kid :private-key :public-keys}
                                              :public-keys ed25519-public-key? "Ed25519 public key")]
    (check! (instance? PrivateKey private-key) ":private-key must be a PrivateKey")
    (ed25519-provider* kid private-key keys opts)))

(defn ed25519-provider
  "State provider that signs the serialized state with Ed25519. The state is
   readable by the client; do not put secrets in it.

   key-or-config can be:
   - a java.security.KeyPair (single-key mode, tokens use key ID \"default\":
     s1.default.<payload>.<sig>)
   - :auto (generates an Ed25519 KeyPair once for this provider instance;
     construct once and reuse; restarting or another process invalidates tokens)
   - a key-ring map {:kid \"k2\" :private-key signing-key
     :public-keys {\"default\" old-pub \"k2\" new-pub}} for zero-downtime
     rotation (tokens use s1.<kid>.<payload>.<sig>). The private key must match
     the public key for :kid.

   Options:
   - :serializer - a serialization/Serializer (required)
   - :ttl - validity period in seconds (default 900; nil uses the default)
   - :max-token-bytes - maximum encoded token length in bytes, default 512 KiB
     (524288); pass nil to opt out"
  [key-or-config opts]
  (cond
    (= :auto key-or-config)
    (let [kp (ed25519-key-pair)]
      (ed25519-provider* default-kid (.getPrivate kp) {default-kid (.getPublic kp)} opts))

    (instance? KeyPair key-or-config)
    (let [^KeyPair kp key-or-config
          priv (.getPrivate kp)
          pub (.getPublic kp)]
      (check! (instance? PrivateKey priv) "Ed25519 KeyPair must contain a PrivateKey")
      (check! (ed25519-public-key? pub) "Ed25519 KeyPair must contain an Ed25519 PublicKey")
      (ed25519-provider* default-kid priv {default-kid pub} opts))

    (map? key-or-config)
    (resolve-ed25519-ring key-or-config opts)

    :else (throw (ex-info "Ed25519 provider requires a KeyPair, :auto, or a key-ring map" {}))))

;; --- AES-GCM ---------------------------------------------------------------------

(defn aes-key
  "Creates an AES-128 key from 16 bytes, an AES-256 key from 32 bytes, or
   generates a random AES-128 key when passed :auto."
  ^SecretKey [k]
  (if (= :auto k)
    (SecretKeySpec. (random-bytes 16) "AES")
    (do
      (check! (and (bytes? k) (#{16 32} (alength ^bytes k)))
              "AES key must be a 16- or 32-byte array, or :auto")
      (SecretKeySpec. ^bytes k "AES"))))

(defn generate-aes-key
  "Generates a random AES key of 128 (default) or 256 bits."
  (^SecretKey [] (generate-aes-key 128))
  (^SecretKey [bits]
   (if-let [n (get {128 16 256 32} bits)]
     (aes-key (random-bytes n))
     (throw (ex-info "AES key size must be 128 or 256 bits" {:bits bits})))))

(def ^:private aes-prefix-dot "e1.")
(def ^:private ^:const aes-kid-start 3)
(def ^:private ^:const min-aes-body-b64-len 38)

(deftype AesKeyEntry [^SecretKey key ^bytes aad])

(defn- aes-aad ^bytes [^String kid]
  (utf8 (str aes-prefix-dot kid)))

(defn- aes-cipher ^Cipher [^SecretKey key mode ^bytes aad ^bytes nonce]
  (doto (Cipher/getInstance "AES/GCM/NoPadding")
    (.init (int mode) key (GCMParameterSpec. 128 nonce 0 12))
    (.updateAAD aad)))

(defn aes-gcm-provider
  "State provider that encrypts and authenticates the serialized state with
   AES-GCM (128- or 256-bit key, random 96-bit nonce, 128-bit tag). The client
   cannot read it.

   key-or-config can be:
   - an AES SecretKey with 16 or 32 encoded bytes (single-key mode, tokens use
     key ID \"default\": e1.default.<body>)
   - :auto (generates a random AES-128 key once for this provider instance;
     construct once and reuse; restarting or another process invalidates tokens)
   - a key-ring map {:kid \"k2\" :keys {\"default\" old-key \"k2\" new-key}} for
     zero-downtime rotation (tokens use e1.<kid>.<body> with \"e1.<kid>\"
     authenticated as GCM associated data; 128- and 256-bit keys can be mixed
     in the same ring).

   With random 96-bit GCM nonces, rotate well before 2^32 encryptions under a
   single key across all writers sharing that key. Distribute a new key to all
   readers before activating its :kid, and retain retired keys until their
   tokens expire (remove compromised keys immediately).

   Options:
   - :serializer - a serialization/Serializer (required)
   - :ttl - validity period in seconds (default 900; nil uses the default)
   - :max-token-bytes - maximum encoded token length in bytes, default 512 KiB
     (524288); pass nil to opt out"
  [key-or-config opts]
  (let [{:keys [kid keys]} (resolve-symmetric-keys key-or-config generate-aes-key
                                                   #(secret-key? % "AES" #{16 32})
                                                   "AES SecretKey with 16 or 32 encoded bytes")
        {:keys [serializer ttl-ms max-token-bytes]} (validate-serialized-opts opts)
        key-entries (reduce-kv (fn [m k v] (assoc m k (AesKeyEntry. v (aes-aad k)))) {} keys)
        ^AesKeyEntry active-entry (get key-entries kid)
        ^SecretKey active-key (.-key active-entry)
        ^bytes emit-aad (.-aad active-entry)
        emit-prefix (str aes-prefix-dot kid ".")]
    (reify StateProvider
      (emit-state [_ binding value]
        (let [pt (utf8 (envelope serializer ttl-ms binding value))
              nonce (random-bytes 12)
              cipher (aes-cipher active-key Cipher/ENCRYPT_MODE emit-aad nonce)
              out-len (+ 12 (.getOutputSize cipher (alength pt)))
              out (byte-array out-len)
              _ (System/arraycopy nonce 0 out 0 12)
              written (.doFinal cipher pt 0 (alength pt) out 12)
              final-len (+ 12 written)
              out (if (== final-len out-len) out (Arrays/copyOf out (int final-len)))]
          (check-emitted-token (str emit-prefix (b64 out)) max-token-bytes)))
      (recall-state [_ binding token]
        (let [d2 (check-token-prefix token aes-prefix-dot max-token-bytes)
              ^String token token
              body-start (unchecked-inc d2)
              body-len (- (.length token) body-start)]
          (when (< body-len min-aes-body-b64-len)
            (invalid :malformed))
          (let [b (decode (.substring token (int body-start)))
                token-kid (.substring token (int aes-kid-start) (int d2))]
            (if-let [^AesKeyEntry entry (get key-entries token-kid)]
              (let [pt (try (.doFinal (aes-cipher (.-key entry) Cipher/DECRYPT_MODE (.-aad entry) b)
                                      b 12 (- (alength b) 12))
                            (catch BadPaddingException _ (invalid :verification-failed)))]
                (open-envelope serializer binding (String. ^bytes pt StandardCharsets/UTF_8)))
              (invalid :verification-failed))))))))

;; --- KV store --------------------------------------------------------------------

(def ^:private kv-prefix "k1.")

(defn- kv-handle [token]
  (when-not (string? token) (invalid :missing))
  (let [^String token token]
    (when-not (and (== 46 (.length token))
                   (.startsWith token kv-prefix)
                   (canonical-b64url-range? token 3 46))
      (invalid :malformed))
    (.substring token 3)))

(defn kv-provider
  "State provider that stores the state in a KVStore under a random 256-bit
   handle; the requestState is the handle. States can be recalled repeatedly
   until they expire.

   Options:
   - :ttl - validity period in seconds (default 900; nil uses the default)"
  ([store] (kv-provider store nil))
  ([store opts]
   (util/check-unknown-keys! opts #{:ttl} "kv-provider" true)
   (check! (satisfies? KVStore store) "store must satisfy KVStore")
   (let [ttl-ms (provider-ttl-ms opts)]
     (reify StateProvider
       (emit-state [_ binding value]
         (let [handle (b64 (random-bytes 32))
               exp (expires-at ttl-ms)]
           (store! store handle {:value value :binding binding :expires-at exp} exp)
           (str kv-prefix handle)))
       (recall-state [_ binding token]
         (let [entry (lookup store (kv-handle token))]
           (when (nil? entry) (invalid :not-found))
           (when-not (and (map? entry)
                          (contains? entry :binding)
                          (contains? entry :value)
                          (integer? (:expires-at entry)))
             (invalid :malformed))
           (when-not (= binding (:binding entry)) (invalid :binding-mismatch))
           (when-not (< (now) (:expires-at entry)) (invalid :expired))
           (:value entry)))))))

(defprotocol Cleanable
  (cleanup! [store] "Removes expired entries, returns the number removed."))

(deftype StoreEntry [entry ^long expires-at])

(defn- expired-entry? [^StoreEntry e]
  (<= (.-expires-at e) (long (now))))

(defn- sweep! [^ConcurrentHashMap m]
  (let [^Iterator it (.iterator (.entrySet m))]
    (if (.hasNext it)
      (let [^Map$Entry e0 (.next it)
            ^StoreEntry v0 (.getValue e0)
            now-ms (long (now))]
        (loop [n 0, ^Map$Entry e e0, ^StoreEntry v v0]
          (let [n (if (and (<= (.-expires-at v) now-ms) (.remove m (.getKey e) v))
                    (unchecked-inc n)
                    n)]
            (if (.hasNext it)
              (let [^Map$Entry next-e (.next it)]
                (recur n next-e (.getValue next-e)))
              n))))
      0)))

(defn- run-sweep-with-latch! [^ConcurrentHashMap m cleanup-state ^CountDownLatch latch]
  (try
    (sweep! m)
    (finally
      (reset! cleanup-state (mono-ns))
      (.countDown latch))))

(defn- cleanup-due? [^long last-ns ^long interval-ns]
  (>= (unchecked-subtract (long (mono-ns)) last-ns) interval-ns))

(defn- maybe-cleanup!
  [^ConcurrentHashMap m cleanup-state ^long interval-ns max-entries]
  (loop []
    (let [s @cleanup-state]
      (cond
        (instance? CountDownLatch s)
        ;; Only block concurrent writers when the store is at capacity and
        ;; needs the in-flight sweep to reclaim space before inserting.
        (when (and max-entries (>= (.size m) (int max-entries)))
          (.await ^CountDownLatch s))

        (not (cleanup-due? (long s) interval-ns))
        nil

        :else
        (let [latch (CountDownLatch. 1)]
          (if (compare-and-set! cleanup-state s latch)
            (run-sweep-with-latch! m cleanup-state latch)
            (recur)))))))

(defn- validate-memory-store-opts! [max-entries cleanup-interval-ms]
  (bounded/validate-limit :max-entries max-entries)
  (when (some? cleanup-interval-ms)
    (check! (and (integer? cleanup-interval-ms) (<= 1 cleanup-interval-ms Long/MAX_VALUE))
            (str ":cleanup-interval-ms must be a positive integer up to " Long/MAX_VALUE " or nil")
            {:cleanup-interval-ms cleanup-interval-ms})))

(defn- put-memory-entry! [^ConcurrentHashMap m cleanup-state max-entries key ^StoreEntry v]
  (when (nil? (.replace m key v))
    ;; Capacity is best-effort: concurrent inserts can pass the size check
    ;; before either is visible. Avoid locking writes just to enforce an exact cap.
    (when max-entries
      (let [limit (int max-entries)]
        (when (>= (.size m) limit)
          (let [s @cleanup-state]
            (when (instance? CountDownLatch s)
              (.await ^CountDownLatch s)))
          (check! (< (.size m) limit) "Request state store is full" {:type ::store-full}))))
    (.put m key v)))

(defn- lookup-memory-entry! [^ConcurrentHashMap m key]
  (when-let [^StoreEntry e (.get m key)]
    (when (expired-entry? e)
      (.remove m key e))
    (.-entry e)))

(defn memory-store
  "In-memory KVStore. Expired entries are removed lazily on lookup (which still
   returns the observed entry so callers can distinguish expiry from absence)
   and periodically by automatic cleanup! on store! calls. No background thread
   is started; call cleanup! explicitly if an idle store needs reclaiming.

   Options (omitted = library default, nil = disabled/unlimited, positive
   integer = active bound/interval):
   - :max-entries - soft maximum number of entries, default 10000 (nil disables
     the cap); store! throws ex-info with :type ::store-full when inserting a
      new key at or above the limit (concurrent inserts may briefly exceed it).
      Expired entries count toward the limit until lookup or cleanup removes
      them, so writes may fail even when there are expired entries.
   - :cleanup-interval-ms - minimum milliseconds between automatic cleanup!
     scans on store!, default 1000 (nil disables the interval throttle)"
  ([] (memory-store nil))
  ([opts]
   (util/check-unknown-keys! opts #{:max-entries :cleanup-interval-ms} "memory-store" true)
   (let [max-entries (get opts :max-entries 10000)
         cleanup-interval-ms (get opts :cleanup-interval-ms 1000)]
     (validate-memory-store-opts! max-entries cleanup-interval-ms)
     (let [^ConcurrentHashMap m (ConcurrentHashMap.)
           cleanup-state (atom (mono-ns))
           interval-ns (if cleanup-interval-ms
                         (long (min (* (bigint cleanup-interval-ms) 1000000N) Long/MAX_VALUE))
                         0)]
       (reify
         KVStore
         (store! [_ key entry expires-at]
           (maybe-cleanup! m cleanup-state interval-ns max-entries)
           (put-memory-entry! m cleanup-state max-entries key (StoreEntry. entry (long expires-at)))
           nil)
         (lookup [_ key] (lookup-memory-entry! m key))
         (delete! [_ key] (.remove m key) nil)
         Cleanable
         (cleanup! [_] (sweep! m)))))))

;; --- misc --------------------------------------------------------------------------

(def ^:private default-digest-opts
  (eb/options {:numbers :clojure}))

(defn params-digest
  "SHA-256 digest (base64url) of a value's canonical structure via Equibytes,
   useful in a binding to tie state to the salient parameters of a request.

   Uses Equibytes' `:numbers :clojure` policy by default, so collections,
   records, and numbers follow Clojure's `=` semantics independently of map,
   set, or record iteration order and concrete sequence type, while preserving
   element order for sequences.

   Optional `opts` may be a map or pre-compiled `equibytes.core/options` object.
   When a map omits `:numbers` (or sets it to nil), `:clojure` is used.
   Changing options or digest format invalidates outstanding tokens whose
   bindings include the digest."
  ([v] (params-digest v default-digest-opts))
  ([v opts]
   (let [opts (cond
                (nil? opts) default-digest-opts
                (map? opts) (cond-> opts (nil? (:numbers opts)) (assoc :numbers :clojure))
                :else opts)
         md (MessageDigest/getInstance "SHA-256")]
     (eb/write-to md v opts)
     (b64 (.digest md)))))
