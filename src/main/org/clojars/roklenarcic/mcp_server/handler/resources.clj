(ns org.clojars.roklenarcic.mcp-server.handler.resources
  "This namespace handles resource-related MCP protocol operations.
  Resources represent files, data, or content that can be accessed by clients
  through URIs. Supports both built-in static resources (registered with
  `server/add-resource`) and custom dynamic providers (registered with
  `server/set-resources-provider`). Legacy resource subscriptions live in
  `legacy.handler.resources`."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply ?assoc]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- provider-list-result
  [{:keys [resources nextCursor _meta ttlMs cacheScope] :as result} cache-hints?]
  (cond
    (instance? JSONRPCError result) result
    (c/input-required? result) (c/internal-error "resources/list does not support input-required")

    (not (and (sequential? resources)
              (every? map? resources)
              (or (nil? nextCursor) (string? nextCursor))))
    (c/internal-error "Resource listing provider returned an invalid result")

    :else
    (cond-> (?assoc {:resources resources} :nextCursor nextCursor :_meta _meta)
      cache-hints? (?assoc :ttlMs ttlMs :cacheScope cacheScope))))

(defn- empty-resources-page [ctx cursor]
  (let [res (pagination/paginate [] :uri cursor (mcp/page-size ctx))]
    (if (instance? JSONRPCError res) res {:resources []})))

(defn resources-list
  "Handles resources/list requests from the client.

   Parameters:
   - server-context: the shared server or legacy session
   - params: request parameters containing optional :cursor for pagination

   Returns a list of available resources or method-not-found if resources are
   not supported."
  [server-context req-meta {:keys [cursor] :as params}]
  (log/debug "Client requested resource list" (when cursor (str " with cursor: " cursor)))
  (let [ctx (runtime/definition server-context)
        {:keys [resources-provider resources resource-templates]} (:handlers ctx)]
    (cond
      (and resources-provider (res/listable? resources-provider))
      (if (and (some? cursor) (not (string? cursor)))
        (c/invalid-params "Invalid cursor")
        (do
          (log/trace "Delegating to resources provider for listing")
          (papply (res/list-resources resources-provider
                                      (common/exchange server-context req-meta params)
                                      cursor)
                  provider-list-result (runtime/server? server-context))))

      resources-provider
      (empty-resources-page ctx cursor)

      (or (seq resources) (seq resource-templates))
      (common/paginated-handler-list ctx :resources cursor :resources)

      :else
      (do
        (log/info "Resources list requested but resources not supported")
        (c/method-not-found "resources/list")))))

(defn get-resource-result
  "Converts a resource read result to outbound MCP wire format.

   Parameters:
   - resp: resource read result. May be a JSONRPCError, InputRequired, a plain
     ReadResourceResult map (with :contents and optional :_meta), a resource
     contents map, a String/byte[]/InputStream, or a collection of them.
   - req-uri: the URI that was requested

   Returns a map in MCP resource response format with :contents and optional
   :_meta keys. Pass false for cache-hints? to omit modern cache fields."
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
  "Handles resources/read requests from the client.

   Parameters:
   - server-context: the shared server or legacy session
   - params: request parameters containing :uri

   Returns the resource content or an error."
  [server-context req-meta {:keys [uri] :as params}]
  (log/trace "Processing resource read for URI:" uri)
  (let [ctx (runtime/definition server-context)
        {:keys [resources-provider resources resource-templates]} (:handlers ctx)
        limit (mcp/max-content-stream-bytes ctx)
        cache-hints? (runtime/server? server-context)]
    (cond
      (and (nil? resources-provider) (empty? resources) (empty? resource-templates))
      (do
        (log/warn "Resource request but resources not supported")
        (c/method-not-found "resources/read"))

      (not (string? uri))
      (do
        (log/warn "Invalid URI parameter type:" (type uri))
        (c/invalid-params "Param 'uri' needs to be a string."))

      resources-provider
      (do
        (log/info "Reading resource via provider:" uri)
        (-> (common/invoke server-context req-meta params #(res/read-resource resources-provider % uri))
            (content/convert-result provider-read-result uri limit cache-hints?)))

      :else
      (if-let [spec (get resources uri)]
        (do
          (log/info "Reading static resource:" uri)
          (-> (common/invoke server-context req-meta params #((:handler spec) % {:uri uri}))
              (content/convert-result get-resource-result uri limit cache-hints?)))
        (do
          (log/warn "Resource not found:" uri)
          (c/resource-not-found uri))))))

(defn templates-list [server-context _req-meta {:keys [cursor]}]
  (log/trace "Templates list called")
  (common/paginated-handler-list (runtime/definition server-context) :resource-templates cursor :resourceTemplates))

(defn ->resource-template
  "Validates and normalizes a resource template spec to wire format. :annotations,
   when present, must be an MCP Annotations map (:audience, :priority,
   :lastModified); nil is omitted."
  [spec]
  (mc/normalize-resource-annotations "Resource template" (validate/resource-template! spec)))

(defn add-resources-handlers
  "Adds resource-related handlers to the dispatch table.

   Parameters:
   - m: existing dispatch table map

   Returns the dispatch table with resource handlers added."
  [m]
  (assoc m
         "resources/list" [resources-list :request]
         "resources/read" [resources-read :request]
         "resources/templates/list" [templates-list :request]))
