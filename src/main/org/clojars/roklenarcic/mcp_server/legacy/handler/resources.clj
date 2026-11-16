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
            [org.clojars.roklenarcic.mcp-server.resources :as res]))

(defn subscribe
  "Handles resources/subscribe requests from the client.

   Returns an empty result map per the MCP spec."
  [exchange res]
  (log/debug "Subscribing to resource:" (:uri res))
  (let [resources (h.resources/resources' (c/get-session exchange))]
    (res/subscribe resources exchange (:uri res))
    {}))

(defn unsubscribe
  "Handles resources/unsubscribe requests from the client.

   Returns an empty result map per the MCP spec."
  [exchange res]
  (log/debug "Unsubscribing from resource:" (:uri res))
  (let [resources (h.resources/resources' (c/get-session exchange))]
    (res/unsubscribe resources exchange (:uri res))
    {}))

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

(defn notify-changed-list [rpc-session]
  (when (::mcp/initialized? @rpc-session)
    (rpc/send-notification rpc-session "notifications/resources/list_changed" nil)))

(defn add-subscription-handlers [m]
  (assoc m
         "resources/subscribe" (h.resources/wrap-resource subscribe)
         "resources/unsubscribe" (h.resources/wrap-resource unsubscribe)))
