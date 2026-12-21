(ns org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch
  "Builds the legacy (initialize handshake) dispatch table."
  (:require [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as logging]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]))

(def ^:private init-exempt-methods
  "Legacy entries that work before the session is initialized."
  #{"initialize" "notifications/initialized" "notifications/cancelled" "ping" :client-resp})

(defn wrap-init-check
  "Requires initialization for legacy methods that cannot run during the handshake."
  [method handler]
  (if (init-exempt-methods method)
    handler
    (client/wrap-check-init handler)))

(defn wrap-table
  "Normalizes a legacy dispatch map so every entry is a [handler type] pair,
   applying the legacy initialization check where required."
  [table]
  (into {}
        (map (fn [[method entry]]
               (let [[handler kind] (rpc/dispatch-entry entry)]
                 [method [(wrap-init-check method handler) kind]])))
        table))

(defn legacy-table
  "Builds the legacy dispatch table from the shared (era-neutral) handlers.
   Cancellation can run before the legacy handshake completes."
  [shared]
  (-> shared
      resources/add-subscription-handlers
      wrap-table
      (assoc "ping" [(fn [_ _ _] {}) :request]
             :client-resp [l.rpc/handle-client-response :notification]
             "logging/setLevel" [(-> logging/logging-set-level
                                     logging/wrap-logging-enabled
                                     client/wrap-check-init)
                                 :request]
             "notifications/roots/list_changed" [legacy/handle-changed-root :notification]
             "notifications/progress" [client/handle-progress :notification])
      init/add-init-handlers))
