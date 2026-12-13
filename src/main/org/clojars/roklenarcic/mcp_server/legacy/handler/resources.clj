(ns org.clojars.roklenarcic.mcp-server.legacy.handler.resources
  "Resource subscriptions for legacy sessions (resources/subscribe,
  resources/unsubscribe and session-targeted notifications).

  MCP 2026-07-28 replaces these with subscriptions/listen."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as h.resources]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply pcompose]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- subscription-resources
  "The session's resource provider when it supports subscriptions, else nil."
  [rpc-session]
  (let [resources (h.resources/resources' rpc-session)]
    (when (and resources (res/supports-subscriptions? resources))
      resources)))

(defn- subscription-result [result]
  (if (instance? JSONRPCError result) result {}))

(defn subscribe-request
  "Handles resources/subscribe requests from the client.

   Returns an empty result map per the MCP spec. Method not found when the
   resource provider does not support subscriptions, invalid params when the
   uri is not a string, and resource not found when the resource does not exist."
  [rpc-session req-meta {:keys [uri] :as params}]
  (let [resources (subscription-resources rpc-session)]
    (cond
      (nil? resources)
      ((rpc/method-not-found-handler "resources/subscribe") rpc-session req-meta params)

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      :else
      (let [exchange (client/create-req-session rpc-session req-meta params)]
        (pcompose (res/get-resource resources exchange uri)
                  (fn [res]
                    (cond
                      (instance? JSONRPCError res) res
                      (some? res)
                      (do (log/debug "Subscribing to resource:" uri)
                          (papply (res/subscribe resources exchange uri) subscription-result))
                      :else
                      (do (log/warn "Resource not found:" uri)
                          (c/resource-not-found uri)))))))))

(defn unsubscribe-request
  "Handles resources/unsubscribe requests from the client.

   Returns an empty result map per the MCP spec. The resource is not looked up,
   so a client can drop a subscription after the resource has been removed.
   Method not found when the resource provider does not support subscriptions."
  [rpc-session req-meta {:keys [uri] :as params}]
  (let [resources (subscription-resources rpc-session)]
    (cond
      (nil? resources)
      ((rpc/method-not-found-handler "resources/unsubscribe") rpc-session req-meta params)

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      :else
      (do (log/debug "Unsubscribing from resource:" uri)
          (papply (res/unsubscribe resources (client/create-req-session rpc-session req-meta params) uri)
                  subscription-result)))))

(defn notify-changed
  "Notifies the client that a resource has changed, if subscriptions are enabled
   and the client has subscribed to this URI.

   Parameters:
   - rpc-session: the session atom
   - uri: URI of the resource that changed"
  [rpc-session uri]
  (let [resources (h.resources/resources' rpc-session)
        exchange (client/create-req-session rpc-session nil nil)]
    (when (and resources
               (res/supports-subscriptions? resources)
               (::mcp/initialized? @rpc-session)
               (res/subscribed? resources exchange uri))
      (log/debug "Sending resource change notification for:" uri)
      (rpc/send-notification (c/get-session exchange) "notifications/resources/updated" {:uri uri}))))

(defn notify-changed-list
  "Notifies the client that the resource list changed, when the session is
   initialized and the resource provider supports list change notifications."
  [rpc-session]
  (when (and (::mcp/initialized? @rpc-session)
             (some-> (h.resources/resources' rpc-session) res/supports-list-changed?))
    (rpc/send-notification rpc-session "notifications/resources/list_changed" nil)))

(defn add-subscription-handlers [m]
  (assoc m
         "resources/subscribe" [subscribe-request :request]
         "resources/unsubscribe" [unsubscribe-request :request]))
