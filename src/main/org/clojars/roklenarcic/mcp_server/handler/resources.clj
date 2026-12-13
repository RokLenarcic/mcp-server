(ns org.clojars.roklenarcic.mcp-server.handler.resources
  "This namespace handles resource-related MCP protocol operations.
  Resources represent files, data, or content that can be accessed by clients.
  This handler manages resource listing, reading, and templates. Legacy
  resource subscriptions live in legacy.handler.resources."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.util :refer [annotations->wire papply pcompose ?assoc]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn resources'
  "Retrieves the resources handler from a session.
   
   Parameters:
   - rpc-session: the session atom
   
   Returns the resources handler object or nil if not configured."
  [rpc-session]
  (let [resources (-> @rpc-session mcp/handlers :resources)]
    (log/trace "Retrieved resources handler from session:" (some? resources))
    resources))

(defn resources-list
  "Handles resources/list requests from the client.
   
   Parameters:
   - rpc-session: the session atom
   - params: request parameters containing optional :cursor for pagination
   
   Returns a list of available resources or method-not-found if resources are
   not supported."
  [rpc-session req-meta {:keys [cursor] :as params}]
  (log/debug "Client requested resource list" (when cursor (str " with cursor: " cursor)))
  (let [handlers (mcp/handlers @rpc-session)
        res (:resources handlers)]
    (cond
      res
      (do
        (log/trace "Delegating to resources handler for listing")
        (papply (res/list-resources res (common/exchange rpc-session req-meta params) cursor)
                (fn [result]
                  (cond
                    (instance? JSONRPCError result) result
                    (m/input-required? result) (c/internal-error nil "resources/list does not support input-required")
                    :else (?assoc {:resources (:resources result)}
                                  :nextCursor (:nextCursor result)
                                  :_meta (:_meta result)
                                  :ttlMs (:ttlMs result)
                                  :cacheScope (:cacheScope result))))))

      (seq (:resource-templates handlers))
      (common/paginated-list rpc-session cursor :resources [])

      :else
      (do
        (log/info "Resources list requested but resources not supported")
        ((rpc/method-not-found-handler "resources/list") rpc-session req-meta params)))))

(defn wrap-resource
  "Middleware that wraps resource access handlers with common validation.
   
   This middleware:
   1. Checks if resources are supported
   2. Validates the URI parameter
   3. Resolves the resource from the URI
   4. Calls the wrapped handler with the resolved resource:
       (handler exchange res)

   Parameters:
   - handler: the handler function to wrap
   
   Returns a wrapped handler that performs resource validation and resolution."
  [handler]
  (fn [rpc-session req-meta {:keys [uri] :as params}]
    (log/trace "Processing resource request for URI:" uri)
    (let [handlers (mcp/handlers @rpc-session)
          resources (:resources handlers)
          templates? (boolean (seq (:resource-templates handlers)))]
      (cond
        (and (nil? resources) (not templates?))
        (do
          (log/warn "Resource request but resources not supported")
          ((rpc/method-not-found-handler "resources/read") rpc-session req-meta params))

        (not (string? uri))
        (do
          (log/warn "Invalid URI parameter type:" (type uri))
          (c/invalid-params "Param 'uri' needs to be a string."))

        (nil? resources)
        (do
          (log/warn "Resource not found:" uri)
          (c/resource-not-found uri))

        :else
        (let [exchange (common/exchange rpc-session req-meta params)]
          (log/trace "Attempting to resolve resource:" uri)
          (pcompose (res/get-resource resources exchange uri)
                    (fn [res]
                      (cond
                        (instance? JSONRPCError res) res
                        (some? res)
                        (do
                          (log/trace "Resource resolved successfully, calling handler")
                          (handler exchange (cond-> res (nil? (:uri res)) (assoc :uri uri))))
                        :else
                        (do
                          (log/warn "Resource not found:" uri)
                          (c/resource-not-found uri))))))))))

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
   (if (or (instance? JSONRPCError resp) (m/input-required? resp))
     resp
     (let [envelope? (and (map? resp) (contains? resp :contents))
           items (extract-resource-items (if envelope? (:contents resp) resp))
           normalized (mapv #(content/normalize-resource req-uri % stream-limit) items)]
       (if envelope?
         (cond-> (assoc resp :contents normalized)
           (nil? (:_meta resp)) (dissoc :_meta))
         {:contents normalized})))))

(defn resources-read
  "Handles resources/read requests from the client.

   Parameters:
   - exchange: request exchange used to resolve and read the resource
   - res: resolved resource object containing :uri and :handler

   Returns the resource content or an error."
  [exchange res]
  (log/info "Reading resource:" (:uri res))
  (let [limit (some-> (common/exchange-session exchange) deref mcp/max-content-stream-bytes)]
    (-> (common/invoke exchange #((:handler res) % (:uri res)))
        (content/convert-result get-resource-result (:uri res) limit))))

(defn templates-list [rpc-session _req-meta {:keys [cursor]}]
  (log/trace "Templates list called")
  (common/paginated-list rpc-session cursor :resourceTemplates
                         (get-in @rpc-session [mcp/handlers :resource-templates])))

(defn ->resource-template
  "Converts a resource template spec to wire format. :annotations, when
   present, must be an MCP Annotations map (:audience, :priority,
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
         "resources/read" [(wrap-resource resources-read) :request]
         "resources/templates/list" [templates-list :request]))
