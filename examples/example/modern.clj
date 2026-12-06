(ns example.modern
  "Modern Streamable HTTP: per-request client metadata and optional progress."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.adapter.jetty :refer [run-jetty]]))

(defn get-forecast [request {:keys [city]}]
  (let [client-name (get-in (modern/client-spec request) [:info :name])
        {:keys [forecast-count]} (swap! (modern/context request) update :forecast-count inc)]
    ;; A no-op unless the client requested progress and the transport can send it.
    (modern/report-progress request {:progress 1 :total 1 :message "Mock forecast ready"})
    (format "Mock forecast for %s: sunny (server report #%d, requested by %s)."
            city forecast-count (or client-name "unknown client"))))

(def forecast-tool
  (server/tool "get_forecast" "Returns a mock forecast for a city"
               (server/obj-schema nil
                                  {:city (server/mcp-header (server/str-schema "City" nil) "City")}
                                  ["city"])
               get-forecast))

(defn start []
  (let [context (-> (server/make-session
                     (server/server-info "Forecast Service" "1.0.0" "Provides mock forecasts")
                     (json/serde {})
                     {mcp/supported-versions #{"2026-07-28"}
                      ;; Shared by every request; the client's metadata is not stored here.
                      :forecast-count 0})
                    (server/add-tool forecast-tool))]
    ;; No legacy session store or initialize handshake.
    (run-jetty (http/ring-handler context nil
                                  {:allowed-hosts ["127.0.0.1" "localhost"]
                                   :allowed-origins []})
               {:host "127.0.0.1" :port 5557})))
