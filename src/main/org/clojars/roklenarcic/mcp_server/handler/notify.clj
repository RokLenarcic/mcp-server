(ns org.clojars.roklenarcic.mcp-server.handler.notify
  "List-change and resource-update notifications for both protocol eras."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as l.resources]))

(defn- modern-opts [session-map opts]
  (let [can-receive? (or (:can-receive-event? opts)
                         (mcp/can-receive-event? session-map))]
    (cond-> (or opts {})
      can-receive? (assoc :can-receive-event? can-receive?))))

(defn resource-updated
  "Notifies modern listeners subscribed to uri, and the legacy session's
   client if it is subscribed."
  ([session uri] (resource-updated session uri nil))
  ([session uri opts]
   (let [s @session]
     (subscriptions/notify-resource-updated (::mcp/subscriptions s) uri (modern-opts s opts))
     (l.resources/notify-changed session uri))))

(defn list-changed
  "Notifies modern listeners that the list of `kind` (:tools, :prompts, or
   :resources) has changed. For :resources, also notifies a legacy session."
  ([session kind] (list-changed session kind nil))
  ([session kind opts]
   (let [s @session]
     (subscriptions/notify-list-changed (::mcp/subscriptions s) kind (modern-opts s opts))
     (when (= :resources kind)
       (l.resources/notify-changed-list session)))))

(defn resources-list-changed
  "Notifies modern listeners and the legacy session's client that the list of
   resources has changed."
  ([session] (resources-list-changed session nil))
  ([session opts] (list-changed session :resources opts)))
