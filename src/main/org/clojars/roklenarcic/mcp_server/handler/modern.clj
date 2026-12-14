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
  (:import (java.util.concurrent CompletableFuture)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

;; --- request ----------------------------------------------------------------

(defn- resolve-sender [rpc-session req-meta]
  (if (contains? req-meta ::mcp/send-to-client)
    (::mcp/send-to-client req-meta)
    (::mcp/send-to-client @rpc-session)))

(defn- send-notification [sender rpc-session method params]
  (when sender
    (sender (ser/serialize (mcp/serde @rpc-session)
                           (?assoc {:jsonrpc "2.0" :method method} :params params)))
    true))

(defn create-exchange
  "Creates an MCP 2026-07-28 `core/Request`."
  [rpc-session req-meta params]
  (let [{:keys [_meta inputResponses requestState]} params
        transport-meta (delay (rpc/sanitize-transport-meta req-meta))
        req-meta-map (when (map? _meta) (delay (stringify-meta-keys _meta)))
        cancelled (when-let [^CompletableFuture fut (rpc/cancelled-future req-meta)]
                    (delay (.copy fut)))]
    (reify c/Request
      (server [_] rpc-session)
      (state [_] (:state @rpc-session))
      (transport-meta [_] @transport-meta)
      (notification-sender [_]
        (when-let [sender (resolve-sender rpc-session req-meta)]
          (fn [method notif-params]
            (send-notification sender rpc-session method notif-params))))
      (request-meta [_] (if req-meta-map @req-meta-map _meta))
      (client-spec [_]
        {:clientInfo (era/meta-get _meta era/meta-client-info)
         :capabilities (era/meta-get _meta era/meta-client-capabilities)
         :protocolVersion (era/meta-get _meta era/meta-protocol-version)})
      (input-responses [_] inputResponses)
      (request-state [_] requestState)
      (log-msg [_ level logger msg data]
        (c/log-deprecation-warning)
        (h.logging/log-locally level logger msg data)
        (let [server-level (:logging (mcp/server-info @rpc-session))]
          (when (and (h.logging/loggable? server-level level)
                     (h.logging/loggable? (h.logging/parse-level (era/meta-get _meta era/meta-log-level)) level))
            (send-notification (resolve-sender rpc-session req-meta) rpc-session
                               "notifications/message"
                               (h.logging/message-params level logger msg data)))))
      (report-progress [_ msg]
        (boolean
         (when-let [token (era/meta-get _meta :progressToken)]
           (send-notification (resolve-sender rpc-session req-meta) rpc-session
                              "notifications/progress"
                              (assoc msg :progressToken token)))))
      (cancelled-future [_]
        (when cancelled @cancelled)))))

;; --- result decoration ------------------------------------------------------

(defn- result-map? [r]
  (and (map? r) (not (instance? JSONRPCError r))))

(defn- add-result-meta* [result wire-server-info]
  (if (result-map? result)
    (cond-> result
      (not (contains? result :resultType)) (assoc :resultType "complete")
      (and wire-server-info
           (nil? (era/meta-get (:_meta result) era/meta-server-info)))
      (assoc-in [:_meta era/meta-server-info] wire-server-info))
    result))

(defn add-result-meta
  "Adds resultType and serverInfo _meta to a result map. Values already set by
   the handler win."
  [result server-info]
  (if (result-map? result)
    (add-result-meta* result (when server-info (discover/->server-info server-info)))
    result))

(defn- remap-error [result]
  (if (and (instance? JSONRPCError result) (= parse/RESOURCE_NOT_FOUND (:code result)))
    ;; 2026-07-28 replaces -32002 with -32602
    (assoc result :code parse/INVALID_PARAMS)
    result))

(defn- wire-server-info [session-map]
  (when-let [server-info (mcp/server-info session-map)]
    (let [[cached-src cached-wire] (::mcp/wire-server-info session-map)]
      (if (identical? server-info cached-src)
        cached-wire
        (discover/->server-info server-info)))))

(defn- finish
  "Converts a raw handler result to the modern wire result."
  [result rpc-session _meta]
  (let [session-map @rpc-session
        result (if (c/input-required? result)
                 (input-required/input-required->result
                  (era/meta-get _meta era/meta-client-capabilities)
                  result)
                 result)]
    (-> result
        remap-error
        (add-result-meta* (wire-server-info session-map)))))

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

       :else
       (when-some [log-level (era/meta-get _meta era/meta-log-level)]
         (when (nil? (h.logging/parse-level log-level))
           (c/invalid-params (str "Invalid " era/meta-log-level " value")
                             {:invalid [era/meta-log-level]})))))))

(defn wrap-modern-request
  "Middleware for modern request handlers: validates _meta, installs the
   modern request constructor and converts the
   result to the modern wire format."
  [handler]
  (fn modern-request [context req-meta params]
    (let [_meta (:_meta params)
          error (when-not (and (some? _meta)
                               (identical? _meta (::mcp/validated-meta req-meta)))
                  (validate-meta _meta @context))]
      (if error
        error
        (let [req-meta (assoc req-meta ::mcp/exchange-fn create-exchange)]
          (papply (handler context req-meta params) finish context _meta))))))

(defn- add-cache-headers [result context]
  (if (and (result-map? result) (= "complete" (:resultType result "complete")))
    (let [{:keys [ttl-ms scope]} (:cache (mcp/server-info @context))]
      (cond-> result
        (not (contains? result :ttlMs)) (assoc :ttlMs (or ttl-ms 0))
        (not (contains? result :cacheScope)) (assoc :cacheScope (or scope "private"))))
    result))

(defn wrap-cacheable
  "Adds ttlMs and cacheScope to complete results (CacheableResult). Defaults
   come from server-info :cache {:ttl-ms .. :scope ..}; a handler can set
   :ttlMs / :cacheScope on the result itself."
  [handler]
  (fn cacheable [context req-meta params]
    (papply (handler context req-meta params) add-cache-headers context)))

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
