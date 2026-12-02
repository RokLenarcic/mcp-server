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
  (:import (java.io IOException OutputStream)
           (java.security SecureRandom)
           (java.util Base64)
           (java.util.concurrent CompletableFuture ConcurrentHashMap LinkedBlockingDeque)
           (org.clojars.roklenarcic.mcp_server.legacy.server.sse StreamableSession)))

;; --- session id generation -------------------------------------------------

(defn- new-session-id []
  (let [buffer (byte-array 32)]
    (.nextBytes (SecureRandom.) buffer)
    (.encodeToString (Base64/getUrlEncoder) buffer)))

;; --- Sessions protocol & in-memory implementation --------------------------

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

(defrecord MemorySessionStore [^ConcurrentHashMap storage]
  Sessions
  (get-session [_ session-id] (.get storage session-id))
  (delete-session [_ session-id]
    (log/trace "Deleting session:" session-id)
    (.remove storage session-id))
  (add-session [_ ss]
    (let [session-id (::mcp/id @(:session ss))]
      (assert session-id "session must have ::mcp/id set before being added")
      (.put storage session-id ss)
      (log/debug "Session registered:" session-id)
      ss))
  (all-sessions [_]
    (iterator-seq (.iterator (.values storage)))))

(defn memory-sessions-store
  "An in-memory Sessions store backed by ConcurrentHashMap."
  []
  (->MemorySessionStore (ConcurrentHashMap.)))

(defn protocol-version-ok?
  "Accept the request when MCP-Protocol-Version is absent or matches a
  supported legacy version."
  [req]
  (let [hdr (header req "mcp-protocol-version")]
    (or (nil? hdr) (boolean (init/allowed-protocol-versions hdr)))))

;; --- session creation ------------------------------------------------------

(defn create-session
  "Builds a fresh StreamableSession from `session-map`, assigning a new
  `::mcp/id`, wiring in the SSE send-to-client function, the bounded outbound
  queue, and the change watcher. The session is NOT added to any store; the
  caller decides when (and whether) to register it via `add-session`.

  The outbound queue is bounded by `::mcp/sse-queue-capacity` (default 1024)
  so a slow or disconnected client cannot grow memory without bound; when
  the queue is full the oldest queued message is dropped to make room.

  The replay buffer (held on the StreamableSession record, not in the atom)
  is bounded by `::mcp/sse-replay-capacity` (default matches
  `::mcp/sse-queue-capacity`) and holds events that were written successfully
  so they can be re-sent on a GET reconnect that supplies a `Last-Event-ID`
  header. When full the oldest entry is dropped."
  [session-map]
  (let [capacity (or (::mcp/sse-queue-capacity session-map) 1024)
        replay-cap (or (::mcp/sse-replay-capacity session-map) capacity)
        session (atom (-> session-map
                          (assoc ::mcp/id (new-session-id)
                                 ::mcp/session-creation-time (System/currentTimeMillis)
                                 ::mcp/q (LinkedBlockingDeque. (int capacity)))
                          (dissoc ::mcp/sse-queue-capacity ::mcp/sse-replay-capacity
                                  ::mcp/prefer-sse? ::mcp/max-request-body-bytes
                                  ::mcp/sse-keep-alive-ms ::mcp/sse-buffer-size ::mcp/sse-executor
                                  ::mcp/on-subscribe ::mcp/can-receive-event?
                                  ::mcp/auto-notify-list-changes?
                                  ::mcp/subscriptions)))]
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
  3. Invokes the supplied `dispatch` thunk (a zero-arg closure over
     `rpc/handle-parsed`). Three outcomes:
     - Non-future result: write + deregister + close inline.
      - CompletableFuture in sync Ring mode: wait for the completion
        callback to write + deregister + close, then return.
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
      (let [close-stream (fn []
                           (try (.close ^OutputStream os)
                                (catch Throwable e
                                  (log/debug e "POST-SSE OS close failed"))))
            complete (fn [resp error]
                       (try
                         (let [resp (if error (http-util/internal-error-response id error) resp)]
                           (sse/write-post-response-and-deregister
                            ss os (when resp (http-util/serialize-response serde resp id))))
                         (catch Throwable e
                           (log/error e "POST-SSE write failed"))
                         (finally
                           (sse/deregister-post-stream ss os)
                           (close-stream))))]
        (try
          (.flush ^OutputStream os)
          (sse/register-post-stream ss os)
          (let [result (binding [sse/*post-stream* os] (dispatch))]
            (if (instance? CompletableFuture result)
              (let [completion (.handle ^CompletableFuture result
                                        (reify java.util.function.BiFunction
                                          (apply [_ resp error] (complete resp error))))]
                (when sync? @completion))
              (complete result nil)))
          (catch Throwable e
            (if (instance? IOException e)
              (complete nil nil)
              (complete nil e))))))))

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
            session (:session ss)]
        (papply (rpc/handle-parsed parsed (rpc/dispatch-for (mcp/dispatch-table session-map) false) session req)
                (fn [r]
                  (let [[response success?]
                        (try
                          [(json-resp 200 r serde) (and (map? r) (not (:error r)))]
                          (catch Exception e
                            [(json-resp 200 (http-util/internal-error-response (:id parsed) e) serde) false]))]
                    (if success?
                      (do (add-session sessions ss)
                          (assoc-in response [:headers "Mcp-Session-Id"] (::mcp/id @session)))
                      response)))))

      :else
      (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                  "Mcp-Session-Id header required" (:id parsed) serde))))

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
        {::mcp/keys [dispatch-table serde]} @session
        table (rpc/dispatch-for dispatch-table false)
        item-type (:item-type parsed)]
    (if (= :request item-type)
      (let [dispatch #(cancel/track-dispatch
                       tracker (:id parsed)
                       (fn [cancelled]
                         (rpc/handle-parsed parsed table session
                                            (assoc req ::mcp/cancelled-future cancelled))))]
        {:status 200
         :headers sse/streaming-headers
         :body (post-sse-resp ss dispatch serde sync? (:id parsed))})
      (let [req-meta (if (and (= :notification item-type) (= "notifications/cancelled" (:method parsed)))
                       (assoc req ::mcp/cancel-request #(cancel/cancel-id! tracker %1 %2))
                       req)]
        (papply (rpc/handle-parsed parsed table session req-meta) post-response item-type serde)))))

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
  [req ^StreamableSession ss sync?]
  (.close ^java.io.Closeable (:body req))
  (let [last-event-id (parse-event-id (header req "last-event-id"))]
    {:status 200
     :headers sse/streaming-headers
     :body (sse/get-resp ss sync? last-event-id)}))

;; --- routing ---------------------------------------------------------------

(defn route-post
  "Routes a legacy POST. `parsed` is the parsed body; header validation
  (Content-Type, Accept) has already been done."
  [req parsed sessions {::mcp/keys [serde] :as session-map} sync?]
  (if-let [session-id (header req "mcp-session-id")]
    (if-let [ss (get-session sessions session-id)]
      (if (protocol-version-ok? req)
        (handle-session-post req parsed ss sync?)
        (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                    (str "Unsupported MCP-Protocol-Version: "
                         (header req "mcp-protocol-version"))
                    serde))
      (error-resp 404 parse/INVALID_REQUEST "Not Found"
                  "Session not found" serde))
    (handle-init-post req parsed sessions session-map)))

(defn route-get
  [req sessions {::mcp/keys [serde]} sync?]
  (if (accepts? (header req "accept") "text/event-stream")
    (if-let [session-id (header req "mcp-session-id")]
      (if-let [ss (get-session sessions session-id)]
        (if (protocol-version-ok? req)
          (handle-get req ss sync?)
          (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                      (str "Unsupported MCP-Protocol-Version: "
                           (header req "mcp-protocol-version"))
                      serde))
        (error-resp 404 parse/INVALID_REQUEST "Not Found"
                    "Session not found" serde))
      (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                  "Mcp-Session-Id header required" serde))
    (error-resp 406 parse/INVALID_REQUEST "Not Acceptable"
                "Accept must include text/event-stream" serde)))

(defn route-delete
  [req sessions {::mcp/keys [serde]}]
  (if-let [session-id (header req "mcp-session-id")]
    (if-let [^StreamableSession ss (delete-session sessions session-id)]
      (let [session (:session ss)]
        (remove-watch session ::watcher)
        (locking (:send-mutex ss)
          (sse/set-os! ss nil))
        (cancel/cancel-all! (:cancel-tracker ss) "Session deleted")
        (l.rpc/fail-session-requests! session "Session deleted")
        (empty-resp 200))
      (error-resp 404 parse/INVALID_REQUEST "Not Found"
                  "Session not found" serde))
    (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                "Mcp-Session-Id header required" serde)))
