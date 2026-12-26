(ns org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch
  "Builds the legacy (initialize handshake) dispatch table."
  (:require [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as logging]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]))

(def ^:private init-exempt-methods
  "Legacy entries that work before the session is initialized."
  #{"initialize" "notifications/initialized" "notifications/cancelled" "ping" :client-resp})

(defn wrap-legacy-method
  "Validates request progress tokens and requires initialization where applicable."
  [method handler kind]
  (let [handler (if (init-exempt-methods method) handler (client/wrap-check-init handler))]
    (if (= :notification kind)
      handler
      (fn [request params]
        ;; A bare legacy handler can also receive notifications.
        (or (when-not (= :notification (:item-type request))
              (era/progress-token-error (:_meta params)))
            (handler request params))))))

(defn wrap-table
  "Normalizes a legacy dispatch map so every entry is a [handler type] pair,
   applying legacy request checks."
  [table]
  (reduce-kv (fn [acc method entry]
               (let [[handler kind] (rpc/dispatch-entry entry)]
                 (assoc acc method [(wrap-legacy-method method handler kind) kind])))
             {} table))

(defn legacy-table
  "Builds the legacy dispatch table from the shared (era-neutral) handlers.
   Cancellation can run before the legacy handshake completes."
  [shared]
  (-> shared
      resources/add-subscription-handlers
      (assoc "logging/setLevel" [(logging/wrap-logging-enabled logging/logging-set-level) :request]
             "ping" [(fn [_ _] {}) :request])
      init/add-init-handlers
      wrap-table
      (assoc :client-resp [l.rpc/handle-client-response :notification]
             "notifications/roots/list_changed" [legacy/handle-changed-root :notification]
             "notifications/progress" [client/handle-progress :notification])))
