(ns org.clojars.roklenarcic.mcp-server.json-rpc-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.util.concurrent CompletableFuture CompletionException ExecutionException Executor TimeoutException)))

(def test-serde (charred/serde {}))

(deftest internal-error-response-test
  (let [failure (ex-info "Private serialization detail" {:private true})]
    (log-test/with-log
      (is (= {:response {:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}}
              :logged [[:error failure]]}
             {:response (rpc/internal-error-response 7 (CompletionException. failure))
              :logged (mapv (juxt :level :throwable) (log-test/the-log))})))))

(deftest parse-string-test
  (testing "Valid JSON-RPC messages"
    (are [json expected] (= expected (rpc/parse-string json test-serde))
      "{\"jsonrpc\":\"2.0\",\"method\":\"test\",\"params\":{\"a\":1},\"id\":123}"
      (parse/->request "test" {:a 1} 123)

      "{\"jsonrpc\":\"2.0\",\"method\":\"test\",\"params\":{\"a\":1}}"
      (parse/->notification "test" {:a 1})

      "{\"jsonrpc\":\"2.0\",\"result\":{\"success\":true},\"id\":123}"
      (parse/->notification :client-resp {:result {:success true} :id 123})))

  (testing "Invalid JSON-RPC messages and rejected batches"
    (are [json expected]
         (let [parsed (rpc/parse-string json test-serde)]
           (= expected {:item-type (:item-type parsed) :id (:id parsed) :code (get-in parsed [:error :code])}))
      "[{\"jsonrpc\":\"2.0\",\"method\":\"test1\",\"id\":1},{\"jsonrpc\":\"2.0\",\"method\":\"test2\",\"id\":2}]"
      {:item-type :error :id nil :code parse/INVALID_REQUEST}

      "invalid json{"
      {:item-type :error :id nil :code parse/PARSE_ERROR}

      "{\"method\":\"test\",\"id\":123}"
      {:item-type :error :id 123 :code parse/INVALID_REQUEST}

      "[]"
      {:item-type :error :id nil :code parse/INVALID_REQUEST})))

(deftest parse-record-creation-test
  (are [actual expected] (= expected (into {} actual))
    (parse/->request "test-method" {:param 1} 123)
    {:id 123 :result nil :error nil :method "test-method" :params {:param 1} :item-type :request}

    (parse/->notification "notify-method" {:data "test"})
    {:id nil :result nil :error nil :method "notify-method" :params {:data "test"} :item-type :notification}

    (parse/->error -32600 "Invalid Request" "error data" 456)
    {:id 456 :result nil :error {:code -32600 :message "Invalid Request" :data "error data"}
     :method nil :params nil :item-type :error}

    (parse/parse-error (Exception. "JSON parse failed"))
    {:id nil :result nil :error {:code parse/PARSE_ERROR :message "Parse error"}
     :method nil :params nil :item-type :error}

    (parse/parse-error (Exception. "JSON parse failed") true)
    {:id nil :result nil :error {:code parse/PARSE_ERROR :message "Parse error" :data "JSON parse failed"}
     :method nil :params nil :item-type :error}

    (parse/invalid-request "missing field" 789)
    {:id 789 :result nil :error {:code parse/INVALID_REQUEST :message "Invalid Request" :data "missing field"}
     :method nil :params nil :item-type :error}))

(deftest parse-request-validation-test
  (testing "Valid requests accept string and integer IDs and optional params"
    (are [id params] (= (parse/->request "test" params id)
                        (parse/parse-request {:jsonrpc "2.0" :method "test" :id id :params params}))
      0 {}
      1 nil
      "request-1" []))

  (testing "Only an absent ID makes a valid method call a notification"
    (is (= (parse/->notification "test")
           (parse/parse-request {:jsonrpc "2.0" :method "test"}))))

  (testing "Invalid envelopes always return an error, with the ID only if valid"
    (are [msg id data] (= (parse/invalid-request data id) (parse/parse-request msg))
      {:jsonrpc "1.0" :method "test" :id 1} 1 "Wrong JSONRPC version"
      {:jsonrpc "1.0" :method "test" :id []} nil "Wrong JSONRPC version"
      {:jsonrpc "2.0"} nil "Method must be a string"
      {:jsonrpc "2.0" :id 1} 1 "Method must be a string"
      {:jsonrpc "2.0" :method 123} nil "Method must be a string"
      {:jsonrpc "2.0" :method "test" :params false} nil "Params must be an object or array"
      {:jsonrpc "2.0" :method "test" :id "req" :params (apply str (repeat 65536 "x"))}
      "req" "Params must be an object or array"))

  (testing "Invalid IDs are rejected in both method calls and client responses"
    (are [id] (= (repeat 2 (parse/invalid-request "ID must be a string or integer" nil))
                 (map #(parse/parse-request (assoc % :jsonrpc "2.0" :id id))
                      [{:method "test"} {:result {}}]))
      nil false [] {} 1.5 1.0))

  (testing "Non-object JSON values return Invalid Request"
    (are [json] (= (parse/invalid-request "Message must be a JSON object" nil)
                   (rpc/parse-string json test-serde))
      "42" "true" "\"hello\"" "null")))

(deftest parse-client-response-validation-test
  (testing "Result and error are detected by field presence"
    (are [payload] (= (parse/->notification :client-resp (assoc payload :id 123))
                      (parse/parse-request (assoc payload :jsonrpc "2.0" :id 123)))
      {:result {:success true}}
      {:result false}
      {:result nil}
      {:error {:code -1 :message "oops"}}
      {:result nil :error {:code -1 :message "oops"}}
      {:result {} :error nil}))

  (testing "A reply needs an ID and must not have a method field"
    (are [payload id] (= (parse/invalid-request "A response must have an ID and exactly one of result or error, with no method" id)
                         (parse/parse-request (assoc payload :jsonrpc "2.0")))
      {:result nil} nil
      {:id 123 :method "test" :result {}} 123
      {:id 123 :method nil :result {}} 123
      {:id 123 :method "test" :result nil :error {:code -1 :message "oops"}} 123)))

(deftest json-serialization-test
  (testing "Object serialization"
    (let [obj {:test "value" :number 42}
          serialized (ser/serialize test-serde obj)]
      (is (string? serialized))
      (is (.contains serialized "test"))
      (is (.contains serialized "value"))))

  (testing "Vector serialization"
    (let [vec [{:id 1} {:id 2}]
          serialized (ser/serialize test-serde vec)]
      (is (string? serialized))
      (is (.startsWith serialized "["))
      (is (.endsWith serialized "]")))))

(deftest response-creation-test
  (testing "Success response"
    (is (= {:id 123 :jsonrpc "2.0" :result {:result "success"}}
           (rpc/make-response {:result "success"} 123))))

  (testing "Error response with JSONRPCError"
    (is (= {:error {:code -32602
                    :message "test error"}
            :id 456
            :jsonrpc "2.0"}
           (rpc/make-response (c/invalid-params "test error") 456))))

  (testing "Error response creation"
    (is (= {:error {:code -32600
                    :data "test data"
                    :message "Invalid Request"}
            :id 789
            :jsonrpc "2.0"}
           (rpc/make-error-response -32600 "Invalid Request" "test data" 789)))))

(deftest handle-parsed-test
  (let [handled (atom false)
        table {"test-method" [(fn [_ _] {:success true}) :request]
               "test-notification" [(fn [_ _] (reset! handled true)) :notification]
               "async-method" [(fn [_ _] (CompletableFuture/completedFuture {:async true})) :request]}]
    (are [msg expected-async? expected]
         (let [resp (test-in/dispatch (atom {}) table msg)
               async? (instance? CompletableFuture resp)]
           (= {:async? expected-async? :resp expected}
              {:async? async? :resp (if async? @resp resp)}))
      (parse/->request "test-method" {} 1)
      false {:jsonrpc "2.0" :result {:success true} :id 1}

      (parse/->request "unknown-method" {} 1)
      false {:jsonrpc "2.0"
             :error {:code parse/METHOD_NOT_FOUND :message "Method 'unknown-method' not found."}
             :id 1}

      (parse/->request "async-method" {} 1)
      true {:jsonrpc "2.0" :result {:async true} :id 1}

      (parse/->error -32600 "Test error" nil 123)
      false {:jsonrpc "2.0" :error {:code -32600 :message "Test error"} :id 123})

    (testing "Notification handling"
      (is (= {:resp nil :handled? true}
             {:resp (test-in/dispatch (atom {}) table
                                      (parse/->notification "test-notification" {}))
              :handled? @handled})))))

(defn- logged-exceptions []
  (into [] (keep (fn [{:keys [level throwable]}] (when throwable [level throwable]))) (log-test/the-log)))

(deftest handler-exception-response-test
  (let [failure (ex-info "Private detail" {:private true})
        request (parse/->request "test" {} "req-1")
        run (fn [context handler]
              (log-test/with-log
                (let [cancellation (cancel/lifecycle)
                      cancelled (cancel/cancelled-future cancellation)
                      resp (test-in/dispatch context {"test" [handler :request]}
                                             request {:lifecycle cancellation})]
                  {:response (if (instance? CompletableFuture resp) @resp resp)
                   :cancellation-outcome (.getNow cancelled ::pending)
                   :logged (logged-exceptions)})))
        throwing (fn [& _] (throw failure))
        deref-failed (fn [& _] @(CompletableFuture/failedFuture failure))
        failed (fn [& _]
                 (CompletableFuture/failedFuture
                  (CompletionException. (ExecutionException. (CompletionException. failure)))))]
    (are [expose? handler message]
         (= {:response {:jsonrpc "2.0" :id "req-1" :error {:code -32603 :message message}}
             :cancellation-outcome ::pending
             :logged [[:error failure]]}
            (run (atom {:expose-error-messages? expose?}) handler))
      nil throwing "Internal server error"
      nil deref-failed "Internal server error"
      nil failed "Internal server error"
      true throwing "Private detail"
      true deref-failed "Private detail"
      true failed "Private detail"
      "true" failed "Internal server error")
    (testing "explicitly returned errors keep their message and data"
      (is (= {:response {:jsonrpc "2.0" :id "req-1"
                         :error {:code -32603 :message "Try again" :data {:retry true}}}
              :cancellation-outcome ::pending
              :logged []}
             (run (atom {}) (constantly (c/internal-error "Try again" {:retry true}))))))))

(deftest synchronous-and-asynchronous-handler-errors-test
  (let [failure (IllegalStateException. "Private detail")
        request (parse/->request "test" {} 42)
        throwing (fn [& _] (throw failure))
        ;; The handler succeeds, but inspecting the returned envelope fails.
        bad-envelope (sorted-map-by throwing :jsonrpc "2.0")
        failed (fn [& _] (CompletableFuture/failedFuture (CompletionException. failure)))]
    (are [handler level message]
         (= {:response {:jsonrpc "2.0" :id 42 :error {:code -32603 :message message}}
             :logged [[level failure]]}
            (log-test/with-log
              (let [response (rpc/handle-resolved (request/create {} request {}) handler (:params request))]
                {:response (if (instance? CompletableFuture response) @response response)
                 :logged (logged-exceptions)})))
      throwing :error "Internal server error"
      failed :error "Internal server error"
      (constantly bad-envelope) :error "Internal server error"
      (constantly (CompletableFuture/completedFuture bad-envelope)) :error "Internal server error"
      (rpc/wrap-error throwing :warn {:expose-message? true}) :warn "Private detail"
      (rpc/wrap-error failed :warn {:expose-message? true}) :warn "Private detail")))

(deftest stack-overflow-response-test
  (let [failure (StackOverflowError.)
        req (request/create {} (parse/->request "test" {} 42) {})
        expected {:jsonrpc "2.0" :id 42 :error {:code -32603 :message "Internal server error"}}
        throwing (fn [& _] (throw failure))
        bad-envelope (sorted-map-by throwing :jsonrpc "2.0")]
    (doseq [[wrap level] [[identity :error] [#(rpc/wrap-error % :warn) :warn]]]
      (are [handler]
           (= [expected [[level failure]]]
              (log-test/with-log
                (let [reply (rpc/handle-resolved req (wrap handler) {})]
                  [(if (instance? CompletableFuture reply) @reply reply) (logged-exceptions)])))
        throwing
        (constantly (CompletableFuture/failedFuture failure))
        (constantly (CompletableFuture/failedFuture (CompletionException. (ExecutionException. failure))))))
    (testing "overflow while inspecting an asynchronously returned envelope"
      (log-test/with-log
        (is (= expected @(rpc/handle-resolved req (constantly (CompletableFuture/completedFuture bad-envelope)) {})))))
    (testing "custom parsers and response serializers"
      (let [serde (reify ser/Serializer
                    (deserialize [_ _] (throw failure))
                    (serialize [_ response]
                      (if (:result response) (throw failure) (ser/serialize test-serde response))))]
        (log-test/with-log
          (is (= [(parse/->error -32700 "Parse error" nil) expected]
                 [(rpc/parse-string "{}" serde)
                  (ser/deserialize test-serde (rpc/serialize-response serde (rpc/make-response {} 42)))])))))))

(deftest handler-errors-bypass-recovery-test
  (let [failure (AssertionError. "Handler invariant")
        request (parse/->request "test" {} 42)
        failed (CompletableFuture/failedFuture failure)]
    (doseq [wrap [identity #(rpc/wrap-error % :error)]]
      (are [handler] (identical? failure
                                 (try
                                   (let [response (rpc/handle-resolved (request/create {} request {}) (wrap handler) (:params request))]
                                     (if (instance? CompletableFuture response) @response response))
                                   (catch ExecutionException e (ex-cause e))
                                   (catch AssertionError e e)))
        (fn [& _] (throw failure))
        (fn [& _] @failed)
        (fn [& _] failed)))))

(deftest failed-notification-and-cancelled-request-test
  (let [failure (ex-info "Handler failed" {})
        context (atom {:expose-error-messages? true})]
    (testing "notification exceptions are logged without responding"
      (log-test/with-log
        (let [response (test-in/dispatch context {"test" [(fn [& _] (throw failure)) :notification]}
                                         (parse/->notification "test" {}))]
          (is (= {:response nil :logged [[:error failure]]}
                 {:response response :logged (logged-exceptions)})))))
    (testing "a request that fails after cancellation logs at :debug and suppresses response"
      (doseq [wrap [identity #(rpc/wrap-error % :warn)]]
        (log-test/with-log
          (let [pending (CompletableFuture.)
                cancellation (cancel/lifecycle)
                reply (test-in/dispatch context {"test" [(wrap (constantly pending)) :request]}
                                        (parse/->request "test" {} 1) {:lifecycle cancellation})]
            (cancel/on-cancel! cancellation #(.completeExceptionally pending (CompletionException. failure)))
            (cancel/cancel! cancellation "gone")
            (is (= {:response nil :logged [[:debug failure]]}
                   {:response @reply :logged (logged-exceptions)}))))
        (log-test/with-log
          (let [cancellation (cancel/lifecycle)
                reply (test-in/dispatch context {"test" [(wrap (fn [& _]
                                                                 (cancel/cancel! cancellation "gone")
                                                                 (throw failure))) :request]}
                                        (parse/->request "test" {} 2) {:lifecycle cancellation})]
            (is (= {:response nil :logged [[:debug failure]]}
                   {:response reply :logged (logged-exceptions)}))))))))

(deftest scheduled-cancellation-test
  (testing "cancelled while queued never invokes handler"
    (let [task (atom nil)
          executor (reify Executor (execute [_ runnable] (reset! task runnable)))
          cancellation (cancel/lifecycle)
          called (atom false)
          handler (fn [& _] (reset! called true))
          response (test-in/dispatch (test-in/test-server {:executor executor}) {"mutate" [handler :request]}
                                     (parse/->request "mutate" {} 1) {:lifecycle cancellation})]
      (cancel/cancel! cancellation "disconnected")
      (.run ^Runnable @task)
      (is (= {:called? false :response nil}
             {:called? @called :response @response}))))

  (testing "already cancelled before submit skips executor"
    (let [submitted? (atom false)
          called? (atom false)
          executor (reify Executor (execute [_ _] (reset! submitted? true)))
          cancellation (doto (cancel/lifecycle) (cancel/cancel! "disconnected"))
          response (test-in/dispatch (test-in/test-server {:executor executor}) {"mutate" [(fn [& _] (reset! called? true)) :request]}
                                     (parse/->request "mutate" {} 1) {:lifecycle cancellation})]
      (is (= [nil false false] [response @submitted? @called?])))))

(deftest cancelled-in-flight-and-nil-result-test
  (let [ctx (atom {})]
    (testing "pre-cancelled and in-flight sync/async handlers suppress responses"
      (let [pre-called (atom false)
            pre-resp (test-in/dispatch ctx {"op" [(fn [& _] (reset! pre-called true)) :request]}
                                       (parse/->request "op" {} 0) {:lifecycle (doto (cancel/lifecycle) (cancel/cancel! "gone"))})
            sync-cancel (cancel/lifecycle)
            sync-resp (test-in/dispatch ctx {"op" [(fn [& _] (cancel/cancel! sync-cancel "gone") {:ok true}) :request]}
                                        (parse/->request "op" {} 1) {:lifecycle sync-cancel})
            async-cancel (cancel/lifecycle)
            pending (CompletableFuture.)
            async-resp (test-in/dispatch ctx {"op" [(constantly pending) :request]}
                                         (parse/->request "op" {} 2) {:lifecycle async-cancel})]
        (cancel/cancel! async-cancel "gone")
        (.complete pending {:ok true})
        (is (= {:pre-called? false :pre nil :sync nil :async nil}
               {:pre-called? @pre-called :pre pre-resp :sync sync-resp :async @async-resp}))))
    (testing "non-cancelled handlers legitimately returning nil still produce a JSON-RPC result"
      (let [sync-resp (test-in/dispatch ctx {"op" [(constantly nil) :request]}
                                        (parse/->request "op" {} 1) {:lifecycle (cancel/lifecycle)})
            async-resp (test-in/dispatch ctx {"op" [(constantly (CompletableFuture/completedFuture nil)) :request]}
                                         (parse/->request "op" {} 2) {:lifecycle (cancel/lifecycle)})]
        (is (= {:sync {:jsonrpc "2.0" :result nil :id 1}
                :async {:jsonrpc "2.0" :result nil :id 2}}
               {:sync sync-resp :async @async-resp}))))))

(deftest legacy-immediate-response-test
  (let [session (atom {:serde test-serde})]
    (swap! session assoc ::mcp/send-to-client
           (fn [text]
             (let [id (:id (ser/deserialize test-serde text))]
               (l.rpc/handle-client-response (request/create session) {:id id :result {:immediate true}}))))
    (let [result (l.rpc/send-request session "test" {} 30)]
      (is (= {:result {:immediate true} :pending? false}
             {:result (deref result 1000 ::timeout)
              :pending? (l.rpc/has-pending-requests? session)})))))

(deftest legacy-send-failure-cleanup-test
  (doseq [failure-point [:serialize :send]]
    (let [error (ex-info "failed" {:at failure-point})
          serde (reify ser/Serializer
                  (serialize [_ value]
                    (if (= :serialize failure-point) (throw error) (ser/serialize test-serde value)))
                  (deserialize [_ text]
                    (ser/deserialize test-serde text)))
          session (atom {:serde serde ::mcp/send-to-client (fn [_] (throw error))})]
      (is (= {:error error :pending? false}
             {:error (try (l.rpc/send-request session "test" {} 30)
                          (catch Exception e e))
              :pending? (l.rpc/has-pending-requests? session)})))))

(deftest legacy-error-data-test
  (doseq [data ["detail" 42 [1 2] {:detail true} nil]]
    (let [sent-id (atom nil)
          session (atom {:serde test-serde
                         ::mcp/send-to-client #(reset! sent-id (:id (ser/deserialize test-serde %)))})
          result (l.rpc/send-request session "test" {} 30)]
      (l.rpc/handle-client-response (request/create session) {:id @sent-id :error {:code -1 :message "oops" :data data}})
      (is (= {:message "oops" :data {:code -1 :type :jsonrpc-client-error :data data} :pending? false}
             (merge (try (.get result 1 java.util.concurrent.TimeUnit/SECONDS)
                         (catch ExecutionException e
                           {:message (ex-message (.getCause e)) :data (ex-data (.getCause e))}))
                    {:pending? (l.rpc/has-pending-requests? session)}))))))

(deftest malformed-legacy-error-completes-the-pending-request-test
  (doseq [payload [nil false "oops" 42 [] {:code -1 :message 42} {:code -1}]]
    (let [sent (atom nil)
          session (atom {:serde test-serde
                         ::mcp/send-to-client #(reset! sent (ser/deserialize test-serde %))})
          result (l.rpc/send-request session "roots/list" nil 30)
          id (:id @sent)
          parsed (rpc/parse-string (ser/serialize test-serde {:jsonrpc "2.0" :id id :error payload}) test-serde)]
      (try
        (l.rpc/handle-client-response (request/create session) (:params parsed))
        (let [failure (try (.getNow result ::pending)
                           (catch CompletionException e (.getCause e)))]
          (is (= {:message "Malformed client error response" :type :jsonrpc-client-error :pending? false}
                 {:message (when (instance? Throwable failure) (ex-message failure))
                  :type (:type (ex-data failure))
                  :pending? (l.rpc/has-pending-requests? session)})))
        (finally (l.rpc/fail-session-requests! session "Test finished"))))))

(deftest malformed-legacy-reply-test
  (let [table (rpc/dispatch-for (:dispatch @(test-in/test-server)) false)
        sent (atom nil)
        session (atom {:serde test-serde
                       ::mcp/send-to-client #(reset! sent (ser/deserialize test-serde %))})
        result (l.rpc/send-request session "roots/list" nil nil)
        id (:id @sent)
        reply {:id id :result {:roots []} :error nil}
        dispatch #(test-in/dispatch session table (parse/parse-request (assoc % :jsonrpc "2.0")))]
    (testing "opposite-direction calls and unknown reply IDs leave the request pending"
      (is (= [{:jsonrpc "2.0" :id id :result {}} parse/INVALID_REQUEST nil false]
             [(dispatch {:id id :method "ping"})
              (get-in (dispatch (assoc reply :method "ping")) [:error :code])
              (dispatch (assoc reply :id (inc id)))
              (.isDone result)])))
    (testing "the matching reply fails the caller without sending a JSON-RPC response"
      (is (= [nil :jsonrpc-client-error false]
             [(dispatch reply)
              (try (.getNow result ::pending)
                   (catch CompletionException e (:type (ex-data (ex-cause e)))))
              (l.rpc/has-pending-requests? session)])))))

(deftest malformed-legacy-reply-timeout-test
  (let [sent (atom [])
        session (atom {:serde test-serde
                       ::mcp/send-to-client #(swap! sent conj (ser/deserialize test-serde %))})
        expire (atom nil)
        cleanups (atom 0)
        entered (promise)
        release (promise)
        cleanup #(do (swap! cleanups inc) (deliver entered true) (deref release 3000 nil))
        result (with-redefs [l.rpc/schedule-timeout! (fn [_ _ _ expire!] (reset! expire expire!))]
                 (l.rpc/send-request session nil "roots/list" nil 30 {:on-done cleanup}))
        reply {:id (:id (first @sent)) :result nil :error {:code -1 :message "oops"}}
        handler (future (l.rpc/handle-client-response (request/create session) reply))]
    (try
      (is (true? (deref entered 2000 false)))
      (@expire (TimeoutException.))
      (is (false? (.isDone result)))
      (finally (deliver release true)))
    (is (= [nil "Malformed client response: both result and error are present" 1 ["roots/list"] false]
           [(deref handler 2000 ::timeout)
            (try (.getNow result ::pending)
                 (catch CompletionException e (ex-message (ex-cause e))))
            @cleanups (mapv :method @sent) (l.rpc/has-pending-requests? session)]))))

(deftest client-request-management-test
  (testing "pending requests are scoped per session atom even when ::mcp/id matches"
    (let [sent-a (atom nil)
          sent-b (atom nil)
          session-a (atom {::mcp/id "same-id" :serde test-serde
                           ::mcp/send-to-client #(reset! sent-a (:id (ser/deserialize test-serde %)))})
          session-b (atom {::mcp/id "same-id" :serde test-serde
                           ::mcp/send-to-client #(reset! sent-b (:id (ser/deserialize test-serde %)))})
          fut-a (l.rpc/send-request session-a "roots/list" nil nil)
          fut-b (l.rpc/send-request session-b "roots/list" nil nil)]
      (try
        (l.rpc/fail-session-requests! session-a "Replaced")
        (is (= {:a-failed? true :b-done? false :a-pending? false :b-pending? true}
               {:a-failed? (.isCompletedExceptionally fut-a)
                :b-done? (.isDone fut-b)
                :a-pending? (l.rpc/has-pending-requests? session-a)
                :b-pending? (l.rpc/has-pending-requests? session-b)}))
        (finally
          (.cancel fut-b false))))))

(deftest resolve-bare-handler-test
  (let [handler (constantly :ok)
        table {"custom" handler}]
    (are [kind] (identical? handler (rpc/resolve-method table kind "custom"))
      :request
      :notification)))

(deftest middleware-test
  (let [base (fn [& _] "original")
        prefix-mw (fn [handler prefix] (fn [& args] (str prefix "-" (apply handler args))))
        wrap-with (fn [prefix] #(prefix-mw % prefix))]
    (are [mws expected] (= expected ((rpc/apply-middleware base mws) {} {}))
      [(wrap-with "wrapped")] "wrapped-original"
      [(wrap-with "m1") (wrap-with "m2")] "m1-m2-original"
      [[prefix-mw "test"]] "test-original")
    (let [table {"method1" [(fn [& _] "result1") :request]
                 "method2" [(fn [& _] "result2") :request]}
          wrapped (rpc/with-middleware table [(wrap-with "wrapped")])]
      (is (= ["wrapped-result1" "wrapped-result2"]
             (mapv #((first (get wrapped %)) {} {}) ["method1" "method2"]))))))

(deftest era-specific-middleware-test
  (let [handler (fn [& _] "original")
        middleware (fn [handler]
                     (fn [& args] (str "wrapped-" (apply handler args))))
        legacy {"test" [handler :request]}
        modern {"test" [handler :request]}
        dispatch (rpc/dispatch legacy modern)
        results (fn [dispatch]
                  (mapv #((first (get (rpc/dispatch-for dispatch %) "test")) nil nil) [false true]))]
    (are [actual expected] (= expected (results actual))
      (rpc/with-middleware dispatch [middleware]) ["wrapped-original" "wrapped-original"]
      (rpc/with-middleware dispatch [middleware] :legacy) ["wrapped-original" "original"]
      (rpc/with-middleware dispatch [middleware] :modern) ["original" "wrapped-original"])
    (is (= [true true]
           [(identical? modern (:modern (rpc/with-middleware dispatch [middleware] :legacy)))
            (identical? legacy (:legacy (rpc/with-middleware dispatch [middleware] :modern)))]))
    (is (= "wrapped-original" ((first (get (rpc/with-middleware legacy [middleware] :legacy) "test")) nil nil)))
    (are [table era] (thrown? clojure.lang.ExceptionInfo (rpc/with-middleware table [middleware] era))
      legacy :modern
      dispatch :unknown
      legacy :unknown)))

(deftest error-middleware-test
  (let [failure (ex-info "Private detail" {:private true})
        run (fn [handler context opts]
              (log-test/with-log
                (let [wrapped (apply rpc/wrap-error handler :error opts)
                      response (wrapped (request/create context) {})
                      async? (instance? CompletableFuture response)]
                  {:response (if async? @response response) :async? async? :logged (logged-exceptions)})))
        throwing (fn [& _] (throw failure))
        deref-failed (fn [& _] @(CompletableFuture/failedFuture failure))
        failed (fn [& _] (CompletableFuture/failedFuture (CompletionException. failure)))
        dev {:expose-error-messages? true}
        generic "Internal server error"]
    (are [handler context options async? message]
         (= {:response (c/internal-error message) :async? async? :logged [[:error failure]]}
            (run handler context options))
      throwing {} [] false generic
      failed {} [] true generic
      failed (atom dev) [] true "Private detail"
      throwing {} [{:expose-message? true}] false "Private detail"
      deref-failed {} [{:expose-message? true}] false "Private detail"
      failed dev [{:expose-message? false}] true generic
      throwing dev [{:expose-message? nil}] false generic)
    (testing "the opt-in still returns a generic string for missing or empty exception messages"
      (doseq [cause [(NullPointerException.) (Exception. "")
                     (CompletionException. nil nil) (ExecutionException. nil nil)]]
        (is (= {:response (c/internal-error generic) :async? false :logged [[:error cause]]}
               (run (fn [& _] (throw cause)) dev [])))))))

(deftest handle-client-response-test
  (testing "Unmatched or missing-id responses are silently ignored"
    (let [session (atom {::mcp/id "no-such-pending"})]
      (are [resp] (nil? (l.rpc/handle-client-response (request/create session) resp))
        {:result {:success true} :id 9999}
        {:error {:code -1 :message "oops"} :id 9999}
        {:result {} :id 10000000000000000000N}
        {:error {:code -1 :message "oops"} :id (biginteger -10000000000000000000N)}
        {:result {:success true}}
        nil)))

  (testing "Unknown-id response does not disturb other pending entries on the same session"
    (let [sent-id (atom nil)
          session (atom {::mcp/id "session-A" :serde test-serde
                         ::mcp/send-to-client #(reset! sent-id (:id (ser/deserialize test-serde %)))})
          fut (l.rpc/send-request session "test" {} nil)]
      (try
        (is (= {:ret nil :done? false :still-pending? true}
               {:ret (l.rpc/handle-client-response (request/create session) {:result {:success true} :id (inc @sent-id)})
                :done? (.isDone fut)
                :still-pending? (l.rpc/has-pending-requests? session)}))
        (finally (.cancel fut false)))))

  (testing "Response completes only on the originating session"
    (let [sent-id (atom nil)
          session-a (atom {::mcp/id "session-A" :serde test-serde
                           ::mcp/send-to-client #(reset! sent-id (:id (ser/deserialize test-serde %)))})
          session-b (atom {::mcp/id "session-B" :serde test-serde ::mcp/send-to-client identity})
          fut (l.rpc/send-request session-a "test" {} nil)
          id @sent-id
          hijack-ret (l.rpc/handle-client-response (request/create session-b) {:result {:hijacked true} :id id})
          after-hijack {:ret hijack-ret :done? (.isDone fut) :pending? (l.rpc/has-pending-requests? session-a)}
          _ (l.rpc/handle-client-response (request/create session-a) {:result {:legit true} :id (bigint id)})]
      (is (= {:after-hijack {:ret nil :done? false :pending? true}
              :done? true :value {:legit true} :pending? false}
             {:after-hijack after-hijack
              :done? (.isDone fut)
              :value (.getNow fut ::pending)
              :pending? (l.rpc/has-pending-requests? session-a)})))))

(deftest base-session-test
  (let [server-info {:name "test" :version "1.0"}
        dispatch {"ping" (fn [& _] "pong")}]
    (is (= {:server-info server-info
            :serde test-serde
            :dispatch dispatch
            :handlers {}
            ::mcp/logging-level nil}
           (rpc/base-session server-info test-serde dispatch)))))

(deftest notification-and-request-test
  (let [sent (atom [])
        session (atom {::mcp/send-to-client #(swap! sent conj (ser/deserialize test-serde %))
                       :serde test-serde})]
    (rpc/send-notification session "test/notification" {:data "test"})
    (let [notif-sent (first (reset-vals! sent []))
          fut (l.rpc/send-request session "test/request" {:param "value"} 30)]
      (is (match? {:without-transport nil
                   :notif [{:jsonrpc "2.0" :method "test/notification" :params {:data "test"}}]
                   :future? true
                   :req [{:jsonrpc "2.0" :method "test/request" :params {:param "value"} :id number?}]}
                  {:without-transport (rpc/send-notification (atom {}) "notifications/test" nil)
                   :notif notif-sent
                   :future? (instance? CompletableFuture fut)
                   :req @sent})))))

(deftest parse-constants-test
  (is (= [-32700 -32600 -32601 -32602 -32603 -32002]
         [parse/PARSE_ERROR parse/INVALID_REQUEST parse/METHOD_NOT_FOUND
          parse/INVALID_PARAMS parse/INTERNAL_ERROR parse/RESOURCE_NOT_FOUND])))

(deftest typed-dispatch-entries-test
  (let [calls (atom [])
        req-handler (fn [_ params] (swap! calls conj [:req params]) {:ok true})
        notif-handler (fn [_ params] (swap! calls conj [:notif params]) nil)
        any-handler (fn [_ params] (swap! calls conj [:any params]) {:any true})
        table {"op/run" [req-handler :request]
               "notifications/ping" [notif-handler :notification]
               "op/either" [any-handler nil]}
        run (fn [msg]
              (reset! calls [])
              (let [ctx (atom {})
                    resp (test-in/dispatch ctx table msg)]
                {:resp resp :calls @calls :ctx @ctx}))]
    (are [msg expected] (= expected (run msg))
      (parse/->request "op/run" {:x 1} 1)
      {:resp {:jsonrpc "2.0" :result {:ok true} :id 1}
       :calls [[:req {:x 1}]]
       :ctx {}}

      (parse/->notification "op/run" {:x 1})
      {:resp nil :calls [] :ctx {}}

      (parse/->notification "notifications/ping" {:x 2})
      {:resp nil :calls [[:notif {:x 2}]] :ctx {}}

      (parse/->request "notifications/ping" {:x 2} 2)
      {:resp {:jsonrpc "2.0"
              :error {:code parse/INVALID_REQUEST
                      :message "Method 'notifications/ping' is a notification and must not have an id."}
              :id 2}
       :calls []
       :ctx {}}

      (parse/->request "op/either" {:x 3} 3)
      {:resp {:jsonrpc "2.0" :result {:any true} :id 3}
       :calls [[:any {:x 3}]]
       :ctx {}}

      (parse/->notification "op/either" {:x 3})
      {:resp nil :calls [[:any {:x 3}]] :ctx {}}

      (parse/->request "nope/missing" {} 5)
      {:resp {:jsonrpc "2.0"
              :error {:code parse/METHOD_NOT_FOUND
                      :message "Method 'nope/missing' not found."}
              :id 5}
       :calls []
       :ctx {}}

      (parse/->notification "nope/missing" {})
      {:resp nil :calls [] :ctx {}})

    (testing "with-middleware preserves handler types on pair entries"
      (let [seen (atom [])
            mw (fn [h] (fn [request params] (swap! seen conj (:method request)) (h request params)))
            wrapped (rpc/with-middleware table [mw])
            ctx (atom {})]
        (test-in/dispatch ctx wrapped
                          (parse/->request "op/run" {} 1))
        (test-in/dispatch ctx wrapped
                          (parse/->notification "notifications/ping" {}))
        (test-in/dispatch ctx wrapped
                          (parse/->notification "op/run" {}))
        (test-in/dispatch ctx wrapped
                          (parse/->notification "op/either" {}))
        (is (= ["op/run" "notifications/ping" "op/either"] @seen))))))

(deftest handle-request-cancelled-delegates-to-transport-test
  (let [calls (atom [])
        request {::mcp/cancel-request (fn [id reason] (swap! calls conj [id reason]))}]
    (common/handle-request-cancelled request {:requestId 10 :reason "client stopped"})
    (common/handle-request-cancelled request {:requestId 11})
    (common/handle-request-cancelled request {:requestId 12 :reason {:message "invalid"}})
    (common/handle-request-cancelled {} {:requestId 13 :reason "ignored without transport hook"})
    (is (= [[10 "client stopped"] [11 "Client cancelled"] [12 "Client cancelled"]] @calls))))

(deftest transport-cancellation-test
  (testing "a closed transport suppresses a late response without claiming cancellation or hiding errors"
    (let [open? (atom true)
          request (cancel/lifecycle)
          signal (cancel/cancelled-future request)
          failure (ex-info "Handler failed" {})
          pending (CompletableFuture.)]
      (cancel/observe-transport! request #(deref open?))
      (log-test/with-log
        (let [reply (test-in/dispatch (atom {}) {"test" (constantly pending)}
                                      (parse/->request "test" {} 1) {:lifecycle request})]
          (reset! open? false)
          (.completeExceptionally pending failure)
          (is (= [nil [[:error failure]] false true]
                 [(deref reply 1000 ::timeout) (logged-exceptions) (.isDone signal) (#'cancel/claim-finish! request)]))))))
  (testing "a request constructed after cancellation in middleware still observes its reason"
    (let [cancellation (cancel/lifecycle)
          observed (promise)
          handler (fn [request params]
                    (cancel/cancel! cancellation "stop")
                    (let [request (common/exchange request params)]
                      (deliver observed [(some-> (c/cancelled-future request) (.getNow ::pending))
                                         (c/transport-meta request)]))
                    {})
          response (test-in/dispatch (test-in/test-server) {"test" handler}
                                     (parse/->request "test" {} 1) {:lifecycle cancellation})]
      (is (= [nil ["stop" {::mcp/request-id 1 ::mcp/operation {:method "test"}}]]
             [response (deref observed 1000 ::timeout)]))))
  (testing "transport-supplied :lifecycle never mutates context and governs response/cancellation"
    (let [ctx (atom {:other 1})
          watches (atom 0)
          _ (add-watch ctx ::w (fn [_ _ _ _] (swap! watches inc)))
          active (cancel/lifecycle)
          failed (cancel/lifecycle)
          notification (cancel/lifecycle)
          done (cancel/lifecycle)
          signals (mapv cancel/cancelled-future [active failed done notification])
          seen (atom ::unset)
          table {"ok" [(fn [request _] (reset! seen (:lifecycle request)) {:v 1}) :request]
                 "boom" [(fn [_ _] (throw (ex-info "fail" {}))) :request]
                 "note" [(fn [request _] (reset! seen (:lifecycle request)) {:ignored true}) :notification]}
          err {:code parse/INVALID_REQUEST :message "Invalid Request"}]
      (cancel/cancel! done "disconnected")
      (are [msg opts expected-resp expected-seen]
           (do (reset! seen ::unset)
               (let [resp (test-in/dispatch ctx table
                                            msg opts)]
                 (= {:resp expected-resp :seen expected-seen}
                    {:resp (if (:error resp) (update resp :error select-keys [:code :message]) resp)
                     :seen @seen})))
        (parse/->request "ok" {} 1) {:lifecycle active} {:jsonrpc "2.0" :result {:v 1} :id 1} active
        (parse/->request "ok" {} 5) {:lifecycle nil} {:jsonrpc "2.0" :result {:v 1} :id 5} nil
        (parse/->request "ok" {} 7) {} {:jsonrpc "2.0" :result {:v 1} :id 7} nil
        (parse/->request "boom" {} 6) {:lifecycle nil} {:jsonrpc "2.0" :error {:code parse/INTERNAL_ERROR :message "Internal server error"} :id 6} ::unset
        (parse/->request "ok" {} 2) {:lifecycle done} nil ::unset
        (parse/->request "boom" {} 3) {:lifecycle failed} {:jsonrpc "2.0" :error {:code parse/INTERNAL_ERROR :message "Internal server error"} :id 3} ::unset
        (parse/->request "boom" {} 4) {:lifecycle done} nil ::unset
        (parse/->notification "note" {}) {:lifecycle notification} nil nil
        {:item-type :error :error err :id 1} {:lifecycle active} {:jsonrpc "2.0" :error err :id 1} ::unset
        {:item-type :error :error err :id 2} {:lifecycle done} nil ::unset)
      (is (= {:outcomes [::pending ::pending "disconnected" ::pending]
              :ctx {:other 1}
              :watches 0}
             {:outcomes (mapv #(.getNow ^CompletableFuture % ::pending) signals)
              :ctx @ctx
              :watches @watches})))))

(deftest legacy-send-request-cancel-semantics-test
  (let [start-req! (fn []
                     (let [sent (atom [])
                           session (atom {:serde test-serde
                                          ::mcp/send-to-client #(swap! sent conj (ser/deserialize test-serde %))})
                           fut (l.rpc/send-request session "test/op" {} 30)]
                       {:session session :id (:id (first @sent)) :sent sent :fut fut}))]
    (testing "cancel transitions once, removes the pending entry, and notifies the client once"
      (let [{:keys [session id sent fut]} (start-req!)]
        (is (= {:first true :second false :cancelled? true :pending? false
                :notifications [{:jsonrpc "2.0" :method "notifications/cancelled"
                                 :params {:requestId id}}]}
               {:first (.cancel fut true)
                :second (.cancel fut true)
                :cancelled? (.isCancelled fut)
                :notifications (subvec @sent 1)
                :pending? (l.rpc/has-pending-requests? session)}))))

    (testing "cancel(false) removes the pending entry without notifying the client"
      (let [{:keys [session sent fut]} (start-req!)]
        (is (= {:res true :cancelled? true :notifications [] :pending? false}
               {:res (.cancel fut false)
                :cancelled? (.isCancelled fut)
                :notifications (subvec @sent 1)
                :pending? (l.rpc/has-pending-requests? session)}))))

    (testing "cancelling an already-completed future is a no-op"
      (let [{:keys [session id sent fut]} (start-req!)]
        (l.rpc/handle-client-response (request/create session) {:id id :result {:done true}})
        (is (= {:res false :cancelled? false :notifications [] :value {:done true}}
               {:res (.cancel fut true)
                :cancelled? (.isCancelled fut)
                :notifications (subvec @sent 1)
                :value (.getNow fut ::missing)}))))))

(deftest fail-session-requests-isolation-test
  (let [session-a (atom {::mcp/id "sess-fail-a" :serde test-serde ::mcp/send-to-client (fn [_])})
        session-b (atom {::mcp/id "sess-fail-b" :serde test-serde ::mcp/send-to-client (fn [_])})
        fut-a (l.rpc/send-request session-a "roots/list" nil 30)
        fut-b (l.rpc/send-request session-b "roots/list" nil nil)]
    (try
      (l.rpc/fail-session-requests! session-a "Session deleted")
      (is (= {:a-error {:message "Session deleted" :type :session-closed}
              :b-done? false}
             {:a-error (try (.get fut-a 1 java.util.concurrent.TimeUnit/SECONDS)
                            (catch ExecutionException e
                              {:message (ex-message (.getCause e)) :type (:type (ex-data (.getCause e)))}))
              :b-done? (.isDone fut-b)}))
      (finally
        (.cancel fut-b false)))))
