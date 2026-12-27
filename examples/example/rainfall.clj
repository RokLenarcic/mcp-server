(ns example.rainfall
  "Legacy Streamable HTTP with application state scoped to each client session."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as core]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.adapter.jetty :refer [run-jetty]]))

(def server-info
  (server/server-info "Rainfall Service"
                      "1.0.0"
                      :instructions "This service provides data about rainfall based on location"))

(defn get-rainfall [exchange {:keys [location]}]
  (let [{:keys [report-count]} (swap! (core/session-context exchange) update :report-count inc)]
    (format "Mock rainfall for %s last month: %d mm (session report #%d)."
            location (rand-int 120) report-count)))

(def tool (server/tool
           "get_rainfall"
           (server/obj-schema nil
                              {:location (server/str-schema "Location of interest" nil)}
                              ["location"])
           get-rainfall
           :description "Reports last month's rainfall based on the location"))

(defn start []
  (let [server (server/create-server
                {mcp/server-info server-info
                 mcp/serde (json/serde {})
                 mcp/supported-versions #{"2025-11-25" "2025-06-18"}
                 mcp/tools [tool]
                 mcp/session-context-fn #(atom {:report-count 0})})]
    (run-jetty (http/ring-handler server
                                  {:allowed-hosts ["127.0.0.1" "localhost"]
                                   :allowed-origins []})
               {:host "127.0.0.1" :port 5556})))
