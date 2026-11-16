(ns org.clojars.roklenarcic.mcp-server.request-state
  "Providers for MRTR requestState values.

  The requestState returned in an input-required result passes through the
  client and comes back on retry, so it is attacker-controlled input. A
  StateProvider turns a value into an opaque requestState string and back,
  verifying it on the way in:

  - hmac-provider    - serialized value + HMAC-SHA256 (readable by the client)
  - ed25519-provider - serialized value + Ed25519 signature (readable by the client)
  - aes-gcm-provider - AES-128-GCM encrypted value (not readable by the client)
  - kv-provider      - random 256-bit handle, the value is kept in a KVStore

  Every state carries an expiry (provider :ttl-ms) and a binding, which
  identifies who and what the state was issued for, e.g.
  {:principal \"alice\" :operation [\"tools/call\" \"book-flight\"]}. The
  binding given to recall-state must equal the one given to emit-state.

  States can be recalled any number of times until they expire. Neither
  signing nor encryption prevents replay within the expiry window.

  Example:

    (def states (request-state/hmac-provider
                  (request-state/hmac-key (System/getenv \"MCP_STATE_KEY\"))
                  {:serializer (edn/serde) :ttl-ms 600000}))

    ;; in a tool handler
    (let [binding {:principal user :operation [\"tools/call\" \"book-flight\"]}]
      (if-let [token (modern/request-state request)]
        (let [state (request-state/recall-state states binding token)]
          ...continue with state...)
        (modern/input-required {\"confirm\" (modern/elicitation-input ...)}
                               (request-state/emit-state states binding {:step 1}))))

  recall-state throws ex-info with :type ::invalid-state and a :reason
  (:missing, :malformed, :verification-failed, :expired, :binding-mismatch or
  :not-found) when the state cannot be used."
  (:require [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.nio.charset StandardCharsets)
           (java.security KeyPair KeyPairGenerator MessageDigest PrivateKey PublicKey SecureRandom Signature)
           (java.util Arrays Base64)
           (java.util.concurrent ConcurrentHashMap)
           (javax.crypto Cipher Mac SecretKey)
           (javax.crypto.spec GCMParameterSpec SecretKeySpec)))

(defprotocol StateProvider
  (emit-state [provider binding value]
    "Returns an opaque requestState string carrying value, bound to binding.")
  (recall-state [provider binding token]
    "Returns the value of a requestState string created with emit-state with an
     equal binding. Throws ex-info with :type ::invalid-state otherwise."))

(defprotocol KVStore
  "Storage for kv-provider. Implementations are responsible for physically
   removing expired entries (e.g. with a TTL in the backing store); the
   provider checks expiry on recall regardless."
  (store! [store key entry expires-at]
    "Stores entry (a map) under the string key, expires-at is epoch millis.")
  (lookup [store key] "Returns the stored entry or nil.")
  (delete! [store key] "Removes the entry."))

;; --- helpers ---------------------------------------------------------------------

(def default-ttl-ms (* 15 60 1000))

(def ^:private ^SecureRandom random (SecureRandom.))

(defn- b64 ^String [^bytes b] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) b))

(defn- unb64 ^bytes [^String s] (.decode (Base64/getUrlDecoder) s))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- random-bytes ^bytes [n]
  (let [b (byte-array n)] (.nextBytes random b) b))

(defn- invalid [reason]
  (throw (ex-info (str "Invalid request state: " (name reason)) {:type ::invalid-state :reason reason})))

(defn- now [] (System/currentTimeMillis))

(defn- expires-at [ttl-ms] (+ (now) (or ttl-ms default-ttl-ms)))

(defn- normalize
  "Round-trips a value through the serializer, so a binding compares equal to
   one read back from a state (e.g. JSON turns keywords into strings)."
  [serializer v]
  (ser/deserialize serializer (ser/serialize serializer v)))

(defn- envelope ^String [serializer ttl-ms binding value]
  (ser/serialize serializer {:v 1 :d value :e (expires-at ttl-ms) :b binding}))

(defn- open-envelope
  "Deserializes and checks a verified envelope string, returns the value."
  [serializer binding ^String s]
  (let [m (ser/deserialize serializer s)]
    (when-not (and (map? m) (= 1 (:v m)) (number? (:e m)))
      (invalid :malformed))
    (when-not (< (now) (:e m))
      (invalid :expired))
    (when-not (= (:b m) (normalize serializer binding))
      (invalid :binding-mismatch))
    (:d m)))

(defn- split-token
  "Splits token into its parts if it starts with prefix and has n parts."
  [token ^String prefix n]
  (when-not (string? token) (invalid :missing))
  (let [parts (vec (.split ^String token "\\." -1))]
    (when-not (and (= n (count parts)) (= prefix (first parts)) (every? seq parts))
      (invalid :malformed))
    parts))

(defn- decode [^String s]
  (try (unb64 s) (catch IllegalArgumentException _ (invalid :malformed))))

(defn- signed-provider
  "Provider for tokens of the form prefix.payload.signature, where signature
   covers \"prefix.payload\"."
  [prefix sign verify serializer ttl-ms]
  (reify StateProvider
    (emit-state [_ binding value]
      (let [signed (str prefix "." (b64 (utf8 (envelope serializer ttl-ms binding value))))]
        (str signed "." (b64 (sign (utf8 signed))))))
    (recall-state [_ binding token]
      (let [[_ payload sig] (split-token token prefix 3)]
        (when-not (verify (utf8 (str prefix "." payload)) (decode sig))
          (invalid :verification-failed))
        (open-envelope serializer binding (String. (decode payload) StandardCharsets/UTF_8))))))

;; --- HMAC-SHA256 -----------------------------------------------------------------

(defn hmac-key
  "Creates an HMAC-SHA256 key from a string or byte array of at least 32 bytes."
  ^SecretKey [k]
  (let [b (if (string? k) (utf8 k) ^bytes k)]
    (when (< (alength ^bytes b) 32)
      (throw (ex-info "HMAC key must be at least 32 bytes" {})))
    (SecretKeySpec. b "HmacSHA256")))

(defn- hmac ^bytes [^SecretKey key ^bytes data]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac key)
    (.doFinal mac data)))

(defn hmac-provider
  "State provider that signs the serialized state with HMAC-SHA256. The state
   is readable by the client; do not put secrets in it.

   Options:
   - :serializer - a serialization/Serialization (required)
   - :ttl-ms - validity period, default 15 minutes"
  [^SecretKey key {:keys [serializer ttl-ms]}]
  (signed-provider "h1"
                   #(hmac key %)
                   #(MessageDigest/isEqual (hmac key %1) ^bytes %2)
                   serializer ttl-ms))

;; --- Ed25519 ---------------------------------------------------------------------

(defn ed25519-key-pair
  "Generates a new Ed25519 KeyPair."
  ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn ed25519-provider
  "State provider that signs the serialized state with Ed25519. The state is
   readable by the client; do not put secrets in it.

   private-key is needed to emit states, public-key to recall them; pass nil
   private-key for a verify-only provider.

   Options:
   - :serializer - a serialization/Serialization (required)
   - :ttl-ms - validity period, default 15 minutes"
  [^PrivateKey private-key ^PublicKey public-key {:keys [serializer ttl-ms]}]
  (signed-provider "s1"
                   (fn [^bytes data]
                     (when-not private-key
                       (throw (ex-info "Ed25519 provider has no private key" {})))
                     (let [s (Signature/getInstance "Ed25519")]
                       (.initSign s private-key)
                       (.update s data)
                       (.sign s)))
                   (fn [^bytes data ^bytes sig]
                     (let [s (Signature/getInstance "Ed25519")]
                       (.initVerify s public-key)
                       (.update s data)
                       (try (.verify s sig)
                            (catch java.security.SignatureException _ false))))
                   serializer ttl-ms))

;; --- AES-128-GCM -----------------------------------------------------------------

(defn aes-key
  "Creates an AES-128 key from 16 bytes."
  ^SecretKey [^bytes b]
  (when-not (= 16 (alength b))
    (throw (ex-info "AES-128 key must be 16 bytes" {})))
  (SecretKeySpec. b "AES"))

(defn generate-aes-key
  "Generates a random AES-128 key."
  ^SecretKey []
  (aes-key (random-bytes 16)))

(def ^:private aes-prefix "e1")

(defn aes-gcm-provider
  "State provider that encrypts and authenticates the serialized state with
   AES-128-GCM (random 96-bit nonce, 128-bit tag). The client cannot read it.

   Options:
   - :serializer - a serialization/Serialization (required)
   - :ttl-ms - validity period, default 15 minutes"
  [^SecretKey key {:keys [serializer ttl-ms]}]
  (let [aad (utf8 aes-prefix)
        cipher (fn [mode ^bytes nonce]
                 (doto (Cipher/getInstance "AES/GCM/NoPadding")
                   (.init (int mode) key (GCMParameterSpec. 128 nonce))
                   (.updateAAD aad)))]
    (reify StateProvider
      (emit-state [_ binding value]
        (let [nonce (random-bytes 12)
              ct (.doFinal ^Cipher (cipher Cipher/ENCRYPT_MODE nonce) (utf8 (envelope serializer ttl-ms binding value)))
              out (byte-array (+ 12 (alength ct)))]
          (System/arraycopy nonce 0 out 0 12)
          (System/arraycopy ct 0 out 12 (alength ct))
          (str aes-prefix "." (b64 out))))
      (recall-state [_ binding token]
        (let [[_ body] (split-token token aes-prefix 2)
              b (decode body)]
          (when (< (alength b) (+ 12 16)) (invalid :malformed))
          (let [pt (try (.doFinal ^Cipher (cipher Cipher/DECRYPT_MODE (Arrays/copyOfRange b 0 12))
                                  b 12 (- (alength b) 12))
                        (catch javax.crypto.AEADBadTagException _ (invalid :verification-failed)))]
            (open-envelope serializer binding (String. ^bytes pt StandardCharsets/UTF_8))))))))

;; --- KV store --------------------------------------------------------------------

(def ^:private kv-prefix "k1")

(defn kv-provider
  "State provider that stores the state in a KVStore under a random 256-bit
   handle; the requestState is the handle. States can be recalled repeatedly
   until they expire.

   Options:
   - :ttl-ms - validity period, default 15 minutes"
  [store {:keys [ttl-ms]}]
  (reify StateProvider
    (emit-state [_ binding value]
      (let [handle (b64 (random-bytes 32))
            exp (expires-at ttl-ms)]
        (store! store handle {:value value :binding binding :expires-at exp} exp)
        (str kv-prefix "." handle)))
    (recall-state [_ binding token]
      (let [[_ handle] (split-token token kv-prefix 2)
            entry (lookup store handle)]
        (when-not entry (invalid :not-found))
        (when-not (< (now) (:expires-at entry)) (invalid :expired))
        (when-not (= binding (:binding entry)) (invalid :binding-mismatch))
        (:value entry)))))

(defprotocol Cleanable
  (cleanup! [store] "Removes expired entries, returns the number removed."))

(defn memory-store
  "In-memory KVStore. Expired entries are not returned, and are removed by
   cleanup! (call it periodically) or when the store is full. No background
   thread is started.

   Options:
   - :max-entries - maximum number of entries, default 10000; store! throws
     ex-info with :type ::store-full when exceeded after cleanup"
  ([] (memory-store nil))
  ([{:keys [max-entries] :or {max-entries 10000}}]
   (let [m (ConcurrentHashMap.)
         expired? (fn [[_ exp]] (<= exp (now)))]
     (reify
       KVStore
       (store! [this key entry expires-at]
         (when (>= (.size m) max-entries)
           (cleanup! this)
           (when (>= (.size m) max-entries)
             (throw (ex-info "Request state store is full" {:type ::store-full}))))
         (.put m key [entry expires-at])
         nil)
       (lookup [_ key]
         (when-let [e (.get m key)]
           (when-not (expired? e) (first e))))
       (delete! [_ key] (.remove m key) nil)
       Cleanable
       (cleanup! [_]
         (let [n (volatile! 0)
               it (.iterator (.entrySet m))]
           (while (.hasNext it)
             (when (expired? (.getValue ^java.util.Map$Entry (.next it)))
               (.remove it)
               (vswap! n inc)))
           @n))))))

;; --- misc --------------------------------------------------------------------------

(defn params-digest
  "SHA-256 digest (base64url) of a value's serialization, useful in a binding
   to tie state to the salient parameters of a request. The serialization is
   not canonical: use the same serializer and equal values to get equal digests."
  [serializer v]
  (b64 (.digest (MessageDigest/getInstance "SHA-256") (utf8 (ser/serialize serializer v)))))
