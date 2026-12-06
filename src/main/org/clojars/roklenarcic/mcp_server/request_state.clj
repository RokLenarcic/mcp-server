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
      (if-let [token (modern/request-state request)]
        (let [state (request-state/recall-state states binding token)]
          ...continue with state...)
        (modern/input-required {\"confirm\" (modern/elicitation-input ...)}
                               (request-state/emit-state states binding {:step 1}))))

  recall-state throws ex-info with message \"Invalid request state\", :type
  ::invalid-state, and a :reason (:missing, :malformed, :verification-failed,
  :expired, :binding-mismatch or :not-found) in ex-data for server-side
  diagnostics. Signed and encrypted providers bound encoded token length with
  :max-token-bytes (default 512 KiB; pass nil to opt out) and throw ex-info
  with :type ::token-too-large when emit-state would exceed it."
  (:require [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.io ByteArrayOutputStream DataOutputStream OutputStream)
           (java.nio.charset StandardCharsets)
           (java.security DigestOutputStream KeyPair KeyPairGenerator MessageDigest PrivateKey PublicKey SecureRandom Signature)
           (java.util Arrays Base64 Iterator Map$Entry)
           (java.util.concurrent ConcurrentHashMap CountDownLatch)
           (javax.crypto Cipher Mac SecretKey)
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
  (lookup [store key] "Returns the stored entry or nil.")
  (delete! [store key] "Removes the entry."))

;; --- helpers ---------------------------------------------------------------------

(def default-ttl-ms (* 15 60 1000))

(def default-max-token-bytes (* 512 1024))

(def ^:private ^SecureRandom random (SecureRandom.))

(defn- b64 ^String [^bytes b] (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) b))

(defn- unb64 ^bytes [^String s] (.decode (Base64/getUrlDecoder) s))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- random-bytes ^bytes [n]
  (let [b (byte-array n)] (.nextBytes random b) b))

(defn- invalid [reason]
  (throw (ex-info "Invalid request state" {:type ::invalid-state :reason reason})))

(defn- now [] (System/currentTimeMillis))

(defn- mono-ns [] (System/nanoTime))

(defn- expires-at [ttl-ms] (+ (now) (or ttl-ms default-ttl-ms)))

(defn- check-required [v what]
  (when (nil? v) (throw (ex-info (str what " is required") {}))))

(defn- check-ttl [ttl-ms]
  (when (and (some? ttl-ms) (not (pos-int? ttl-ms)))
    (throw (ex-info ":ttl-ms must be a positive integer" {:ttl-ms ttl-ms}))))

(defn- resolve-max-token-bytes [opts]
  (let [limit (get opts :max-token-bytes default-max-token-bytes)]
    (when-not (or (nil? limit) (and (pos-int? limit) (<= limit Integer/MAX_VALUE)))
      (throw (ex-info (str ":max-token-bytes must be nil or a positive integer up to " Integer/MAX_VALUE)
                      {:max-token-bytes limit})))
    limit))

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
  (cond
    (contains? m kw) (get m kw)
    (contains? m str-k) (get m str-k)
    :else missing))

(defn- open-envelope
  "Deserializes and checks a verified envelope string, returns the value."
  [serializer binding ^String s]
  (let [m (ser/deserialize serializer s)]
    (when-not (map? m)
      (invalid :malformed))
    (let [v (envelope-field m :v "v")
          e (envelope-field m :e "e")
          b (envelope-field m :b "b")
          d (envelope-field m :d "d")]
      (when-not (and (= 1 v)
                     (int? e)
                     (not (identical? b missing))
                     (not (identical? d missing)))
        (invalid :malformed))
      (when-not (= b (normalize serializer binding))
        (invalid :binding-mismatch))
      (when-not (< (now) e)
        (invalid :expired))
      d)))

(def ^:private kid-pattern #"[A-Za-z0-9_-]{1,64}")

(defn- valid-kid? [k]
  (and (string? k) (boolean (re-matches kid-pattern k))))

(defn- check-kid [k what]
  (when-not (valid-kid? k)
    (throw (ex-info (str what " must be 1-64 ASCII letters, digits, underscores, or hyphens")
                    {:kid k}))))

(defn- validate-key-map [m key-pred key-desc opt-name]
  (when-not (and (map? m) (seq m))
    (throw (ex-info (str opt-name " must be a non-empty map of key ID to " key-desc) {})))
  (reduce-kv (fn [acc k v]
               (check-kid k (str opt-name " key ID"))
               (when-not (key-pred v)
                 (throw (ex-info (str "Invalid " key-desc " for key ID " (pr-str k)) {:kid k})))
               (assoc acc k v))
             {}
             m))

(defn- resolve-symmetric-keys [key-or-config auto-fn key-pred key-desc]
  (cond
    (= :auto key-or-config) {:kid "" :keys {"" (auto-fn)}}
    (key-pred key-or-config) {:kid "" :keys {"" key-or-config}}
    (map? key-or-config)
    (let [keys (validate-key-map (:keys key-or-config) key-pred key-desc ":keys")
          kid (:kid key-or-config)]
      (check-kid kid ":kid")
      (when-not (contains? keys kid)
        (throw (ex-info ":kid must be present in :keys" {:kid kid})))
      {:kid kid :keys keys})
    :else (throw (ex-info (str key-desc ", :auto, or key-ring map is required") {}))))

(defn- split-token
  "Splits token into its parts if it is within max-token-bytes, starts with
   prefix, has n parts, has an empty or valid key ID in part 1, and has
   non-empty remaining parts."
  [token ^String prefix n max-token-bytes]
  (when-not (string? token) (invalid :missing))
  (when (and max-token-bytes (> (.length ^String token) (long max-token-bytes)))
    (invalid :malformed))
  (let [parts (vec (.split ^String token "\\." -1))]
    (when-not (and (= n (count parts))
                   (= prefix (nth parts 0))
                   (let [kid (nth parts 1)]
                     (or (empty? kid) (valid-kid? kid)))
                   (every? seq (subvec parts 2)))
      (invalid :malformed))
    parts))

(defn- decode ^bytes [^String s]
  (try (unb64 s) (catch IllegalArgumentException _ (invalid :malformed))))

(defn- signed-provider
  "Provider for tokens of the form prefix.kid.payload.signature, where
   signature covers \"prefix.kid.payload\"."
  [^String prefix active-kid sign verify serializer ttl-ms max-token-bytes]
  (reify StateProvider
    (emit-state [_ binding value]
      (let [signed (str prefix "." active-kid "." (b64 (utf8 (envelope serializer ttl-ms binding value))))]
        (check-emitted-token (str signed "." (b64 (sign (utf8 signed)))) max-token-bytes)))
    (recall-state [_ binding token]
      (let [[_ kid payload sig] (split-token token prefix 4 max-token-bytes)]
        (when-not (verify kid (utf8 (str prefix "." kid "." payload)) (decode sig))
          (invalid :verification-failed))
        (open-envelope serializer binding (String. (decode payload) StandardCharsets/UTF_8))))))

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
    (let [^bytes b (cond (string? k) (utf8 k)
                         (bytes? k) k
                         :else (throw (ex-info "HMAC key must be a string, byte array, or :auto" {})))]
      (when (< (alength ^bytes b) 32)
        (throw (ex-info "HMAC key must be at least 32 bytes" {})))
      (SecretKeySpec. b "HmacSHA256"))))

(defn- hmac ^bytes [^SecretKey key ^bytes data]
  (let [mac (Mac/getInstance "HmacSHA256")]
    (.init mac key)
    (.doFinal mac data)))

(defn hmac-provider
  "State provider that signs the serialized state with HMAC-SHA256. The state
   is readable by the client; do not put secrets in it.

   key-or-config can be:
   - a SecretKey (single-key mode, tokens use an empty key ID: h1..<payload>.<sig>)
   - :auto (generates a random 256-bit key once for this provider instance;
     construct once and reuse; restarting or another process invalidates tokens)
   - a key-ring map {:kid \"k2\" :keys {\"k1\" old-key \"k2\" new-key}} for
     rotation (tokens use h1.<kid>.<payload>.<sig>; key IDs must be 1-64 ASCII
     letters, digits, underscores, or hyphens). Distribute a new key to all
     readers before activating its :kid, and keep retired keys until their
     tokens expire (remove compromised keys immediately).

   Options:
   - :serializer - a serialization/Serialization (required)
   - :ttl-ms - validity period, default 15 minutes
   - :max-token-bytes - maximum encoded token length in bytes, default 512 KiB
     (524288); pass nil to opt out"
  [key-or-config {:keys [serializer ttl-ms] :as opts}]
  (let [{:keys [kid keys]} (resolve-symmetric-keys key-or-config generate-hmac-key #(instance? SecretKey %) "HMAC key")]
    (check-required serializer ":serializer option")
    (check-ttl ttl-ms)
    (let [max-token-bytes (resolve-max-token-bytes opts)
          ^SecretKey active-key (get keys kid)]
      (signed-provider "h1"
                       kid
                       #(hmac active-key %)
                       (fn [token-kid ^bytes data ^bytes sig]
                         (if-let [^SecretKey k (get keys token-kid)]
                           (MessageDigest/isEqual (hmac k data) sig)
                           false))
                       serializer ttl-ms max-token-bytes))))

;; --- Ed25519 ---------------------------------------------------------------------

(defn ed25519-key-pair
  "Generates a new Ed25519 KeyPair."
  ^KeyPair []
  (.generateKeyPair (KeyPairGenerator/getInstance "Ed25519")))

(defn- ed25519-provider*
  [active-kid ^PrivateKey private-key public-keys {:keys [serializer ttl-ms] :as opts}]
  (check-required serializer ":serializer option")
  (check-ttl ttl-ms)
  (let [max-token-bytes (resolve-max-token-bytes opts)]
    (signed-provider "s1"
                     active-kid
                     (fn [^bytes data]
                       (when-not private-key
                         (throw (ex-info "Ed25519 provider has no private key" {})))
                       (let [s (Signature/getInstance "Ed25519")]
                         (.initSign s private-key)
                         (.update s data)
                         (.sign s)))
                     (fn [token-kid ^bytes data ^bytes sig]
                       (when (empty? public-keys)
                         (throw (ex-info "Ed25519 provider has no public key" {})))
                       (if-let [^PublicKey public-key (get public-keys token-kid)]
                         (let [s (Signature/getInstance "Ed25519")]
                           (.initVerify s public-key)
                           (.update s data)
                           (try (.verify s sig)
                                (catch java.security.SignatureException _ false)))
                         false))
                     serializer ttl-ms max-token-bytes)))

(defn ed25519-provider
  "State provider that signs the serialized state with Ed25519. The state is
   readable by the client; do not put secrets in it.

   2-arity: (ed25519-provider key-or-config opts)
   - :auto generates an Ed25519 KeyPair once for this provider instance
     (construct once and reuse; restarting or another process invalidates tokens)
   - a key-ring map {:kid \"k2\" :private-key signing-key
     :public-keys {\"k1\" old-pub \"k2\" new-pub}} for rotation (tokens use
     s1.<kid>.<payload>.<sig>; omit both :kid and :private-key for a
     verify-only ring)

   3-arity: (ed25519-provider private-key public-key opts)
   - single-key mode (tokens use an empty key ID: s1..<payload>.<sig>).
     private-key is needed to emit states, public-key to recall them; pass nil
     private-key for a verify-only provider.

   Options:
   - :serializer - a serialization/Serialization (required)
   - :ttl-ms - validity period, default 15 minutes
   - :max-token-bytes - maximum encoded token length in bytes, default 512 KiB
     (524288); pass nil to opt out"
  ([key-or-config opts]
   (cond
     (= :auto key-or-config)
     (let [kp (ed25519-key-pair)]
       (ed25519-provider* "" (.getPrivate kp) {"" (.getPublic kp)} opts))

     (map? key-or-config)
     (let [{:keys [kid private-key public-keys]} key-or-config
           pubs (validate-key-map public-keys #(instance? PublicKey %) "Ed25519 public key" ":public-keys")]
       (when (not= (some? kid) (some? private-key))
         (throw (ex-info ":kid and :private-key must both be provided or both omitted" {})))
       (when (some? kid)
         (check-kid kid ":kid")
         (when-not (instance? PrivateKey private-key)
           (throw (ex-info ":private-key must be a PrivateKey" {})))
         (when-not (contains? pubs kid)
           (throw (ex-info ":kid must be present in :public-keys" {:kid kid}))))
       (ed25519-provider* kid private-key pubs opts))

     :else (throw (ex-info "Ed25519 provider requires :auto or a key-ring map" {}))))
  ([private-key public-key opts]
   (when (and (some? private-key) (not (instance? PrivateKey private-key)))
     (throw (ex-info "Ed25519 private key must be a PrivateKey or nil" {})))
   (when (and (some? public-key) (not (instance? PublicKey public-key)))
     (throw (ex-info "Ed25519 public key must be a PublicKey or nil" {})))
   (ed25519-provider* "" private-key (when public-key {"" public-key}) opts)))

;; --- AES-GCM ---------------------------------------------------------------------

(defn aes-key
  "Creates an AES-128 key from 16 bytes, an AES-256 key from 32 bytes, or
   generates a random AES-128 key when passed :auto."
  ^SecretKey [k]
  (if (= :auto k)
    (SecretKeySpec. (random-bytes 16) "AES")
    (do
      (when-not (and (bytes? k) (#{16 32} (alength ^bytes k)))
        (throw (ex-info "AES key must be a 16- or 32-byte array, or :auto" {})))
      (SecretKeySpec. ^bytes k "AES"))))

(defn generate-aes-key
  "Generates a random AES key of 128 (default) or 256 bits."
  (^SecretKey [] (generate-aes-key 128))
  (^SecretKey [bits]
   (if-let [n (get {128 16 256 32} bits)]
     (aes-key (random-bytes n))
     (throw (ex-info "AES key size must be 128 or 256 bits" {:bits bits})))))

(def ^:private aes-prefix "e1")

(defn- aes-secret-key? [k]
  (and (instance? SecretKey k) (= "AES" (.getAlgorithm ^SecretKey k))))

(defn- aes-aad ^bytes [^String kid]
  (utf8 (str aes-prefix "." kid)))

(defn- aes-cipher ^Cipher [^SecretKey key mode ^bytes aad ^bytes nonce]
  (doto (Cipher/getInstance "AES/GCM/NoPadding")
    (.init (int mode) key (GCMParameterSpec. 128 nonce))
    (.updateAAD aad)))

(defn aes-gcm-provider
  "State provider that encrypts and authenticates the serialized state with
   AES-GCM (128- or 256-bit key, random 96-bit nonce, 128-bit tag). The client
   cannot read it.

   key-or-config can be:
   - an AES SecretKey (single-key mode, tokens use an empty key ID: e1..<body>)
   - :auto (generates a random AES-128 key once for this provider instance;
     construct once and reuse; restarting or another process invalidates tokens)
   - a key-ring map {:kid \"k2\" :keys {\"k1\" old-key \"k2\" new-key}} for
     rotation (tokens use e1.<kid>.<body> with \"e1.<kid>\" authenticated as
     GCM associated data; 128- and 256-bit keys can be mixed in the same ring).

   With random 96-bit GCM nonces, rotate well before 2^32 encryptions under a
   single key across all writers sharing that key. Distribute a new key to all
   readers before activating its :kid, and retain retired keys until their
   tokens expire (remove compromised keys immediately).

   Options:
   - :serializer - a serialization/Serialization (required)
   - :ttl-ms - validity period, default 15 minutes
   - :max-token-bytes - maximum encoded token length in bytes, default 512 KiB
     (524288); pass nil to opt out"
  [key-or-config {:keys [serializer ttl-ms] :as opts}]
  (let [{:keys [kid keys]} (resolve-symmetric-keys key-or-config generate-aes-key aes-secret-key? "AES key")]
    (check-required serializer ":serializer option")
    (check-ttl ttl-ms)
    (let [max-token-bytes (resolve-max-token-bytes opts)
          ^SecretKey active-key (get keys kid)
          emit-aad (aes-aad kid)]
      (reify StateProvider
        (emit-state [_ binding value]
          (let [nonce (random-bytes 12)
                ct (.doFinal (aes-cipher active-key Cipher/ENCRYPT_MODE emit-aad nonce)
                             (utf8 (envelope serializer ttl-ms binding value)))
                out (byte-array (+ 12 (alength ct)))]
            (System/arraycopy nonce 0 out 0 12)
            (System/arraycopy ct 0 out 12 (alength ct))
            (check-emitted-token (str aes-prefix "." kid "." (b64 out)) max-token-bytes)))
        (recall-state [_ binding token]
          (let [[_ token-kid body] (split-token token aes-prefix 3 max-token-bytes)
                b (decode body)]
            (when (< (alength b) (+ 12 16)) (invalid :malformed))
            (if-let [^SecretKey k (get keys token-kid)]
              (let [pt (try (.doFinal (aes-cipher k Cipher/DECRYPT_MODE (aes-aad token-kid) (Arrays/copyOfRange b 0 12))
                                      b 12 (- (alength b) 12))
                            (catch javax.crypto.AEADBadTagException _ (invalid :verification-failed)))]
                (open-envelope serializer binding (String. ^bytes pt StandardCharsets/UTF_8)))
              (invalid :verification-failed))))))))

;; --- KV store --------------------------------------------------------------------

(def ^:private kv-prefix "k1")
(def ^:private kv-token-pattern #"k1\.([A-Za-z0-9_-]{43})")

(defn- kv-handle [token]
  (when-not (string? token) (invalid :missing))
  (when-not (= 46 (.length ^String token)) (invalid :malformed))
  (or (second (re-matches kv-token-pattern token))
      (invalid :malformed)))

(defn kv-provider
  "State provider that stores the state in a KVStore under a random 256-bit
   handle; the requestState is the handle. States can be recalled repeatedly
   until they expire.

   Options:
   - :ttl-ms - validity period, default 15 minutes"
  [store {:keys [ttl-ms]}]
  (check-required store "KVStore")
  (check-ttl ttl-ms)
  (reify StateProvider
    (emit-state [_ binding value]
      (let [handle (b64 (random-bytes 32))
            exp (expires-at ttl-ms)]
        (store! store handle {:value value :binding binding :expires-at exp} exp)
        (str kv-prefix "." handle)))
    (recall-state [_ binding token]
      (let [handle (kv-handle token)
            entry (lookup store handle)]
        (when-not entry (invalid :not-found))
        (when-not (= binding (:binding entry)) (invalid :binding-mismatch))
        (when-not (< (now) (:expires-at entry)) (invalid :expired))
        (:value entry)))))

(defprotocol Cleanable
  (cleanup! [store] "Removes expired entries, returns the number removed."))

(deftype StoreEntry [entry expires-at])

(defn- expired-entry? [^StoreEntry e]
  (<= (.-expires-at e) (now)))

(defn- sweep! [^ConcurrentHashMap m]
  (let [n (volatile! 0)
        ^Iterator it (.iterator (.entrySet m))]
    (while (.hasNext it)
      (let [^Map$Entry e (.next it)
            ^StoreEntry v (.getValue e)]
        (when (and (expired-entry? v) (.remove m (.getKey e) v))
          (vswap! n inc))))
    @n))

(defn- maybe-cleanup!
  [^ConcurrentHashMap m cleanup-state ^long interval-ns]
  (loop []
    (let [s @cleanup-state]
      (if (instance? CountDownLatch s)
        (.await ^CountDownLatch s)
        (when (>= (unchecked-subtract (long (mono-ns)) (long s)) interval-ns)
          (let [latch (CountDownLatch. 1)]
            (if (compare-and-set! cleanup-state s latch)
              (try
                (sweep! m)
                (finally
                  (reset! cleanup-state (mono-ns))
                  (.countDown latch)))
              (recur))))))))

(defn memory-store
  "In-memory KVStore. Expired entries are removed lazily on lookup (which still
   returns the observed entry so callers can distinguish expiry from absence)
   and periodically by automatic cleanup! on store! calls. No background thread
   is started; call cleanup! explicitly if an idle store needs reclaiming.

   Options:
   - :max-entries - soft maximum number of entries, default 10000; store! throws
     ex-info with :type ::store-full when inserting a new key at or above the
     limit (concurrent inserts may briefly exceed it)
   - :cleanup-interval-ms - minimum milliseconds between automatic cleanup!
     scans on store!, default 1000; 0 disables the interval throttle"
  ([] (memory-store nil))
  ([{:keys [max-entries cleanup-interval-ms]
     :or {max-entries 10000 cleanup-interval-ms 1000}}]
   (when-not (pos-int? max-entries)
     (throw (ex-info ":max-entries must be a positive integer" {:max-entries max-entries})))
   (when-not (nat-int? cleanup-interval-ms)
     (throw (ex-info ":cleanup-interval-ms must be a non-negative integer"
                     {:cleanup-interval-ms cleanup-interval-ms})))
   (let [^ConcurrentHashMap m (ConcurrentHashMap.)
         cleanup-state (atom (mono-ns))
         interval-ns (long (min (* (bigint cleanup-interval-ms) 1000000N) Long/MAX_VALUE))]
     (reify
       KVStore
       (store! [_ key entry expires-at]
         (maybe-cleanup! m cleanup-state interval-ns)
         (let [v (StoreEntry. entry expires-at)]
           (when (nil? (.replace m key v))
             ;; Capacity is best-effort: concurrent inserts can pass the size check
             ;; before either is visible. Avoid locking writes just to enforce an exact cap.
             (when (>= (.size m) max-entries)
               (throw (ex-info "Request state store is full" {:type ::store-full})))
             (.put m key v)))
         nil)
       (lookup [_ key]
         (when-let [^StoreEntry e (.get m key)]
           (when (expired-entry? e)
             (.remove m key e))
           (.-entry e)))
       (delete! [_ key] (.remove m key) nil)
       Cleanable
       (cleanup! [_] (sweep! m))))))

;; --- misc --------------------------------------------------------------------------

(declare write-canonical!)

(defn- canonical-bytes ^bytes [serializer v]
  (let [baos (ByteArrayOutputStream.)]
    (write-canonical! (DataOutputStream. baos) serializer v)
    (.toByteArray baos)))

(defn- write-sorted-entries! [^DataOutputStream out serializer m]
  (let [entries (sort (fn [a b]
                        (let [c (Arrays/compareUnsigned ^bytes (nth a 0) ^bytes (nth b 0))]
                          (if (zero? c)
                            (Arrays/compareUnsigned (canonical-bytes serializer (nth a 1))
                                                    (canonical-bytes serializer (nth b 1)))
                            c)))
                      (map (fn [e] [(canonical-bytes serializer (key e)) (val e)]) m))]
    (.writeInt out (count m))
    (doseq [[^bytes kb v] entries]
      (.write out kb)
      (write-canonical! out serializer v))))

(defn- write-canonical! [^DataOutputStream out serializer v]
  (cond
    (record? v)
    (let [cls (utf8 (.getName ^Class (class v)))]
      (.writeByte out (int \R))
      (.writeInt out (alength cls))
      (.write out cls)
      (write-sorted-entries! out serializer v))

    (map? v)
    (do
      (.writeByte out (int \M))
      (write-sorted-entries! out serializer v))

    (set? v)
    (let [items (sort #(Arrays/compareUnsigned ^bytes %1 ^bytes %2)
                      (map #(canonical-bytes serializer %) v))]
      (.writeByte out (int \S))
      (.writeInt out (count v))
      (doseq [^bytes item items]
        (.write out item)))

    (sequential? v)
    (let [xs (if (counted? v) v (vec v))]
      (.writeByte out (int \Q))
      (.writeInt out (count xs))
      (doseq [x xs]
        (write-canonical! out serializer x)))

    :else
    (let [b (utf8 (ser/serialize serializer v))]
      (.writeByte out (int \L))
      (.writeByte out (cond (keyword? v) (int \k)
                            (symbol? v) (int \y)
                            (char? v) (int \c)
                            :else (int \v)))
      (.writeInt out (alength b))
      (.write out b))))

(defn params-digest
  "SHA-256 digest (base64url) of a value's canonical structure, useful in a
   binding to tie state to the salient parameters of a request.

   Independent of map, set, and record iteration order, while preserving element
   order for sequences (vectors, lists, seqs). Records are tagged with their
   class name so they do not collide with plain maps. Leaf values are encoded
   with serializer, so the digest still depends on the serializer and its leaf
   encoding. Changing the serializer or digest format invalidates outstanding
   tokens whose bindings include the digest."
  [serializer v]
  (check-required serializer "Serialization")
  (let [md (MessageDigest/getInstance "SHA-256")
        out (DataOutputStream. (DigestOutputStream. (OutputStream/nullOutputStream) md))]
    (write-canonical! out serializer v)
    (b64 (.digest md))))
