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
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.util :refer [annotations->wire papply ?assoc]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- paginate-static-resources [context-val cursor static-resources]
  (let [page-size (mcp/page-size context-val)
        descriptors (sort-by :uri (mapv #(dissoc % :handler) (vals static-resources)))
        result (pagination/paginate descriptors :uri cursor page-size)]
    (if (instance? JSONRPCError result)
      result
      (?assoc {:resources (:items result)} :nextCursor (:nextCursor result)))))

(defn resources-list
  "Handles resources/list requests from the client.

   Parameters:
   - server-context: the server context (or legacy session) atom
   - params: request parameters containing optional :cursor for pagination

   Returns a list of available resources or method-not-found if resources are
   not supported."
  [server-context req-meta {:keys [cursor] :as params}]
  (log/debug "Client requested resource list" (when cursor (str " with cursor: " cursor)))
  (let [ctx @server-context
        {:keys [resources-provider resources resource-templates]} (mcp/handlers ctx)]
    (cond
      resources-provider
      (if (res/listable? resources-provider)
        (do
          (log/trace "Delegating to resources provider for listing")
          (papply (res/list-resources resources-provider
                                      (common/exchange server-context req-meta params)
                                      cursor)
                  (fn [result]
                    (cond
                      (instance? JSONRPCError result) result
                      (c/input-required? result) (c/internal-error nil "resources/list does not support input-required")
                      :else (?assoc {:resources (:resources result)}
                                    :nextCursor (:nextCursor result)
                                    :_meta (:_meta result)
                                    :ttlMs (:ttlMs result)
                                    :cacheScope (:cacheScope result))))))
        (common/paginated-list server-context cursor :resources []))

      (seq resources)
      (paginate-static-resources ctx cursor resources)

      (seq resource-templates)
      (common/paginated-list server-context cursor :resources [])

      :else
      (do
        (log/info "Resources list requested but resources not supported")
        ((rpc/method-not-found-handler "resources/list") server-context req-meta params)))))

(defn- resource-item? [x]
  (or (mc/resource-contents-map? x)
      (string? x)
      (mc/binary-body? x)))

(defn- extract-resource-items [contents]
  (cond
    (resource-item? contents) [contents]
    (and (coll? contents) (not (mc/map-like? contents))) contents
    :else (throw (ex-info "Resource read contents must be a resource contents map, string, binary data, or collection of them"
                          {:type (type contents)}))))

(defn get-resource-result
  "Converts a resource read result to outbound MCP wire format.

   Parameters:
   - resp: resource read result. May be a JSONRPCError, InputRequired, a plain
     ReadResourceResult map (with :contents and optional :_meta), a resource
     contents map, a String/byte[]/InputStream, or a collection of them.
   - req-uri: the URI that was requested

   Returns a map in MCP resource response format with :contents and
   optional :_meta keys."
  ([resp req-uri] (get-resource-result resp req-uri nil))
  ([resp req-uri stream-limit]
   (if (or (instance? JSONRPCError resp) (c/input-required? resp))
     resp
     (let [envelope? (and (map? resp) (contains? resp :contents))
           items (extract-resource-items (if envelope? (:contents resp) resp))
           normalized (mapv #(content/normalize-resource req-uri % stream-limit) items)]
       (if envelope?
         (cond-> (assoc resp :contents normalized)
           (nil? (:_meta resp)) (dissoc :_meta))
         {:contents normalized})))))

(defn- provider-read-result [resp req-uri stream-limit]
  (if (nil? resp)
    (do (log/warn "Resource not found:" req-uri)
        (c/resource-not-found req-uri))
    (get-resource-result resp req-uri stream-limit)))

(defn resources-read
  "Handles resources/read requests from the client.

   Parameters:
   - server-context: the server context (or legacy session) atom
   - params: request parameters containing :uri

   Returns the resource content or an error."
  [server-context req-meta {:keys [uri] :as params}]
  (log/trace "Processing resource read for URI:" uri)
  (let [ctx @server-context
        {:keys [resources-provider resources resource-templates]} (mcp/handlers ctx)
        limit (mcp/max-content-stream-bytes ctx)]
    (cond
      (and (nil? resources-provider) (empty? resources) (empty? resource-templates))
      (do
        (log/warn "Resource request but resources not supported")
        ((rpc/method-not-found-handler "resources/read") server-context req-meta params))

      (not (string? uri))
      (do
        (log/warn "Invalid URI parameter type:" (type uri))
        (c/invalid-params "Param 'uri' needs to be a string."))

      resources-provider
      (do
        (log/info "Reading resource via provider:" uri)
        (-> (common/invoke server-context req-meta params #(res/read-resource resources-provider % uri))
            (content/convert-result provider-read-result uri limit)))

      :else
      (if-let [spec (get resources uri)]
        (do
          (log/info "Reading static resource:" uri)
          (-> (common/invoke server-context req-meta params #((:handler spec) % {:uri uri}))
              (content/convert-result get-resource-result uri limit)))
        (do
          (log/warn "Resource not found:" uri)
          (c/resource-not-found uri))))))

(defn templates-list [server-context _req-meta {:keys [cursor]}]
  (log/trace "Templates list called")
  (common/paginated-list server-context cursor :resourceTemplates
                         (vals (get-in @server-context [mcp/handlers :resource-templates]))))

(defn ->resource-template
  "Validates and normalizes a resource template spec to wire format. :annotations,
   when present, must be an MCP Annotations map (:audience, :priority,
   :lastModified); nil is omitted."
  [all]
  (let [annotations (:annotations all)]
    (when (and (some? annotations) (not (map? annotations)))
      (throw (ex-info "Resource template :annotations must be a map or nil"
                      {:annotations annotations})))
    (cond-> (dissoc all :annotations)
      (some? annotations) (assoc :annotations (annotations->wire annotations)))))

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
