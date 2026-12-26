(ns org.clojars.roklenarcic.mcp-server.handler.modern
  "Modern (MCP 2026-07-28) request handling.

  Every modern request carries its protocol version, client capabilities and
  client info in `params._meta`. The dispatch request carries the shared server
  and transport metadata. User handlers receive a `core/Request`
  exposing the server (the server cannot send
  requests to the client; handlers return `core/input-required` instead).

  This namespace builds the modern dispatch table. Its middleware validates
  `_meta` and retry fields and decorates results (resultType, serverInfo,
  cache hints)."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.input-required :as input-required]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

;; --- result decoration ------------------------------------------------------

(defn- result-map? [r]
  (and (map? r) (not (instance? JSONRPCError r)) (not= "2.0" (:jsonrpc r))))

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

(defn- required-meta-error [_meta field type-description]
  (if (era/meta-contains? _meta field)
    (c/invalid-params (str field " must be " type-description) {:invalidMeta [field]})
    (c/invalid-params (str "Missing required _meta field " field) {:missingMeta [field]})))

(defn validate-meta
  "Validates the per-request _meta. Returns a JSONRPCError or nil if valid."
  ([_meta] (validate-meta _meta nil))
  ([_meta context]
   (let [version (era/meta-get _meta era/meta-protocol-version)
         caps (era/meta-get _meta era/meta-client-capabilities)]
     (cond
       (nil? version)
       (required-meta-error _meta era/meta-protocol-version "a string")

       (not (and (era/modern-versions version) (era/version-enabled? context version)))
       (c/unsupported-protocol-version (era/enabled-versions context) version)

       (not (map? caps))
       (required-meta-error _meta era/meta-client-capabilities "an object")

       (and (era/meta-contains? _meta era/meta-client-info)
            (not (era/valid-client-info? (era/meta-get _meta era/meta-client-info))))
       (c/invalid-params (str era/meta-client-info " must be an object with string 'name' and 'version'")
                         {:invalidMeta [era/meta-client-info]})

       :else
       (or (era/progress-token-error _meta)
           (when-some [log-level (era/meta-get _meta era/meta-log-level)]
             (when (nil? (h.logging/parse-level log-level))
               (c/invalid-params (str "Invalid " era/meta-log-level " value")
                                 {:invalidMeta [era/meta-log-level]}))))))))

(defn wrap-modern-request
  "Validates _meta, inputResponses and requestState before invoking the handler
   and converts the result to the modern wire format."
  [handler]
  (fn modern-request [{:keys [server] :as request} params]
    (let [_meta (:_meta params)]
      (or (when-not (and (some? _meta)
                         (identical? _meta (::mcp/validated-meta request)))
            (validate-meta _meta @server))
          (input-required/retry-params-error (:inputResponses params) (:requestState params))
          (papply (handler request params) finish server _meta)))))

(defn- add-cache-hints [result ttl-ms scope]
  (if (and (result-map? result) (= "complete" (:resultType result "complete")))
    (cond-> result
      (nil? (:ttlMs result)) (assoc :ttlMs ttl-ms)
      (nil? (:cacheScope result)) (assoc :cacheScope scope))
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
    (fn cacheable [request params]
      (papply (handler request params) add-cache-hints ttl-ms scope))))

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
