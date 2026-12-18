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
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse :refer [mono-ns]]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [header accepts? json-resp empty-resp error-resp]]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [papply]]
            [ring.core.protocols :as ring])
  (:import (java.io Closeable IOException OutputStream)
           (java.security SecureRandom)
           (java.util ArrayList Base64 Iterator Map$Entry)
           (java.util.concurrent CompletableFuture ConcurrentHashMap CountDownLatch LinkedBlockingDeque TimeUnit)
           (java.util.concurrent.atomic AtomicBoolean AtomicLong AtomicReference)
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
  "Default expiration for half-initialized legacy HTTP sessions (after `initialize`,
   before `notifications/initialized`) in `memory-sessions-store` (30 seconds)."
  30)

(def default-cleanup-interval-ms
  "Default minimum interval between automatic idle-session sweeps in `memory-sessions-store`."
  1000)

(defprotocol Sessions
  "Storage for HTTP transport sessions. Custom stores must call
   `teardown-session!` when evicting a session outside the HTTP DELETE route."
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

(defn teardown-session!
  "Detach a removed StreamableSession from the shared server, fail pending
   requests and close its streams. Idempotent. Call outside store locks."
  [ss reason]
  (when-let [close-streams! (sse/detach-session-streams! ss)]
    (let [session (:session ss)]
      (try
        (runtime/disconnect! session)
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

(defn- session-entry [ss]
  (sse/touch-session! ss)
  (SessionEntry. ss (:last-access-ns ss)))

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
    (when-not (active-post-stream? ss)
      (when-let [timeout-ns (effective-timeout-ns ss idle-timeout-ns init-timeout-ns)]
        (>= (unchecked-subtract now-ns (.get ^AtomicLong (.-last-access-ns entry)))
            (long timeout-ns))))))

(def ^:private evict-expired-entries!
  (fn evict
    ([^ConcurrentHashMap storage ^long now-ns idle-timeout-ns init-timeout-ns]
     (evict storage now-ns idle-timeout-ns init-timeout-ns nil))
    ([^ConcurrentHashMap storage now-ns idle-timeout-ns init-timeout-ns ^ArrayList live]
     (let [now-ns (long now-ns)
           evicted (ArrayList.)
           ^Iterator it (.iterator (.entrySet storage))]
       (while (.hasNext it)
         (let [^Map$Entry e (.next it)
               ^SessionEntry entry (.getValue e)]
           (if (expired-entry? entry now-ns idle-timeout-ns init-timeout-ns)
             (when (.remove storage (.getKey e) entry)
               (.add evicted (.-ss entry)))
             (when live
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

(defn- replace-existing-session!
  [^ConcurrentHashMap storage session-id ss]
  (and (.containsKey storage session-id)
       (some? (.replace storage session-id (session-entry ss)))))

(defn- try-insert-session!
  [^ConcurrentHashMap storage ^ReentrantLock insert-lock max-sessions session-id ss]
  (if-not max-sessions
    (do (.put storage session-id (session-entry ss))
        true)
    (do (.lock insert-lock)
        (try
          (let [replacing? (.containsKey storage session-id)
                full? (and (not replacing?) (>= (.size storage) (long max-sessions)))]
            (if full?
              false
              (do (.put storage session-id (session-entry ss))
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
      (if (and (or idle-timeout-ns init-timeout-ns)
               (expired-entry? entry (mono-ns) idle-timeout-ns init-timeout-ns))
        (do (when (.remove storage session-id entry)
              (teardown-session! (.-ss entry) "Session expired"))
            nil)
        (doto (.-ss entry) (sse/touch-session!)))))
  (delete-session [_ session-id]
    (log/trace "Deleting session:" session-id)
    (when-let [^SessionEntry entry (.remove storage session-id)]
      (doto (.-ss entry) (teardown-session! "Session deleted"))))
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
      (let [live (ArrayList.)
            ^ArrayList evicted (evict-expired-entries! storage (mono-ns) idle-timeout-ns init-timeout-ns live)]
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

   In-flight POST-SSE requests keep a session alive. The idle timeout restarts
   when the last POST-SSE stream detaches. Passive GET-SSE streams are subject to
   `:idle-timeout` because Ring does not signal silent client disconnects. Idle
   expired sessions are evicted lazily on lookup/listing and during automatic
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
   - :init-timeout        - additional idle limit in seconds between `initialize`
                            and `notifications/initialized` (default 30; nil
                            leaves only `:idle-timeout` in effect)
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
  supported legacy version."
  [req]
  (let [hdr (header req "mcp-protocol-version")]
    (or (nil? hdr) (boolean (init/allowed-protocol-versions hdr)))))

;; --- session creation ------------------------------------------------------

(def default-sse-retention 120)

(defn create-session
  "Builds a fresh StreamableSession referencing `server`, assigning a new
  `::mcp/id` and wiring in the SSE sender and outbound queue.
  The session is NOT added to any store; the caller
  decides when (and whether) to register it via `add-session`.

  Optional `opts` map:
  - `:sse-retention` - maximum age of queued and replay events in seconds
    (default 120; nil disables age-based eviction)
  - `:capacity` - outbound queue capacity (default 1024, or nil for unbounded);
    when bounded and full the oldest queued message is dropped to make room
  - `:replay-cap` - replay buffer capacity on the StreamableSession record
    (default matches `:capacity`, or nil for unbounded) for `Last-Event-ID`
    resumability on GET reconnect; when bounded and full the oldest entry is
    dropped."
  ([server] (create-session server nil))
  ([server {:keys [capacity replay-cap] :as opts}]
   (util/check-unknown-keys! opts #{:capacity :replay-cap :sse-retention} "create-session" true)
   (let [capacity (if (contains? opts :capacity) capacity 1024)
         replay-cap (if (contains? opts :replay-cap) replay-cap capacity)
         retention (util/seconds-opt opts :sse-retention default-sse-retention)
         q (if capacity (LinkedBlockingDeque. (int capacity)) (LinkedBlockingDeque.))
         session (runtime/new-session
                  server
                  {::mcp/id (new-session-id)
                   ::mcp/session-creation-time (System/currentTimeMillis)
                   ::mcp/q q
                   ::mcp/sse-retention-ms (when retention (.toMillis TimeUnit/SECONDS retention))})]
     (sse/make-streamable-session session replay-cap))))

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

(defn- dispatch-post-sse [ss ^OutputStream os dispatch tracked close-stream]
  (let [close-post (fn [reason]
                     (try
                       (when reason (cancel/cancel! tracked reason))
                       (finally (close-stream))))]
    (cancel/run-cancellable
     tracked
     (fn []
       ;; Keep the initial flush inside run-cancellable so failure releases tracking.
       (.flush os)
       (when (and (cancel/cancelled-future tracked) (sse/register-post-stream ss os close-post))
         ;; A cancellation during registration runs this hook immediately.
         (cancel/on-cancel! tracked close-stream)
         (when-let [cancelled (and (not (sse/closed? ss)) (cancel/cancelled-future tracked))]
           (dispatch {::mcp/cancelled-future cancelled
                      ::mcp/send-to-client (sse/send-to-client-fn ss os)})))))))

(defn- post-sse-resp
  "Streamable SSE response body for a legacy JSON-RPC POST request.
   Flushes 200 + SSE headers, registers `os` as the preferred POST-SSE stream
   for this exchange, writes the final response event via
   `sse/write-post-response-and-deregister`, and closes `os`. For async
   CompletableFuture results, attaches `.whenComplete` and waits for stream
   closure only when `sync?` is true."
  [^StreamableSession ss dispatch serde sync? id]
  ;; Track before Ring attaches the stream. Share the teardown lock so a
  ;; request cannot enter the tracker after the session's cancellation sweep.
  (let [tracked (locking (:closed? ss)
                  (when-not (sse/closed? ss)
                    (cancel/track! (:cancel-tracker ss) id)))
        ;; Stream attachment and future completion may run on other threads.
        dispatch! (bound-fn [os close!] (dispatch-post-sse ss os dispatch tracked close!))
        serialize! (bound-fn [resp] (http-util/serialize-response serde resp id))]
    (reify ring/StreamableResponseBody
      (write-body-to-stream [_ _ os]
        (let [closed? (AtomicBoolean.)
              stream-closed (when sync? (CompletableFuture.))
              close-stream (fn []
                             (when (.compareAndSet closed? false true)
                               (try
                                 (sse/deregister-post-stream ss os)
                                 (try (.close ^OutputStream os)
                                      (catch Throwable e (log/debug e "POST-SSE OS close failed")))
                                 (finally
                                   (when stream-closed (.complete stream-closed nil))))))
              complete (fn [resp error]
                         (try
                           (when (and (not (.get closed?)) (not (sse/closed? ss)))
                             (let [resp (if error (http-util/internal-error-response id error) resp)]
                               (sse/write-post-response-and-deregister
                                ss os (when resp (serialize! resp)))))
                           (catch Throwable e
                             (log/error e "POST-SSE write failed"))
                           (finally (close-stream))))]
          (if (or (sse/closed? ss) (nil? (cancel/cancelled-future tracked)))
            (close-stream)
            (try
              (let [result (dispatch! os close-stream)]
                (if (instance? CompletableFuture result)
                  (do (.whenComplete ^CompletableFuture result complete)
                      (when sync? @stream-closed))
                  (complete result nil)))
              (catch Throwable e
                (complete nil (when-not (instance? IOException e) e))))))))))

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

(defn- missing-session-id-resp
  ([serde] (missing-session-id-resp nil serde))
  ([id serde]
   (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
               "Mcp-Session-Id header required" id serde)))

(defn handle-init-post
  "Handles a POST that arrived without an Mcp-Session-Id header; the only
  acceptable payload is a valid initialize request.

  The new session is created up front so the initialize handler can mutate
  it, but it is only registered with the session store (and its
   Mcp-Session-Id returned to the client) after the handler's success response
   has been serialized. Handler and serialization errors leave the store
   untouched; serialization errors get a best-effort internal-error response."
  [req parsed sessions server session-opts]
  (let [{:keys [serde dispatch]} @server]
    (cond
      (= :error (:item-type parsed))
      (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

      (and (= :request (:item-type parsed))
           (= "initialize" (:method parsed)))
      (let [ss (create-session server session-opts)
            ctx {:sessions sessions :ss ss :id (:id parsed) :serde serde}]
        (papply (rpc/handle-parsed parsed (rpc/dispatch-for dispatch false) (:session ss) req)
                #(finalize-init-post ctx %)))

      :else
      (missing-session-id-resp (:id parsed) serde))))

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
        {:keys [dispatch serde]} (runtime/definition session)
        table (rpc/dispatch-for dispatch false)
        {:keys [item-type method params]} parsed]
    (if (= :request item-type)
      (let [dispatch (fn [req-meta]
                       (rpc/handle-parsed parsed table session (merge req req-meta)))]
        {:status 200
         :headers http-util/sse-headers
         :body (post-sse-resp ss dispatch serde sync? (:id parsed))})
      (let [req-meta (if (and (= :notification item-type) (= "notifications/cancelled" method))
                       (assoc req ::mcp/cancel-request (cancel/cancel-callback tracker (:requestId params)))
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
     :headers http-util/sse-headers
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

(defn- with-valid-session [req sessions serde on-session]
  (if-let [ss (open-session sessions (header req "mcp-session-id"))]
    (if (protocol-version-ok? req)
      (on-session ss)
      (unsupported-protocol-version-resp req serde))
    (session-not-found serde)))

(defn route-post
  "Routes a legacy POST. `parsed` is the parsed body; header validation
  (Content-Type, Accept) has already been done."
  ([req parsed sessions server sync?]
   (route-post req parsed sessions server sync? nil))
  ([req parsed sessions server sync? session-opts]
   (if (header req "mcp-session-id")
     (with-valid-session req sessions (:serde @server) #(handle-session-post req parsed % sync?))
     (handle-init-post req parsed sessions server session-opts))))

(defn route-get
  [req sessions {:keys [serde]} sync?]
  (cond
    (not (accepts? (header req "accept") "text/event-stream"))
    (http-util/not-acceptable serde "text/event-stream")

    (nil? (header req "mcp-session-id"))
    (missing-session-id-resp serde)

    :else
    (with-valid-session req sessions serde #(handle-get req % sync?))))

(defn route-delete
  [req sessions {:keys [serde]}]
  (let [session-id (header req "mcp-session-id")]
    (cond
      (nil? session-id)
      (missing-session-id-resp serde)

      (not (protocol-version-ok? req))
      (unsupported-protocol-version-resp req serde)

      :else
      (if-let [^StreamableSession ss (delete-session sessions session-id)]
        (do (teardown-session! ss "Session deleted")
            (empty-resp 200))
        (session-not-found serde)))))
