(ns org.clojars.roklenarcic.mcp-server.legacy.handler.resources
  "Resource subscriptions for legacy sessions (resources/subscribe,
  resources/unsubscribe and session-targeted notifications).

  MCP 2026-07-28 replaces these with subscriptions/listen."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- subscription-result [result]
  (if (instance? JSONRPCError result) result {}))

(defn- subscription-mode
  "Returns :provider (with the provider), :static (with static resources map),
   or nil when legacy subscriptions are not supported."
  [session-val allow-empty-static?]
  (let [{:keys [resources-provider resources]} (mcp/handlers session-val)]
    (cond
      resources-provider
      (when (legacy/legacy-subscriptions-supported? resources-provider)
        [:provider resources-provider])

      (or (seq resources)
          (and allow-empty-static?
               (or (contains? (mcp/handlers session-val) :resources)
                   (seq (::mcp/resource-subscriptions session-val)))))
      [:static resources]

      :else nil)))

(defn subscribe-request
  "Handles resources/subscribe requests from the client.

   Returns an empty result map per the MCP spec. Method not found when resource
   subscriptions are not supported, invalid params when the uri is not a string,
   and resource not found when the resource does not exist."
  [rpc-session req-meta {:keys [uri] :as params}]
  (let [[mode target] (subscription-mode @rpc-session false)]
    (cond
      (nil? mode)
      ((rpc/method-not-found-handler "resources/subscribe") rpc-session req-meta params)

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      (= :provider mode)
      (do (log/debug "Subscribing to resource via provider:" uri)
          (papply (legacy/subscribe target (legacy/create-req-session rpc-session req-meta params) uri)
                  subscription-result))

      (contains? target uri)
      (do (log/debug "Subscribing to static resource:" uri)
          (swap! rpc-session update ::mcp/resource-subscriptions (fnil conj #{}) uri)
          {})

      :else
      (do (log/warn "Resource not found:" uri)
          (c/resource-not-found uri)))))

(defn unsubscribe-request
  "Handles resources/unsubscribe requests from the client.

   Returns an empty result map per the MCP spec. A client can drop a
   subscription even after the static resource has been removed.
   Method not found when resource subscriptions are not supported."
  [rpc-session req-meta {:keys [uri] :as params}]
  (let [[mode target] (subscription-mode @rpc-session true)]
    (cond
      (nil? mode)
      ((rpc/method-not-found-handler "resources/unsubscribe") rpc-session req-meta params)

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      (= :provider mode)
      (do (log/debug "Unsubscribing from resource via provider:" uri)
          (papply (legacy/unsubscribe target (legacy/create-req-session rpc-session req-meta params) uri)
                  subscription-result))

      :else
      (do (log/debug "Unsubscribing from static resource:" uri)
          (swap! rpc-session update ::mcp/resource-subscriptions disj uri)
          {}))))

(defn notify-changed
  "Notifies the client that a resource has changed, if subscriptions are enabled
   and the client has subscribed to this URI.

   Parameters:
   - rpc-session: the legacy session atom
   - uri: URI of the resource that changed"
  [rpc-session uri]
  (let [s @rpc-session]
    (when (::mcp/initialized? s)
      (let [provider (get-in s [mcp/handlers :resources-provider])
            subscribed? (if provider
                          (and (legacy/legacy-subscriptions-supported? provider)
                               (legacy/subscribed? provider (legacy/create-req-session rpc-session nil nil) uri))
                          (contains? (::mcp/resource-subscriptions s) uri))]
        (when subscribed?
          (log/debug "Sending resource change notification for:" uri)
          (rpc/send-notification rpc-session "notifications/resources/updated" {:uri uri}))))))

(defn notify-changed-list
  "Notifies the client that the resource list changed, when the session is
   initialized and the resource provider (or built-in static resources) supports
   list change notifications."
  [rpc-session]
  (let [s @rpc-session
        {:keys [resources-provider resources resource-templates]} (mcp/handlers s)]
    (when (and (::mcp/initialized? s)
               (if resources-provider
                 (res/list-changed-supported? resources-provider)
                 (boolean (or (seq resources) (seq resource-templates) (contains? (mcp/handlers s) :resources)))))
      (rpc/send-notification rpc-session "notifications/resources/list_changed" nil))))

(defn add-subscription-handlers [m]
  (assoc m
         "resources/subscribe" [subscribe-request :request]
         "resources/unsubscribe" [unsubscribe-request :request]))
