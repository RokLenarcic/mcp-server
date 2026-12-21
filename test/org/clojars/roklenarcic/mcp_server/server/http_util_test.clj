(ns org.clojars.roklenarcic.mcp-server.server.http-util-test
  (:require [clojure.test :refer [are deftest is]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util])
  (:import (java.util.concurrent CompletionException)))

(deftest internal-error-response-test
  (let [failure (ex-info "Private serialization detail" {:private true})]
    (log-test/with-log
      (is (= {:response {:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}}
              :logged [[:error failure]]}
             {:response (http-util/internal-error-response 7 (CompletionException. failure))
              :logged (mapv (juxt :level :throwable) (log-test/the-log))})))))

(deftest json-content-type-test
  (are [content-type expected] (= expected (http-util/json-content-type? {:headers {"content-type" content-type}}))
    "application/json" true
    "application/json;charset=utf-8" true
    "\tapplication/json ; charset=utf-8" true
    "APPLICATION/JSON" true
    " APPLICATION/JSON ; charset=UTF-8" true
    "application/jsonp" false
    "application/json-patch+json" false
    "application/json, text/plain" false
    "text/plain" false
    "" false
    nil false))

(deftest parse-body-uses-only-request-content-test
  (let [serde (charred/serde {})]
    (is (= {:item-type :request :method "ping" :id 1}
           (select-keys (http-util/parse-body {:body "{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"id\":1}"} serde)
                        [:item-type :method :id])))
    (are [body] (= {:item-type :error :code -32700 :id nil}
                   (let [{:keys [item-type id error]} (http-util/parse-body {:body body} serde)]
                     {:item-type item-type :code (:code error) :id id}))
      nil "not-a-request.json")))

(deftest accepts-test
  (are [accept expected] (= expected (http-util/accepts? accept "text/event-stream"))
    "APPLICATION/JSON, TEXT/EVENT-STREAM; Q = 0.25" true
    "Text/*" true
    "*/*" true
    "*/*;q=0.1, text/*;q=0, text/event-stream;q=0.2" true
    "*/*;q=0.1, text/*;q=0" false
    "text/event-stream;q=0.000, text/*, */*" false
    "text/event-stream; Q = \t0.25 \t;q=0" true
    "text/event-stream;q=;q=1" false
    "text/event-stream;q=0 .5;q=1, */*" false
    (str "text/event-stream;q=a" (.repeat " " 4096) "b") false
    "text/event-stream;q=bogus" false
    "text/event-stream;q=1.5" false
    "text/plain;note=\"other, text/event-stream, ignored\"" false
    "text/plain;note=\"other; q=0\", text/event-stream" true
    "application/*" false
    "" false
    nil false))

(deftest accept-flags-test
  (are [accept expected] (= expected (http-util/accept-flags accept))
    nil 0
    "" 0
    "application/json" 1
    "text/event-stream" 2
    "application/json, text/event-stream" 3
    "text/event-stream, application/json" 3
    "application/json,text/event-stream" 3
    "text/event-stream,application/json" 3
    "*/*" 3
    "APPLICATION/JSON;q=0.5, TEXT/EVENT-STREAM;q=0" 1
    "application/*, text/plain" 1
    "text/plain;note=\"application/json, text/event-stream\", text/event-stream" 2
    "application/json;q=0, text/event-stream;q=0, */*" 0))
