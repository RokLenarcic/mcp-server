(ns build.native-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.java.process :as proc]
            [clojure.string :as str]))

(defn- exchange! [reader writer id method params]
  (let [message (cond-> {:jsonrpc "2.0" :method method :params params}
                  id (assoc :id id))]
    (.write ^java.io.Writer writer (str (json/write-str message) "\n"))
    (.flush ^java.io.Writer writer)
    (when id
      (let [line (.readLine ^java.io.BufferedReader reader)
            reply (when line (json/read-str line :key-fn keyword))]
        (when-not (and (= "2.0" (:jsonrpc reply)) (= id (:id reply))
                       (map? (:result reply)) (not (contains? reply :error)))
          (throw (ex-info "Unexpected native server response" {:request message :reply reply})))
        (:result reply)))))

(defn- exercise! [process era]
  (with-open [reader (io/reader (proc/stdout process) :encoding "UTF-8")
              writer (io/writer (proc/stdin process) :encoding "UTF-8")]
    (let [request (partial exchange! reader writer)
          client {:name "native-test" :version "1"}
          params (if (= era :modern)
                   {:_meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
                            "io.modelcontextprotocol/clientCapabilities" {}
                            "io.modelcontextprotocol/clientInfo" client}}
                   {})
          tool "get_current_weather"]
      (when (= era :legacy)
        (let [init (request 1 "initialize" {:protocolVersion "2025-11-25"
                                            :capabilities {} :clientInfo client})]
          (when-not (= "2025-11-25" (:protocolVersion init))
            (throw (ex-info "Unexpected legacy protocol version" init))))
        (request nil "notifications/initialized" {}))
      (let [listing (request 2 "tools/list" params)]
        (when-not (some #(= tool (:name %)) (:tools listing))
          (throw (ex-info "Weather tool missing" {:era era :listing listing}))))
      (let [result (request 3 "tools/call" (assoc params :name tool :arguments {:location "Oslo"}))
            content (first (:content result))]
        (when-not (and (not (:isError result)) (= "text" (:type content))
                       (str/starts-with? (:text content "") "Weather at location Oslo"))
          (throw (ex-info "Unexpected weather result" {:era era :result result})))))))

(defn check-weather! [binary]
  (doseq [era [:modern :legacy]]
    (let [process (proc/start {:err :inherit} binary)]
      (try
        (let [test-run (proc/io-task #(do (exercise! process era) (.waitFor process)))
              exit (deref test-run 10000 :timeout)]
          (when-not (= 0 exit)
            (throw (ex-info "Native weather server failed to exit cleanly" {:era era :exit exit}))))
        (finally
          (when (.isAlive process) (.destroyForcibly process)))))))
