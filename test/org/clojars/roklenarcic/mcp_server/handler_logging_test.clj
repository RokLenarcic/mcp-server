(ns org.clojars.roklenarcic.mcp-server.handler-logging-test
  (:require [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.impl :as log-impl]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as logging]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern-handler]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as l.logging]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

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

  (testing "message below the threshold is suppressed"
    (are [threshold msg-level] (not (logging/loggable? threshold msg-level))
      :error   :debug
      :error   :info
      :error   :warning
      :warning :debug
      :warning :info)))

;; ---------------------------------------------------------------------------
;; do-log — client notification behaviour

(defn- make-session
  "Minimal session atom for logging tests."
  [logging-level]
  (atom {::mcp/logging-level logging-level
         :serde              nil
         ::mcp/send-to-client (fn [_])}))

(deftest do-log-no-threshold-test
  (testing "nothing sent to client when logging-level is not configured"
    (let [notifications (atom [])
          session       (atom {::mcp/send-to-client (fn [_])})]
      (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification
                    (fn [_ method params] (swap! notifications conj {:method method :params params}))]
        (l.logging/do-log session :error "my-logger" "boom" nil))
      (is (empty? @notifications)))))

(deftest do-log-filtered-test
  (testing "message below threshold is NOT forwarded"
    (let [notifications (atom [])
          session       (make-session :error)]
      (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification
                    (fn [_ method params] (swap! notifications conj {:method method :params params}))]
        (l.logging/do-log session :debug "my-logger" "verbose detail" {:k 1}))
      (is (empty? @notifications))))

  (testing "message at threshold IS forwarded"
    (let [notifications (atom [])
          session       (make-session :warning)]
      (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification
                    (fn [_ method params] (swap! notifications conj {:method method :params params}))]
        (l.logging/do-log session :warning "my-logger" "heads up" nil))
      (is (= 1 (count @notifications)))))

  (testing "message above threshold IS forwarded"
    (let [notifications (atom [])
          session       (make-session :warning)]
      (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification
                    (fn [_ method params] (swap! notifications conj {:method method :params params}))]
        (l.logging/do-log session :error "my-logger" "bad thing" {:detail "x"}))
      (is (= 1 (count @notifications))))))

(deftest do-log-notification-shape-test
  (testing "notification carries actual message level, not the threshold"
    (let [notifications (atom [])
          session       (make-session :warning)]   ; threshold = :warning
      (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification
                    (fn [_ method params] (swap! notifications conj {:method method :params params}))]
        ;; log at :error while threshold is :warning — level in notification must be "error"
        (l.logging/do-log session :error "svc" "something failed" nil))
      (is (match? [{:method "notifications/message"
                    :params {:level  "error"
                             :logger "svc"
                             :data   {:message "something failed"}}}]
                  @notifications)))))

;; ---------------------------------------------------------------------------
;; logging/setLevel handler

(deftest logging-set-level-test
  (testing "valid level is stored in session"
    (let [session (atom {})]
      (l.logging/logging-set-level session nil {:level "warning"})
      (is (= :warning (::mcp/logging-level @session)))))

  (testing "valid level returns empty map"
    (let [session (atom {})]
      (is (= {} (l.logging/logging-set-level session nil {:level "debug"})))))

  (testing "invalid level returns an error"
    (let [session (atom {})
          result  (l.logging/logging-set-level session nil {:level "LOUD"})]
      (is (= (c/invalid-params "Unsupported logging level LOUD")
             result)))))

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

(deftest unknown-level-not-loggable-test
  (testing "unknown message levels are never forwarded, even at the lowest threshold"
    (is (false? (logging/loggable? :debug :bogus)))
    (is (false? (logging/loggable? :debug nil)))))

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
        (logging/log-locally :critical "app" "boom" {:k 1})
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
                             {:invalid ["io.modelcontextprotocol/logLevel"]})
           (modern-handler/validate-meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
                                          "io.modelcontextprotocol/clientCapabilities" {}
                                          "io.modelcontextprotocol/logLevel" "LOUD"}
                                         nil)))))

(deftest wrap-logging-enabled-test
  (let [handler (l.logging/wrap-logging-enabled (fn [_ _ _] {}))]
    (are [logging expected] (= expected (handler (atom {:server-info {:logging logging}}) nil {:level "debug"}))
      :info {}
      nil (c/->JSONRPCError -32601 "Method 'logging/setLevel' not found." nil))))
