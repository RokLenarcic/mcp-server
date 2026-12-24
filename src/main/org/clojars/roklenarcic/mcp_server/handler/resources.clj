(ns org.clojars.roklenarcic.mcp-server.handler.resources
  "Resource handlers. Legacy subscriptions live in `legacy.handler.resources`."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.resource-registry :as registry]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply ?assoc]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- resource-page [resources]
  (when (sequential? resources)
    (try
      (mapv validate/resource-desc! resources)
      (catch clojure.lang.ExceptionInfo _ nil))))

(defn- provider-list-result
  [{:keys [resources nextCursor _meta ttlMs cacheScope] :as result} cache-hints?]
  (cond
    (instance? JSONRPCError result) result
    (c/input-required? result) (c/internal-error "resources/list does not support input-required")

    :else
    (if-let [page (when (or (nil? nextCursor) (string? nextCursor)) (resource-page resources))]
      (cond-> (?assoc {:resources page} :nextCursor nextCursor :_meta _meta)
        cache-hints? (?assoc :ttlMs ttlMs :cacheScope cacheScope))
      (c/internal-error "Resource listing provider returned an invalid result"))))

(defn resources-list
  "Lists a page of resources. Providers with listing support own their cursors."
  [server-context req-meta {:keys [cursor] :as params}]
  (log/debug "Client requested resource list" (when cursor (str " with cursor: " cursor)))
  (let [ctx (runtime/definition server-context)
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
      (cond-> (res/list-resources provider (common/exchange server-context req-meta params) cursor)
        (get-in ctx [:handlers :resources-provider])
        (papply provider-list-result (runtime/server? server-context))))))

(defn get-resource-result
  "Normalizes a ReadResourceResult or shorthand, defaulting missing URIs to
   req-uri. Pass false for cache-hints? to omit modern cache fields."
  ([resp req-uri] (get-resource-result resp req-uri nil))
  ([resp req-uri stream-limit] (get-resource-result resp req-uri stream-limit true))
  ([resp req-uri stream-limit cache-hints?]
   (if (or (instance? JSONRPCError resp) (c/input-required? resp))
     resp
     (let [envelope? (and (map? resp) (contains? resp :contents))
           items (mc/extract-resource-items (if envelope? (:contents resp) resp))
           normalized (mapv #(content/normalize-resource req-uri % stream-limit) items)]
       (if envelope?
         (cond-> (assoc resp :contents normalized)
           (nil? (:_meta resp)) (dissoc :_meta)
           (not cache-hints?) (dissoc :ttlMs :cacheScope))
         {:contents normalized})))))

(defn- provider-read-result [resp req-uri stream-limit cache-hints?]
  (if (nil? resp)
    (do (log/warn "Resource not found:" req-uri)
        (c/resource-not-found req-uri))
    (get-resource-result resp req-uri stream-limit cache-hints?)))

(defn resources-read
  "Reads a URI from the current resource provider."
  [server-context req-meta {:keys [uri] :as params}]
  (log/trace "Processing resource read for URI:" uri)
  (let [ctx (runtime/definition server-context)
        provider (registry/provider ctx)]
    (cond
      (nil? provider)
      (c/method-not-found "resources/read")

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      :else
      (-> (common/invoke server-context req-meta params #(res/read-resource provider % uri))
          (content/convert-result provider-read-result uri (mcp/max-content-stream-bytes ctx)
                                  (runtime/server? server-context))))))

(def templates-list (common/list-handler :resource-templates))

(defn ->resource-template
  "Validates and normalizes a resource template spec to wire format. :annotations,
   when present, must be an MCP Annotations map (:audience, :priority,
   :lastModified); nil is omitted."
  [spec]
  (mc/normalize-resource-annotations "Resource template" (validate/resource-template! spec)))
