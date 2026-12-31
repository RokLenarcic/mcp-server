(ns org.clojars.roklenarcic.mcp-server.legacy.handler.resources
  "Resource subscriptions for legacy sessions (resources/subscribe,
  resources/unsubscribe and session-targeted notifications).

  MCP 2026-07-28 replaces these with subscriptions/listen."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.resource-registry :as registry]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- subscribe! [limit session uri]
  ;; Concurrent hooks can finish together. Decide from this swap's result,
  ;; where an existing URI is still a success even at capacity.
  (let [add (fn [uris]
              (if (and limit (>= (count uris) limit)) uris (conj uris uri)))
        state (swap! session update ::mcp/resource-subscriptions (fnil add #{}))]
    (if (contains? (::mcp/resource-subscriptions state) uri)
      {}
      (c/->JSONRPCError -32000 "Subscription URI capacity reached" {:limit limit}))))

(defn- unsubscribe! [session uri]
  (swap! session update ::mcp/resource-subscriptions (fnil disj #{}) uri)
  {})

(defn- subscription-provider [definition]
  (let [provider (registry/provider definition)]
    (when (legacy/legacy-subscriptions-supported? provider)
      provider)))

(defn- handle-subscription [{:keys [session lifecycle] :as request} {:keys [uri] :as params} provider hook commit!]
  (cond
    (not (string? uri)) (c/invalid-params "Param 'uri' needs to be a string.")
    (str/blank? uri) (c/invalid-params "Param 'uri' must not be blank.")
    :else
    (let [result (when provider (common/invoke request params hook provider uri))]
      (papply result (fn [value]
                       (cond
                         (instance? JSONRPCError value) value
                         (cancel/stop-processing? lifecycle) nil
                         :else (commit! session uri)))))))

(defn subscribe-request
  "Handles resources/subscribe requests from the client.

   Returns an empty result map per the MCP spec. Method not found when resource
   subscriptions are not supported, invalid params when the URI is not a non-blank string,
   resource not found when the resource does not exist, and -32000 when the
   session has no room for another distinct URI."
  [{:keys [server] :as request} params]
  (let [definition @server]
    (if-let [provider (subscription-provider definition)]
      (handle-subscription request params provider legacy/subscribe
                           (partial subscribe! (:max-subscription-uris definition)))
      (c/method-not-found "resources/subscribe"))))

(defn unsubscribe-request
  "Handles resources/unsubscribe requests from the client.

   Returns an empty result map per the MCP spec. A client can drop a
   subscription even after the resource or provider has been removed.
   Method not found when resource subscriptions are not supported."
  [{:keys [server session] :as request} params]
  (let [provider (subscription-provider @server)]
    (if (or provider (seq (::mcp/resource-subscriptions @session)))
      (handle-subscription request params provider legacy/unsubscribe unsubscribe!)
      (c/method-not-found "resources/unsubscribe"))))

(defn notify-changed
  "Notifies the client that a resource has changed if subscribed to this URI.

   Parameters:
   - rpc-session: the legacy session atom
   - uri: URI of the resource that changed"
  [rpc-session uri]
  (let [s @rpc-session]
    (when (and (::mcp/initialized? s)
               (contains? (::mcp/resource-subscriptions s) uri))
      (log/debug "Sending resource change notification for:" uri)
      (rpc/send-notification rpc-session "notifications/resources/updated" {:uri uri}))))

(defn notify-changed-list
  "Notifies initialized clients when the provider supports list changes."
  [rpc-session]
  (when (and (::mcp/initialized? @rpc-session)
             (res/list-changed-supported? (registry/provider (runtime/definition rpc-session))))
    (rpc/send-notification rpc-session "notifications/resources/list_changed" nil)))

(defn add-subscription-handlers [m]
  (assoc m
         "resources/subscribe" [subscribe-request :request]
         "resources/unsubscribe" [unsubscribe-request :request]))
