(ns example.rainfall
  "Legacy Streamable HTTP with application state scoped to each client session."
  (:require [charred.api :as wire]
            [clj-http.client :as client]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as core]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.adapter.jetty :refer [run-jetty]]))

(def server-info
  (server/server-info "Rainfall Service"
                      "1.0.0"
                      "This service provides data about rainfall based on location"))

(defn get-rainfall [exchange {:keys [location]}]
  (let [session (core/context exchange)
        {:keys [report-count]} (swap! session update :report-count inc)]
    (format "Mock rainfall for %s last month: %d mm (session report #%d)."
            location (rand-int 120) report-count)))

(def tool (server/tool
           "get_rainfall"
           "Reports last month's rainfall based on the location"
           (server/obj-schema nil
                              {:location (server/str-schema "Location of interest" nil)}
                              ["location"])
           get-rainfall))

(defn start []
  (let [session (-> (server/make-session
                     server-info (json/serde {})
                     {mcp/supported-versions #{"2025-11-25" "2025-06-18"}
                      ;; Copied into a separate atom for each initialize handshake.
                      :report-count 0})
                    (server/add-tool tool))]
    (run-jetty (http/ring-handler session (legacy-http/memory-sessions-store)
                                  {:allowed-hosts ["127.0.0.1" "localhost"]
                                   :allowed-origins []})
               {:host "127.0.0.1" :port 5556})))

(defn post-to-http-client
  "Send a JSON-RPC request to the running server. The first call should be an
   `initialize` request without a session id. Pass the response's
   `Mcp-Session-Id` on subsequent calls. Use nil for a notification id."
  ([id method params]
   (post-to-http-client id method params nil))
  ([id method params session-id]
   (client/post "http://127.0.0.1:5556/"
                {:content-type :json
                 :accept "application/json, text/event-stream"
                 :headers (when session-id {"Mcp-Session-Id" session-id})
                 :body (wire/write-json-str
                        (cond-> {:jsonrpc "2.0" :method method :params params}
                          (some? id) (assoc :id id)))})))
