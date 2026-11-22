(ns org.clojars.roklenarcic.mcp-server.handler.resources
  "This namespace handles resource-related MCP protocol operations.
  Resources represent files, data, or content that can be accessed by clients.
  This handler manages resource listing, reading, and templates. Legacy
  resource subscriptions live in legacy.handler.resources."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply to-role-list ?assoc]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn resources'
  "Retrieves the resources handler from a session.
   
   Parameters:
   - rpc-session: the session atom
   
   Returns the resources handler object or nil if not configured."
  [rpc-session]
  (let [resources (-> @rpc-session ::mcp/handlers :resources)]
    (log/trace "Retrieved resources handler from session:" (some? resources))
    resources))

(defn resources-list
  "Handles resources/list requests from the client.
   
   Parameters:
   - rpc-session: the session atom
   - params: request parameters containing optional :cursor for pagination
   
   Returns a list of available resources or an error if resources not supported."
  [rpc-session req-meta {:keys [cursor] :as params}]
  (log/debug "Client requested resource list" (when cursor (str " with cursor: " cursor)))

  (if-let [res (resources' rpc-session)]
    (do
      (log/trace "Delegating to resources handler for listing")
      (let [result (res/list-resources res (common/exchange rpc-session req-meta params) cursor)]
        (if (instance? JSONRPCError result)
          result
          (?assoc {:resources (:resources result)} :nextCursor (:nextCursor result)))))
    (do
      (log/info "Resources list requested but resources not supported")
      (c/invalid-params "Resources are not supported"))))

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

    (if-let [resources (resources' rpc-session)]
      (if (string? uri)
        (let [exchange (common/exchange rpc-session req-meta params)]
          (log/trace "Attempting to resolve resource:" uri)
          (if-let [res (res/get-resource resources exchange uri)]
            (do
              (log/trace "Resource resolved successfully, calling handler")
              (handler exchange res))
            (do
              (log/warn "Resource not found:" uri)
              (c/resource-not-found uri))))
        (do
          (log/warn "Invalid URI parameter type:" (type uri))
          (c/invalid-params "Param 'uri' needs to be a string.")))
      (do
        (log/warn "Resource request but resources not supported")
        (c/invalid-params "Resources are not supported")))))

(defn get-resource-result
  "Converts a resource read result to MCP wire format.

   Parameters:
   - resp: resource read result. May be a JSONRPCError, a
     ResourceReadResult wrapper (carries :_meta), a ResourceContents object,
     or a collection of ResourceContents objects.
   - req-uri: the URI that was requested

   Returns a map in MCP resource response format with :contents and
   optional :_meta keys."
  [resp req-uri]
  (cond
    (or (instance? JSONRPCError resp) (m/input-required? resp)) resp

    (satisfies? p/ResourceReadResult resp)
    (let [contents (p/-read-contents resp)
          contents (if (satisfies? p/ResourceContents contents) [contents] contents)]
      (-> {:contents (mapv #(content/proto->resource req-uri %) contents)}
          (?assoc :_meta (p/-read-meta resp))))

    :else
    {:contents (mapv #(content/proto->resource req-uri %)
                     (if (satisfies? p/ResourceContents resp) [resp] resp))}))

(defn resources-read
  "Handles resources/read requests from the client.

   Parameters:
   - exchange: request exchange used to resolve and read the resource
   - res: resolved resource object containing :uri and :handler

   Returns the resource content or an error."
  [exchange res]
  (log/info "Reading resource:" (:uri res))
  (-> (common/invoke exchange #((:handler res) % (:uri res)))
      (papply get-resource-result (:uri res))))

(defn templates-list [rpc-session req-meta {:keys [cursor] :as _params}]
  (log/trace "Templates list called")
  (let [templates (get-in @rpc-session [::mcp/handlers :resource-templates])]
    (if templates
      (let [page-size (::mcp/page-size @rpc-session)
            sorted    (sort-by :name templates)
            {:keys [items nextCursor]} (pagination/paginate sorted :name cursor page-size)]
        (?assoc {:resourceTemplates items} :nextCursor nextCursor))
      {:resourceTemplates []})))

(defn ->resource-template [all]
  (-> all
      (update :annotations (fn [annotations]
                             (when annotations
                               (log/debug "Processing" (count annotations) "template annotations")
                               (mapv #(update % :audience to-role-list) annotations))))))

(defn add-resources-handlers
  "Adds resource-related handlers to the dispatch table.

   Parameters:
   - m: existing dispatch table map

   Returns the dispatch table with resource handlers added."
  [m]
  (assoc m
         "resources/list" resources-list
         "resources/read" (wrap-resource resources-read)
         "resources/templates/list" templates-list))
