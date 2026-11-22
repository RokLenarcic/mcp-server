(ns org.clojars.roklenarcic.mcp-server.apps-test
  (:require [clojure.test :refer [are deftest is]]
            [org.clojars.roklenarcic.mcp-server.apps :as apps]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]))

(deftest html-resource-test
  (let [uri "ui://example/app.html"
        html "<!doctype html><title>Example</title>"
        payload {:uri uri :text html :mimeType "text/html;profile=mcp-app"}]
    (are [options expected] (= expected (content/proto->resource nil (apply apps/html-resource uri html options)))
      [] payload
      [:connect-domains []
       :resource-domains ["https://static.example.com"]
       :frame-domains ["https://frame.example.com"]
       :base-uri-domains ["https://base.example.com"]]
      (assoc payload :_meta {:ui {:csp {:connectDomains []
                                        :resourceDomains ["https://static.example.com"]
                                        :frameDomains ["https://frame.example.com"]
                                        :baseUriDomains ["https://base.example.com"]}}}))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must start with ui://"
                          (apps/html-resource "file:///app.html" html)))))
