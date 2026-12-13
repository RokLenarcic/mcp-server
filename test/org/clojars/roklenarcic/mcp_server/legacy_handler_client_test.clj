(ns org.clojars.roklenarcic.mcp-server.legacy-handler-client-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.resources :as resources])
  (:import (java.io IOException)
           (java.util.concurrent CancellationException CompletableFuture ExecutionException TimeUnit)))

(def ^:private serde (charred/serde {}))

(deftest change-watcher-continues-after-send-failure-test
  (let [attempted (atom [])
        observed (atom nil)
        session (atom {::mcp/initialized? true
                       ::mcp/serde serde
                       ::mcp/send-to-client (fn [message]
                                              (let [method (:method (rpc/json-deserialize serde message))]
                                                (swap! attempted conj method)
                                                (when (= "notifications/tools/list_changed" method)
                                                  (throw (IOException. "Broken pipe")))))})
        handlers {:tools {"tool" {}} :prompts {"prompt" {}} :resource-templates {"template" {}}}]
    (add-watch session ::list-changes client/change-watcher)
    (add-watch session ::observe (fn [_ _ _ new] (reset! observed (::mcp/handlers new))))
    (let [updated (swap! session assoc ::mcp/handlers handlers)]
      (is (= {:updated handlers :observed handlers
              :attempted ["notifications/tools/list_changed"
                          "notifications/prompts/list_changed"
                          "notifications/resources/list_changed"]}
             {:updated (::mcp/handlers updated) :observed @observed :attempted @attempted})))))

(deftest change-watcher-respects-resources-supports-list-changed-test
  (are [supports? expected]
       (let [sent (atom [])
             res (when (some? supports?)
                   (reify
                     resources/Resources
                     (read-resource [_ _ _] nil)
                     resources/ResourceListing
                     (list-resources [_ _ _] {:resources []})
                     (supports-list-changed? [_] supports?)))
             session (atom {::mcp/initialized? true
                            ::mcp/serde serde
                            ::mcp/handlers (cond-> {} res (assoc :resources-provider res))
                            ::mcp/send-to-client (fn [msg]
                                                   (swap! sent conj (:method (rpc/json-deserialize serde msg))))})]
         (add-watch session ::list-changes client/change-watcher)
         (swap! session assoc-in [::mcp/handlers :resource-templates] {"t" {:name "t" :uriTemplate "file:///{x}"}})
         (= expected @sent))
    false []
    true ["notifications/resources/list_changed"]
    nil ["notifications/resources/list_changed"]))

(deftest elicitation-capability-test
  (testing "form elicitation needs a form capability, or a bare elicitation object for backward compatibility"
    (are [capabilities expected] (= expected
                                    (let [exchange (legacy/create-req-session (atom {::mcp/client-capabilities capabilities}) nil nil)]
                                      (with-redefs [client/do-elicitation (fn [& _] :form-sent)
                                                    client/do-elicitation-url (fn [& _] :url-sent)]
                                        [(legacy/elicitation exchange "msg" {})
                                         (legacy/elicitation-url exchange "msg" "https://example.com" "id")])))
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
                                         (reset! seen (contains? @(c/context exchange) ::mcp/roots)))}})]
    (legacy/handle-changed-root session nil nil)
    (is (false? @seen))))

(deftest legacy-request-protocol-test
  (testing "legacy exchange implements unified core/Request protocol"
    (let [sent (atom [])
          session (atom {::mcp/serde serde
                         ::mcp/client-info {:name "old-client" :version "1.0"}
                         ::mcp/client-capabilities {:roots {}}
                         ::mcp/protocol-version "2025-11-25"
                         ::mcp/send-to-client #(swap! sent conj (rpc/json-deserialize serde %))})
          exchange (legacy/create-req-session session
                                              {:ring :req
                                               ::mcp/request-id 7
                                               ::mcp/exchange-fn identity
                                               ::mcp/send-to-client identity}
                                              {:_meta {"com.example/trace" "abc" :progressToken "p1"}
                                               :inputResponses {:k {:action "accept"}}
                                               :requestState "ignored"})
          sender (c/notification-sender exchange)
          progress-sent? (c/report-progress exchange {:progress 1 :total 2})
          custom-sent? (sender "notifications/custom" {:x 1})]
      (is (= {:request? true
              :legacy? true
              :same-context? true
              :transport-meta {:ring :req ::mcp/request-id 7}
              :request-meta {"com.example/trace" "abc" :progressToken "p1"}
              :client-spec {:clientInfo {:name "old-client" :version "1.0"}
                            :capabilities {:roots {}}
                            :protocolVersion "2025-11-25"}
              :protocol-version "2025-11-25"
              :input-responses nil
              :request-state nil
              :has-sender? true
              :progress-sent? true
              :custom-sent? true
              :sent [{:jsonrpc "2.0" :method "notifications/progress" :params {:progress 1 :total 2 :progressToken "p1"}}
                     {:jsonrpc "2.0" :method "notifications/custom" :params {:x 1}}]}
             {:request? (satisfies? c/Request exchange)
              :legacy? (legacy/legacy-exchange? exchange)
              :same-context? (identical? session (c/context exchange))
              :transport-meta (c/transport-meta exchange)
              :request-meta (c/request-meta exchange)
              :client-spec (c/client-spec exchange)
              :protocol-version (c/protocol-version exchange)
              :input-responses (c/input-responses exchange)
              :request-state (c/request-state exchange)
              :has-sender? (fn? sender)
              :progress-sent? progress-sent?
              :custom-sent? custom-sent?
              :sent @sent})))))

(deftest cancelled-future-fallback-and-capture-test
  (testing "untracked exchange returns nil when cancellation is unavailable"
    (let [exchange (legacy/create-req-session (atom {}) {} {})]
      (is (nil? (c/cancelled-future exchange)))))

  (testing "exchange retains its copy and reason after cancellation completes the future"
    (let [cancelled (CompletableFuture.)
          session (atom {})
          exchange (legacy/create-req-session session {::mcp/request-id 42
                                                       ::mcp/cancelled-future cancelled
                                                       ::mcp/cancel-request (fn [_ _])} {})
          copy (c/cancelled-future exchange)]
      (common/handle-request-cancelled session
                                       {::mcp/cancel-request (fn [id reason]
                                                               (when (= 42 id)
                                                                 (.complete cancelled reason)))}
                                       {:requestId 42 :reason "user aborted"})
      (let [fut (c/cancelled-future exchange)]
        (is (= {:transport-meta {::mcp/request-id 42}
                :same-copy? true :original? false :reason "user aborted"}
               {:transport-meta (c/transport-meta exchange)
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

(deftest list-roots-cache-eviction-test
  (testing "evicts cached roots delay on a client error, disconnect, or synchronous send failure"
    (doseq [mode [:error :disconnect :throw]]
      (let [attempt (atom 0)
            session (atom {::mcp/initialized? true
                           ::mcp/serde serde
                           ::mcp/client-capabilities {:roots {:listChanged true}}})]
        (swap! session assoc ::mcp/send-to-client
               (fn [msg]
                 (let [parsed (rpc/json-deserialize serde msg)]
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
          :disconnect (let [f1 (client/list-roots session nil)]
                        (l.rpc/fail-session-requests! session)
                        (is (thrown? ExecutionException (.get ^CompletableFuture f1 1 TimeUnit/SECONDS)))))
        (is (not (contains? @session ::mcp/roots)) (str "mode " mode " should evict poisoned cache"))
        (let [f2 (client/list-roots session nil)]
          (is (= [{:uri "file:///ok" :name "ok"}] (.get ^CompletableFuture f2 1 TimeUnit/SECONDS))))))))

(deftest cached-list-roots-caller-cancellation-test
  (let [sent (atom [])
        session (atom {::mcp/serde serde
                       ::mcp/client-capabilities {:roots {:listChanged true}}
                       ::mcp/send-to-client #(swap! sent conj (rpc/json-deserialize serde %))})
        roots [{:uri "file:///ok" :name "ok"}]
        ^CompletableFuture first-caller (client/list-roots session nil)
        ^CompletableFuture second-caller (client/list-roots session nil)]
    (try
      (is (.cancel first-caller true))
      (is (thrown? CancellationException (.get first-caller 1 TimeUnit/SECONDS)))
      (l.rpc/handle-client-response session nil {:id (:id (first @sent)) :result {:roots roots}})
      (is (= {:second roots :later roots :methods ["roots/list"]}
             {:second (.get second-caller 1 TimeUnit/SECONDS)
              :later (.get ^CompletableFuture (client/list-roots session nil) 1 TimeUnit/SECONDS)
              :methods (mapv :method @sent)}))
      (finally (l.rpc/fail-session-requests! session)))))

(deftest list-roots-invalid-capabilities-test
  (are [caps] (let [sent (atom [])
                    session (atom {::mcp/serde serde
                                   ::mcp/client-capabilities caps
                                   ::mcp/send-to-client #(swap! sent conj %)})]
                (= [[] []] [(.get ^CompletableFuture (client/list-roots session nil) 1 TimeUnit/SECONDS) @sent]))
    nil
    "invalid"
    ["roots"]
    {:roots true}
    {:roots []}))
