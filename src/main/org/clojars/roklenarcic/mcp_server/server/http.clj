(ns org.clojars.roklenarcic.mcp-server.server.http
  "Streamable HTTP transport.

  Serves both protocol eras on a single endpoint:

  - Modern (2026-07-28): stateless. Every request is a POST carrying
    MCP-Protocol-Version, Mcp-Method (and Mcp-Name for tools/call,
    resources/read and prompts/get) headers that must match the body. The
    response is a single JSON object, or an SSE stream scoped to the request
    when the request opted into progress or log notifications, for
     subscriptions/listen, or when content negotiation selects SSE. There are no
    sessions, no GET stream and no resumability. Closing the response stream
    cancels the request: SSE responses get periodic keep-alive comments so a disconnect surfaces as a
    write failure, and the :register-cancel option lets the HTTP server
    integration signal disconnects it detects itself.

  - Legacy (2025-06-18, 2025-11-25): session based, see legacy.server.http.

  A request is routed to the legacy transport when it carries Mcp-Session-Id,
  is an initialize request, or declares a legacy (or no) MCP-Protocol-Version
  without modern _meta in the body."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [post-headers-error header json-resp empty-resp parse-body]]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc fn-once papply]]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CancellationException CompletableFuture Executor ScheduledExecutorService ScheduledFuture ScheduledThreadPoolExecutor ThreadFactory TimeUnit)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

;; --- legacy session store API (re-exported) --------------------------------

(def Sessions
  "Storage protocol for legacy HTTP transport sessions, see legacy.server.http/Sessions."
  l.http/Sessions)

(def get-session l.http/get-session)
(def delete-session l.http/delete-session)
(def add-session l.http/add-session)
(def all-sessions l.http/all-sessions)
(def memory-sessions-store l.http/memory-sessions-store)
(def cleanup-sessions! l.http/cleanup-sessions!)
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
    (doto (ScheduledThreadPoolExecutor.
           1
           (reify ThreadFactory
             (newThread [_ r]
               (doto (Thread. ^Runnable r "mcp-sse-keepalive") (.setDaemon true)))))
      (.setRemoveOnCancelPolicy true))))

(defn- write-sse-frame!
  [^OutputStream os msg]
  (cond
    (nil? msg) nil
    (identical? mailbox/idle-item msg)
    (do (.write os (.getBytes ":\n\n" StandardCharsets/UTF_8))
        (.flush os))
    (string? msg)
    (do (.write os (.getBytes (str "data: " msg "\n\n") StandardCharsets/UTF_8))
        (.flush os))
    (seq msg)
    (let [sb (StringBuilder.)]
      (run! (fn [^String s]
              (doto sb
                (.append "data: ")
                (.append s)
                (.append "\n\n")))
            msg)
      (.write os (.getBytes (.toString sb) StandardCharsets/UTF_8))
      (.flush os))))

(defn- cancel-timer!
  [^ScheduledFuture ka]
  (when ka
    (try (.cancel ka false)
         (catch Throwable e (log/error e "SSE keep-alive timer cancellation failed")))))

(defn- finish-sse!
  "Closes a live SSE mailbox. On cancellation, discards pending items;
   otherwise appends the final JSON-RPC event if one can be rendered."
  [mailbox serde id cancelled response error]
  (cond
    ;; A subscription can finish dispatch before the transport's cancellation callback runs.
    (rpc/cancelled? cancelled) (mailbox/abort! mailbox nil)
    (mailbox/open? mailbox)
    (let [payload (try
                    (when-let [response (if error (http-util/internal-error-response id error) response)]
                      (http-util/serialize-response serde response id))
                    (catch Throwable e
                      (log/error e "Failed to prepare final SSE response")
                      nil))]
      (mailbox/close! mailbox payload)))
  nil)

(defn- sse-fail-reason [cause item]
  (case cause
    :overflow "SSE buffer overflow"
    :executor-rejected "SSE executor rejected write task"
    :write-error (if (identical? mailbox/idle-item item) "SSE keep-alive failed" "Response stream closed")
    "Response stream closed"))

(defn- make-sse-stream
  "SSE stream channel backed by `mailbox`. Supports both inline synchronous
   writes (`sse-executor` nil) and bounded asynchronous draining with
   batch fairness and coalesced keep-alives. `closed` settles after
   the timer and output stream have been cleaned up."
  [^OutputStream os on-fail sse-executor sse-buffer-size]
  (let [keep-alive (atom nil)
        notify-fail! (fn-once [reason error]
                              (when (and error (not (instance? IOException error)))
                                (log/error error "SSE write failed unexpectedly"))
                              (try (on-fail reason)
                                   (catch Exception cancellation-error
                                     (log/debug cancellation-error "SSE cancellation callback failed"))))
        mb (mailbox/create
            {:write-fn (fn [item]
                         (write-sse-frame! os (if (fn? item) (item) item)))
             :on-overflow #(notify-fail! (sse-fail-reason :overflow nil) nil)
             :executor sse-executor
             :buffer-size (long (or sse-buffer-size mailbox/default-buffer-size))
             :rethrow-sync-errors? (nil? sse-executor)})
        ^CompletableFuture mailbox-closed (:closed-fut mb)
        closed (.whenComplete mailbox-closed
                              (fn [_ _]
                                (try
                                  (cancel-timer! (first (reset-vals! keep-alive nil)))
                                  (finally
                                    (try (.close os)
                                         (catch Throwable e (log/debug e "SSE close failed")))))))
        ;; A cancellation callback may reenter the stream and wait on `closed`.
        _ (.thenAccept closed
                       (fn [failure]
                         (when-let [{:keys [cause item error]} failure]
                           (notify-fail! (sse-fail-reason cause item) error))))
        send! (fn [msg]
                (mailbox/offer! mb msg)
                nil)]
    {:mailbox mb
     :send! send!
     :closed closed
     :set-keep-alive! (fn [^ScheduledFuture sf]
                        (when sf
                          (reset! keep-alive sf)
                          (when-not (mailbox/open? mb)
                            (cancel-timer! (first (reset-vals! keep-alive nil))))))}))

(defn- start-keep-alive!
  [mb interval-ms]
  (when (and interval-ms (pos? interval-ms))
    ;; An exception from the scheduled task suppresses subsequent ticks.
    (.scheduleAtFixedRate ^ScheduledExecutorService @scheduler
                          #(when (false? (mailbox/offer-if-idle! mb))
                             (throw (CancellationException. "SSE stream closed")))
                          interval-ms interval-ms TimeUnit/MILLISECONDS)))

(defn- sse-resp-body
  "Streams the response to a modern request as SSE. Notifications produced
   while handling the request are written as events; the final response ends
   the stream. Write failures cancel the request, and cancellation aborts the
   stream even if dispatch is still pending."
  [{:keys [dispatch cancel serde sync? keep-alive-ms id ^CompletableFuture cancelled
           sse-executor sse-buffer-size]}]
  (reify ring/StreamableResponseBody
    (write-body-to-stream [_ _ os]
      (let [{:keys [mailbox send! set-keep-alive! closed]}
            (make-sse-stream os cancel sse-executor sse-buffer-size)
            ^CompletableFuture outcome
            (try
              (when-not (rpc/cancelled? cancelled)
                (.flush ^OutputStream os))
              (if (rpc/cancelled? cancelled)
                (do (mailbox/abort! mailbox nil)
                    (CompletableFuture/completedFuture nil))
                (do (set-keep-alive! (start-keep-alive! mailbox keep-alive-ms))
                    (let [result (dispatch send! mailbox)]
                      (if (instance? CompletableFuture result)
                        result
                        (CompletableFuture/completedFuture result)))))
              (catch IOException _
                (try (cancel "SSE response failed")
                     (catch Throwable cancellation-error
                       (log/debug cancellation-error "SSE cancellation callback failed")))
                (CompletableFuture/completedFuture nil))
              (catch Throwable e (CompletableFuture/failedFuture e)))]
        (.handle outcome (fn [response error]
                           (finish-sse! mailbox serde id cancelled response error)))
        (when sync? @closed)))))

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
  "True when the request needs a notification channel: it has a progress token,
   opts into logging, or opens subscriptions/listen."
  [{:keys [method params]}]
  (let [_meta (:_meta params)]
    (or (= "subscriptions/listen" method)
        (some? (era/meta-get _meta "progressToken"))
        (some? (era/meta-get _meta era/meta-log-level)))))

(defn- modern-response-type [req parsed session-map]
  (if (= :notification (:item-type parsed))
    :empty
    (let [accept (header req "accept")
          sse? (http-util/accepts? accept "text/event-stream")
          json? (http-util/accepts? accept "application/json")]
      (cond
        (streaming? parsed) (when sse? :sse)
        (and sse? (or (::mcp/prefer-sse? session-map) (not json?))) :sse
        json? :json))))

(defn- json-rpc-resp
  "Ring response for a (non-streamed) modern JSON-RPC response."
  [resp serde]
  (cond
    (nil? resp) (empty-resp 202)
    :else {:status (if (:error resp) (error-status (:error resp)) 200)
           :headers {"Content-Type" "application/json"}
           :body (http-util/serialize-response serde resp)}))

(defn- modern-dispatcher
  "Returns :dispatch and :cancel functions and the :cancelled future (or nil
   when cancellation is unavailable, such as notifications or JSON responses
   without `mcp/register-cancel`) for a validated modern message. Calling
   (dispatch send) or (dispatch send stream-mailbox) runs rpc/handle-parsed
   against the modern table and shared server context. Its return value is the
   JSON-RPC response or a future of that response, independently of the
   notification sender.

   `send` is a transport function accepting a serialized notification string.
   Passing nil explicitly disables the outbound notification channel, including
   any session-sender fallback. It does not disable responses or MRTR results.
   Notifications on an ordinary response stream must relate to that request;
   background changes belong on matching subscriptions/listen streams.

  `cancel` aborts any attached SSE mailbox first, then completes the request's
  cancellation future. It is called when an SSE write fails, and it is handed
  to the session's `mcp/register-cancel` delegate (if any) so the HTTP server
  integration can signal a client disconnect it detects itself (e.g. Servlet
  AsyncListener, http-kit on-close), which also covers non-streamed JSON
  responses. Calls after dispatch finishes are no-ops and retain no references
  to the future or stream."
  ([req parsed session-map server-context]
   (modern-dispatcher req parsed session-map server-context true))
  ([req {:keys [id] :as parsed} session-map server-context sse?]
   (let [dispatch-table (rpc/dispatch-for (mcp/dispatch-table session-map) true)
         register (and id (mcp/register-cancel session-map))
         cancellation (when (and id (or sse? register))
                        (cancel/make-cancellation id "Client disconnected"))
         cancelled (cancel/cancelled-future cancellation)
         cancel (fn cancel
                  ([] (cancel/cancel! cancellation) nil)
                  ([reason] (cancel/cancel! cancellation reason) nil))]
     {:dispatch (fn dispatch
                  ([send] (dispatch send nil))
                  ([send stream-mailbox]
                   (when stream-mailbox
                     (cancel/on-cancel! cancellation #(mailbox/abort! stream-mailbox nil)))
                   (when register
                     (try (register req cancel)
                          (catch Exception e (log/warn e "register-cancel delegate failed"))))
                   (let [req-meta (?assoc (assoc req ::mcp/send-to-client send
                                                 ::mcp/cancelled-future cancelled)
                                          ::mcp/outbound-mailbox stream-mailbox
                                          ::mcp/outbound-batch? (when stream-mailbox true))]
                     (cancel/run-cancellable
                      cancellation
                      #(rpc/handle-parsed parsed dispatch-table server-context req-meta)))))
      :cancel cancel
      :cancelled cancelled})))

(defn- modern-request-error
  "Returns a pre-dispatch error for a modern request, or nil when it can run."
  [parsed session-map]
  (when (= :request (:item-type parsed))
    (or (modern/validate-meta (get-in parsed [:params :_meta]) session-map)
        (let [resolved (rpc/resolve-method (rpc/dispatch-for (mcp/dispatch-table session-map) true)
                                           :request
                                           (:method parsed))]
          (when (instance? JSONRPCError resolved) resolved)))))

(def ^:private sse-headers
  (assoc http-util/sse-headers "X-Accel-Buffering" "no"))

(defn- streaming-response
  "Returns an SSE Ring response. Dispatch runs when Ring attaches the output
   stream, using its sender directly. The transport does not schedule handler
   execution; handlers may return plain values or CompletableFutures.

   HTTP status is committed before dispatch. Later processing errors are sent
   as JSON-RPC error events. sync? controls whether body consumption waits for
   stream closure; both modes close the stream after the final response."
  ([dispatch cancel cancelled id serde sync? keep-alive]
   (streaming-response dispatch cancel cancelled id serde sync? keep-alive nil nil))
  ([dispatch cancel cancelled id serde sync? keep-alive sse-executor sse-buffer-size]
   {:status 200
    :headers sse-headers
    :body (sse-resp-body {:dispatch dispatch :cancel cancel :cancelled cancelled
                          :id id :serde serde :sync? sync? :keep-alive-ms keep-alive
                          :sse-executor sse-executor :sse-buffer-size sse-buffer-size})}))

(defn- handle-modern-post
  "Validates and dispatches a modern POST, returning a Ring response or future.

   Rejects HTTP notifications/cancelled: cancellation is signalled by closing
   the response stream. Accepted inbound notifications get an empty 202 and no
   outbound notification channel. Ordinary requests use a JSON response with
   a nil sender unless streaming is requested or content negotiation selects SSE.
   A nil sender makes outbound progress/logging unavailable; final responses
   and MRTR input requests still travel in the returned result.

   Unlike legacy session streams, modern HTTP response streams cannot carry
   unrelated notifications. List changes and resource updates are delivered
   through active subscriptions/listen requests."
  [req parsed session-map server-context sync?]
  (let [serde (mcp/serde session-map)
        err (or (mcp-headers/validate req parsed session-map)
                (when (= "notifications/cancelled" (:method parsed))
                  (c/invalid-request "HTTP cancellation is signalled by closing the response stream"))
                (modern-request-error parsed session-map))
        response-type (when-not err (modern-response-type req parsed session-map))]
    (cond
      err
      (json-resp (error-status err) (rpc/make-response err (:id parsed)) serde)

      (nil? response-type)
      (http-util/not-acceptable serde (if (streaming? parsed)
                                        "text/event-stream"
                                        "application/json or text/event-stream"))

      :else
      (let [{:keys [dispatch cancel cancelled]}
            (modern-dispatcher req parsed session-map server-context (= :sse response-type))]
        (case response-type
          :empty (papply (dispatch nil) (fn [_] (empty-resp 202)))
          :sse (streaming-response dispatch cancel cancelled (:id parsed) serde sync?
                                   (::mcp/sse-keep-alive-ms session-map keep-alive-ms)
                                   (::mcp/sse-executor session-map)
                                   (::mcp/sse-buffer-size session-map))
          :json (papply (dispatch nil) json-rpc-resp serde))))))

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
  (or (http-util/post-content-type-error req serde)
      (let [parsed (try
                     (parse-body req serde (::mcp/max-request-body-bytes session-map))
                     (catch clojure.lang.ExceptionInfo e
                       (if (= :max-request-body-bytes (::bounded/limit-exceeded (ex-data e)))
                         ::body-too-large
                         (throw e))))]
        (cond
          (= ::body-too-large parsed)
          (http-util/text-resp 413 "Request body too large")

          (= :error (:item-type parsed))
          (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

          (legacy-request? req parsed)
          (if-let [error (legacy-version-error req parsed session-map)]
            (if (= :notification (:item-type parsed))
              (empty-resp 202)
              (json-resp 400 (rpc/make-response error (:id parsed)) serde))
            (or (post-headers-error req serde)
                (l.http/route-post req parsed sessions session-map sync?)))

          :else
          (handle-modern-post req parsed session-map server-context sync?)))))

(defn- modern-get-or-delete?
  "GET/DELETE without a legacy session from a modern client: 405."
  [req]
  (and (nil? (header req "mcp-session-id"))
       (contains? era/modern-versions (header req "mcp-protocol-version"))))

(defn handle-common
  "Dispatches an HTTP request to the appropriate route after the host and origin check."
  [req allowed-request? sessions session-map server-context sync?]
  (try
    (let [origin (header req "origin")
          method (:request-method req)
          legacy-enabled? (era/legacy-enabled? session-map)]
      (log/debug "HTTP request - method:" method "origin:" origin "sync?:" sync?)
      (cond
        (not (allowed-request? req))
        (http-util/text-resp 403 "Forbidden")

        (= :post method) (route-post req sessions session-map server-context sync?)

        (and (#{:get :delete} method)
             (or (not legacy-enabled?) (modern-get-or-delete? req)))
        (http-util/text-resp 405 "Method Not Allowed" {"Allow" "POST"})

        (#{:get :delete} method)
        (if-let [error (legacy-version-error req nil session-map)]
          (json-resp 400 (rpc/make-response error nil) (mcp/serde session-map))
          (if (= :get method)
            (l.http/route-get req sessions session-map sync?)
            (l.http/route-delete req sessions session-map)))

        :else
        (http-util/text-resp 405 "Method Not Allowed" {"Allow" (if legacy-enabled? "POST, GET, DELETE" "POST")})))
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
    - :allowed-hosts - collection of allowed destination hostnames, matched
      case-insensitively against Ring's :server-name (no port). nil disables
      this check; when configured, a missing or unlisted hostname gets 403.
    - :allowed-origins - collection of allowed Origin header values (exact
      match). nil disables this check; missing Origin is always accepted.
      An empty collection rejects every present Origin.
    - :max-request-body-bytes - maximum body size for POST requests (default
      4 MiB, nil disables the limit). Larger bodies get HTTP 413.
    - :client-req-timeout-ms - positive integer legacy client request timeout
      in ms (default 120000)
    - :sse-queue-capacity - positive integer limit on messages buffered per
      legacy session while no SSE stream is attached (default 1024). When full,
      the oldest queued message is dropped to make room for the newest.
    - :sse-replay-capacity - positive integer limit on successfully written
      events retained per legacy session for `Last-Event-ID` replay on reconnect
      (default: same as :sse-queue-capacity). When full, the oldest entry is dropped.
    - :prefer-sse? - prefer request-scoped SSE streams over JSON for modern
      responses when the client accepts both (default false)
    - :sse-keep-alive-ms - integer interval between modern SSE keep-alive
      comments (default 15000, 0 or negative disables). The periodic write also
      detects client disconnects, which cancel the request.
    - :sse-executor - optional `java.util.concurrent.Executor` used to drain
      modern SSE writes (notifications, keep-alives, and final responses)
      asynchronously through a bounded per-stream buffer. When nil (default),
      modern SSE writes run inline and keep-alives share a single timer thread.
      For remote production deployments with many or unreliable clients, pass
      an executor (e.g. `(Executors/newVirtualThreadPerTaskExecutor)` on JDK
      21+ or a sized thread pool) so a stalled client cannot block keep-alives,
      subscription fan-out, or `server/stop-subscriptions`.
    - :sse-buffer-size - positive integer max queued outbound events per modern
      SSE stream when `:sse-executor` is set (default 256). Overflow cancels and
      closes the stalled stream.
    - :register-cancel - (fn [ring-request cancel]) called for every modern
      request before its handler runs. `cancel` is a (fn ([]) ([reason]))
      that cancels the request; call it from your HTTP server integration
      when it detects that the client went away (e.g. Servlet AsyncListener,
      http-kit on-close, Netty close future). This is the only way to detect
       disconnects on non-streamed (JSON) responses. On SSE, cancellation drops
       queued events and closes the stream after any active write. Calling it
       after dispatch finishes is a no-op. Can also be set in the session
       template with the `mcp/register-cancel` key.

  Returns a Ring handler that supports both 1-arity (synchronous) and
  3-arity (asynchronous) Ring operation. Prefer synchronous operation until
  you need async, but be aware of sync-mode DoS limits (for example, modern
  `subscriptions/listen` SSE streams pin Ring threads in 1-arity sync mode,
  and `:sse-executor nil` runs SSE keep-alives on a shared timer thread).
  See doc/dos-mitigation.md for deployment guidance."
  [session-template sessions {:keys [allowed-hosts allowed-origins client-req-timeout-ms prefer-sse? max-request-body-bytes
                                     sse-queue-capacity sse-replay-capacity
                                     sse-keep-alive-ms sse-executor sse-buffer-size
                                     register-cancel]
                              :or {max-request-body-bytes (* 4 1024 1024)
                                   sse-buffer-size mailbox/default-buffer-size}}]
  (log/debug "Creating Ring handler for MCP Streamable HTTP")
  (when (and (nil? sessions) (era/legacy-enabled? @session-template))
    (throw (ex-info "Legacy protocol versions are enabled, ring-handler needs a sessions store"
                    {:versions (era/enabled-versions @session-template)})))
  (when (and (some? sse-executor) (not (instance? Executor sse-executor)))
    (throw (ex-info ":sse-executor must be a java.util.concurrent.Executor or nil"
                    {:sse-executor sse-executor})))
  (when-not (or (nil? prefer-sse?) (boolean? prefer-sse?))
    (throw (ex-info ":prefer-sse? must be a boolean or nil" {:prefer-sse? prefer-sse?})))
  (let [delegate (if (nil? register-cancel) (mcp/register-cancel @session-template) register-cancel)]
    (when (and (some? delegate) (not (ifn? delegate)))
      (throw (ex-info ":register-cancel must be callable or nil" {:register-cancel delegate}))))
  (let [allowed-request? (http-util/host-origin-check allowed-hosts allowed-origins)
        body-limit (bounded/validate-limit :max-request-body-bytes max-request-body-bytes)
        buffer-size (or (bounded/validate-limit :sse-buffer-size sse-buffer-size)
                        mailbox/default-buffer-size)
        timeout (or (http-util/validate-ms :client-req-timeout-ms client-req-timeout-ms 1) 120000)
        capacity (or (bounded/validate-limit :sse-queue-capacity sse-queue-capacity) 1024)
        replay-cap (or (bounded/validate-limit :sse-replay-capacity sse-replay-capacity) capacity)
        keep-alive (http-util/validate-ms :sse-keep-alive-ms sse-keep-alive-ms Long/MIN_VALUE)
        session-map-of #(cond-> (assoc @session-template
                                       ::mcp/timeout-ms timeout
                                       ::mcp/prefer-sse? (boolean prefer-sse?)
                                       ::mcp/max-request-body-bytes body-limit
                                       ::mcp/sse-queue-capacity capacity
                                       ::mcp/sse-replay-capacity replay-cap
                                       ::mcp/sse-buffer-size buffer-size)
                          keep-alive (assoc ::mcp/sse-keep-alive-ms keep-alive)
                          sse-executor (assoc ::mcp/sse-executor sse-executor)
                          register-cancel (assoc mcp/register-cancel register-cancel))]
    (lazy/warm-up!)
    (fn
      ([req]
       (when sessions (l.rpc/cleanup-requests timeout))
       (let [resp (handle-common req allowed-request? sessions (session-map-of) session-template true)]
         (if (instance? CompletableFuture resp) @resp resp)))
      ([req respond raise]
       (http-util/respond-async
        (fn []
          (when sessions (l.rpc/cleanup-requests timeout))
          (handle-common req allowed-request? sessions (session-map-of) session-template false))
        respond raise)))))
