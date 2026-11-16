(ns org.clojars.roklenarcic.mcp-server.handler.subscriptions
  "subscriptions/listen (MCP 2026-07-28): long-lived notification streams for
  list changes and resource updates.

  A registry of active listeners is created with the session template
  (::mcp/subscriptions). Changes to the template's tools, prompts and resource
  templates, and calls to server/notify-resource-changed, are delivered to the
  listeners that opted in to the corresponding notification type."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (java.util.concurrent CompletableFuture ConcurrentHashMap)))

(defprotocol SubscriptionRegistry
  (-add [this key listener])
  (-remove [this key])
  (-listeners [this]))

(extend-type ConcurrentHashMap
  SubscriptionRegistry
  (-add [this key listener] (.put this key listener))
  (-remove [this key] (.remove this key))
  (-listeners [this] (vec (.values this))))

(defn registry
  "Creates an in-memory subscription registry."
  []
  (ConcurrentHashMap.))

(defn- send-to-listener [{:keys [send serde subscription-id done] :as listener} method params]
  (locking listener
    (when-not (.isDone ^CompletableFuture done)
      (try
        (send (rpc/json-serialize serde {:jsonrpc "2.0"
                                         :method method
                                         :params (assoc-in (or params {}) [:_meta era/meta-subscription-id] subscription-id)}))
        (catch Exception e
          (log/debug e "Failed to deliver subscription notification")
          (.complete ^CompletableFuture done (c/internal-error nil "Failed to deliver subscription notification"))))))
  nil)

(def ^:private list-changed
  {:tools ["toolsListChanged" "notifications/tools/list_changed"]
   :prompts ["promptsListChanged" "notifications/prompts/list_changed"]
   :resources ["resourcesListChanged" "notifications/resources/list_changed"]})

(defn notify-list-changed
  "Notifies listeners that opted into list changes of kind (:tools, :prompts or :resources)."
  [registry kind]
  (when registry
    (let [[filter-key method] (list-changed kind)]
      (doseq [l (-listeners registry)
              :when (get-in l [:filter filter-key])]
        (send-to-listener l method nil)))))

(defn notify-resource-updated
  "Notifies listeners subscribed to the resource uri."
  [registry uri]
  (when registry
    (doseq [l (-listeners registry)
            :when (contains? (get-in l [:filter "resourceSubscriptions"]) uri)]
      (send-to-listener l "notifications/resources/updated" {:uri uri}))))

(defn template-watcher
  "Watch function for the session template atom; sends list changed
   notifications to modern listeners."
  [_ _ o n]
  (let [reg (::mcp/subscriptions n)
        oh (::mcp/handlers o)
        nh (::mcp/handlers n)]
    (when (not= (:tools oh) (:tools nh)) (notify-list-changed reg :tools))
    (when (not= (:prompts oh) (:prompts nh)) (notify-list-changed reg :prompts))
    (when (not= (:resource-templates oh) (:resource-templates nh)) (notify-list-changed reg :resources))))

(defn close-all
  "Gracefully ends all subscriptions in the registry (e.g. on shutdown)."
  [registry]
  (doseq [{:keys [^CompletableFuture done subscription-id] :as listener}
          (locking registry (-listeners registry))]
    (locking listener
      (.complete done {:_meta {era/meta-subscription-id subscription-id}}))))

(defn- accepted-filter
  "The subset of the requested filter the server honors: a notification type
  is acknowledged only when the server's (modern) capabilities advertise it."
  [requested capabilities]
  (let [requested (update-keys (or requested {}) name)
        allowed? (fn [k path] (and (true? (get requested k)) (true? (get-in capabilities path))))]
    (?assoc {}
            "toolsListChanged" (when (allowed? "toolsListChanged" [:tools :listChanged]) true)
            "promptsListChanged" (when (allowed? "promptsListChanged" [:prompts :listChanged]) true)
            "resourcesListChanged" (when (allowed? "resourcesListChanged" [:resources :listChanged]) true)
            "resourceSubscriptions" (let [uris (get requested "resourceSubscriptions")]
                                      (when (and (true? (get-in capabilities [:resources :subscribe]))
                                                 (sequential? uris) (every? string? uris))
                                        (vec uris))))))

(defn listen
  "Handles subscriptions/listen. Acknowledges the subscription, then keeps the
   request open, delivering opted-in notifications until the client cancels
   (notifications/cancelled on stdio, closing the stream on HTTP) or the
   server ends the subscription with close-all.

   Only notification types advertised in the server capabilities (as returned
   by server/discover) are acknowledged and delivered."
  [rpc-session req-meta {:keys [notifications]}]
  (if-let [subscriptions (::mcp/subscriptions @rpc-session)]
   ;; Resolve the stdio sender under the same lock used to remove it at EOF.
    (locking subscriptions
      (let [{::mcp/keys [serde server-info handlers]} @rpc-session
            send-to-client (get req-meta ::mcp/send-to-client (::mcp/send-to-client @rpc-session))
            id (::mcp/request-id req-meta)
            accepted (accepted-filter notifications (discover/->capabilities server-info handlers true))
            ^CompletableFuture cancelled (rpc/cancelled-future rpc-session req-meta)
            done (CompletableFuture.)
            key (Object.)
            listener {:filter (update accepted "resourceSubscriptions" set)
                      :send send-to-client
                      :serde serde
                      :subscription-id id
                      :done done}]
        (if send-to-client
          (do
            (.whenComplete done (reify java.util.function.BiConsumer
                                  (accept [_ _ _] (-remove subscriptions key))))
            (when cancelled
          ;; Transport cancellation can run while holding its output lock.
          ;; Do not acquire the listener lock here (delivery takes them in
          ;; the opposite order).
              (.whenComplete cancelled (reify java.util.function.BiConsumer
                                         (accept [_ _ _] (.complete done nil)))))
        ;; Register before acknowledging, but serialize opening with close-all.
        ;; Deliveries wait on the listener until its acknowledgement is sent.
            (locking subscriptions
              (locking listener
                (when-not (.isDone done)
                  (-add subscriptions key listener)
                  (send-to-listener listener "notifications/subscriptions/acknowledged" {:notifications accepted})
              ;; Cancellation may have completed before -add, when its
              ;; removal callback could not yet find the listener.
                  (when (.isDone done) (-remove subscriptions key)))))
            done)
          (c/internal-error nil "Subscriptions are not available on this transport"))))
    (c/internal-error nil "Subscriptions are not available on this transport")))
