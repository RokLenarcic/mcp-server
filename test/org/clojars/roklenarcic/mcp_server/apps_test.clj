(ns org.clojars.roklenarcic.mcp-server.apps-test
  (:require [clojure.test :refer [are deftest is]]
            [org.clojars.roklenarcic.mcp-server.apps :as apps]
            [org.clojars.roklenarcic.mcp-server.core :as core]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]))

(deftest meta-test
  (let [uri "ui://example/app.html"]
    (is (= {:ui {:resourceUri uri}} (apps/meta uri))))
  (are [uri] (thrown? clojure.lang.ExceptionInfo (apps/meta uri))
    "https://example.com/app"
    nil))

(defn- legacy-request [capabilities]
  (legacy/create-req-session (atom {:org.clojars.roklenarcic.mcp-server/client-capabilities capabilities}) nil nil))

(defn- modern-request [capabilities]
  (h.modern/create-exchange (atom {}) {} {:_meta {"io.modelcontextprotocol/clientCapabilities" capabilities}}))

(deftest client-supports-apps-test
  (are [capabilities expected]
       (= expected
          (apps/client-supports-apps? (legacy-request capabilities))
          (apps/client-supports-apps? (modern-request capabilities)))
    {:extensions {:io.modelcontextprotocol/ui {:mimeTypes ["text/html;profile=mcp-app"]}}} true
    {"extensions" {"io.modelcontextprotocol/ui" {"mimeTypes" ["text/html;profile=mcp-app"]}}} true
    {:extensions {:io.modelcontextprotocol/ui {:mimeTypes ["text/html"]}}} false
    {:extensions {:io.modelcontextprotocol/ui {:mimeTypes "text/html;profile=mcp-app"}}} false
    {:extensions {:io.modelcontextprotocol/ui {}}} false
    {} false))

(deftest html-resource-test
  (let [uri "ui://example/app.html"
        html "<!doctype html><title>Example</title>"
        payload {:uri uri :text html :mimeType "text/html;profile=mcp-app"}]
    (are [options expected] (= expected (apply apps/html-resource uri html options))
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
