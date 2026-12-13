(ns org.clojars.roklenarcic.mcp-server.handler.notify
  "List-change and resource-update notifications for both protocol eras."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as l.resources]))

(def ^:private list-changed-methods
  {:tools "notifications/tools/list_changed"
   :prompts "notifications/prompts/list_changed"
   :resources "notifications/resources/list_changed"})

(defn- modern-opts [session-map opts]
  (let [can-receive? (mcp/can-receive-event? session-map)]
    (cond-> (dissoc (or opts {}) :can-receive-event?)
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
  "Notifies clients of both protocol eras that the list of `kind` (:tools,
   :prompts, or :resources) has changed."
  ([session kind] (list-changed session kind nil))
  ([session kind opts]
   (let [method (or (get list-changed-methods kind)
                    (throw (ex-info "kind must be :tools, :prompts, or :resources" {:kind kind})))
         s @session]
     (subscriptions/notify-list-changed (::mcp/subscriptions s) kind (modern-opts s opts))
     (case kind
       :resources (l.resources/notify-changed-list session)
       (when (::mcp/initialized? s)
         (rpc/send-notification session method nil))))))
