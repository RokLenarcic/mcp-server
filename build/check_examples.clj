(ns build.check-examples
  "Run by check-examples in a fresh JVM with compiled examples and no analyzer."
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests successful?]]
            [example.runner :as runner]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [ring.adapter.jetty :as jetty]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.nio.charset StandardCharsets)))

(def client {:name "example-check" :version "1"})

(def modern-meta
  {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
   "io.modelcontextprotocol/clientCapabilities" {:elicitation {:form {}}}
   "io.modelcontextprotocol/clientInfo" client})

(defn- request [id method params]
  (cond-> {:jsonrpc "2.0" :method method :params params}
    id (assoc :id id)))

(defn- call [id tool args]
  (request id "tools/call" {:name tool :arguments args :_meta modern-meta}))

(defn- parse-response [body]
  (let [{:keys [result error] :as response} (json/read-json body :key-fn keyword)]
    (if result response (throw (ex-info "Example request failed" error)))))

(defn- result [body]
  (:result (parse-response body)))

(defn- text [result]
  (get-in result [:content 0 :text]))

;; Replace only the process boundaries. Exercise the examples' own registrations,
;; transports, JSON codecs and request contexts without opening ports or stdin.
(defn- stdio [example messages]
  (let [input (str/join "\n" (map json/write-json-str messages))
        in (ByteArrayInputStream. (.getBytes input StandardCharsets/UTF_8))
        out (ByteArrayOutputStream.)]
    (with-redefs [server/start-server-on-streams (fn [srv _ _] (streams/run srv in out {}))]
      (runner/start {:tool example}))
    ;; Concurrent requests can complete in any order.
    (into {} (map (comp (juxt :id :result) parse-response))
          (str/split-lines (.toString out StandardCharsets/UTF_8)))))

(deftest weather-test
  (let [{report 1} (stdio 'weather [(call 1 "get_current_weather" {:location "Oslo"})])]
    (is (str/starts-with? (text report) "Weather at location Oslo is "))))

(deftest melody-test
  (let [{first-phrase 1 next-phrase 2 ui 3}
        (stdio 'apps [(call 1 "show_melody" {})
                      (call 2 "next_melody" {:id "steps"})
                      (request 3 "resources/read" {:uri "ui://demo/melody.html" :_meta modern-meta})])]
    (is (= ["steps" "arpeggio" true]
           [(get-in first-phrase [:structuredContent :id])
            (get-in next-phrase [:structuredContent :id])
            (str/includes? (get-in ui [:contents 0 :text]) "<script")]))))

(defn- start-http [example]
  (with-redefs [jetty/run-jetty (fn [handler _] handler)]
    (runner/start {:tool example})))

(defn- post [handler headers message]
  (let [response (handler {:request-method :post :server-name "localhost"
                           :headers (merge {"host" "localhost" "content-type" "application/json"
                                            "accept" "application/json, text/event-stream"} headers)
                           :body (json/write-json-str message)})]
    (when-not (#{200 202} (:status response))
      (throw (ex-info "Example HTTP request failed" response)))
    response))

(defn- sse-result [{:keys [body] :as response}]
  (let [out (ByteArrayOutputStream.)]
    (ring/write-body-to-stream body response out)
    (result (second (re-find #"(?m)^data: (.+)$" (.toString out StandardCharsets/UTF_8))))))

(deftest rainfall-test
  (let [handler (start-http 'legacy)
        init (post handler {} (request 1 "initialize" {:protocolVersion "2025-11-25"
                                                       :clientInfo client :capabilities {}}))
        headers {"mcp-session-id" (get-in init [:headers "Mcp-Session-Id"])
                 "mcp-protocol-version" (:protocolVersion (result (:body init)))}
        report #(-> (post handler headers (request % "tools/call" {:name "get_rainfall"
                                                                   :arguments {:location "Oslo"}}))
                    sse-result text)]
    (post handler headers (request nil "notifications/initialized" {}))
    (is (= ["1" "2"] (mapv #(second (re-find #"session report #(\d+)" (report %))) [2 3])))))

(defn- modern [handler message]
  (let [{:keys [name arguments]} (:params message)
        headers (cond-> {"mcp-protocol-version" "2026-07-28" "mcp-method" "tools/call" "mcp-name" name}
                  (= name "get_forecast") (assoc "mcp-param-city" (:city arguments)))]
    (result (:body (post handler headers message)))))

(deftest modern-test
  (let [handler (start-http 'modern)]
    (is (= "Mock forecast for Oslo: sunny (server report #1, requested by example-check)."
           (text (modern handler (call 1 "get_forecast" {:city "Oslo"})))))))

(deftest mrtr-test
  (is (every? #(nil? (io/resource %)) ["example/mrtr.clj" "clojure/tools/analyzer/jvm.clj"
                                       "clojure/tools/analyzer/jvm__init.class"]))
  (let [handler (start-http 'mrtr)
        confirm {:confirm {:action "accept" :content {:confirmed true}}}
        forecast (call 1 "confirm_forecast" {:city "Oslo"})
        outing (call 3 "plan_outing" {:city "Oslo"})
        retry (fn [id previous answers]
                (modern handler (-> outing
                                    (assoc :id id)
                                    (update :params assoc :requestState (:requestState previous)
                                            :inputResponses answers))))
        activity (modern handler outing)
        confirmation (retry 4 activity {:activity {:action "accept" :content {:kind "picnic"}}})
        planned (retry 5 confirmation confirm)]
    (is (= [[:confirm] "Mock forecast for Oslo: sunny."]
           [(keys (:inputRequests (modern handler forecast)))
            (text (modern handler (assoc-in (assoc forecast :id 2) [:params :inputResponses] confirm)))]))
    (is (= [[:activity] [:confirm] "Planned a picnic in Oslo (demo only)."]
           [(keys (:inputRequests activity)) (keys (:inputRequests confirmation)) (text planned)]))
    (is (nil? (find-ns 'org.clojars.roklenarcic.mcp-server.mrtr.compiler)))))

(when-not (successful? (run-tests))
  (System/exit 1))
