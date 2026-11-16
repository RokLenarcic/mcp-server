(ns org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch
  "Builds the legacy (initialize handshake) dispatch table."
  (:require [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as logging]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]))

(defn legacy-table
  "Builds the legacy dispatch table from the shared (era-neutral) handlers.
   Shared handlers require an initialized session."
  [shared]
  (-> shared
      resources/add-subscription-handlers
      (update-vals client/wrap-check-init)
      (assoc "ping" (fn [_ _ _] {})
             :client-resp l.rpc/handle-client-response
             "logging/setLevel" logging/logging-set-level
             "notifications/roots/list_changed" client/handle-changed-root
             "notifications/progress" client/handle-progress)
      init/add-init-handlers))
