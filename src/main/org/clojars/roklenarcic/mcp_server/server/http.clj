(ns org.clojars.roklenarcic.mcp-server.server.http
  "Streamable HTTP transport.

  Serves both protocol eras on a single endpoint:

  - Modern (2026-07-28): stateless. Every request is a POST carrying
    MCP-Protocol-Version, Mcp-Method (and Mcp-Name for tools/call,
    resources/read and prompts/get) headers that must match the body. The
    response is a single JSON object, or an SSE stream scoped to the request
    when the request opted into progress or log notifications, for
    subscriptions/listen, or when :prefer-sse? is enabled. There are no
    sessions, no GET stream and no resumability. Closing the response stream
    cancels the request: SSE responses get periodic keep-alive comments so a disconnect surfaces as a
    write failure, and the :register-cancel option lets the HTTP server
    integration signal disconnects it detects itself.

  - Legacy (2025-06-18, 2025-11-25): session based, see legacy.server.http.

  A request is routed to the legacy transport when it carries Mcp-Session-Id,
  is an initialize request, or declares a legacy (or no) MCP-Protocol-Version
  without modern _meta in the body."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [header json-resp empty-resp parse-body]]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply pcatch]]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture Executors ScheduledExecutorService ScheduledFuture ThreadFactory TimeUnit)))

;; --- legacy session store API (re-exported) --------------------------------

(def Sessions
  "Storage protocol for legacy HTTP transport sessions, see legacy.server.http/Sessions."
  l.http/Sessions)

(def get-session l.http/get-session)
(def delete-session l.http/delete-session)
(def add-session l.http/add-session)
(def all-sessions l.http/all-sessions)
(def memory-sessions-store l.http/memory-sessions-store)
(def create-session l.http/create-session)

;; --- era routing -------------------------------------------------------------

(defn legacy-request?
  "True when the POST should be served by the legacy session transport."
  [req parsed]
  (let [version (header req "mcp-protocol-version")]
    (boolean
     (or (header req "mcp-session-id")
         (= "initialize" (:method parsed))
         (= :client-resp (:method parsed))
         (contains? era/legacy-versions version)
         (and (nil? version) (not (era/modern-message? parsed)))))))

;; --- modern SSE response -------------------------------------------------------

(def keep-alive-ms
  "Default interval of SSE keep-alive comments on modern SSE response streams.
  Besides keeping intermediaries from closing idle connections, the periodic
  write is what detects a client disconnect (write failure = cancellation)."
  15000)

(def ^:private ^ScheduledExecutorService scheduler
  (delay
    (Executors/newSingleThreadScheduledExecutor
     (reify ThreadFactory
       (newThread [_ r]
         (doto (Thread. ^Runnable r "mcp-sse-keepalive") (.setDaemon true)))))))

(defn- sse-writer
  "Returns a function that writes a string as an SSE data event, or nil as an
   empty keep-alive comment. Returns nil on success. On IOException, signals
   request cancellation and rethrows; subsequent calls still attempt a write."
  [^OutputStream os on-fail]
  (fn write [msg]
    (locking os
      (try
        (.write os (.getBytes (if (nil? msg) ":\n\n" (str "data: " msg "\n\n")) StandardCharsets/UTF_8))
        (.flush os)
        nil
        (catch IOException e
          (try (on-fail)
               (catch Exception cancellation-error
                 (log/debug cancellation-error "SSE cancellation callback failed")))
          (throw e))))))

(defn- start-keep-alive!
  [send! cancel interval-ms]
  (when (and interval-ms (pos? interval-ms))
    (.scheduleAtFixedRate ^ScheduledExecutorService @scheduler
                          #(try (send! nil)
                                (catch Exception e
                                  (log/debug e "SSE keep-alive failed")
                                  (cancel "SSE keep-alive failed")
                                  ;; A failed scheduled execution suppresses
                                  ;; subsequent executions of this task.
                                  (throw e)))
                          interval-ms interval-ms TimeUnit/MILLISECONDS)))

(defn- finish-sse!
  [os send! serde keep-alive id cancelled? response error]
  (try
    (when-not (cancelled?)
      (let [response (if error (http-util/internal-error-response id error) response)]
        (when response (send! (http-util/serialize-response serde response id)))))
    (catch Throwable e
      (log/error e "SSE response write failed"))
    (finally
      (some-> ^ScheduledFuture keep-alive (.cancel false))
      (try (.close ^OutputStream os)
           (catch Throwable e (log/debug e "SSE close failed"))))))

(defn- sse-resp-body
  "Streams the response to a modern request as SSE. Notifications produced
  while handling the request are written as events; the final response ends
  the stream. A write failure (client disconnect) cancels the request."
  [{:keys [dispatch cancel serde sync? keep-alive-ms id cancelled?]
    :or {cancelled? (constantly false)}}]
  (reify ring/StreamableResponseBody
    (write-body-to-stream [_ _ os]
      (let [send! (sse-writer os #(cancel "Response stream closed"))
            keep-alive (atom nil)
            finish! #(finish-sse! os send! serde @keep-alive id cancelled? %1 %2)]
        (try
          (.flush ^OutputStream os)
          (reset! keep-alive (start-keep-alive! send! cancel keep-alive-ms))
          (let [result (dispatch send!)]
            (if (instance? CompletableFuture result)
              (let [completion (.handle ^CompletableFuture result
                                        (reify java.util.function.BiFunction
                                          (apply [_ response error]
                                            (finish! response error))))]
                (when sync? @completion))
              (finish! result nil)))
          (catch Throwable e
            (if (instance? IOException e)
              (try (cancel "SSE response failed")
                   (finally (finish! nil nil)))
              (finish! nil e))))))))

;; --- modern POST ----------------------------------------------------------------

(defn- error-status
  "HTTP status for a JSON-RPC error response to a modern request."
  [{:keys [code data]}]
  (cond
    (= code parse/METHOD_NOT_FOUND) 404
    (#{parse/HEADER_MISMATCH parse/MISSING_REQUIRED_CLIENT_CAPABILITY
       parse/UNSUPPORTED_PROTOCOL_VERSION parse/INVALID_REQUEST parse/PARSE_ERROR} code) 400
    (and (= code parse/INVALID_PARAMS) (:missing data)) 400
    :else 200))

(defn- streaming?
  "True when this transport should offer a notification channel by default: the request
   has a progress token, opts into logging, or opens subscriptions/listen.
   Other requests use JSON responses unless :prefer-sse? is enabled."
  [{:keys [method params]}]
  (let [_meta (:_meta params)]
    (or (= "subscriptions/listen" method)
        (some? (:progressToken _meta))
        (some? (era/meta-get _meta era/meta-log-level)))))

(defn- json-rpc-resp
  "Ring response for a (non-streamed) modern JSON-RPC response."
  [resp serde]
  (cond
    (nil? resp) (empty-resp 202)
    :else {:status (if (:error resp) (error-status (:error resp)) 200)
           :headers {"Content-Type" "application/json"}
           :body (http-util/serialize-response serde resp)}))

(defn- modern-dispatcher
  "Returns :dispatch, :cancel and :cancelled? functions for a validated modern
   message. Calling (dispatch send) runs rpc/handle-parsed against the modern
   table and shared server context. Its return value is the JSON-RPC response
   or a future of that response, independently of the notification sender.

   `send` is a transport function accepting a serialized notification string.
   Passing nil explicitly disables the outbound notification channel, including
   any session-sender fallback. It does not disable responses or MRTR results.
   Notifications on an ordinary response stream must relate to that request;
   background changes belong on matching subscriptions/listen streams.

  `cancel` completes the request's cancellation future. It is called when an
  SSE write fails, and it is handed to the session's ::mcp/register-cancel
  delegate (if any) so the HTTP server integration can signal a client
  disconnect it detects itself (e.g. Servlet AsyncListener, http-kit on-close),
  which also covers non-streamed JSON responses. Calls after the request has
  finished are no-ops."
  [req {:keys [id] :as parsed} session-map server-context]
  (let [;; the cancellation future is created up front (handle-parsed keeps an
        ;; existing one), so cancel works even before the handler starts
        key (when id (Object.))
        cancelled (when id (CompletableFuture.))
        dispatch-table (rpc/dispatch-for (::mcp/dispatch-table session-map) true)
        cancel (fn cancel
                 ([] (cancel "Client disconnected"))
                 ([reason]
                  (when-let [^CompletableFuture fut (get (rpc/inflight-map server-context) key)]
                    (when (.complete fut reason)
                      (log/debugf "Request %s cancelled: %s" id reason)))
                  nil))]
    {:dispatch (fn [send]
                 (rpc/update-inflight server-context assoc key cancelled)
                 (when-let [register (and id (::mcp/register-cancel session-map))]
                   (try (register req cancel)
                        (catch Exception e (log/warn e "register-cancel delegate failed"))))
                 (rpc/handle-parsed parsed dispatch-table
                                    server-context
                                    (assoc req ::mcp/send-to-client send
                                           ::mcp/in-flight-key key)))
     :cancel cancel
     :cancelled? #(and cancelled (.isDone cancelled))}))

(defn- modern-request-error
  "Returns a pre-dispatch error for a modern request, or nil when it can run."
  [parsed session-map]
  (when (= :request (:item-type parsed))
    (or (modern/validate-meta (get-in parsed [:params :_meta]) session-map)
        (when-not (contains? (rpc/dispatch-for (::mcp/dispatch-table session-map) true)
                             (:method parsed))
          (c/->JSONRPCError parse/METHOD_NOT_FOUND
                            (format "Method '%s' not found." (:method parsed))
                            nil)))))

(def ^:private sse-headers
  (assoc http-util/sse-headers "X-Accel-Buffering" "no"))

(defn- streaming-response
  "Returns an SSE Ring response. Dispatch runs when Ring attaches the output
   stream, using its sender directly. The transport does not schedule handler
   execution; handlers may return plain values or CompletableFutures.

   HTTP status is committed before dispatch. Later processing errors are sent
   as JSON-RPC error events. sync? controls whether body consumption waits for
   asynchronous completion; both modes close the stream after the final response."
  [dispatch cancel cancelled? id serde sync? keep-alive]
  {:status 200
   :headers sse-headers
   :body (sse-resp-body {:dispatch dispatch :cancel cancel :cancelled? cancelled?
                         :id id :serde serde :sync? sync? :keep-alive-ms keep-alive})})

(defn- handle-modern-post
  "Validates and dispatches a modern POST, returning a Ring response or future.

   Rejects HTTP notifications/cancelled: cancellation is signalled by closing
   the response stream. Accepted inbound notifications get an empty 202 and no
   outbound notification channel. Ordinary requests use a JSON response with
   a nil sender unless streaming? selects them or :prefer-sse? is enabled.
   A nil sender makes outbound progress/logging unavailable; final responses
   and MRTR input requests still travel in the returned result.

   Unlike legacy session streams, modern HTTP response streams cannot carry
   unrelated notifications. List changes and resource updates are delivered
   through active subscriptions/listen requests."
  [req parsed session-map server-context sync?]
  (let [serde (::mcp/serde session-map)
        err (or (mcp-headers/validate req parsed session-map)
                (when (= "notifications/cancelled" (:method parsed))
                  (c/invalid-request "HTTP cancellation is signalled by closing the response stream"))
                (modern-request-error parsed session-map))
        {:keys [dispatch cancel cancelled?]} (when-not err (modern-dispatcher req parsed session-map server-context))]
    (cond
      err
      (json-resp (error-status err) (rpc/make-response err (:id parsed)) serde)

      (= :notification (:item-type parsed))
      (papply (dispatch nil) (fn [_] (empty-resp 202)))

      (or (::mcp/prefer-sse? session-map) (streaming? parsed))
      (streaming-response dispatch cancel cancelled? (:id parsed) serde sync?
                          (::mcp/sse-keep-alive-ms session-map keep-alive-ms))

      :else
      (papply (dispatch nil) json-rpc-resp serde))))

;; --- routing -------------------------------------------------------------------

(defn- legacy-version-error [req parsed session-map]
  (let [version (header req "mcp-protocol-version")
        body-version (era/meta-get (get-in parsed [:params :_meta]) era/meta-protocol-version)
        disabled (some #(when (and (some #{%} era/supported-versions)
                                   (not (era/version-enabled? session-map %)))
                          %)
                       [version body-version])
        requested (or disabled (get-in parsed [:params :protocolVersion]))]
    (when (or disabled (not (era/legacy-enabled? session-map)))
      (c/invalid-request (cond-> {:supported (era/enabled-versions session-map)}
                           requested (assoc :requested requested))
                         (if disabled "Unsupported protocol version" "Legacy protocol versions are disabled")))))

(defn- route-post
  "Validates common HTTP headers, parses the body, and selects the protocol
   era before dispatch. Parse errors produce JSON responses without dispatch."
  [req sessions {::mcp/keys [serde] :as session-map} server-context sync?]
  (or (http-util/post-headers-error req serde)
      (let [parsed (parse-body req serde)]
        (cond
          (= :error (:item-type parsed))
          (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

          (legacy-request? req parsed)
          (if-let [error (legacy-version-error req parsed session-map)]
            (if (= :notification (:item-type parsed))
              (empty-resp 202)
              (json-resp 400 (rpc/make-response error (:id parsed)) serde))
            (l.http/route-post req parsed sessions session-map sync?))

          :else
          (handle-modern-post req parsed session-map server-context sync?)))))

(defn- modern-get-or-delete?
  "GET/DELETE without a legacy session from a modern client: 405."
  [req]
  (and (nil? (header req "mcp-session-id"))
       (contains? era/modern-versions (header req "mcp-protocol-version"))))

(defn handle-common
  "Dispatches an HTTP request to the appropriate route after the origin check."
  [req origins sessions session-map server-context sync?]
  (try
    (let [origin (header req "origin")
          method (:request-method req)]
      (log/debug "HTTP request - method:" method "origin:" origin "sync?:" sync?)
      (cond
        (not (origins origin))
        (http-util/text-resp 403 "Forbidden")

        (= :post method) (route-post req sessions session-map server-context sync?)

        (and (#{:get :delete} method) (modern-get-or-delete? req))
        (http-util/text-resp 405 "Method Not Allowed" {"Allow" "POST"})

        (#{:get :delete} method)
        (if-let [error (legacy-version-error req nil session-map)]
          (json-resp 400 (rpc/make-response error nil) (::mcp/serde session-map))
          (if (= :get method)
            (l.http/route-get req sessions session-map sync?)
            (l.http/route-delete req sessions session-map)))

        :else
        (http-util/text-resp 405 "Method Not Allowed" {"Allow" "POST, GET, DELETE"})))
    (catch Exception e
      (log/error e "Error handling HTTP request")
      (throw e))))

;; --- public API ------------------------------------------------------------

(defn ring-handler
  "Creates a Ring handler implementing the MCP Streamable HTTP transport, for
  both MCP 2026-07-28 (stateless) and legacy (session based) clients.

  Parameters:
   - session-template: mutable server context atom, shared by all modern
     requests and used as the initial state for each new legacy session
  - sessions: a Sessions instance for storing live legacy sessions, or nil
    when the server context enables only modern protocol versions
  - opts: option map
    - :allowed-origins - collection of allowed Origin headers (nil permits all)
    - :client-req-timeout-ms - client request timeout in ms (default 120000),
      legacy only
    - :sse-queue-capacity - max number of messages buffered per legacy session
      while no SSE stream is attached (default 1024). When full, the oldest
      queued message is dropped to make room for the newest.
    - :sse-replay-capacity - max number of successfully-written events
      retained per legacy session for `Last-Event-ID` replay on reconnect
      (default: same as :sse-queue-capacity). When full, the oldest
      replay entry is dropped first.
     - :prefer-sse? - when true, return request-scoped SSE streams for every
       valid modern request instead of JSON responses (default false)
     - :sse-keep-alive-ms - interval of SSE keep-alive comments on modern SSE
      response streams (default 15000, 0 or negative disables). The periodic
      write also detects client disconnects, which cancel the request.
    - :register-cancel - (fn [ring-request cancel]) called for every modern
      request before its handler runs. `cancel` is a (fn ([]) ([reason]))
      that cancels the request; call it from your HTTP server integration
      when it detects that the client went away (e.g. Servlet AsyncListener,
      http-kit on-close, Netty close future). This is the only way to detect
      disconnects on non-streamed (JSON) responses. Calling it after the
      request finished is a no-op. Can also be set in the session template
      as ::mcp/register-cancel.

  Returns a Ring handler that supports both 1-arity (synchronous) and
  3-arity (asynchronous) Ring operation."
  [session-template sessions {:keys [allowed-origins client-req-timeout-ms prefer-sse?
                                     sse-queue-capacity sse-replay-capacity
                                     sse-keep-alive-ms register-cancel]}]
  (log/debug "Creating Ring handler for MCP Streamable HTTP")
  (let [origins (if allowed-origins (set allowed-origins) (constantly true))
        timeout (or client-req-timeout-ms 120000)
        capacity (or sse-queue-capacity 1024)
        replay-cap (or sse-replay-capacity capacity)
        session-map-of #(cond-> (assoc @session-template
                                       ::mcp/timeout-ms timeout
                                       ::mcp/prefer-sse? (boolean prefer-sse?)
                                       ::mcp/sse-queue-capacity capacity
                                       ::mcp/sse-replay-capacity replay-cap)
                          sse-keep-alive-ms (assoc ::mcp/sse-keep-alive-ms sse-keep-alive-ms)
                          register-cancel (assoc ::mcp/register-cancel register-cancel))]
    (fn
      ([req]
       (l.rpc/cleanup-requests timeout)
       (let [resp (handle-common req origins sessions (session-map-of) session-template true)]
         (if (instance? CompletableFuture resp) @resp resp)))
      ([req respond raise]
       (l.rpc/cleanup-requests timeout)
       (try
         (-> (handle-common req origins sessions (session-map-of) session-template false)
             (papply respond)
             (pcatch raise))
         (catch Exception e (raise e)))))))
