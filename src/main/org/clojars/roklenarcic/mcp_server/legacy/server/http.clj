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
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [header accepts? json-resp empty-resp error-resp]]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]]
            [ring.core.protocols :as ring])
  (:import (java.io Closeable IOException OutputStream)
           (java.security SecureRandom)
           (java.util ArrayList Base64 Iterator Map$Entry)
           (java.util.concurrent CompletableFuture ConcurrentHashMap CountDownLatch LinkedBlockingDeque)
           (java.util.concurrent.atomic AtomicBoolean AtomicLong AtomicReference)
           (java.util.concurrent.locks ReentrantLock)
           (java.util.function BiConsumer)
           (org.clojars.roklenarcic.mcp_server.legacy.server.sse StreamableSession)))

;; --- session id generation -------------------------------------------------

(def ^:private ^SecureRandom session-id-random (SecureRandom.))

(defn- new-session-id []
  (let [buffer (byte-array 32)]
    (.nextBytes session-id-random buffer)
    (.encodeToString (Base64/getUrlEncoder) buffer)))

;; --- Sessions protocol & in-memory implementation --------------------------

(def default-max-sessions
  "Default maximum number of concurrent legacy HTTP sessions in `memory-sessions-store`."
  50000)

(def default-idle-timeout-ms
  "Default idle expiration for legacy HTTP sessions in `memory-sessions-store` (30 minutes)."
  (* 30 60 1000))

(def default-init-timeout-ms
  "Default expiration for half-initialized legacy HTTP sessions (after `initialize`,
   before `notifications/initialized`) in `memory-sessions-store` (30 seconds)."
  30000)

(def default-cleanup-interval-ms
  "Default minimum interval between automatic idle-session sweeps in `memory-sessions-store`."
  1000)

(defprotocol Sessions
  "Storage for HTTP transport sessions."
  (get-session [this session-id]
    "Returns the StreamableSession for `session-id`, or nil.")
  (delete-session [this session-id]
    "Removes the session and returns the removed StreamableSession, or nil.")
  (add-session [this ss]
    "Registers `ss` (a StreamableSession) in the store using ::mcp/id from
    its session atom; returns `ss`. Callers must have set ::mcp/id beforehand
    (typically via `create-session`).")
  (all-sessions [this]
    "Returns a seq of all active StreamableSessions."))

(defprotocol CleanableSessions
  (cleanup-sessions! [this]
    "Evicts and tears down idle expired sessions, returning the number removed."))

(defn- teardown-session!
  [ss reason]
  (when-let [close-streams! (sse/detach-session-streams! ss)]
    (let [session (:session ss)]
      (remove-watch session ::watcher)
      (try
        (swap! session dissoc ::mcp/send-to-client)
        (finally
          (try
            (cancel/cancel-all! (:cancel-tracker ss) reason)
            (l.rpc/fail-session-requests! session reason)
            (finally
              (close-streams!))))))))

(defn- active-post-stream?
  [ss]
  (boolean (some-> (:post-streams ss) deref seq)))

(deftype SessionEntry [ss ^AtomicLong last-access-ns])

(defn- effective-timeout-ns
  [ss idle-timeout-ns init-timeout-ns]
  (if (and init-timeout-ns (false? (some-> (:session ss) deref ::mcp/initialized?)))
    (if idle-timeout-ns
      (min (long idle-timeout-ns) (long init-timeout-ns))
      (long init-timeout-ns))
    idle-timeout-ns))

(defn- expired-entry?
  [^SessionEntry entry ^long now-ns idle-timeout-ns init-timeout-ns]
  (let [ss (.-ss entry)]
    (if (active-post-stream? ss)
      (do (.set ^AtomicLong (.-last-access-ns entry) now-ns)
          false)
      (if-let [timeout-ns (effective-timeout-ns ss idle-timeout-ns init-timeout-ns)]
        (>= (unchecked-subtract now-ns (.get ^AtomicLong (.-last-access-ns entry)))
            (long timeout-ns))
        false))))

(defn- evict-expired-entries!
  [^ConcurrentHashMap storage ^long now-ns idle-timeout-ns init-timeout-ns]
  (let [evicted (ArrayList.)
        ^Iterator it (.iterator (.entrySet storage))]
    (while (.hasNext it)
      (let [^Map$Entry e (.next it)
            ^SessionEntry entry (.getValue e)]
        (when (and (expired-entry? entry now-ns idle-timeout-ns init-timeout-ns)
                   (.remove storage (.getKey e) entry))
          (.add evicted (.-ss entry)))))
    evicted))

(defn- teardown-evicted!
  [^ArrayList evicted]
  (let [n (.size evicted)]
    (dotimes [i n]
      (teardown-session! (.get evicted i) "Session expired"))
    n))

(defn- ms->ns ^long [ms]
  (long (min (* (bigint ms) 1000000N) Long/MAX_VALUE)))

(defn- mono-ns ^long []
  (System/nanoTime))

(defn- valid-ms-value? [v min-val]
  (and (integer? v) (<= min-val v Long/MAX_VALUE)))

(defn- validate-ms! [option v min-val]
  (when (some? v)
    (when-not (valid-ms-value? v min-val)
      (let [kind (if (zero? min-val) "a non-negative" "a positive")]
        (throw (ex-info (str option " must be " kind " integer up to " Long/MAX_VALUE " or nil")
                        {option v}))))
    (long v)))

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

(defn- replace-existing-session!
  [^ConcurrentHashMap storage session-id ss]
  (and (.containsKey storage session-id)
       (some? (.replace storage session-id (SessionEntry. ss (AtomicLong. (mono-ns)))))))

(defn- try-insert-session!
  [^ConcurrentHashMap storage ^ReentrantLock insert-lock max-sessions session-id ss]
  (if-not max-sessions
    (do (.put storage session-id (SessionEntry. ss (AtomicLong. (mono-ns))))
        true)
    (do (.lock insert-lock)
        (try
          (let [replacing? (.containsKey storage session-id)
                full? (and (not replacing?) (>= (.size storage) (long max-sessions)))]
            (if full?
              false
              (do (.put storage session-id (SessionEntry. ss (AtomicLong. (mono-ns))))
                  true)))
          (finally
            (.unlock insert-lock))))))

(defn- insert-session!
  [^ConcurrentHashMap storage ^ReentrantLock insert-lock ^AtomicReference cleanup-state
   max-sessions session-id ss ^CountDownLatch in-flight]
  (or (try-insert-session! storage insert-lock max-sessions session-id ss)
      (let [latch (or in-flight
                      (let [s (.get cleanup-state)]
                        (when (instance? CountDownLatch s) s)))]
        (if latch
          (do (.await ^CountDownLatch latch)
              (try-insert-session! storage insert-lock max-sessions session-id ss))
          false))))

(defrecord MemorySessionStore [^ConcurrentHashMap storage
                               ^ReentrantLock insert-lock
                               max-sessions
                               idle-timeout-ns
                               init-timeout-ns
                               ^long cleanup-interval-ns
                               ^AtomicReference cleanup-state]
  Sessions
  (get-session [_ session-id]
    (when-let [^SessionEntry entry (.get storage session-id)]
      (let [now-ns (mono-ns)]
        (if (and (or idle-timeout-ns init-timeout-ns)
                 (expired-entry? entry now-ns idle-timeout-ns init-timeout-ns))
          (do (when (.remove storage session-id entry)
                (teardown-session! (.-ss entry) "Session expired"))
              nil)
          (do (.set ^AtomicLong (.-last-access-ns entry) now-ns)
              (.-ss entry))))))
  (delete-session [_ session-id]
    (log/trace "Deleting session:" session-id)
    (some-> ^SessionEntry (.remove storage session-id) .-ss))
  (add-session [_ ss]
    (let [session-id (::mcp/id @(:session ss))]
      (assert session-id "session must have ::mcp/id set before being added")
      (when-not (replace-existing-session! storage session-id ss)
        (let [sweep-res (maybe-cleanup! storage cleanup-state cleanup-interval-ns
                                        idle-timeout-ns init-timeout-ns)
              evicted (when (instance? ArrayList sweep-res) sweep-res)
              in-flight (when (instance? CountDownLatch sweep-res) sweep-res)
              inserted? (try
                          (insert-session! storage insert-lock cleanup-state max-sessions
                                           session-id ss in-flight)
                          (finally
                            (when evicted
                              (teardown-evicted! evicted))))]
          (when-not inserted?
            (throw (ex-info "Legacy session store is full"
                            {:type ::session-store-full :limit max-sessions})))))
      (log/debug "Session registered:" session-id)
      ss))
  (all-sessions [_]
    (if (or idle-timeout-ns init-timeout-ns)
      (let [now-ns (mono-ns)
            live (ArrayList.)
            evicted (ArrayList.)
            ^Iterator it (.iterator (.entrySet storage))]
        (while (.hasNext it)
          (let [^Map$Entry e (.next it)
                ^SessionEntry entry (.getValue e)]
            (if (expired-entry? entry now-ns idle-timeout-ns init-timeout-ns)
              (when (.remove storage (.getKey e) entry)
                (.add evicted (.-ss entry)))
              (.add live (.-ss entry)))))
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

   Sessions with an active in-flight POST-SSE request will not expire while that
   request is running; passive GET-SSE streams are subject to `:idle-timeout-ms`
   because Ring does not signal silent client disconnects on GET streams. Idle
   expired sessions are evicted lazily on lookup/listing and during automatic
   sweeps on `add-session`. No background thread is started; call
   `cleanup-sessions!` explicitly to reclaim an idle store.

   Options:
   - :max-sessions        - maximum number of concurrent sessions (default 50000;
                            nil disables the cap). When full after any due
                            expiry sweep, `add-session` throws ex-info with
                            `:type ::session-store-full` and `initialize`
                            returns HTTP 503.
   - :idle-timeout-ms     - milliseconds of inactivity before an idle session
                            expires (default 1800000 = 30 minutes; nil disables)
   - :init-timeout-ms     - milliseconds before a half-initialized session (after
                            `initialize`, before `notifications/initialized`)
                            expires (default 30000 = 30 seconds; nil disables
                            and falls back to `:idle-timeout-ms`)
   - :cleanup-interval-ms - minimum milliseconds between automatic expiry sweeps
                            on `add-session`, including at capacity (default
                            1000; nil disables throttle)."
  ([] (memory-sessions-store nil))
  ([opts]
   (let [max-sessions (bounded/validate-limit :max-sessions (get opts :max-sessions default-max-sessions))
         idle-timeout-ms (validate-ms! :idle-timeout-ms (get opts :idle-timeout-ms default-idle-timeout-ms) 1)
         init-timeout-ms (validate-ms! :init-timeout-ms (get opts :init-timeout-ms default-init-timeout-ms) 1)
         cleanup-interval-ms (validate-ms! :cleanup-interval-ms (get opts :cleanup-interval-ms default-cleanup-interval-ms) 1)]
     (->MemorySessionStore (ConcurrentHashMap.)
                           (ReentrantLock.)
                           max-sessions
                           (when idle-timeout-ms (ms->ns idle-timeout-ms))
                           (when init-timeout-ms (ms->ns init-timeout-ms))
                           (if cleanup-interval-ms (ms->ns cleanup-interval-ms) 0)
                           (AtomicReference. (mono-ns))))))

(defn protocol-version-ok?
  "Accept the request when MCP-Protocol-Version is absent or matches a
  supported legacy version."
  [req]
  (let [hdr (header req "mcp-protocol-version")]
    (or (nil? hdr) (boolean (init/allowed-protocol-versions hdr)))))

;; --- session creation ------------------------------------------------------

(defn create-session
  "Builds a fresh StreamableSession from `session-map`, assigning a new
  `::mcp/id`, wiring in the SSE send-to-client function, the outbound queue,
  and the change watcher. The session is NOT added to any store; the caller
  decides when (and whether) to register it via `add-session`.

  The outbound queue is bounded by `::mcp/sse-queue-capacity` (default 1024,
  or nil for unbounded) so a slow or disconnected client cannot grow memory
  without bound; when bounded and full the oldest queued message is dropped to
  make room.

  The replay buffer (held on the StreamableSession record, not in the atom)
  is bounded by `::mcp/sse-replay-capacity` (default matches
  `::mcp/sse-queue-capacity`, or nil for unbounded) and holds events that were
  written successfully so they can be re-sent on a GET reconnect that supplies
  a `Last-Event-ID` header. When bounded and full the oldest entry is dropped."
  [session-map]
  (let [capacity (if (contains? session-map ::mcp/sse-queue-capacity)
                   (::mcp/sse-queue-capacity session-map)
                   1024)
        replay-cap (if (contains? session-map ::mcp/sse-replay-capacity)
                     (::mcp/sse-replay-capacity session-map)
                     capacity)
        q (if capacity (LinkedBlockingDeque. (int capacity)) (LinkedBlockingDeque.))
        session (atom (-> session-map
                          rpc/clone-session-state
                          (assoc ::mcp/id (new-session-id)
                                 ::mcp/session-creation-time (System/currentTimeMillis)
                                 ::mcp/q q)
                          (dissoc ::mcp/sse-queue-capacity ::mcp/sse-replay-capacity
                                  ::mcp/prefer-sse? ::mcp/max-request-body-bytes
                                  ::mcp/sse-keep-alive-ms ::mcp/sse-buffer-size ::mcp/sse-executor
                                  ::mcp/register-cancel
                                  ::mcp/wire-server-info
                                  ::mcp/subscriptions ::mcp/warmup
                                  :subscriptions? :max-subscription-listeners :max-subscription-uris
                                  :on-subscribe :can-receive-event? :auto-notify-list-changes?)))]
    (add-watch session ::watcher l.client/change-watcher)
    (sse/make-streamable-session session replay-cap)))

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

(defn- close-post-os! [^OutputStream os]
  (try (.close os)
       (catch Throwable e
         (log/debug e "POST-SSE OS close failed"))))

(defn- make-post-stream-closer
  [^OutputStream os ^AtomicBoolean closed? ^CompletableFuture stream-closed]
  (fn []
    (when (.compareAndSet closed? false true)
      (try (close-post-os! os)
           (finally
             (when stream-closed (.complete stream-closed nil)))))))

(defn- write-post-sse-result!
  [{:keys [ss os serde id]} resp error]
  (let [resp (if error (http-util/internal-error-response id error) resp)]
    (sse/write-post-response-and-deregister
     ss os (when resp (http-util/serialize-response serde resp id)))))

(defn- make-post-sse-completer
  [{:keys [ss os ^AtomicBoolean closed? close-stream] :as ctx}]
  (fn [resp error]
    (try
      (when (and (not (.get closed?)) (not (sse/closed? ss)))
        (write-post-sse-result! ctx resp error))
      (catch Throwable e
        (log/error e "POST-SSE write failed"))
      (finally
        (sse/deregister-post-stream ss os)
        (close-stream)))))

(defn- make-post-close-cb [tracker id cancelled close-stream]
  (fn [reason]
    (try
      (when reason
        (cancel/cancel-request! tracker id cancelled reason))
      (finally
        (close-stream)))))

(defn- dispatch-post-sse [{:keys [ss os dispatch id close-stream]}]
  (let [tracker (:cancel-tracker ss)]
    (cancel/track-dispatch
     tracker id
     (fn [cancelled]
       (let [close-post (make-post-close-cb tracker id cancelled close-stream)]
         (when (and (sse/register-post-stream ss os close-post)
                    (not (sse/closed? ss))
                    (not (rpc/cancelled? cancelled)))
           (binding [sse/*post-stream* os]
             (dispatch cancelled))))))))

(defn- finish-post-sse! [result complete sync? stream-closed]
  (if (instance? CompletableFuture result)
    (do
      (.whenComplete ^CompletableFuture result
                     (reify BiConsumer
                       (accept [_ resp err] (complete resp err))))
      (when sync? @stream-closed))
    (complete result nil)))

(defn- run-post-sse-stream!
  [{:keys [ss ^OutputStream os sync? stream-closed close-stream] :as ctx}]
  (let [complete (make-post-sse-completer ctx)]
    (if (sse/closed? ss)
      (close-stream)
      (try
        (.flush os)
        (finish-post-sse! (dispatch-post-sse ctx) complete sync? stream-closed)
        (catch Throwable e
          (complete nil (when-not (instance? IOException e) e)))))))

(defn- post-sse-resp
  "Streamable response body for a POST whose parsed item is a JSON-RPC
  request.

  Per MCP 2025-06-18 Streamable HTTP, the server MAY (and this transport
  does) return an SSE stream as the POST response so that server-initiated
  messages produced during dispatch can piggyback on the same connection.
  Concretely, the body:

  1. Flushes the response so the client sees `200 + text/event-stream`
     headers before any handler work begins.
  2. Registers the response OutputStream as a request-scoped POST-SSE
     stream and binds it to `sse/*post-stream*` for the duration of the
     dispatch so that server-initiated messages produced by synchronous
     handler code route deterministically to this exact stream first.
   3. Invokes `dispatch` with the tracked request's cancellation future.
     - Non-future result: write + deregister + close inline.
       - CompletableFuture in sync Ring mode: wait until the stream closes.
      - CompletableFuture in async Ring mode: attach a `.handle`
       callback that writes + deregisters + closes the OutputStream,
       and return immediately.
  4. Writes the JSON-RPC response as a single SSE event and atomically
     deregisters the stream under `send-mutex` via
     `sse/write-post-response-and-deregister`.
  5. Closes the response OutputStream so the HTTP response finishes —
      in async mode that close completes the underlying `AsyncContext`.

   Dispatch failures produce a best-effort internal-error event. Every outcome,
   including serialization and stream failures, deregisters and closes the stream."
  [^StreamableSession ss dispatch serde sync? id]
  (reify ring/StreamableResponseBody
    (write-body-to-stream [_ _ os]
      (let [closed? (AtomicBoolean.)
            stream-closed (when sync? (CompletableFuture.))
            close-stream (make-post-stream-closer os closed? stream-closed)]
        (run-post-sse-stream! {:ss ss :os os :dispatch dispatch :serde serde
                               :sync? sync? :id id :closed? closed?
                               :stream-closed stream-closed :close-stream close-stream})))))

(defn- serialize-init-response [r id serde]
  (try
    [(json-resp 200 r serde) (and (map? r) (not (:error r)))]
    (catch Exception e
      [(json-resp 200 (http-util/internal-error-response id e) serde) false])))

(defn- register-initialized-session [{:keys [sessions ss id serde]} response]
  (try
    (add-session sessions ss)
    (assoc-in response [:headers "Mcp-Session-Id"] (::mcp/id @(:session ss)))
    (catch clojure.lang.ExceptionInfo e
      (when-not (= ::session-store-full (:type (ex-data e)))
        (throw e))
      (teardown-session! ss "Session capacity reached")
      (error-resp 503 -32000 "Session capacity reached"
                  {:limit (:limit (ex-data e))} id serde))))

(defn- finalize-init-post [{:keys [ss id serde] :as ctx} r]
  (let [[response success?] (serialize-init-response r id serde)]
    (if success?
      (register-initialized-session ctx response)
      (do (teardown-session! ss "Session initialization failed")
          response))))

(defn handle-init-post
  "Handles a POST that arrived without an Mcp-Session-Id header; the only
  acceptable payload is a valid initialize request.

  The new session is created up front so the initialize handler can mutate
  it, but it is only registered with the session store (and its
   Mcp-Session-Id returned to the client) after the handler's success response
   has been serialized. Handler and serialization errors leave the store
   untouched; serialization errors get a best-effort internal-error response."
  [req parsed sessions session-map]
  (let [serde (mcp/serde session-map)]
    (cond
      (= :error (:item-type parsed))
      (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

      (and (= :request (:item-type parsed))
           (= "initialize" (:method parsed)))
      (let [ss (create-session session-map)
            ctx {:sessions sessions :ss ss :id (:id parsed) :serde serde}]
        (papply (rpc/handle-parsed parsed (rpc/dispatch-for (mcp/dispatch session-map) false) (:session ss) req)
                #(finalize-init-post ctx %)))

      :else
      (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                  "Mcp-Session-Id header required" (:id parsed) serde))))

(defn- session-not-found [serde]
  (error-resp 404 parse/INVALID_REQUEST "Not Found" "Session not found" serde))

(defn- handle-session-post
  "Handles a POST routed to an existing session: parse, dispatch, respond.

  Request items return an SSE-streamed response (handled inside
  `post-sse-resp` so that mid-dispatch server-initiated messages can
  piggyback on the same connection per MCP 2025-06-18). Notifications
  and client responses still return 202 with an empty body; parse and
  invalid-request errors still return 400 with a JSON error body.

  `sync?` flows through to `post-sse-resp` so it can decide whether to
  block on a CompletableFuture result (sync adapter) or attach a callback
  and return immediately (async adapter)."
  [req parsed ^StreamableSession ss sync?]
  (let [session (:session ss)
        tracker (:cancel-tracker ss)
        {:keys [dispatch serde]} @session
        table (rpc/dispatch-for dispatch false)
        item-type (:item-type parsed)]
    (if (= :request item-type)
      (let [dispatch (fn [cancelled]
                       (rpc/handle-parsed parsed table session
                                          (assoc req ::mcp/cancelled-future cancelled)))]
        {:status 200
         :headers sse/streaming-headers
         :body (post-sse-resp ss dispatch serde sync? (:id parsed))})
      (let [req-meta (if (and (= :notification item-type) (= "notifications/cancelled" (:method parsed)))
                       (assoc req ::mcp/cancel-request #(cancel/cancel-id! tracker %1 %2))
                       req)]
        (if (sse/closed? ss)
          (session-not-found serde)
          (papply (rpc/handle-parsed parsed table session req-meta) post-response item-type serde))))))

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
    (.close ^Closeable body))
  (let [last-event-id (parse-event-id (header req "last-event-id"))]
    {:status 200
     :headers sse/streaming-headers
     :body (sse/get-resp ss sync? last-event-id)}))

;; --- routing ---------------------------------------------------------------

(defn- open-session [sessions session-id]
  (when-let [ss (get-session sessions session-id)]
    (when-not (sse/closed? ss)
      ss)))

(defn- unsupported-protocol-version-resp [req serde]
  (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
              (str "Unsupported MCP-Protocol-Version: "
                   (header req "mcp-protocol-version"))
              serde))

(defn- missing-session-id-resp [serde]
  (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
              "Mcp-Session-Id header required" serde))

(defn- with-valid-session [req sessions serde on-session]
  (if-let [ss (open-session sessions (header req "mcp-session-id"))]
    (if (protocol-version-ok? req)
      (on-session ss)
      (unsupported-protocol-version-resp req serde))
    (session-not-found serde)))

(defn route-post
  "Routes a legacy POST. `parsed` is the parsed body; header validation
  (Content-Type, Accept) has already been done."
  [req parsed sessions {:keys [serde] :as session-map} sync?]
  (if (header req "mcp-session-id")
    (with-valid-session req sessions serde #(handle-session-post req parsed % sync?))
    (handle-init-post req parsed sessions session-map)))

(defn route-get
  [req sessions {:keys [serde]} sync?]
  (cond
    (not (accepts? (header req "accept") "text/event-stream"))
    (error-resp 406 parse/INVALID_REQUEST "Not Acceptable"
                "Accept must include text/event-stream" serde)

    (nil? (header req "mcp-session-id"))
    (missing-session-id-resp serde)

    :else
    (with-valid-session req sessions serde #(handle-get req % sync?))))

(defn route-delete
  [req sessions {:keys [serde]}]
  (if-let [session-id (header req "mcp-session-id")]
    (if-let [^StreamableSession ss (delete-session sessions session-id)]
      (do (teardown-session! ss "Session deleted")
          (empty-resp 200))
      (session-not-found serde))
    (missing-session-id-resp serde)))
