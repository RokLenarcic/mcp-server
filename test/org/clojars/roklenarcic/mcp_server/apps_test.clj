(ns org.clojars.roklenarcic.mcp-server.apps-test
  (:require [clojure.test :refer [are deftest is]]
            [org.clojars.roklenarcic.mcp-server.apps :as apps]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]))

(deftest meta-test
  (let [uri "ui://example/app.html"]
    (is (= {:ui {:resourceUri uri}} (apps/meta uri))))
  (are [uri] (thrown? clojure.lang.ExceptionInfo (apps/meta uri))
    "https://example.com/app"
    "ui://"
    "ui:// \t"
    nil))

(deftest app-only-meta-test
  (is (= {:ui {:visibility ["app"]}} apps/app-only-meta)))

(defn- legacy-request [capabilities]
  (common/exchange (request/create (atom {:org.clojars.roklenarcic.mcp-server/client-capabilities capabilities})) nil))

(defn- modern-request [capabilities]
  (common/exchange {:server (atom {})} {:_meta {"io.modelcontextprotocol/clientCapabilities" capabilities}}))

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
    {:extensions {:io.modelcontextprotocol/ui true}} false
    {:extensions ["io.modelcontextprotocol/ui"]} false
    ["extensions"] false
    nil false
    {} false))

(deftest html-resource-test
  (let [uri "ui://example/app.html"
        html "<!doctype html><title>Example</title>"
        payload {:uri uri :text html :mimeType "text/html;profile=mcp-app"}]
    (are [options expected] (= expected (apply apps/html-resource uri html options))
      [] payload
      [:connect-domains nil :resource-domains nil :frame-domains nil :base-uri-domains nil
       :permissions nil :domain nil :prefers-border nil]
      payload
      [:connect-domains []
       :resource-domains '("https://static.example.com")
       :frame-domains ["https://frame.example.com"]
       :base-uri-domains ["https://base.example.com"]]
      (assoc payload :_meta {:ui {:csp {:connectDomains []
                                        :resourceDomains ["https://static.example.com"]
                                        :frameDomains ["https://frame.example.com"]
                                        :baseUriDomains ["https://base.example.com"]}}})
      [:permissions {:microphone {} :clipboardWrite {}}
       :domain "player.example.com"
       :prefers-border false]
      (assoc payload :_meta {:ui {:permissions {:microphone {} :clipboardWrite {}}
                                  :domain "player.example.com"
                                  :prefersBorder false}})
      [:connect-domains ["https://api.example.com"]
       :permissions {:camera {}}
       :prefers-border true]
      (assoc payload :_meta {:ui {:csp {:connectDomains ["https://api.example.com"]}
                                  :permissions {:camera {}}
                                  :prefersBorder true}}))
    (is (= {:unknown [:connectDomains]}
           (try (apps/html-resource uri html :connectDomains ["https://example.com"])
                (catch clojure.lang.ExceptionInfo e (ex-data e)))))
    (are [options] (thrown? clojure.lang.ExceptionInfo (apply apps/html-resource uri html options))
      [:connect-domains "https://example.com"]
      [:resource-domains #{"https://example.com"}]
      [:frame-domains [123]]
      [:base-uri-domains [""]]
      [:connect-domains ["  "]]
      [:permissions true]
      [:permissions {:camera true}]
      [:permissions {:camera nil}]
      [:domain ""]
      [:domain "  "]
      [:domain 42]
      [:prefers-border "true"]
      [:prefers-border 1])
    (are [bad-uri] (thrown-with-msg? clojure.lang.ExceptionInfo #"must start with ui://"
                                     (apps/html-resource bad-uri html))
      "file:///app.html" "ui://" "ui://  " nil 42)
    (are [bad-html] (thrown-with-msg? clojure.lang.ExceptionInfo #"HTML must be a string"
                                      (apps/html-resource uri bad-html))
      nil 42 {:text html})))
