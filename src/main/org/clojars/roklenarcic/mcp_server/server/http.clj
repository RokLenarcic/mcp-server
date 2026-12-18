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
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [post-accept-error header json-resp empty-resp parse-body]]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc fn-once papply]]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CancellationException CompletableFuture ScheduledExecutorService ScheduledFuture TimeUnit)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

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

(def default-sse-keep-alive
  "Default interval in seconds of keep-alive comments on modern SSE response streams.
  Besides keeping intermediaries from closing idle connections, the periodic
  write is what detects a client disconnect (write failure = cancellation)."
  15)

(def ^:private ^ScheduledExecutorService scheduler
  (delay (util/new-daemon-scheduler "mcp-sse-keepalive")))

(def ^:private ^"[B" sse-keep-alive-bytes (.getBytes ":\n\n" StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-data-prefix-bytes (.getBytes "data: " StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-frame-suffix-bytes (.getBytes "\n\n" StandardCharsets/UTF_8))

(defn- write-sse-data!
  [^OutputStream os ^String msg]
  (.write os sse-data-prefix-bytes)
  (.write os (.getBytes (json-common/single-line-json msg) StandardCharsets/UTF_8))
  (.write os sse-frame-suffix-bytes))

(defn- write-sse-frame!
  [^OutputStream os msg]
  (cond
    (nil? msg) nil
    (identical? mailbox/idle-item msg)
    (do (.write os sse-keep-alive-bytes)
        (.flush os))
    (string? msg)
    (do (write-sse-data! os msg)
        (.flush os))
    (seq msg)
    (do (run! #(write-sse-data! os %) msg)
        (.flush os))))

(defn- finish-sse!
  "Closes a live SSE mailbox with the final JSON-RPC event if one can be
   rendered. Cancellation aborts the mailbox through the dispatcher's hook."
  [mailbox serde id response error]
  (when (mailbox/open? mailbox)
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

(defn- safe-cancel-sse! [cancel reason]
  (try (cancel reason)
       (catch Throwable cancellation-error
         (log/debug cancellation-error "SSE cancellation callback failed"))))

(defn- make-fail-notifier [on-fail]
  (fn-once [reason error]
           (when (and error (not (instance? IOException error)))
             (log/error error "SSE write failed unexpectedly"))
           (safe-cancel-sse! on-fail reason)))

(defn- attach-stream-cleanup!
  [^CompletableFuture mailbox-closed keep-alive ^OutputStream os notify-fail!]
  (let [closed (.whenComplete mailbox-closed
                              (fn [_ _]
                                (try
                                  (util/cancel-timer-atom! keep-alive "SSE keep-alive")
                                  (finally
                                    (try (.close os)
                                         (catch Throwable e (log/debug e "SSE close failed")))))))]
    ;; A cancellation callback may reenter the stream and wait on `closed`.
    (.thenAccept closed
                 (fn [failure]
                   (when-let [{:keys [cause item error]} failure]
                     (notify-fail! (sse-fail-reason cause item) error))))
    closed))

(defn- make-keep-alive-setter [keep-alive mb]
  (fn [^ScheduledFuture sf]
    (when sf
      (reset! keep-alive sf)
      (when-not (mailbox/open? mb)
        (util/cancel-timer-atom! keep-alive "SSE keep-alive")))))

(defn- make-sse-stream
  "SSE stream channel backed by `mailbox`. Supports both inline synchronous
   writes (`sse-executor` nil) and bounded (or unbounded when `sse-buffer-size`
   is nil) asynchronous draining with batch fairness and coalesced keep-alives.
   `closed` settles after the timer and output stream have been cleaned up."
  [^OutputStream os on-fail sse-executor sse-buffer-size]
  (let [keep-alive (atom nil)
        notify-fail! (make-fail-notifier on-fail)
        mb (mailbox/create
            {:write-fn #(write-sse-frame! os (if (fn? %) (%) %))
             :on-overflow #(notify-fail! (sse-fail-reason :overflow nil) nil)
             :executor sse-executor
             :buffer-size sse-buffer-size
             :rethrow-sync-errors? (nil? sse-executor)})
        closed (attach-stream-cleanup! (:closed-fut mb) keep-alive os notify-fail!)]
    {:mailbox mb
     :send! (fn [msg] (mailbox/offer! mb msg) nil)
     :closed closed
     :set-keep-alive! (make-keep-alive-setter keep-alive mb)}))

(defn- start-keep-alive!
  [mb interval-ms]
  (when (and interval-ms (pos? interval-ms))
    ;; An exception from the scheduled task suppresses subsequent ticks.
    (.scheduleAtFixedRate ^ScheduledExecutorService @scheduler
                          #(when (false? (mailbox/offer-if-idle! mb))
                             (throw (CancellationException. "SSE stream closed")))
                          interval-ms interval-ms TimeUnit/MILLISECONDS)))

(defn- to-future [result]
  (if (instance? CompletableFuture result)
    result
    (CompletableFuture/completedFuture result)))

(defn- start-sse-dispatch!
  [^OutputStream os {:keys [mailbox send! set-keep-alive!]}
   {:keys [dispatch cancel keep-alive-ms ^CompletableFuture cancelled]}]
  (try
    (when-not (rpc/cancelled? cancelled)
      (.flush os))
    (if (rpc/cancelled? cancelled)
      (do (mailbox/abort! mailbox nil)
          (CompletableFuture/completedFuture nil))
      (do (set-keep-alive! (start-keep-alive! mailbox keep-alive-ms))
          (to-future (dispatch send! mailbox))))
    (catch IOException _
      (safe-cancel-sse! cancel "SSE response failed")
      ;; The initial flush can fail before dispatch installs the cancel hook.
      (mailbox/abort! mailbox nil)
      (CompletableFuture/completedFuture nil))
    (catch Throwable e (CompletableFuture/failedFuture e))))

(defn- sse-resp-body
  "Streams the response to a modern request as SSE. Notifications produced
   while handling the request are written as events; the final response ends
   the stream. Write failures cancel the request, and cancellation aborts the
   stream even if dispatch is still pending."
  [{:keys [cancel serde sync? id sse-executor sse-buffer-size] :as opts}]
  ;; Capture Ring request bindings before either body attachment or dispatch
  ;; completion moves response serialization onto another thread.
  (let [finish! (bound-fn [mailbox response error]
                  (finish-sse! mailbox serde id response error))]
    (reify ring/StreamableResponseBody
      (write-body-to-stream [_ _ os]
        (let [{:keys [mailbox closed] :as stream}
              (make-sse-stream os cancel sse-executor sse-buffer-size)
              ^CompletableFuture outcome (start-sse-dispatch! os stream opts)]
          (.handle outcome (fn [response error] (finish! mailbox response error)))
          (when sync? @closed))))))

;; --- modern POST ----------------------------------------------------------------

(defn- error-status
  "HTTP status for a JSON-RPC error response to a modern request."
  [{:keys [code data]}]
  (cond
    (= code parse/METHOD_NOT_FOUND) 404
    (#{parse/HEADER_MISMATCH parse/MISSING_REQUIRED_CLIENT_CAPABILITY
       parse/UNSUPPORTED_PROTOCOL_VERSION parse/INVALID_REQUEST parse/PARSE_ERROR} code) 400
    (and (= code parse/INVALID_PARAMS) (or (:missingMeta data) (:invalidMeta data))) 400
    :else 200))

(defn- streaming?
  "True when the request needs a notification channel: it has a progress token,
   opts into logging, or opens subscriptions/listen."
  [{:keys [method params]}]
  (let [_meta (:_meta params)]
    (or (= "subscriptions/listen" method)
        (some? (era/meta-get _meta :progressToken))
        (some? (era/meta-get _meta era/meta-log-level)))))

(defn- modern-response-type [req parsed ring-opts]
  (if (= :notification (:item-type parsed))
    :empty
    (let [flags (http-util/accept-flags (header req "accept"))
          json? (not (zero? (bit-and flags 1)))
          sse? (not (zero? (bit-and flags 2)))
          prefer-sse? (:prefer-sse? ring-opts)]
      (cond
        (streaming? parsed) (when sse? :sse)
        (and sse? (or prefer-sse? (not json?))) :sse
        json? :json))))

(defn- json-rpc-resp
  "Ring response for a (non-streamed) modern JSON-RPC response."
  [resp serde]
  (if (nil? resp)
    (empty-resp 202)
    {:status (if (:error resp) (error-status (:error resp)) 200)
     :headers {"Content-Type" "application/json"}
     :body (http-util/serialize-response serde resp)}))

(defn- invoke-register-cancel! [register req cancel]
  (when register
    (try (register req cancel)
         (catch Exception e (log/warn e "register-cancel delegate failed")))))

(defn- modern-dispatcher
  "Returns :dispatch and :cancel functions and the :cancelled future (or nil
   when cancellation is unavailable, such as notifications or JSON responses
   without `:register-cancel`) for a validated modern message."
  [req {:keys [id] :as parsed} server-context sse? {:keys [resolved validated-meta validated-tools register-cancel]}]
  (let [register (and id register-cancel)
        cancellation (when (and id (or sse? register))
                       (cancel/make-cancellation id "Client disconnected"))
        cancelled (cancel/cancelled-future cancellation)
        cancel (when (or sse? register)
                 (fn cancel
                   ([] (cancel/cancel! cancellation) nil)
                   ([reason] (cancel/cancel! cancellation reason) nil)))]
    {:dispatch (fn dispatch
                 ([send] (dispatch send nil))
                 ([send stream-mailbox]
                  (when stream-mailbox
                    (cancel/on-cancel! cancellation #(mailbox/abort! stream-mailbox nil)))
                  (invoke-register-cancel! register req cancel)
                  (let [req-meta (?assoc (assoc req ::mcp/send-to-client send
                                                ::mcp/cancelled-future cancelled)
                                         ::mcp/outbound-mailbox stream-mailbox
                                         ::mcp/outbound-batch? (when stream-mailbox true)
                                         ::mcp/validated-meta validated-meta
                                         ::mcp/validated-tools validated-tools)]
                    (cancel/run-cancellable
                     cancellation
                     #(rpc/handle-resolved parsed resolved server-context req-meta)))))
     :cancel cancel
     :cancelled cancelled}))

(defn- prepare-modern-post
  "Validates a modern POST and resolves its handler once. For tools/call,
   retain only the tool checked against the headers. An empty map records
   a missing tool so registration before dispatch cannot change the result."
  [req parsed session-map]
  (if-let [err (or (mcp-headers/validate req parsed session-map)
                   (when (= "notifications/cancelled" (:method parsed))
                     (c/invalid-request "HTTP cancellation is signalled by closing the response stream")))]
    {:error err}
    (let [dispatch-table (rpc/dispatch-for (mcp/dispatch session-map) true)
          item-type (:item-type parsed)
          method (:method parsed)]
      (if (= :request item-type)
        (let [params (:params parsed)
              _meta (:_meta params)]
          (if-let [err (or (rpc/params-error params)
                           (modern/validate-meta _meta session-map))]
            {:error err}
            (let [resolved (rpc/resolve-method dispatch-table :request method)]
              (if (instance? JSONRPCError resolved)
                {:error resolved}
                (cond-> {:resolved resolved :validated-meta _meta}
                  (= "tools/call" method)
                  (assoc :validated-tools (select-keys (get-in session-map [:handlers :tools])
                                                       [(util/get-key params :name)])))))))
        {:resolved (rpc/resolve-method dispatch-table item-type method)}))))

(defn- streaming-response
  "Returns an SSE Ring response. Dispatch runs when Ring attaches the output
   stream, using its sender directly. The transport does not schedule handler
   execution; handlers may return plain values or CompletableFutures.

   HTTP status is committed before dispatch. Later processing errors are sent
   as JSON-RPC error events. sync? controls whether body consumption waits for
   stream closure; both modes close the stream after the final response."
  [dispatch cancel cancelled id serde sync? keep-alive-ms sse-executor sse-buffer-size]
  {:status 200
   :headers http-util/sse-headers
   :body (sse-resp-body {:dispatch (bound-fn* dispatch) :cancel cancel :cancelled cancelled
                         :id id :serde serde :sync? sync? :keep-alive-ms keep-alive-ms
                         :sse-executor sse-executor :sse-buffer-size sse-buffer-size})})

(defn- dispatch-modern-response
  [req parsed {:keys [session-map server-context sync? ring-opts]} response-type prepared]
  (let [serde (mcp/serde session-map)
        {:keys [keep-alive-ms buffer-size sse-executor register-cancel]} ring-opts
        dispatch-opts (assoc prepared :register-cancel register-cancel)
        {:keys [dispatch cancel cancelled]}
        (modern-dispatcher req parsed server-context (= :sse response-type) dispatch-opts)]
    (case response-type
      :empty (papply (dispatch nil) (fn [_] (empty-resp 202)))
      :sse (streaming-response dispatch cancel cancelled (:id parsed) serde sync?
                               keep-alive-ms sse-executor buffer-size)
      :json (papply (dispatch nil) json-rpc-resp serde))))

(defn- handle-modern-post
  "Validates and dispatches a modern POST, returning a Ring response or future."
  [req parsed {:keys [session-map ring-opts] :as ctx}]
  (let [serde (mcp/serde session-map)
        {:keys [error] :as prepared} (prepare-modern-post req parsed session-map)
        response-type (when-not error (modern-response-type req parsed ring-opts))]
    (cond
      error (json-resp (error-status error) (rpc/make-response error (:id parsed)) serde)
      (nil? response-type)
      (http-util/not-acceptable serde (if (streaming? parsed)
                                        "text/event-stream"
                                        "application/json or text/event-stream"))
      :else (dispatch-modern-response req parsed ctx response-type prepared))))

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
      (c/invalid-request (if disabled "Unsupported protocol version" "Legacy protocol versions are disabled")
                         (cond-> {:supported (era/enabled-versions session-map)}
                           requested (assoc :requested requested))))))

(defn- parse-post-body [req serde max-bytes]
  (try
    (parse-body req serde max-bytes)
    (catch clojure.lang.ExceptionInfo e
      (if (= :max-request-body-bytes (::bounded/limit-exceeded (ex-data e)))
        ::body-too-large
        (throw e)))))

(defn- handle-legacy-post [req parsed sessions {:keys [session-map server-context sync? ring-opts]}]
  (let [serde (mcp/serde session-map)]
    (if-let [error (legacy-version-error req parsed session-map)]
      (if (= :notification (:item-type parsed))
        (empty-resp 202)
        (json-resp 400 (rpc/make-response error (:id parsed)) serde))
      (or (post-accept-error req serde)
          (l.http/route-post req parsed sessions server-context sync? (:legacy-session-opts ring-opts))))))

(defn- route-post
  "Validates common HTTP headers, parses the body, and selects the protocol
   era before dispatch. Parse errors produce JSON responses without dispatch."
  [req sessions {:keys [session-map ring-opts] :as ctx}]
  (let [serde (mcp/serde session-map)
        body-limit (:body-limit ring-opts)]
    (or (http-util/post-content-type-error req serde)
        (let [parsed (parse-post-body req serde body-limit)]
          (cond
            (= ::body-too-large parsed)
            (http-util/text-resp 413 "Request body too large")

            (= :error (:item-type parsed))
            (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

            (legacy-request? req parsed)
            (handle-legacy-post req parsed sessions ctx)

            :else
            (handle-modern-post req parsed ctx))))))

(defn- modern-get-or-delete?
  "GET/DELETE without a legacy session from a modern client: 405."
  [req]
  (and (nil? (header req "mcp-session-id"))
       (contains? era/modern-versions (header req "mcp-protocol-version"))))

(defn- route-get-or-delete [req method sessions {:keys [session-map sync?]}]
  (if (or (not (era/legacy-enabled? session-map)) (modern-get-or-delete? req))
    (http-util/text-resp 405 "Method Not Allowed" {"Allow" "POST"})
    (if-let [error (legacy-version-error req nil session-map)]
      (json-resp 400 (rpc/make-response error nil) (mcp/serde session-map))
      (if (= :get method)
        (l.http/route-get req sessions session-map sync?)
        (l.http/route-delete req sessions session-map)))))

(defn- dispatch-http-request [req allowed-request? sessions {:keys [session-map] :as ctx}]
  (let [method (:request-method req)]
    (log/debug "HTTP request - method:" method "origin:" (header req "origin") "sync?:" (:sync? ctx))
    (cond
      (not (allowed-request? req))
      (http-util/text-resp 403 "Forbidden")

      (= :post method)
      (route-post req sessions ctx)

      (#{:get :delete} method)
      (route-get-or-delete req method sessions ctx)

      :else
      (let [allow (if (era/legacy-enabled? session-map) "POST, GET, DELETE" "POST")]
        (http-util/text-resp 405 "Method Not Allowed" {"Allow" allow})))))

(defn handle-common
  "Dispatches an HTTP request to the appropriate route after the host and origin check."
  [req allowed-request? sessions session-map server-context sync? ring-opts]
  (try
    (dispatch-http-request req allowed-request? sessions
                           {:session-map session-map
                            :server-context server-context
                            :sync? sync?
                            :ring-opts ring-opts})
    (catch Exception e
      (log/error e "Error handling HTTP request")
      (throw e))))

;; --- public API ------------------------------------------------------------

(def ^:private ring-option-keys
  #{:legacy-sessions :allowed-hosts :allowed-origins :max-request-body-bytes
    :sse-retention :sse-queue-capacity :sse-replay-capacity :prefer-sse?
    :sse-keep-alive :sse-executor :sse-buffer-size :register-cancel})

(defn- normalize-ring-opts
  [context-map
   {:keys [allowed-hosts allowed-origins prefer-sse? sse-executor register-cancel legacy-sessions] :as opts}]
  (util/check-unknown-keys! opts ring-option-keys "http/ring-handler" true)
  (when (and (contains? opts :legacy-sessions) (nil? legacy-sessions) (era/legacy-enabled? context-map))
    (throw (ex-info "Legacy protocol versions are enabled, ring-handler needs a :legacy-sessions store"
                    {:versions (era/enabled-versions context-map)})))
  (let [sessions (delay (or legacy-sessions (l.http/memory-sessions-store)))]
    (util/check-optional-executor! :sse-executor sse-executor)
    (util/check-boolean! :prefer-sse? prefer-sse? true)
    (util/check-optional-fn! :register-cancel register-cancel)
    (let [capacity (bounded/validate-limit-opt opts :sse-queue-capacity 1024)
          replay-cap (if (contains? opts :sse-replay-capacity)
                       (bounded/validate-limit :sse-replay-capacity (:sse-replay-capacity opts))
                       capacity)
          retention (util/seconds-opt opts :sse-retention l.http/default-sse-retention)
          keep-alive (util/seconds-opt opts :sse-keep-alive default-sse-keep-alive)]
      {:legacy-sessions sessions
       :allowed-request? (http-util/host-origin-check allowed-hosts allowed-origins)
       :body-limit (bounded/validate-limit-opt opts :max-request-body-bytes (* 4 1024 1024))
       :buffer-size (bounded/validate-limit-opt opts :sse-buffer-size mailbox/default-buffer-size)
       :legacy-session-opts {:sse-retention retention
                             :capacity capacity
                             :replay-cap replay-cap}
       :keep-alive-ms (when keep-alive (.toMillis TimeUnit/SECONDS keep-alive))
       :prefer-sse? (boolean prefer-sse?)
       :sse-executor sse-executor
       :register-cancel register-cancel})))

(defn ring-handler
  "Creates a Ring handler implementing the MCP Streamable HTTP transport for
   both MCP 2026-07-28 (stateless) and legacy (session-based) clients.

   Parameters:
   - server: server from `server/create-server`, shared by both protocol eras
   - opts (optional): map with optional keys (omitted = library default,
     nil = disabled/unlimited, positive integer = active bound/interval):
     - :legacy-sessions: `legacy.server.http/Sessions` store for legacy HTTP
        sessions. The default in-memory store is created once, on the first
        request with legacy versions enabled, including after `configure!`.
     - :allowed-hosts, :allowed-origins, :max-request-body-bytes (4 MiB),
       :sse-retention (120 seconds, legacy queued and replay events), :sse-queue-capacity (1024),
       :sse-replay-capacity, :prefer-sse? (false), :sse-keep-alive (15 seconds),
       :sse-executor, :sse-buffer-size (256), :register-cancel.

   Returns a Ring handler supporting 1-arity (sync) and 3-arity (async) modes.
   See doc/dos-mitigation.md for deployment guidance."
  ([server] (ring-handler server {}))
  ([server opts]
   (log/debug "Creating Ring handler for MCP Streamable HTTP")
   (let [{:keys [legacy-sessions allowed-request?] :as norm} (normalize-ring-opts @server opts)
         dispatch! (fn [req sync?]
                     (let [context @server
                           sessions (when (era/legacy-enabled? context) @legacy-sessions)]
                       (handle-common req allowed-request? sessions context server sync? norm)))]
     (lazy/start-warmup! server)
     (fn
       ([req]
        (let [resp (dispatch! req true)]
          (if (instance? CompletableFuture resp) @resp resp)))
       ([req respond raise]
        (http-util/respond-async #(dispatch! req false) respond raise))))))
