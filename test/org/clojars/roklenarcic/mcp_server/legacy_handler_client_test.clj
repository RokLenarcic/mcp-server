(ns org.clojars.roklenarcic.mcp-server.legacy-handler-client-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc])
  (:import (java.util.concurrent CancellationException CompletableFuture ExecutionException TimeUnit)))

(def ^:private serde (charred/serde {}))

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

(deftest req-cancelled-future-fallback-and-capture-test
  (testing "untracked exchange returns nil when cancellation is unavailable"
    (let [exchange (client/create-req-session (atom {}) {} {})]
      (is (nil? (c/req-cancelled-future exchange)))))

  (testing "exchange retains its copy and reason after cancellation completes the future"
    (let [cancelled (CompletableFuture.)
          session (atom {})
          exchange (client/create-req-session session {::mcp/request-id 42
                                                       ::mcp/cancelled-future cancelled
                                                       ::mcp/cancel-request (fn [_ _])} {})
          copy (c/req-cancelled-future exchange)]
      (common/handle-request-cancelled session
                                       {::mcp/cancel-request (fn [id reason]
                                                               (when (= 42 id)
                                                                 (.complete cancelled reason)))}
                                       {:requestId 42 :reason "user aborted"})
      (let [fut (c/req-cancelled-future exchange)]
        (is (= {:req-meta {::mcp/request-id 42}
                :same-copy? true :original? false :reason "user aborted"}
               {:req-meta (c/req-meta exchange)
                :same-copy? (identical? copy fut)
                :original? (identical? cancelled fut)
                :reason (.getNow fut ::missing)}))))))

(deftest send-request-progress-and-cancel-propagation-test
  (testing "cancelling send-request with a progress callback sends notifications/cancelled once and cleans up progress"
    (let [sent (atom [])
          session (atom {::mcp/initialized? true
                         ::mcp/serde serde
                         ::mcp/send-to-client #(swap! sent conj (rpc/json-deserialize serde %))})
          progress-events (atom [])
          fut (client/send-request session "sampling/createMessage" {} #(swap! progress-events conj %))
          req (first @sent)
          token (get-in req [:params :_meta :progressToken])]
      (client/handle-progress session nil {:progressToken token :progress 1})
      (let [c1 (.cancel fut true)
            c2 (.cancel fut true)]
        (is (= {:c1 true :c2 false :progress [{:progressToken token :progress 1}]
                :progress-map {} :cancel-notifs [{:jsonrpc "2.0" :method "notifications/cancelled"
                                                  :params {:requestId (:id req)}}]}
               {:c1 c1 :c2 c2
                :progress @progress-events
                :progress-map (::mcp/client-progress @session)
                :cancel-notifs (vec (rest @sent))})))))

  (testing "send failure cleans up progress token"
    (let [session (atom {::mcp/serde serde
                         ::mcp/send-to-client (fn [_] (throw (ex-info "transport down" {})))})]
      (is (thrown? clojure.lang.ExceptionInfo
                   (client/send-request session "sampling/createMessage" {} identity)))
      (is (= {} (::mcp/client-progress @session)))))

  (testing "progress callbacks are isolated per session"
    (let [seen (atom [])
          session-a (atom {::mcp/initialized? true ::mcp/serde serde ::mcp/send-to-client (fn [_])})
          session-b (atom {::mcp/initialized? true ::mcp/serde serde ::mcp/send-to-client (fn [_])})
          fut (client/send-request session-a "sampling/createMessage" {} #(swap! seen conj %))
          token (first (keys (::mcp/client-progress @session-a)))]
      (try
        (client/handle-progress session-b nil {:progressToken token :progress 50})
        (is (= [] @seen))
        (finally (.cancel fut false))))))

(deftest list-roots-cache-eviction-and-cancel-test
  (testing "evicts cached roots delay on failure, cancellation, and sync send error so retries succeed"
    (doseq [mode [:error :cancel :throw]]
      (let [sent (atom [])
            attempt (atom 0)
            session (atom {::mcp/initialized? true
                           ::mcp/serde serde
                           ::mcp/client-capabilities {:roots {:listChanged true}}})]
        (swap! session assoc ::mcp/send-to-client
               (fn [msg]
                 (let [parsed (rpc/json-deserialize serde msg)]
                   (swap! sent conj parsed)
                   (when (= "roots/list" (:method parsed))
                     (let [n (swap! attempt inc)]
                       (cond
                         (and (= 1 n) (= :throw mode))
                         (throw (ex-info "send failed" {}))

                         (and (= 1 n) (= :error mode))
                         (l.rpc/handle-client-response
                          session nil {:id (:id parsed)
                                       :error {:code -32603 :message "boom"}})

                         (= 2 n)
                         (l.rpc/handle-client-response
                          session nil {:id (:id parsed)
                                       :result {:roots [{:uri "file:///ok" :name "ok"}]}})))))))
        (case mode
          :throw (is (thrown? clojure.lang.ExceptionInfo (client/list-roots session nil)))
          :error (let [f1 (client/list-roots session nil)]
                   (is (thrown? ExecutionException (.get ^CompletableFuture f1 1 TimeUnit/SECONDS))))
          :cancel (let [f1 (client/list-roots session nil)]
                    (is (true? (.cancel ^CompletableFuture f1 true)))
                    (is (thrown? CancellationException (.get ^CompletableFuture f1 1 TimeUnit/SECONDS)))))
        (is (not (contains? @session ::mcp/roots)) (str "mode " mode " should evict poisoned cache"))
        (let [f2 (client/list-roots session nil)]
          (is (= [{:uri "file:///ok" :name "ok"}] (.get ^CompletableFuture f2 1 TimeUnit/SECONDS))))
        (when (= :cancel mode)
          (let [first-id (:id (first @sent))]
            (is (= [{:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId first-id}}]
                   (filterv #(= "notifications/cancelled" (:method %)) @sent)))))))))
