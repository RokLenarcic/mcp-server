(ns org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch
  "Builds the legacy (initialize handshake) dispatch table."
  (:require [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as logging]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]))

(def ^:private handshake-methods
  "Legacy entries that work before the session is initialized."
  #{"initialize" "notifications/initialized" "ping" :client-resp})

(defn wrap-table
  "Normalizes a legacy dispatch map so every entry is a [handler type] pair,
   and requires an initialized session for every entry except handshake methods."
  [table]
  (into {}
        (map (fn [[method entry]]
               (let [[handler kind] (if (vector? entry) entry [entry nil])]
                 [method [(if (handshake-methods method)
                            handler
                            (client/wrap-check-init handler))
                          kind]])))
        table))

(defn legacy-table
  "Builds the legacy dispatch table from the shared (era-neutral) handlers.
   Shared handlers require an initialized session."
  [shared]
  (-> shared
      resources/add-subscription-handlers
      (update-vals #(update % 0 client/wrap-check-init))
      (assoc "ping" [(fn [_ _ _] {}) :request]
             :client-resp [l.rpc/handle-client-response :notification]
             "logging/setLevel" [(-> logging/logging-set-level
                                     logging/wrap-logging-enabled
                                     client/wrap-check-init)
                                 :request]
             "notifications/roots/list_changed" [legacy/handle-changed-root :notification]
             "notifications/progress" [client/handle-progress :notification])
      init/add-init-handlers))
