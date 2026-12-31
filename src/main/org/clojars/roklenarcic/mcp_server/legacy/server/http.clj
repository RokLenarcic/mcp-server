(ns org.clojars.roklenarcic.mcp-server.legacy.server.http
  "Session based Streamable HTTP transport for legacy protocol versions
  (2025-06-18, 2025-11-25).

  A single endpoint exposes three HTTP methods:
  - POST   - client to server JSON-RPC requests, notifications, and responses
  - GET    - long-lived SSE stream for server to client messages
  - DELETE - terminate the session

  After the initialize handshake the server returns a Mcp-Session-Id header;
  clients MUST include that header on every subsequent request and SHOULD
  include MCP-Protocol-Version.

  Routing between this and the modern (2026-07-28) transport happens in
  server.http."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse :refer [mono-ns]]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [header accepts? json-resp empty-resp error-resp]]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [papply]])
  (:import (java.io Closeable)
           (java.security SecureRandom)
           (java.util ArrayList Base64 Iterator Map$Entry)
           (java.util.concurrent CompletableFuture ConcurrentHashMap CountDownLatch TimeUnit)
           (java.util.concurrent.atomic AtomicLong AtomicReference)
           (java.util.concurrent.locks ReentrantLock)
           (org.clojars.roklenarcic.mcp_server.legacy.server.sse StreamableSession)))

;; --- session id generation -------------------------------------------------

(def ^:private session-id-random (delay (SecureRandom.)))

(defn- new-session-id []
  (let [buffer (byte-array 32)]
    (.nextBytes ^SecureRandom @session-id-random buffer)
    (.encodeToString (Base64/getUrlEncoder) buffer)))

;; --- Sessions protocol & in-memory implementation --------------------------

(def default-max-sessions
  "Default maximum number of concurrent legacy HTTP sessions in `memory-sessions-store`."
  50000)

(def default-idle-timeout
  "Default idle expiration for legacy HTTP sessions in `memory-sessions-store` (30 minutes)."
  (* 30 60))

(def default-init-timeout
  "Default deadline for `notifications/initialized` in `memory-sessions-store`
   (30 seconds from session registration)."
  30)

(def default-cleanup-interval-ms
  "Default minimum interval between automatic expiry sweeps in `memory-sessions-store`."
  1000)

(defprotocol Sessions
  "Registry of live, process-local HTTP sessions. Return the original
   StreamableSession instances; they cannot be serialized and restored.
   Stores remove closed sessions via `on-session-closed!` and must call
   `teardown-session!` when evicting a session outside the HTTP DELETE route."
  (get-session [this session-id]
    "Returns the StreamableSession for `session-id`, or nil.")
  (delete-session [this session-id]
    "Removes the session and returns the removed StreamableSession, or nil
     if the session was missing, expired or already closed. The HTTP DELETE
     route tears down returned sessions. If a custom store removes an expired
     session, it must call `teardown-session!` outside any store locks before
     returning nil.")
  (add-session [this ss]
    "Registers `ss` under ::mcp/id from its session atom (set by `create-session`)
     and returns `ss`. After insertion, use `on-session-closed!` to atomically
     remove the entry only if it still holds this instance. If registration
     throws, the store must not retain `ss`.")
  (all-sessions [this]
    "Returns a seq of all active StreamableSessions."))

(defprotocol CleanableSessions
  (cleanup-sessions! [this]
    "Evicts and tears down expired sessions, returning the number removed."))

(defprotocol OwnedSessions
  "Optional store support for the Ring handler's :legacy-session-owner."
  (for-owner [this owner]
    "Returns a Sessions view scoped to a verified, stable owner key. Register,
     look up and remove by both owner and session ID. Other owners' sessions
     must behave as missing, without refreshing their idle timeout. The view
     may be used asynchronously after the Ring handler returns."))

(defn- run-teardown-step! [step f]
  (try
    (f)
    (catch Exception e
      (log/error e (str "Session teardown step failed (" step ")")))))

(defn- finish-session! [{:keys [session cancel-tracker]} reason]
  (run-teardown-step! "disconnect" #(runtime/disconnect! session))
  (run-teardown-step! "cancel-requests" #(cancel/cancel-all! cancel-tracker reason))
  (run-teardown-step! "fail-client-requests" #(l.rpc/fail-session-requests! session reason)))

(defn teardown-session!
  "Stop accepting work immediately. The session writer disconnects the session,
   fails pending requests and closes streams after any active write. Idempotent;
   may run inline without an executor. Call outside store locks."
  [ss reason]
  (sse/close-session! ss reason)
  nil)

(defn on-session-closed!
  "Call (f ss) once after the session writer finishes teardown, for any close
   reason. Register after insertion and outside store locks: if teardown has
   already finished, f runs immediately. Callback exceptions are logged."
  [ss f]
  (util/check-callable! :on-session-closed f)
  (.thenRun ^CompletableFuture (:closed-fut (:mailbox ss))
            #(run-teardown-step! "session store cleanup" (fn [] (f ss))))
  nil)

(deftype SessionEntry [ss ^long created-ns ^AtomicLong last-access-ns])

(defn- session-entry [ss]
  (let [^AtomicLong last-access-ns (:last-access-ns ss)]
    (sse/touch-session! ss)
    (SessionEntry. ss (.get last-access-ns) last-access-ns)))

(defn- expired-entry?
  [^SessionEntry entry ^long now-ns idle-timeout-ns init-timeout-ns]
  (let [ss (.-ss entry)]
    (or (and init-timeout-ns
             (>= (unchecked-subtract now-ns (.-created-ns entry)) (long init-timeout-ns))
             (not (true? (::mcp/initialized? @(:session ss)))))
        (and idle-timeout-ns
             (not (sse/active-post-stream? ss))
             (>= (unchecked-subtract now-ns (.get ^AtomicLong (.-last-access-ns entry)))
                 (long idle-timeout-ns))))))

(defn- expired-now? [entry idle-timeout-ns init-timeout-ns]
  (and (or idle-timeout-ns init-timeout-ns)
       (expired-entry? entry (mono-ns) idle-timeout-ns init-timeout-ns)))

(def ^:private evict-expired-entries!
  (fn evict
    ([^ConcurrentHashMap storage ^long now-ns idle-timeout-ns init-timeout-ns]
     (evict storage now-ns idle-timeout-ns init-timeout-ns nil nil))
    ([^ConcurrentHashMap storage now-ns idle-timeout-ns init-timeout-ns ^ArrayList live owner]
     (let [now-ns (long now-ns)
           evicted (ArrayList.)
           ^Iterator it (.iterator (.entrySet storage))]
       (while (.hasNext it)
         (let [^Map$Entry e (.next it)
               ^SessionEntry entry (.getValue e)]
           (if (expired-entry? entry now-ns idle-timeout-ns init-timeout-ns)
             (when (.remove storage (.getKey e) entry)
               (.add evicted (.-ss entry)))
             (when (and live (or (nil? owner) (= owner (:owner (.getKey e)))))
               (.add live (.-ss entry))))))
       evicted))))

(defn- teardown-evicted!
  [^ArrayList evicted]
  (let [n (.size evicted)]
    (dotimes [i n]
      (teardown-session! (.get evicted i) "Session expired"))
    n))

(defn- run-sweep-with-latch!
  [^ConcurrentHashMap storage ^AtomicReference cleanup-state ^CountDownLatch latch
   now-ns idle-timeout-ns init-timeout-ns]
  (try
    (evict-expired-entries! storage (long now-ns) idle-timeout-ns init-timeout-ns)
    (finally
      (try
        (.set cleanup-state (mono-ns))
        (finally
          (.countDown latch))))))

(defn- maybe-cleanup!
  [^ConcurrentHashMap storage ^AtomicReference cleanup-state cleanup-interval-ns
   idle-timeout-ns init-timeout-ns]
  (when (or idle-timeout-ns init-timeout-ns)
    (let [interval-ns (long cleanup-interval-ns)]
      (loop []
        (let [s (.get cleanup-state)]
          (if (instance? CountDownLatch s)
            s
            (let [now-ns (mono-ns)]
              (when (>= (unchecked-subtract now-ns (long s)) interval-ns)
                (let [latch (CountDownLatch. 1)]
                  (if (.compareAndSet cleanup-state s latch)
                    (run-sweep-with-latch! storage cleanup-state latch now-ns idle-timeout-ns init-timeout-ns)
                    (recur)))))))))))

(defn- run-explicit-cleanup!
  [^ConcurrentHashMap storage ^AtomicReference cleanup-state idle-timeout-ns init-timeout-ns]
  (loop []
    (let [s (.get cleanup-state)]
      (if (instance? CountDownLatch s)
        (evict-expired-entries! storage (mono-ns) idle-timeout-ns init-timeout-ns)
        (let [latch (CountDownLatch. 1)]
          (if (.compareAndSet cleanup-state s latch)
            (run-sweep-with-latch! storage cleanup-state latch (mono-ns) idle-timeout-ns init-timeout-ns)
            (recur)))))))

(defn- teardown-displaced! [^SessionEntry prev ss]
  (when prev
    (let [old (.-ss prev)]
      (when-not (identical? old ss)
        (teardown-session! old "Session replaced")))))

(defn- replace-existing-session!
  "Replaces an existing entry for `session-id`, returning the displaced
   `SessionEntry`, or nil if no entry existed."
  [^ConcurrentHashMap storage session-id ss]
  (when (.containsKey storage session-id)
    (.replace storage session-id (session-entry ss))))

(defn- try-insert-session!
  "Inserts `ss` into `storage` respecting `max-sessions`.
   Returns `::full` if at capacity, otherwise the displaced `SessionEntry` (or nil)."
  [^ConcurrentHashMap storage ^ReentrantLock insert-lock max-sessions session-id ss]
  (if-not max-sessions
    (.put storage session-id (session-entry ss))
    (do (.lock insert-lock)
        (try
          (let [replacing? (.containsKey storage session-id)
                full? (and (not replacing?) (>= (.size storage) (long max-sessions)))]
            (if full?
              ::full
              (.put storage session-id (session-entry ss))))
          (finally
            (.unlock insert-lock))))))

(defn- insert-session!
  "Inserts `ss` into `storage`, waiting for an in-flight expiry sweep once if
   at capacity. Returns `::full` if still full, otherwise the displaced
   `SessionEntry` (or nil)."
  [^ConcurrentHashMap storage ^ReentrantLock insert-lock ^AtomicReference cleanup-state
   max-sessions session-id ss ^CountDownLatch in-flight]
  (let [res (try-insert-session! storage insert-lock max-sessions session-id ss)]
    (if-not (identical? ::full res)
      res
      (if-let [latch (or in-flight
                         (let [s (.get cleanup-state)]
                           (when (instance? CountDownLatch s) s)))]
        (do (.await ^CountDownLatch latch)
            (try-insert-session! storage insert-lock max-sessions session-id ss))
        ::full))))

(defn- session-key [store session-id]
  ;; Scope the lookup itself, before touching the idle timer or removing an entry.
  (if-let [owner (::owner store)] {:owner owner :id session-id} session-id))

(defrecord MemorySessionStore [^ConcurrentHashMap storage
                               ^ReentrantLock insert-lock
                               max-sessions
                               idle-timeout-ns
                               init-timeout-ns
                               ^long cleanup-interval-ns
                               ^AtomicReference cleanup-state]
  OwnedSessions
  (for-owner [this owner]
    (when-not owner
      (throw (ex-info "Session owner is required" {})))
    (assoc this ::owner owner))
  Sessions
  (get-session [this session-id]
    (let [k (session-key this session-id)]
      (when-let [^SessionEntry entry (.get storage k)]
        (if (expired-now? entry idle-timeout-ns init-timeout-ns)
          (do (when (.remove storage k entry)
                (teardown-session! (.-ss entry) "Session expired"))
              nil)
          (when-not (sse/closed? (.-ss entry))
            (doto (.-ss entry) (sse/touch-session!)))))))
  (delete-session [this session-id]
    (log/trace "Deleting session")
    (when-let [^SessionEntry entry (.remove storage (session-key this session-id))]
      (let [ss (.-ss entry)]
        (cond
          (sse/closed? ss) nil
          (expired-now? entry idle-timeout-ns init-timeout-ns) (teardown-session! ss "Session expired")
          :else (doto ss (teardown-session! "Session deleted"))))))
  (add-session [this ss]
    (let [session-id (::mcp/id @(:session ss))
          k (session-key this session-id)]
      (assert session-id "session must have ::mcp/id set before being added")
      (if-let [displaced (replace-existing-session! storage k ss)]
        (teardown-displaced! displaced ss)
        (let [sweep-res (maybe-cleanup! storage cleanup-state cleanup-interval-ns
                                        idle-timeout-ns init-timeout-ns)
              evicted (when (instance? ArrayList sweep-res) sweep-res)
              in-flight (when (instance? CountDownLatch sweep-res) sweep-res)
              res (try
                    (insert-session! storage insert-lock cleanup-state max-sessions
                                     k ss in-flight)
                    (finally
                      (when evicted
                        (teardown-evicted! evicted))))]
          (if (identical? ::full res)
            (throw (ex-info "Legacy session store is full"
                            {:type ::session-store-full :limit max-sessions}))
            (teardown-displaced! res ss))))
      (on-session-closed! ss
                          (fn [closed]
                            (when-let [^SessionEntry entry (.get storage k)]
                              (when (identical? closed (.-ss entry))
                                (.remove storage k entry)))))
      (log/debug "Session registered")
      ss))
  (all-sessions [this]
    (if (or idle-timeout-ns init-timeout-ns (::owner this))
      (let [live (ArrayList.)
            ^ArrayList evicted (evict-expired-entries! storage (mono-ns) idle-timeout-ns init-timeout-ns live (::owner this))]
        (when-not (.isEmpty evicted)
          (teardown-evicted! evicted))
        (seq live))
      (map #(.-ss ^SessionEntry %) (iterator-seq (.iterator (.values storage))))))
  CleanableSessions
  (cleanup-sessions! [_]
    (if (or idle-timeout-ns init-timeout-ns)
      (teardown-evicted!
       (run-explicit-cleanup! storage cleanup-state idle-timeout-ns init-timeout-ns))
      0)))

(defn memory-sessions-store
  "Creates an in-memory Sessions store backed by ConcurrentHashMap.

   `for-owner` scopes registration, lookup, deletion and listing to one
   owner. The original store lists all sessions, but only looks up or deletes
   unscoped sessions by ID. Capacity and expiry cleanup are shared.

   In-flight POST-SSE requests suspend idle expiry until the last POST-SSE
   stream detaches, when the idle timeout restarts. Passive GET-SSE streams
   do not suspend idle expiry because Ring does not signal silent client
   disconnects. Neither activity nor open streams extend the handshake deadline.

   Expired sessions are evicted lazily on lookup/listing and during automatic
   sweeps on `add-session`. No background thread is started; call
   `cleanup-sessions!` explicitly to reclaim an idle store.

   Options:
   - :max-sessions        - maximum number of concurrent sessions (default 50000;
                            nil disables the cap). When full after any due
                            expiry sweep, `add-session` throws ex-info with
                            `:type ::session-store-full` and `initialize`
                            returns HTTP 503.
   - :idle-timeout        - seconds of inactivity before a session expires
                            (default 1800 = 30 minutes; nil disables)
   - :init-timeout        - seconds from session registration after `initialize`
                            to `notifications/initialized` (default 30; nil
                            disables the handshake deadline)
   - :cleanup-interval-ms - minimum milliseconds between automatic expiry sweeps
                            on `add-session`, including at capacity (default
                            1000; nil disables throttle)."
  ([] (memory-sessions-store nil))
  ([opts]
   (util/check-unknown-keys! opts #{:max-sessions :idle-timeout :init-timeout :cleanup-interval-ms}
                             "memory-sessions-store" true)
   (let [max-sessions (bounded/validate-limit-opt opts :max-sessions default-max-sessions)
         idle-timeout (util/seconds-opt opts :idle-timeout default-idle-timeout)
         init-timeout (util/seconds-opt opts :init-timeout default-init-timeout)
         cleanup-interval-ms (http-util/validate-ms-opt opts :cleanup-interval-ms default-cleanup-interval-ms)]
     (->MemorySessionStore (ConcurrentHashMap.)
                           (ReentrantLock.)
                           max-sessions
                           (when idle-timeout (.toNanos TimeUnit/SECONDS idle-timeout))
                           (when init-timeout (.toNanos TimeUnit/SECONDS init-timeout))
                           (.toNanos TimeUnit/MILLISECONDS (or cleanup-interval-ms 0))
                           (AtomicReference. (mono-ns))))))

(defn protocol-version-ok?
  "Accept the request when MCP-Protocol-Version is absent or matches a
  supported legacy version enabled in the supplied server definition."
  ([req] (protocol-version-ok? req nil))
  ([req context]
   (let [hdr (header req "mcp-protocol-version")]
     (or (nil? hdr)
         (and (contains? era/legacy-versions hdr) (era/version-enabled? context hdr))))))

;; --- session creation ------------------------------------------------------

(def default-sse-retention 120)

(defn ^:no-doc normalize-session-opts
  "Validate using the caller's option names. Leave an omitted buffer size
   absent so modern streams and legacy sessions can apply different defaults."
  [opts capacity-key replay-key]
  (let [capacity (bounded/validate-limit-opt opts capacity-key 1024)]
    (cond-> {:capacity capacity
             :replay-cap (bounded/validate-limit-opt opts replay-key capacity)
             :sse-retention (util/seconds-opt opts :sse-retention default-sse-retention)}
      (contains? opts :sse-buffer-size)
      (assoc :sse-buffer-size (bounded/validate-limit :sse-buffer-size (:sse-buffer-size opts))))))

(defn ^:no-doc create-session-validated
  "Builds a session using validated SSE options."
  [server opts]
  (sse/make-streamable-session
   (runtime/new-session server {::mcp/id (new-session-id)
                                ::mcp/session-creation-time (System/currentTimeMillis)})
   (assoc opts :on-close finish-session!)))

(defn create-session
  "Builds a fresh StreamableSession referencing `server`, assigning a new
  `::mcp/id` and wiring in the SSE sender and outbound queue. Session writes
  use the server's `:outbound-executor`.
  The session is NOT added to any store; the caller
  decides when (and whether) to register it via `add-session`.

  Optional `opts` map:
  - `:sse-buffer-size` - maximum queued operations per session (default 1024,
    nil for unbounded); overflow terminates the session
  - `:sse-retention` - maximum age of queued and replay events in seconds
    (default 120; nil disables age-based eviction)
  - `:capacity` - outbound queue capacity (default 1024, or nil for unbounded);
    when bounded and full the oldest queued message is dropped to make room
  - `:replay-cap` - replay buffer capacity on the StreamableSession record
    (default matches `:capacity`, or nil for unbounded) for `Last-Event-ID`
    resumability on GET reconnect; when bounded and full the oldest entry is
    dropped."
  ([server] (create-session server nil))
  ([server opts]
   (util/check-unknown-keys! opts #{:capacity :replay-cap :sse-retention :sse-buffer-size}
                             "create-session" true)
   (create-session-validated server (normalize-session-opts opts :capacity :replay-cap))))

;; --- per-method handlers ---------------------------------------------------

(defn- post-response
  "Maps a dispatched POST result to a Ring response, given the original
  parsed item-type. Argument order matches `papply`: the dispatched value
  arrives first."
  [resp item-type serde]
  (cond
    ;; Parse / invalid-request errors -> 400 + JSON-RPC error body.
    (= :error item-type)
    (json-resp 400 resp serde)

    ;; Notifications and client responses -> 202 no body.
    (nil? resp)
    (empty-resp 202)

    ;; Regular request response -> 200 + JSON body.
    :else
    (json-resp 200 resp serde)))

(defn- serialize-init-response [r id serde]
  (try
    [(json-resp 200 r serde) (and (map? r) (not (:error r)))]
    (catch Throwable e
      [(json-resp 200 (rpc/internal-error-response id e) serde) false])))

(defn- register-initialized-session [{:keys [sessions ss id serde]} response]
  (try
    (add-session sessions ss)
    (assoc-in response [:headers "Mcp-Session-Id"] (::mcp/id @(:session ss)))
    (catch Throwable t
      (if (and (instance? clojure.lang.ExceptionInfo t)
               (= ::session-store-full (:type (ex-data t))))
        (do (teardown-session! ss "Session capacity reached")
            (error-resp 503 -32000 "Session capacity reached"
                        {:limit (:limit (ex-data t))} id serde))
        (do (teardown-session! ss "Session registration failed")
            (throw t))))))

(defn- finalize-init-post [{:keys [ss id serde] :as ctx} r]
  (let [[response success?] (serialize-init-response r id serde)]
    (if success?
      (register-initialized-session ctx response)
      (do (teardown-session! ss "Session initialization failed")
          response))))

(defn- missing-session-id-resp
  ([serde] (missing-session-id-resp nil serde))
  ([id serde]
   (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
               "Mcp-Session-Id header required" id serde)))

(defn- handle-init-post-with-session-factory
  "Handles a POST that arrived without an Mcp-Session-Id header; the only
  acceptable payload is a valid initialize request.

  Create the session up front for dispatch, but register it and return its
  Mcp-Session-Id only after serializing a successful response. Serialization
  errors get a best-effort internal-error response.

  Tradeoff: checking capacity at registration avoids managing reservations
  across async dispatch and serialization. A full store can therefore reject
  a session after context creation and response serialization. Even invalid
  requests can schedule mailbox cleanup."
  [req parsed sessions server session-factory]
  (let [{:keys [serde dispatch]} @server]
    (cond
      (= :error (:item-type parsed))
      (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

      (and (= :request (:item-type parsed))
           (= "initialize" (:method parsed)))
      (let [ss (session-factory server)
            ctx {:sessions sessions :ss ss :id (:id parsed) :serde serde}]
        (papply (rpc/handle-parsed (request/create (:session ss) parsed (dissoc req :body))
                                   (rpc/dispatch-for dispatch false) (:params parsed))
                #(finalize-init-post ctx %)))

      :else
      (missing-session-id-resp (:id parsed) serde))))

(defn handle-init-post
  "Handles an initialize POST, using the same options as `create-session`."
  [req parsed sessions server session-opts]
  (handle-init-post-with-session-factory req parsed sessions server #(create-session % session-opts)))

(defn- session-not-found
  ([serde] (session-not-found nil serde))
  ([id serde]
   (error-resp 404 parse/INVALID_REQUEST "Not Found" "Session not found" id serde)))

(defn- handle-session-post
  "Handles a POST routed to an existing session: parse, dispatch, respond.

  Request items return an SSE-streamed response (handled inside
  `sse/reserve-post!` so that mid-dispatch server-initiated messages can
  piggyback on the same connection per MCP 2025-06-18). Notifications
  and client responses still return 202 with an empty body; parse and
  invalid-request errors still return 400 with a JSON error body.

  `sync?` flows through to `sse/reserve-post!` so it can decide whether to
  block on a CompletableFuture result (sync adapter) or attach a callback
  and return immediately (async adapter)."
  [req parsed ^StreamableSession ss sync?]
  (let [session (:session ss)
        tracker (:cancel-tracker ss)
        {:keys [dispatch serde]} (runtime/definition session)
        table (rpc/dispatch-for dispatch false)
        request (request/create session parsed (dissoc req :body))
        params (:params parsed)
        dispatch #(rpc/handle-parsed % table params)
        item-type (:item-type parsed)]
    (if (= :request item-type)
      (let [id (:id parsed)
            body (sse/reserve-post! ss dispatch serde sync? request)]
        (case body
          nil (session-not-found id serde)
          ::cancel/duplicate (json-resp 400 (rpc/duplicate-id-response id) serde)
          {:status 200
           :headers http-util/sse-headers
           :body body}))
      (let [request (request/with-cancel-target request tracker params)]
        (if (sse/closed? ss)
          (session-not-found (:id parsed) serde)
          (papply (dispatch request) post-response item-type serde))))))

(defn- parse-event-id
  "Parses a `Last-Event-ID` header value into a Long; returns nil if blank,
  missing, or non-numeric."
  [s]
  (some-> s str/trim not-empty parse-long))

(defn- handle-get
  "Handles a GET routed to an existing session: open an SSE stream that
  carries server-originated requests and notifications. Honors a
  `Last-Event-ID` header by replaying buffered events with a higher
  event-id before live delivery resumes."
  [{:keys [body] :as req} ^StreamableSession ss sync?]
  (when (instance? Closeable body)
    (http-util/close-stream-quietly! body "Error closing unused GET body"))
  (let [last-event-id (parse-event-id (header req "last-event-id"))]
    {:status 200
     :headers http-util/sse-headers
     :body (sse/get-resp ss sync? last-event-id)}))

;; --- routing ---------------------------------------------------------------

(defn- open-session [sessions session-id]
  (when-let [ss (get-session sessions session-id)]
    (when-not (sse/closed? ss)
      ss)))

(defn- version-error-response [req parsed context]
  (let [body-version (era/meta-get (get-in parsed [:params :_meta]) era/meta-protocol-version)
        bad-version (cond
                      (not (protocol-version-ok? req context)) (header req "mcp-protocol-version")
                      (and (some? body-version) (some #{body-version} era/supported-versions)
                           (not (era/version-enabled? context body-version))) body-version)]
    (when (or bad-version (not (era/legacy-enabled? context)))
      (let [requested (or bad-version (get-in parsed [:params :protocolVersion]))
            message (cond
                      (not (era/legacy-enabled? context)) "Legacy protocol versions are disabled"
                      (and (= "initialize" (:method parsed)) (era/modern-versions requested))
                      "initialize requires a legacy protocol version; modern requests use per-request _meta instead"
                      :else "Unsupported legacy protocol version")
            error (c/invalid-request message (cond-> {:supported (era/enabled-versions context)}
                                               requested (assoc :requested requested)))]
        (json-resp 400 (rpc/make-response error (:id parsed)) (:serde context))))))

(defn ^:no-doc route-post-with-session-factory
  "Routes a legacy POST. Ring supplies its definition snapshot and needs an
   Accept check; direct callers have already validated the media headers."
  ([req parsed sessions server sync? session-factory]
   (route-post-with-session-factory req parsed sessions server sync? session-factory nil))
  ([req parsed sessions server sync? session-factory ring-context]
   (let [context (or ring-context @server)
         serde (:serde context)]
     (or (version-error-response req parsed context)
         (when ring-context (http-util/post-accept-error req serde))
         (if-let [sid (header req "mcp-session-id")]
           (if-let [ss (open-session sessions sid)]
             (handle-session-post req parsed ss sync?)
             (session-not-found (:id parsed) serde))
           (handle-init-post-with-session-factory req parsed sessions server session-factory))))))

(defn route-post
  "Routes a legacy POST. `parsed` is the parsed body; header validation
  (Content-Type, Accept) has already been done."
  ([req parsed sessions server sync?]
   (route-post-with-session-factory req parsed sessions server sync? create-session))
  ([req parsed sessions server sync? session-opts]
   (route-post-with-session-factory req parsed sessions server sync? #(create-session % session-opts))))

(defn route-get
  [req sessions {:keys [serde] :as context} sync?]
  (or (version-error-response req nil context)
      (cond
        (not (accepts? (header req "accept") "text/event-stream"))
        (http-util/not-acceptable serde "text/event-stream")

        (nil? (header req "mcp-session-id"))
        (missing-session-id-resp serde)

        :else
        (if-let [ss (open-session sessions (header req "mcp-session-id"))]
          (handle-get req ss sync?)
          (session-not-found serde)))))

(defn route-delete
  [req sessions {:keys [serde] :as context}]
  (or (version-error-response req nil context)
      (if-let [session-id (header req "mcp-session-id")]
        (if-let [^StreamableSession ss (delete-session sessions session-id)]
          (do (teardown-session! ss "Session deleted")
              (empty-resp 200))
          (session-not-found serde))
        (missing-session-id-resp serde))))
