(ns org.clojars.roklenarcic.mcp-server.legacy.handler.resources
  "Resource subscriptions for legacy sessions (resources/subscribe,
  resources/unsubscribe and session-targeted notifications).

  MCP 2026-07-28 replaces these with subscriptions/listen."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- subscription-result [result]
  (if (instance? JSONRPCError result) result {}))

(defn- subscription-mode
  "Returns :provider (with the provider), :static (with static resources map),
   or nil when legacy subscriptions are not supported."
  [session allow-empty-static?]
  (let [{:keys [resources-provider resources] :as handlers} (:handlers (runtime/definition session))]
    (cond
      resources-provider
      (when (legacy/legacy-subscriptions-supported? resources-provider)
        [:provider resources-provider])

      (or (seq resources)
          (and allow-empty-static?
               (or (contains? handlers :resources)
                   (seq (::mcp/resource-subscriptions @session)))))
      [:static resources]

      :else nil)))

(defn- handle-subscription
  [rpc-session req-meta {:keys [uri] :as params} method allow-empty-static? provider-fn static-fn]
  (let [[mode target] (subscription-mode rpc-session allow-empty-static?)]
    (cond
      (nil? mode)
      (c/method-not-found method)

      (not (string? uri))
      (c/invalid-params "Param 'uri' needs to be a string.")

      (= :provider mode)
      (do (log/debug method "via provider:" uri)
          (papply (common/invoke rpc-session req-meta params #(provider-fn target % uri))
                  subscription-result))

      :else
      (static-fn rpc-session target uri))))

(defn subscribe-request
  "Handles resources/subscribe requests from the client.

   Returns an empty result map per the MCP spec. Method not found when resource
   subscriptions are not supported, invalid params when the uri is not a string,
   and resource not found when the resource does not exist."
  [rpc-session req-meta params]
  (handle-subscription
   rpc-session req-meta params "resources/subscribe" false legacy/subscribe
   (fn [session resources uri]
     (if (contains? resources uri)
       (do (log/debug "Subscribing to static resource:" uri)
           (swap! session update ::mcp/resource-subscriptions (fnil conj #{}) uri)
           {})
       (do (log/warn "Resource not found:" uri)
           (c/resource-not-found uri))))))

(defn unsubscribe-request
  "Handles resources/unsubscribe requests from the client.

   Returns an empty result map per the MCP spec. A client can drop a
   subscription even after the static resource has been removed.
   Method not found when resource subscriptions are not supported."
  [rpc-session req-meta params]
  (handle-subscription
   rpc-session req-meta params "resources/unsubscribe" true legacy/unsubscribe
   (fn [session _ uri]
     (log/debug "Unsubscribing from static resource:" uri)
     (swap! session update ::mcp/resource-subscriptions disj uri)
     {})))

(defn notify-changed
  "Notifies the client that a resource has changed, if subscriptions are enabled
   and the client has subscribed to this URI.

   Parameters:
   - rpc-session: the legacy session atom
   - uri: URI of the resource that changed"
  [rpc-session uri]
  (let [s @rpc-session]
    (when (::mcp/initialized? s)
      (let [provider (get-in (runtime/definition rpc-session) [:handlers :resources-provider])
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
  (let [{:keys [resources-provider] :as handlers} (:handlers (runtime/definition rpc-session))]
    (when (and (::mcp/initialized? @rpc-session)
               (if resources-provider
                 (res/list-changed-supported? resources-provider)
                 (or (contains? handlers :resources) (contains? handlers :resource-templates))))
      (rpc/send-notification rpc-session "notifications/resources/list_changed" nil))))

(defn add-subscription-handlers [m]
  (assoc m
         "resources/subscribe" [subscribe-request :request]
         "resources/unsubscribe" [unsubscribe-request :request]))
