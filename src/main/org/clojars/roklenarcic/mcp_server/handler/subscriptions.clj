(ns org.clojars.roklenarcic.mcp-server.handler.subscriptions
  "subscriptions/listen (MCP 2026-07-28): long-lived notification streams for
  list changes and resource updates.

  A registry of active listeners is created with the session template
  (::mcp/subscriptions). Changes to the template's tools, prompts and resource
  templates, and calls to server/notify-resource-changed, are delivered to the
  listeners that opted in to the corresponding notification type."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc get-key]])
  (:import (java.util.concurrent CompletableFuture ConcurrentHashMap)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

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

(defn- listener-count [registry]
  (if (instance? ConcurrentHashMap registry)
    (.size ^ConcurrentHashMap registry)
    (count (-listeners registry))))

(defn- send-to-listener [{:keys [send serde subscription-id done lock]} method params]
  (locking lock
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
        oh (mcp/handlers o)
        nh (mcp/handlers n)]
    (when (not= (:tools oh) (:tools nh)) (notify-list-changed reg :tools))
    (when (not= (:prompts oh) (:prompts nh)) (notify-list-changed reg :prompts))
    (when (not= (:resource-templates oh) (:resource-templates nh)) (notify-list-changed reg :resources))))

(defn close-all
  "Gracefully ends all subscriptions in the registry (e.g. on shutdown)."
  [registry]
  (doseq [{:keys [^CompletableFuture done subscription-id lock]}
          (locking registry (-listeners registry))]
    (locking lock
      (.complete done {:_meta {era/meta-subscription-id subscription-id}}))))

(defn- accepted-filter
  "The subset of the requested filter the server honors: a notification type
   is acknowledged only when the server's (modern) capabilities advertise it."
  [requested capabilities]
  (let [allowed? (fn [k path] (and (true? (get-key requested k)) (true? (get-in capabilities path))))]
    (?assoc {}
            "toolsListChanged" (when (allowed? "toolsListChanged" [:tools :listChanged]) true)
            "promptsListChanged" (when (allowed? "promptsListChanged" [:prompts :listChanged]) true)
            "resourcesListChanged" (when (allowed? "resourcesListChanged" [:resources :listChanged]) true)
            "resourceSubscriptions" (let [uris (get-key requested "resourceSubscriptions")]
                                      (when (and (true? (get-in capabilities [:resources :subscribe]))
                                                 (sequential? uris) (every? string? uris))
                                        (vec uris))))))

(defn- register-listener
  [rpc-session subscriptions req-meta key {:keys [^CompletableFuture done] :as listener} limit]
  ;; Only mutate the registry under this lock. Resolve the stdio sender under
  ;; the same lock used to remove it at EOF, but never invoke it here.
  (locking subscriptions
    (let [send (get req-meta ::mcp/send-to-client (::mcp/send-to-client @rpc-session))]
      (cond
        (.isDone done) nil
        (nil? send) (c/internal-error nil "Subscriptions are not available on this transport")
        (and limit (>= (listener-count subscriptions) limit))
        (c/->JSONRPCError -32000 "Subscription listener capacity reached" {:limit limit})

        :else
        (let [listener (assoc listener :send send)]
          (-add subscriptions key listener)
          ;; Cancellation can complete during registration; its callback
          ;; might have already attempted removal before the entry existed.
          (if (.isDone done)
            (do (-remove subscriptions key) nil)
            listener))))))

(defn- open-listener
  [rpc-session subscriptions req-meta accepted serde limit]
  (let [done (CompletableFuture.)
        key (Object.)
        lock (Object.)
        listener {:filter (update accepted "resourceSubscriptions" set)
                  :serde serde
                  :subscription-id (mcp/request-id req-meta)
                  :done done
                  :lock lock}]
    (.whenComplete done (fn [_ _] (locking subscriptions (-remove subscriptions key))))
    (when-let [^CompletableFuture cancelled (rpc/cancelled-future rpc-session req-meta)]
      ;; Cancellation can run while holding the transport output lock.
      ;; It must not acquire the listener lock (delivery takes them in reverse order).
      (.whenComplete cancelled (fn [_ _] (.complete done nil))))
    ;; Lock the listener before publishing it so deliveries (and graceful close)
    ;; wait for the acknowledgment. Never wait on a listener under the registry lock.
    (locking lock
      (let [registration (register-listener rpc-session subscriptions req-meta key listener limit)]
        (if (instance? JSONRPCError registration)
          (do (.complete done nil) registration)
          (do (when registration
                (send-to-listener registration "notifications/subscriptions/acknowledged" {:notifications accepted}))
              done))))))

(defn listen
  "Handles subscriptions/listen. Acknowledges the subscription, then keeps the
   request open, delivering opted-in notifications until the client cancels
   (notifications/cancelled on stdio, closing the stream on HTTP) or the
   server ends the subscription with close-all.

   Only notification types advertised in the server capabilities (as returned
   by server/discover) are acknowledged and delivered."
  [rpc-session req-meta {:keys [notifications]}]
  (let [{::mcp/keys [subscriptions serde server-info handlers max-subscription-listeners max-subscription-uris]} @rpc-session
        uris (get-key notifications "resourceSubscriptions")]
    (cond
      (nil? subscriptions) (c/internal-error nil "Subscriptions are not available on this transport")
      (not (or (nil? notifications) (map? notifications)))
      (c/invalid-params nil "Subscription notifications must be an object")

      (and max-subscription-uris (sequential? uris)
           (> (bounded-count (inc max-subscription-uris) uris) max-subscription-uris))
      (c/invalid-params {:limit max-subscription-uris} "Too many resource URIs in subscription")

      :else
      (open-listener rpc-session subscriptions req-meta
                     (accepted-filter notifications (discover/->capabilities server-info handlers true))
                     serde max-subscription-listeners))))
