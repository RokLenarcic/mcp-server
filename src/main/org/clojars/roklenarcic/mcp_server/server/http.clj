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

  The legacy transport handles initialize, client responses and POSTs with
  a legacy (or no) MCP-Protocol-Version without modern _meta in the body."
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
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc papply]])
  (:import (java.util.concurrent CompletableFuture TimeUnit)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(def default-sse-keep-alive
  "Default interval in seconds of keep-alive comments on modern SSE response streams."
  sse/default-sse-keep-alive)

;; --- era routing -------------------------------------------------------------

(defn legacy-request?
  "True when the POST should be served by the legacy session transport.
   A stale Mcp-Session-Id must not override modern version negotiation."
  [req {:keys [method params] :as parsed}]
  (let [version (header req "mcp-protocol-version")]
    (cond
      (or (= "initialize" method) (= :client-resp method)) true
      (era/modern-meta? (:_meta params)) false
      (nil? version) (not (era/modern-message? parsed))
      :else (contains? era/legacy-versions version))))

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
     :body (rpc/serialize-response serde resp)}))

(defn- disconnect-registrar [register req]
  (when register
    (fn [disconnect!]
      (try
        (register req (fn cancel
                        ([] (cancel nil))
                        ([reason] (disconnect! reason) nil)))
        (catch Exception e (log/warn e "register-cancel delegate failed"))))))

(defn- modern-request
  [server req parsed cancellable? {:keys [validated-meta validated-tools]}]
  (-> (request/create server parsed (dissoc req :body))
      (request/with-lifecycle (when cancellable? (cancel/lifecycle "Client disconnected")))
      (?assoc ::mcp/validated-meta validated-meta
              ::mcp/validated-tools validated-tools)))

(defn- dispatch-modern [{:keys [lifecycle] :as request} resolved params]
  ;; Registration can report a disconnect before the SSE writer has claimed
  ;; cancellation. Don't let a skipped dispatch claim normal completion.
  (when-not (cancel/stop-processing? lifecycle)
    (cancel/run-cancellable lifecycle #(rpc/handle-resolved request resolved params))))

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
  [req {:keys [id params] :as parsed} {:keys [session-map server-context sync? ring-opts]}
   response-type {:keys [resolved] :as prepared}]
  (let [serde (mcp/serde session-map)
        register! (when (some? id) (disconnect-registrar (:register-cancel ring-opts) req))
        request (modern-request server-context req parsed (or (= :sse response-type) register!) prepared)]
    (case response-type
      :empty (papply (rpc/handle-resolved request resolved params) (fn [_] (empty-resp 202)))
      :sse (sse/streaming-response (assoc (:sse-opts ring-opts)
                                          :request request :serde serde :sync? sync?
                                          :register-cancel! register!
                                          :dispatch #(dispatch-modern % resolved params)))
      :json (let [lifecycle (:lifecycle request)]
              (when register! (register! #(cancel/cancel! lifecycle %)))
              (papply (dispatch-modern request resolved params) json-rpc-resp serde)))))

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

(defn- with-legacy-sessions [req sessions owner-fn route]
  (if (and sessions owner-fn)
    (if-let [owner (owner-fn req)]
      (route (l.http/for-owner sessions owner))
      (http-util/text-resp 403 "Forbidden"))
    (route sessions)))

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
            (with-legacy-sessions req sessions (:legacy-session-owner ring-opts)
              #(l.http/route-post-with-session-factory
                req parsed % (:server-context ctx) (:sync? ctx) (:legacy-session-factory ring-opts) session-map))

            :else
            (handle-modern-post req parsed ctx))))))

(defn- modern-get-or-delete?
  "GET/DELETE without a legacy session from a modern client: 405."
  [req]
  (and (nil? (header req "mcp-session-id"))
       (contains? era/modern-versions (header req "mcp-protocol-version"))))

(defn- route-get-or-delete [req method sessions {:keys [session-map sync? ring-opts]}]
  (if (or (not (era/legacy-enabled? session-map))
          (and (era/modern-enabled? session-map) (modern-get-or-delete? req)))
    (http-util/text-resp 405 "Method Not Allowed" {"Allow" "POST"})
    (with-legacy-sessions req sessions (:legacy-session-owner ring-opts)
      #(if (= :get method)
         (l.http/route-get req % session-map sync?)
         (l.http/route-delete req % session-map)))))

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
  #{:legacy-sessions :legacy-session-owner :allowed-hosts :allowed-origins :max-request-body-bytes
    :sse-retention :sse-queue-capacity :sse-replay-capacity :prefer-sse?
    :sse-keep-alive :sse-buffer-size :register-cancel})

(defn- normalize-ring-opts
  [context-map
   {:keys [allowed-hosts allowed-origins prefer-sse? register-cancel legacy-sessions legacy-session-owner] :as opts}]
  (util/check-unknown-keys! opts ring-option-keys "http/ring-handler" true)
  (when (and (contains? opts :legacy-sessions) (nil? legacy-sessions) (era/legacy-enabled? context-map))
    (throw (ex-info "Legacy protocol versions are enabled, ring-handler needs a :legacy-sessions store"
                    {:versions (era/enabled-versions context-map)})))
  (when (and (some? legacy-sessions) (not (satisfies? l.http/Sessions legacy-sessions)))
    (throw (ex-info ":legacy-sessions must implement legacy.server.http/Sessions or be nil"
                    {:legacy-sessions legacy-sessions})))
  (util/check-boolean! :prefer-sse? prefer-sse? true)
  (util/check-optional-fn! :register-cancel register-cancel)
  (util/check-optional-fn! :legacy-session-owner legacy-session-owner)
  (when (and legacy-session-owner legacy-sessions (not (satisfies? l.http/OwnedSessions legacy-sessions)))
    (throw (ex-info ":legacy-session-owner requires a legacy.server.http/OwnedSessions store" {})))
  (let [session-opts (l.http/normalize-session-opts opts :sse-queue-capacity :sse-replay-capacity)
        keep-alive (util/seconds-opt opts :sse-keep-alive default-sse-keep-alive)]
    {:legacy-sessions (delay (or legacy-sessions (l.http/memory-sessions-store)))
     :legacy-session-owner legacy-session-owner
     :allowed-request? (http-util/host-origin-check allowed-hosts allowed-origins)
     :body-limit (bounded/validate-limit-opt opts :max-request-body-bytes (* 4 1024 1024))
     :legacy-session-factory #(l.http/create-session-validated % session-opts)
     :sse-opts {:sse-buffer-size (get session-opts :sse-buffer-size mailbox/default-buffer-size)
                :keep-alive-ms (when keep-alive (.toMillis TimeUnit/SECONDS keep-alive))}
     :prefer-sse? (boolean prefer-sse?)
     :register-cancel register-cancel}))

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
     - :legacy-session-owner: optional `(fn [ring-request] owner-key)` using
        verified identity. A nil or false result returns 403; a different
        owner sees 404. Custom stores must implement `legacy.server.http/OwnedSessions`.
     - :allowed-hosts, :allowed-origins, :max-request-body-bytes (4 MiB),
       :sse-retention (120 seconds, legacy queued and replay events), :sse-queue-capacity (1024),
       :sse-replay-capacity, :prefer-sse? (false), :sse-keep-alive (15 seconds),
       :sse-buffer-size (256 per modern stream, 1024 per legacy
       session), :register-cancel.

   SSE writes use the server's `:outbound-executor` (explicit nil for inline).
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
     (fn
       ([req]
        (try
          (let [resp (dispatch! req true)]
            (if (instance? CompletableFuture resp) @resp resp))
          (catch Exception e
            (throw (rpc/unwrap-exception e)))))
       ([req respond raise]
        (http-util/respond-async #(dispatch! req false) respond raise))))))
