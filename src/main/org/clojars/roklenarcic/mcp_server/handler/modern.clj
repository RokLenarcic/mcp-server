(ns org.clojars.roklenarcic.mcp-server.handler.modern
  "Modern (MCP 2026-07-28) request handling.

  Every modern request carries its protocol version, client capabilities and
  client info in `params._meta`. Dispatch receives the shared server
  and request-local transport metadata. User handlers receive a `core/Request`
  exposing the server (the server cannot send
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
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [papply ?assoc]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

;; --- request ----------------------------------------------------------------

(defn- send-notification [sender rpc-session method params]
  (when sender
    (sender (ser/serialize (mcp/serde @rpc-session)
                           (?assoc {:jsonrpc "2.0" :method method} :params params)))
    true))

(defn create-exchange
  "Creates an MCP 2026-07-28 `core/Request`."
  [rpc-session req-meta params]
  (let [{:keys [_meta inputResponses requestState]} params
        base (rpc/base-request req-meta _meta)]
    (reify c/Request
      (server [_] rpc-session)
      (context [_] (:context rpc-session))
      (transport-meta [_] (rpc/-transport-meta base))
      (notification-sender [_]
        (when (runtime/sender req-meta)
          (fn [method notif-params]
            (send-notification (runtime/sender req-meta) rpc-session method notif-params))))
      (request-meta [_] (rpc/-request-meta base))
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
            (send-notification (runtime/sender req-meta) rpc-session
                               "notifications/message"
                               (h.logging/message-params level logger msg data)))))
      (report-progress [_ msg]
        (boolean
         (when-let [token (era/meta-get _meta :progressToken)]
           (send-notification (runtime/sender req-meta) rpc-session
                              "notifications/progress"
                              (assoc msg :progressToken token)))))
      (cancelled-future [_] (rpc/-cancelled-future base)))))

;; --- result decoration ------------------------------------------------------

(defn- result-map? [r]
  (and (map? r) (not (instance? JSONRPCError r))))

(defn- add-result-meta [result wire-server-info]
  (if (result-map? result)
    (cond-> result
      (not (contains? result :resultType)) (assoc :resultType "complete")
      (and wire-server-info
           (nil? (era/meta-get (:_meta result) era/meta-server-info)))
      (assoc-in [:_meta era/meta-server-info] wire-server-info))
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
        (add-result-meta (wire-server-info session-map)))))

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
                         {:missingMeta [era/meta-protocol-version]})

       (not (and (era/modern-versions version) (era/version-enabled? context version)))
       (c/unsupported-protocol-version (era/enabled-versions context) version)

       (not (map? caps))
       (c/invalid-params (str "Missing required _meta field " era/meta-client-capabilities)
                         {:missingMeta [era/meta-client-capabilities]})

       :else
       (when-some [log-level (era/meta-get _meta era/meta-log-level)]
         (when (nil? (h.logging/parse-level log-level))
           (c/invalid-params (str "Invalid " era/meta-log-level " value")
                             {:invalidMeta [era/meta-log-level]})))))))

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

(defn- add-cache-hints [result ttl-ms scope]
  (if (and (result-map? result) (= "complete" (:resultType result "complete")))
    (cond-> result
      (not (contains? result :ttlMs)) (assoc :ttlMs ttl-ms)
      (not (contains? result :cacheScope)) (assoc :cacheScope scope))
    result))

(defn- wrap-cacheable [handler method opts]
  (util/check-unknown-keys! opts #{:ttl-ms :scope} (str ":cache-by-method " method))
  (let [{:keys [ttl-ms scope] :or {ttl-ms 0 scope "private"}} opts]
    (when-not (and (integer? ttl-ms) (<= 0 ttl-ms))
      (throw (ex-info (str method " :ttl-ms must be a non-negative integer in milliseconds")
                      {:method method :ttl-ms ttl-ms})))
    (when-not (#{"public" "private"} scope)
      (throw (ex-info (str method " :scope must be \"public\" or \"private\"")
                      {:method method :scope scope})))
    (fn cacheable [context req-meta params]
      (papply (handler context req-meta params) add-cache-hints ttl-ms scope))))

(def cacheable-methods
  #{"tools/list" "prompts/list" "resources/list" "resources/read" "resources/templates/list" "server/discover"})

(defn modern-table
  "Builds the modern dispatch table from the shared (era-neutral) handlers."
  ([shared] (modern-table shared {}))
  ([shared cache-by-method]
   (util/check-unknown-keys! cache-by-method cacheable-methods ":cache-by-method")
   (reduce-kv
    (fn [acc method [handler kind :as entry]]
      (assoc acc method
             (if (= :notification kind)
               entry
               [(cond-> (wrap-modern-request handler)
                  (cacheable-methods method) (wrap-cacheable method (get cache-by-method method {})))
                kind])))
    {}
    (assoc shared
           "server/discover" [discover/discover :request]
           "subscriptions/listen" [subscriptions/listen :request]))))
