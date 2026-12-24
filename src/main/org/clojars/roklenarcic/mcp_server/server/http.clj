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
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [header json-resp empty-resp parse-body]]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc papply]])
  (:import (java.util.concurrent CompletableFuture TimeUnit)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(def default-sse-keep-alive
  "Default interval in seconds of keep-alive comments on modern SSE response streams."
  sse/default-sse-keep-alive)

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
                  (invoke-register-cancel! register req
                                           (if stream-mailbox
                                             (fn disconnect
                                               ([] (disconnect nil))
                                               ([reason] (sse/cancel-stream! stream-mailbox reason)))
                                             cancel))
                  (let [req-meta (?assoc (assoc (dissoc req :body) ::mcp/send-to-client send
                                                ::mcp/cancelled-future cancelled)
                                         ::mcp/outbound-mailbox stream-mailbox
                                         ::mcp/outbound-batch? (when stream-mailbox true)
                                         ::mcp/validated-meta validated-meta
                                         ::mcp/validated-tools validated-tools)]
                    ;; Registration may synchronously report a disconnect,
                    ;; before the mailbox worker has delivered cancellation.
                    (when (or (nil? stream-mailbox) (mailbox/open? stream-mailbox))
                      (cancel/run-cancellable
                       cancellation
                       #(rpc/handle-resolved parsed resolved server-context req-meta))))))
     :cancel cancel
     :cancelled cancelled}))

(defn- prepare-modern-post
  "Validates a modern POST and resolves its handler once. For tools/call,
   retain only the tool checked against the headers. An empty map records
   a missing tool so registration before dispatch cannot change the result."
  [req {:keys [item-type method params] :as parsed} session-map]
  (if-let [err (or (mcp-headers/validate-envelope req parsed session-map)
                   (when (= :request item-type) (rpc/params-error params))
                   (mcp-headers/validate-params req parsed session-map)
                   (when (= "notifications/cancelled" method)
                     (c/invalid-request "HTTP cancellation is signalled by closing the response stream")))]
    {:error err}
    (let [dispatch-table (rpc/dispatch-for (mcp/dispatch session-map) true)]
      (if (= :request item-type)
        (let [_meta (:_meta params)]
          (if-let [err (modern/validate-meta _meta session-map)]
            {:error err}
            (let [resolved (rpc/resolve-method dispatch-table :request method)]
              (if (instance? JSONRPCError resolved)
                {:error resolved}
                (cond-> {:resolved resolved :validated-meta _meta}
                  (= "tools/call" method)
                  (assoc :validated-tools (select-keys (get-in session-map [:handlers :tools])
                                                       [(util/get-key params :name)])))))))
        {:resolved (rpc/resolve-method dispatch-table item-type method)}))))

(defn- dispatch-modern-response
  [req parsed {:keys [session-map server-context sync? ring-opts]} response-type prepared]
  (let [serde (mcp/serde session-map)
        dispatch-opts (assoc prepared :register-cancel (:register-cancel ring-opts))
        {:keys [dispatch] :as dispatcher}
        (modern-dispatcher req parsed server-context (= :sse response-type) dispatch-opts)]
    (case response-type
      :empty (papply (dispatch nil) (fn [_] (empty-resp 202)))
      :sse (sse/streaming-response (merge (:sse-opts ring-opts) dispatcher
                                          {:id (:id parsed) :serde serde :sync? sync?}))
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

(defn- parse-post-body [req {:keys [serde expose-error-messages?]} max-bytes]
  (try
    (parse-body req serde max-bytes expose-error-messages?)
    (catch clojure.lang.ExceptionInfo e
      (if (= :max-request-body-bytes (::bounded/limit-exceeded (ex-data e)))
        ::body-too-large
        (throw e)))))

(defn- route-post
  "Validates common HTTP headers, parses the body, and selects the protocol
   era before dispatch. Parse errors produce JSON responses without dispatch."
  [req sessions {:keys [session-map ring-opts] :as ctx}]
  (let [serde (mcp/serde session-map)
        body-limit (:body-limit ring-opts)]
    (or (http-util/post-content-type-error req serde)
        (let [parsed (parse-post-body req session-map body-limit)]
          (cond
            (= ::body-too-large parsed)
            (http-util/text-resp 413 "Request body too large")

            (= :error (:item-type parsed))
            (json-resp 400 {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)} serde)

            (legacy-request? req parsed)
            (l.http/route-post-with-session-factory
             req parsed sessions (:server-context ctx) (:sync? ctx) (:legacy-session-factory ring-opts) session-map)

            :else
            (handle-modern-post req parsed ctx))))))

(defn- modern-get-or-delete?
  "GET/DELETE without a legacy session from a modern client: 405."
  [req]
  (and (nil? (header req "mcp-session-id"))
       (contains? era/modern-versions (header req "mcp-protocol-version"))))

(defn- route-get-or-delete [req method sessions {:keys [session-map sync?]}]
  (if (or (not (era/legacy-enabled? session-map))
          (and (era/modern-enabled? session-map) (modern-get-or-delete? req)))
    (http-util/text-resp 405 "Method Not Allowed" {"Allow" "POST"})
    (if (= :get method)
      (l.http/route-get req sessions session-map sync?)
      (l.http/route-delete req sessions session-map))))

(defn- dispatch-http-request [req {:keys [session-map ring-opts] :as ctx}]
  (let [method (:request-method req)
        sessions (when (era/legacy-enabled? session-map) @(:legacy-sessions ring-opts))]
    (log/debug "HTTP request - method:" method "origin:" (header req "origin") "sync?:" (:sync? ctx))
    (cond
      (not ((:allowed-request? ring-opts) req))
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
  [req ctx]
  (try
    (dispatch-http-request req ctx)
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
  (when (and (some? legacy-sessions) (not (satisfies? l.http/Sessions legacy-sessions)))
    (throw (ex-info ":legacy-sessions must implement legacy.server.http/Sessions or be nil"
                    {:legacy-sessions legacy-sessions})))
  (let [sessions (delay (or legacy-sessions (l.http/memory-sessions-store)))]
    (util/check-optional-executor! :sse-executor sse-executor)
    (util/check-boolean! :prefer-sse? prefer-sse? true)
    (util/check-optional-fn! :register-cancel register-cancel)
    (let [capacity (bounded/validate-limit-opt opts :sse-queue-capacity 1024)
          replay-cap (bounded/validate-limit-opt opts :sse-replay-capacity capacity)
          retention (util/seconds-opt opts :sse-retention l.http/default-sse-retention)
          keep-alive (util/seconds-opt opts :sse-keep-alive default-sse-keep-alive)
          writes {:sse-executor sse-executor
                  :sse-buffer-size (bounded/validate-limit-opt opts :sse-buffer-size mailbox/default-buffer-size)}
          legacy-session-opts (cond-> {:capacity capacity :replay-cap replay-cap
                                       :sse-executor sse-executor
                                       :sse-retention retention}
                                (contains? opts :sse-buffer-size)
                                (assoc :sse-buffer-size (:sse-buffer-size writes)))]
      {:legacy-sessions sessions
       :allowed-request? (http-util/host-origin-check allowed-hosts allowed-origins)
       :body-limit (bounded/validate-limit-opt opts :max-request-body-bytes (* 4 1024 1024))
       :legacy-session-factory #(l.http/create-session-validated % legacy-session-opts)
       :sse-opts (assoc writes :keep-alive-ms (when keep-alive (.toMillis TimeUnit/SECONDS keep-alive)))
       :prefer-sse? (boolean prefer-sse?)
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
       :sse-executor, :sse-buffer-size (256 per modern stream, 1024 per legacy
       session), :register-cancel.

   Returns a Ring handler supporting 1-arity (sync) and 3-arity (async) modes.
   On failure, the sync handler throws the same unwrapped cause that the
   async handler passes to `raise`.
   See doc/dos-mitigation.md for deployment guidance."
  ([server] (ring-handler server {}))
  ([server opts]
   (log/debug "Creating Ring handler for MCP Streamable HTTP")
   (let [ctx {:server-context server :ring-opts (normalize-ring-opts @server opts)}
         dispatch! (fn [req sync?]
                     (handle-common req (assoc ctx :session-map @server :sync? sync?)))]
     (lazy/start-warmup! server)
     (fn
       ([req]
        (try
          (let [resp (dispatch! req true)]
            (if (instance? CompletableFuture resp) @resp resp))
          (catch Exception e
            (throw (rpc/unwrap-exception e)))))
       ([req respond raise]
        (http-util/respond-async #(dispatch! req false) respond raise))))))
