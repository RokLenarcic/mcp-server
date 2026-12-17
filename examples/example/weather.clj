(ns example.weather
  (:gen-class)
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def server-info
  (server/server-info "Weather Service"
                      "1.0.0"
                      :instructions "This service provides various weather data"))

(defn get-weather [_request {:keys [location]}]
  (format "Weather at location %s is %s, temperature is %s degrees"
          location
          (rand-nth ["sunny" "cloudy" "snowing" "rainy" "hailstorm"])
          (- 20 (rand-int 60))))

(def tool (server/tool
           "get_current_weather"
           (server/obj-schema nil
                              {:location (server/str-schema "Location of interest" nil)}
                              ["location"])
           get-weather
           :description "Reports current weather based on the location"))

(defn start []
  (let [server (server/create-server
                {:server-info server-info
                 :serde (json/serde {})
                 :tools [tool]})]
    ;; start a STDIO server
    (server/start-server-on-streams server System/in System/out)))

(defn -main [& _args]
  (start))
