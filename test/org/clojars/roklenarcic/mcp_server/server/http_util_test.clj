(ns org.clojars.roklenarcic.mcp-server.server.http-util-test
  (:require [clojure.test :refer [are deftest is]]
            [clojure.tools.logging.test :as log-test]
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
    " APPLICATION/JSON ; charset=UTF-8" true
    "application/jsonp" false
    "application/json-patch+json" false
    "application/json, text/plain" false
    "text/plain" false
    "" false
    nil false))

(deftest accepts-test
  (are [accept expected] (= expected (http-util/accepts? accept "text/event-stream"))
    "APPLICATION/JSON, TEXT/EVENT-STREAM; Q = 0.25" true
    "Text/*" true
    "*/*" true
    "*/*;q=0.1, text/*;q=0, text/event-stream;q=0.2" true
    "*/*;q=0.1, text/*;q=0" false
    "text/event-stream;q=0.000, text/*, */*" false
    "text/event-stream;q=bogus" false
    "text/event-stream;q=1.5" false
    "text/plain;note=\"other, text/event-stream, ignored\"" false
    "text/plain;note=\"other; q=0\", text/event-stream" true
    "application/*" false
    "" false
    nil false))
