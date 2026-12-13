(ns org.clojars.roklenarcic.mcp-server.handler.modern
  "Modern (MCP 2026-07-28) request handling.

  Every modern request carries its protocol version, client capabilities and
  client info in `params._meta`. Dispatch receives the shared server context
  atom and request-local transport metadata. User handlers receive a `core/Request`
  exposing the shared mutable server context atom (the server cannot send
  requests to the client; handlers return `core/input-required` instead).

  This namespace provides the middleware that validates the per-request
  `_meta`, installs the modern request constructor into req-meta,
  and decorates results (resultType, serverInfo, cache hints), and builds the
  modern dispatch table."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.input-required :as input-required]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply ?assoc stringify-meta-keys]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

;; --- request ----------------------------------------------------------------

(defn create-exchange
  "Creates an MCP 2026-07-28 `core/Request`."
  [rpc-session req-meta params]
  (let [session-map @rpc-session
        {:keys [_meta inputResponses requestState]} params
        sender (get req-meta ::mcp/send-to-client (::mcp/send-to-client session-map))
        serde (mcp/serde session-map)
        server-level (:logging (mcp/server-info session-map))
        client-level (h.logging/parse-level (era/meta-get _meta era/meta-log-level))
        cancelled (when-let [fut (rpc/cancelled-future req-meta)]
                    (.copy fut))
        send (fn [method params]
               (when sender
                 (sender (ser/serialize serde (?assoc {:jsonrpc "2.0" :method method} :params params)))
                 true))
        transport-meta (rpc/sanitize-transport-meta req-meta)
        req-meta-map (stringify-meta-keys _meta)]
    (reify c/Request
      (server [_] rpc-session)
      (state [_] (:state @rpc-session))
      (transport-meta [_] transport-meta)
      (notification-sender [_] (when sender send))
      (request-meta [_] req-meta-map)
      (client-spec [_]
        {:clientInfo (era/meta-get _meta era/meta-client-info)
         :capabilities (era/meta-get _meta era/meta-client-capabilities)
         :protocolVersion (era/meta-get _meta era/meta-protocol-version)})
      (input-responses [_] inputResponses)
      (request-state [_] requestState)
      (log-msg [_ level logger msg data]
        (c/log-deprecation-warning)
        (h.logging/log-locally level logger msg data)
        (when (and (h.logging/loggable? server-level level)
                   (h.logging/loggable? client-level level))
          (send "notifications/message" (h.logging/message-params level logger msg data))))
      (report-progress [_ msg]
        (boolean
         (when-let [token (era/meta-get _meta "progressToken")]
           (send "notifications/progress" (assoc msg :progressToken token)))))
      (cancelled-future [_]
        cancelled))))

;; --- result decoration ------------------------------------------------------

(defn- result-map? [r]
  (and (map? r) (not (instance? JSONRPCError r))))

(defn add-result-meta
  "Adds resultType and serverInfo _meta to a result map. Values already set by
   the handler win."
  [result server-info]
  (if (result-map? result)
    (cond-> result
      (not (contains? result :resultType)) (assoc :resultType "complete")
      (and server-info
           (nil? (era/meta-get (:_meta result) era/meta-server-info)))
      (assoc-in [:_meta era/meta-server-info] (discover/->server-info server-info)))
    result))

(defn- remap-error [result]
  (if (and (instance? JSONRPCError result) (= parse/RESOURCE_NOT_FOUND (:code result)))
    ;; 2026-07-28 replaces -32002 with -32602
    (assoc result :code parse/INVALID_PARAMS)
    result))

(defn- finish
  "Converts a raw handler result to the modern wire result."
  [result rpc-session _meta]
  (let [server-info (mcp/server-info @rpc-session)
        client-capabilities (era/meta-get _meta era/meta-client-capabilities)]
    (-> (if (c/input-required? result)
          (input-required/input-required->result client-capabilities result)
          result)
        remap-error
        (add-result-meta server-info))))

;; --- _meta validation -------------------------------------------------------

(defn validate-meta
  "Validates the per-request _meta. Returns a JSONRPCError or nil if valid."
  ([_meta] (validate-meta _meta nil))
  ([_meta context]
   (let [version (era/meta-get _meta era/meta-protocol-version)
         caps (era/meta-get _meta era/meta-client-capabilities)]
     (cond
       (nil? version)
       (c/invalid-params (str "Missing required _meta field " era/meta-protocol-version)
                         {:missing [era/meta-protocol-version]})

       (not (and (era/modern-versions version) (era/version-enabled? context version)))
       (c/unsupported-protocol-version (era/enabled-versions context) version)

       (not (map? caps))
       (c/invalid-params (str "Missing required _meta field " era/meta-client-capabilities)
                         {:missing [era/meta-client-capabilities]})

       (and (some? (era/meta-get _meta era/meta-log-level))
            (nil? (h.logging/parse-level (era/meta-get _meta era/meta-log-level))))
       (c/invalid-params (str "Invalid " era/meta-log-level " value")
                         {:invalid [era/meta-log-level]})))))

(defn wrap-modern-request
  "Middleware for modern request handlers: validates _meta, installs the
   modern request constructor and converts the
   result to the modern wire format."
  [handler]
  (fn modern-request [context req-meta params]
    (let [_meta (:_meta params)
          error (validate-meta _meta @context)]
      (if error
        error
        (let [req-meta (assoc req-meta ::mcp/exchange-fn create-exchange)]
          (papply (handler context req-meta params) finish context _meta))))))

(defn wrap-cacheable
  "Adds ttlMs and cacheScope to complete results (CacheableResult). Defaults
   come from server-info :cache {:ttl-ms .. :scope ..}; a handler can set
   :ttlMs / :cacheScope on the result itself."
  [handler]
  (fn cacheable [context req-meta params]
    (papply (handler context req-meta params)
            (fn [result]
              (if (and (result-map? result) (= "complete" (:resultType result "complete")))
                (let [{:keys [ttl-ms scope]} (:cache (mcp/server-info @context))]
                  (cond-> result
                    (not (contains? result :ttlMs)) (assoc :ttlMs (or ttl-ms 0))
                    (not (contains? result :cacheScope)) (assoc :cacheScope (or scope "private"))))
                result)))))

(def cacheable-methods
  #{"tools/list" "prompts/list" "resources/list" "resources/read" "resources/templates/list" "server/discover"})

(defn modern-table
  "Builds the modern dispatch table from the shared (era-neutral) handlers."
  [shared]
  (-> (reduce-kv (fn [acc method [handler kind]]
                   (assoc acc method
                          (if (= :notification kind)
                            [handler :notification]
                            [(cond-> (wrap-modern-request handler)
                               (cacheable-methods method) wrap-cacheable)
                             kind])))
                 {}
                 shared)
      (assoc "server/discover" [(-> discover/discover
                                    wrap-modern-request
                                    wrap-cacheable)
                                :request]
             "subscriptions/listen" [(wrap-modern-request subscriptions/listen) :request])))
