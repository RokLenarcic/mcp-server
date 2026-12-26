(ns org.clojars.roklenarcic.mcp-server.legacy-dispatch-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch :as dispatch]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]))

(deftest wrap-table-test
  (let [table (dispatch/wrap-table {"initialize" (fn [_ _] {:initialized true})
                                    "ping" [(fn [_ _] {}) :request]
                                    "custom" (fn [_ _] {:custom true})})
        uninitialized (atom {})
        initialized (atom {::mcp/initialized? true})]
    (is (= {:initialize nil :ping :request :custom nil}
           {:initialize (second (get table "initialize"))
            :ping (second (get table "ping"))
            :custom (second (get table "custom"))}))

    (testing "custom methods require an initialized session"
      (is (= (c/invalid-params "Session not initialized.")
             ((first (get table "custom")) {:session uninitialized} {}))))

    (testing "handshake methods do not require an initialized session"
      (is (= {:initialized true} ((first (get table "initialize")) {:session uninitialized} {})))
      (is (= {} ((first (get table "ping")) {:session uninitialized} nil))))

    (testing "initialized sessions reach custom methods"
      (is (= {:custom true} ((first (get table "custom")) {:session initialized} {}))))

    (testing "a bare handler checks progress tokens only on requests"
      (let [handler (first (get table "custom"))
            invoke #(handler {:session initialized :item-type %} {:_meta {"progressToken" nil}})]
        (is (= [{:invalidMeta ["progressToken"]} {:custom true}]
               [(:data (invoke :request)) (invoke :notification)]))))))

(deftest legacy-set-level-gating-test
  (let [table (dispatch/legacy-table {})
        [set-level kind] (get table "logging/setLevel")]
    (is (= :request kind))
    (testing "logging/setLevel is method not found when the server does not declare logging"
      (is (= (c/->JSONRPCError -32601 "Method 'logging/setLevel' not found." nil)
             (set-level
              (request/create (atom {::mcp/initialized? true :server-info {:logging nil}}))
              {:level "debug"}))))

    (testing "logging/setLevel requires an initialized session"
      (is (= (c/invalid-params "Session not initialized.")
             (set-level
              (request/create (atom {:server-info {:logging :info}}))
              {:level "debug"}))))

    (testing "logging/setLevel stores the level when logging is declared"
      (let [session (atom {::mcp/initialized? true :server-info {:logging :info}})]
        (is (= {} (set-level (request/create session) {:level "debug"})))
        (is (= :debug (::mcp/logging-level @session)))))))
