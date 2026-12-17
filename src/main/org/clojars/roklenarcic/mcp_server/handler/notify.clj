(ns org.clojars.roklenarcic.mcp-server.handler.notify
  "List-change and resource-update notifications for both protocol eras."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as l.resources]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]))

(defn- modern-opts [session-map opts]
  (let [can-receive? (mcp/can-receive-event? session-map)]
    (cond-> (dissoc (or opts {}) :can-receive-event?)
      can-receive? (assoc :can-receive-event? can-receive?))))

(defn- for-legacy! [target f]
  (if-let [sessions (:sessions target)]
    (doseq [session (.values ^java.util.Map sessions)]
      (try (f session)
           (catch Exception e
             (log/warn e "Failed to notify legacy client"))))
    (if (legacy/legacy-exchange? target)
      (when-let [session (runtime/session-by-id (c/server target) (legacy/session-id target))]
        (f session))
      (f target))))

(defn resource-updated
  "Notifies modern and legacy clients subscribed to uri."
  ([target uri] (resource-updated target uri nil))
  ([target uri opts]
   (when-let [registry (:subscriptions target)]
     (subscriptions/notify-resource-updated registry uri (modern-opts @target opts)))
   (for-legacy! target #(l.resources/notify-changed % uri))))

(defn list-changed
  "Notifies clients of both protocol eras that the list of `kind` (:tools,
   :prompts, or :resources) has changed."
  ([target kind] (list-changed target kind nil))
  ([target kind opts]
   (let [method (or (get era/list-changed-methods kind)
                    (throw (ex-info "kind must be :tools, :prompts, or :resources" {:kind kind})))]
     (when-let [registry (:subscriptions target)]
       (subscriptions/notify-list-changed registry kind (modern-opts @target opts)))
     (for-legacy! target (if (= kind :resources)
                           l.resources/notify-changed-list
                           #(when (::mcp/initialized? @%)
                              (rpc/send-notification % method nil)))))))

(defn definition-watcher
  "One change detector for the shared definition. The auto-notify option
   controls modern subscriptions; legacy list changes follow the handshake."
  [server]
  (fn [_ _ old new]
    (doseq [kind (era/changed-list-kinds (:handlers old) (:handlers new))]
      (when (:auto-notify-list-changes? new)
        (subscriptions/notify-list-changed (:subscriptions server) kind (modern-opts new nil)))
      (for-legacy! server #(rpc/send-notification % (era/list-changed-methods kind) nil)))))
