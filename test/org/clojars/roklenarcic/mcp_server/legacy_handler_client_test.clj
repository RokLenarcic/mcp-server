(ns org.clojars.roklenarcic.mcp-server.legacy-handler-client-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]))

(deftest elicitation-capability-test
  (testing "form elicitation needs a form capability, or a bare elicitation object for backward compatibility"
    (are [capabilities expected] (= expected
                                    (let [exchange (client/create-req-session (atom {::mcp/client-capabilities capabilities}) nil nil)]
                                      (with-redefs [client/do-elicitation (fn [& _] :form-sent)
                                                    client/do-elicitation-url (fn [& _] :url-sent)]
                                        [(c/elicitation exchange "msg" {})
                                         (c/elicitation-url exchange "msg" "https://example.com" "id")])))
      {:elicitation {}} [:form-sent nil]
      {:elicitation {:form {}}} [:form-sent nil]
      {:elicitation {:url {}}} [nil :url-sent]
      {} [nil nil])))

(deftest roots-cache-cleared-before-callback-test
  (let [seen (atom nil)
        session (atom {::mcp/initialized? true
                       ::mcp/roots (delay [])
                       ::mcp/handlers {:roots-changed-callback
                                       (fn [exchange]
                                         (reset! seen (contains? @(c/get-session exchange) ::mcp/roots)))}})]
    (client/handle-changed-root session nil nil)
    (is (false? @seen))))
