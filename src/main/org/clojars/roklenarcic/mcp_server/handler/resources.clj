(ns org.clojars.roklenarcic.mcp-server.handler.resources
  "Resource handlers. Legacy subscriptions live in `legacy.handler.resources`."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.resource-registry :as registry]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- valid-cache-hints? [ttl-ms scope]
  (and (or (nil? ttl-ms) (and (integer? ttl-ms) (<= 0 ttl-ms)))
       (or (nil? scope) (#{"public" "private"} scope))))

(defn- resource-page [{:keys [resources nextCursor _meta ttlMs cacheScope] :as result} cache-hints?]
  (when (and (sequential? resources)
             (or (nil? nextCursor) (string? nextCursor))
             (or (nil? _meta) (map? _meta))
             (valid-cache-hints? ttlMs cacheScope))
    (try
      (let [page (mapv #(mc/normalize-resource-annotations "Resource" (validate/resource-desc! %)) resources)]
        (cond-> (validate/omit-nil-fields (assoc result :resources page) [:nextCursor :_meta :ttlMs :cacheScope])
          (not cache-hints?) (dissoc :ttlMs :cacheScope)))
      (catch clojure.lang.ExceptionInfo _ nil))))

(defn- provider-list-result [result cache-hints?]
  (cond
    (instance? JSONRPCError result) result
    (c/input-required? result) (c/internal-error "resources/list does not support input-required")
    :else (or (when (map? result) (resource-page result cache-hints?))
              (c/internal-error "Resource listing provider returned an invalid result"))))

(defn resources-list
  "Lists a page of resources. Providers with listing support own their cursors."
  [{:keys [server] :as request} {:keys [cursor] :as params}]
  (log/debug "Client requested resource list" (when cursor (str " with cursor: " cursor)))
  (let [ctx @server
        provider (registry/provider ctx)]
    (cond
      (nil? provider)
      (c/method-not-found "resources/list")

      (and (some? cursor) (not (string? cursor)))
      (c/invalid-params "Invalid cursor")

      (not (res/listable? provider))
      (if (some? cursor) (c/invalid-params "Invalid cursor") {:resources []})

      :else
      ;; Static descriptors were validated at registration. Reuse their cached wire vector.
      (cond-> (res/list-resources provider (common/exchange request params) cursor)
        (get-in ctx [:handlers :resources-provider])
        (papply provider-list-result (nil? (:session request)))))))

(defn- read-envelope [{:keys [ttlMs cacheScope] :as resp} cache-hints?]
  (when (and cache-hints? (not (valid-cache-hints? ttlMs cacheScope)))
    (throw (ex-info "Resource read result contains invalid cache hints" {})))
  (cond-> (mc/normalize-result-meta "Resource" resp)
    (or (not cache-hints?) (nil? ttlMs)) (dissoc :ttlMs)
    (or (not cache-hints?) (nil? cacheScope)) (dissoc :cacheScope)))

(defn get-resource-result
  "Normalizes a ReadResourceResult or shorthand, defaulting missing URIs to
   req-uri. Pass false for cache-hints? to omit modern cache fields."
  ([resp req-uri] (get-resource-result resp req-uri nil))
  ([resp req-uri stream-limit] (get-resource-result resp req-uri stream-limit true))
  ([resp req-uri stream-limit cache-hints?]
   (if (or (instance? JSONRPCError resp) (c/input-required? resp))
     resp
     (let [envelope (when (and (map? resp) (contains? resp :contents))
                      (read-envelope resp cache-hints?))
           items (mc/extract-resource-items (if envelope (:contents envelope) resp))
           normalized (mapv #(content/normalize-resource req-uri % stream-limit) items)]
       (assoc (or envelope {}) :contents normalized)))))

(defn- provider-read-result [resp req-uri stream-limit cache-hints?]
  (if (nil? resp)
    (do (log/warn "Resource not found:" req-uri)
        (c/resource-not-found req-uri))
    (get-resource-result resp req-uri stream-limit cache-hints?)))

(defn resources-read
  "Reads a URI from the current resource provider."
  [{:keys [server] :as request} {:keys [uri] :as params}]
  (log/trace "Processing resource read for URI:" uri)
  (let [ctx @server
        provider (registry/provider ctx)]
    (cond
      (nil? provider)
      (c/method-not-found "resources/read")

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      (str/blank? uri)
      (c/invalid-params "Param 'uri' must not be blank.")

      :else
      (-> (common/invoke request params res/read-resource provider uri)
          (content/convert-result (:lifecycle request) provider-read-result uri (mcp/max-content-stream-bytes ctx)
                                  (nil? (:session request)))))))

(defn templates-list [{:keys [server]} {:keys [cursor]}]
  (let [ctx @server]
    (if (registry/provider ctx)
      (common/paginated-handler-list ctx :resource-templates cursor)
      (c/method-not-found "resources/templates/list"))))

(defn ->resource-template
  "Validates and normalizes a resource template spec to wire format. :annotations,
   when present, must be an MCP Annotations map (:audience, :priority,
   :lastModified); nil is omitted."
  [spec]
  (mc/normalize-resource-annotations "Resource template" (validate/resource-template! spec)))
