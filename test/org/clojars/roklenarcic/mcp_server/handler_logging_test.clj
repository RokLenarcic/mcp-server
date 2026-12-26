(ns org.clojars.roklenarcic.mcp-server.handler-logging-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.impl :as log-impl]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as logging]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern-handler]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as l.logging]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]))

;; ---------------------------------------------------------------------------
;; loggable? predicate

(deftest loggable-test
  (testing "message at exactly the threshold is forwarded"
    (are [threshold msg-level] (logging/loggable? threshold msg-level)
      :debug     :debug
      :warning   :warning
      :emergency :emergency))

  (testing "message above the threshold is forwarded"
    (are [threshold msg-level] (logging/loggable? threshold msg-level)
      :debug   :info
      :debug   :emergency
      :warning :error
      :error   :critical))

  (testing "message below the threshold or unknown is suppressed"
    (are [threshold msg-level] (not (logging/loggable? threshold msg-level))
      :error   :debug
      :error   :info
      :error   :warning
      :warning :debug
      :warning :info
      :debug   :bogus
      :debug   nil)))

;; ---------------------------------------------------------------------------
;; do-log — client notification behaviour

(defn- run-do-log
  "Calls l.logging/do-log with send-notification captured and returns the sent vector."
  [threshold level logger msg details]
  (let [notifications (atom [])
        session (atom (cond-> {::mcp/send-to-client (fn [_])}
                        threshold (assoc ::mcp/logging-level threshold :serde nil)))]
    (with-redefs [rpc/send-notification
                  (fn [_ _ method params] (swap! notifications conj {:method method :params params}))]
      (l.logging/do-log session nil level logger msg details))
    @notifications))

(deftest do-log-test
  (are [threshold level logger msg details expected]
       (= expected (run-do-log threshold level logger msg details))
    nil      :error   "my-logger" "boom"             nil           []
    :error   :debug   "my-logger" "verbose detail"   {:k 1}        []
    :warning :warning "my-logger" "heads up"         nil
    [{:method "notifications/message"
      :params {:level "warning" :logger "my-logger" :data {:message "heads up" :details nil}}}]
    :warning :error   "svc"       "something failed" {:detail "x"}
    [{:method "notifications/message"
      :params {:level "error" :logger "svc" :data {:message "something failed" :details {:detail "x"}}}}]))

(deftest request-log-msg-test
  (let [serde (cheshire/serde {})
        srv (server/create-server {:server-info (server/server-info "test" "1" :logging :warning)
                                   :serde serde})]
    (doseq [era [:modern :legacy]]
      (testing (name era)
        (let [sent (atom [])
              transport {::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))}
              request (if (= era :modern)
                        (common/exchange (assoc transport :server srv) {:_meta {"io.modelcontextprotocol/logLevel" "warning"}})
                        (common/exchange (request/create (runtime/new-session srv transport)) {}))]
          (is (= {:returns [nil nil nil]
                  :sent [{:jsonrpc "2.0" :method "notifications/message"
                          :params {:level "error" :logger "svc" :data {:message "boom" :details nil}}}]}
                 {:returns (mapv #(c/log-msg request % "svc" "boom" nil) ["info" "error" :other/error])
                  :sent @sent})))))))

(deftest legacy-logging-reconfiguration-test
  (let [info (server/server-info "test" "1" :logging :info)
        serde (cheshire/serde {})
        srv (server/create-server {:server-info info :serde serde})
        sent (atom [])
        session (runtime/new-session srv {::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))})]
    (l.logging/logging-set-level (request/create session) {:level "debug"})
    (l.logging/do-log session nil :debug nil "before" nil)
    (server/configure! srv {:server-info (dissoc info :logging)})
    (l.logging/do-log session nil :info nil "disabled" nil)
    (server/configure! srv {:server-info info})
    (l.logging/do-log session nil :debug nil "after" nil)
    (is (= ["before" "after"] (mapv #(get-in % [:params :data :message]) @sent)))))

;; ---------------------------------------------------------------------------
;; logging/setLevel handler

(deftest logging-set-level-test
  (are [input expected]
       (let [session (atom {})
             result (l.logging/logging-set-level (request/create session) {:level input})]
         (= expected {:result result :level (::mcp/logging-level @session)}))
    "warning" {:result {} :level :warning}
    "debug"   {:result {} :level :debug}
    "LOUD"    {:result (c/invalid-params "Unsupported logging level LOUD") :level nil}))

(deftest message-params-test
  (is (= {:level "info" :data {:message "m" :details nil}}
         (logging/message-params :info nil "m" nil)))
  (is (= {:level "info" :logger "app" :data {:message "m" :details nil}}
         (logging/message-params :info "app" "m" nil))))

(deftest parse-level-test
  (testing "namespaced keywords and unknown levels are rejected"
    (are [level] (nil? (logging/parse-level level))
      :mcp/debug
      "mcp/debug"
      "LOUD"
      {:a 1}
      nil
      123))

  (testing "all string and keyword levels are parsed"
    (are [level expected] (= expected (logging/parse-level level))
      "debug"     :debug
      :debug      :debug
      "info"      :info
      :info       :info
      "notice"    :notice
      :notice     :notice
      "warning"   :warning
      :warning    :warning
      "error"     :error
      :error      :error
      "critical"  :critical
      :critical   :critical
      "alert"     :alert
      :alert      :alert
      "emergency" :emergency
      :emergency  :emergency))

  (testing "unknown strings are not interned as keywords"
    (let [unseen (str "unseen-mcp-log-level-" (java.util.UUID/randomUUID))]
      (is (= {:parsed nil :interned nil}
             {:parsed (logging/parse-level unseen)
              :interned (find-keyword unseen)})))))

(deftest log-locally-unknown-level-test
  (testing "a level without a tools.logging equivalent does not throw"
    (is (= :ok (try (logging/log-locally nil "logger" "msg" nil)
                    :ok
                    (catch Throwable _ :threw))))))

(deftest log-locally-level-gating-test
  (let [writes (atom [])
        pr-calls (atom 0)
        enabled-levels (atom #{:error})
        logger (reify log-impl/Logger
                 (enabled? [_ level] (contains? @enabled-levels level))
                 (write! [_ level throwable msg]
                   (swap! writes conj {:level level :throwable throwable :msg msg})))
        factory (reify log-impl/LoggerFactory
                  (name [_] "test")
                  (get-logger [_ _] logger))]
    (binding [log/*logger-factory* factory]
      (with-redefs [pr-str (fn [x] (swap! pr-calls inc) (str "PR:" x))]
        (logging/log-locally :debug "app" "ignored" {:heavy true})
        (logging/log-locally "critical" "app" "boom" {:k 1})
        (is (= {:pr-calls 1
                :writes [{:level :error :throwable nil :msg "app boom PR:{:k 1}"}]}
               {:pr-calls @pr-calls
                :writes @writes}))))))

(deftest server-info-logging-test
  (testing "server-info stores a valid logging level and rejects unknown ones"
    (is (= {:name "n" :version "1" :logging :warning}
           (server/server-info "n" "1" :logging "warning")))
    (is (thrown? clojure.lang.ExceptionInfo (server/server-info "n" "1" :logging "LOUD")))))

(deftest modern-log-level-error-shape-test
  (testing "an invalid _meta log level is reported with the same data shape as other _meta errors"
    (is (= (c/invalid-params "Invalid io.modelcontextprotocol/logLevel value"
                             {:invalidMeta ["io.modelcontextprotocol/logLevel"]})
           (modern-handler/validate-meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
                                          "io.modelcontextprotocol/clientCapabilities" {}
                                          "io.modelcontextprotocol/logLevel" "LOUD"}
                                         nil)))))

(deftest wrap-logging-enabled-test
  (let [handler (l.logging/wrap-logging-enabled (fn [_ _] {}))]
    (are [logging expected] (= expected (handler (request/create (atom {:server-info {:logging logging}})) {:level "debug"}))
      :info {}
      nil (c/->JSONRPCError -32601 "Method 'logging/setLevel' not found." nil))))
