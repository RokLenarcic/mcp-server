(ns org.clojars.roklenarcic.mcp-server.json-rpc-test
  (:require [clojure.test :refer :all]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.util.concurrent CompletableFuture CompletionException ConcurrentHashMap ExecutionException Executor)))

(def test-serde (charred/serde {}))

(deftest parse-string-test
  (testing "Valid JSON-RPC request"
    (let [json "{\"jsonrpc\":\"2.0\",\"method\":\"test\",\"params\":{\"a\":1},\"id\":123}"
          parsed (rpc/parse-string json test-serde)]
      (is (= "test" (:method parsed)))
      (is (= {:a 1} (:params parsed)))
      (is (= 123 (:id parsed)))
      (is (= :request (:item-type parsed)))))

  (testing "Valid JSON-RPC notification"
    (let [json "{\"jsonrpc\":\"2.0\",\"method\":\"test\",\"params\":{\"a\":1}}"
          parsed (rpc/parse-string json test-serde)]
      (is (= "test" (:method parsed)))
      (is (= {:a 1} (:params parsed)))
      (is (nil? (:id parsed)))
      (is (= :notification (:item-type parsed)))))

  (testing "Valid JSON-RPC client response"
    (let [json "{\"jsonrpc\":\"2.0\",\"result\":{\"success\":true},\"id\":123}"
          parsed (rpc/parse-string json test-serde)]
      (is (= :client-resp (:method parsed)))
      (is (= :notification (:item-type parsed)))
      (is (= {:success true} (get-in parsed [:params :result])))
      (is (= 123 (get-in parsed [:params :id])))))

  (testing "Batch requests are rejected"
    (let [json "[{\"jsonrpc\":\"2.0\",\"method\":\"test1\",\"id\":1},{\"jsonrpc\":\"2.0\",\"method\":\"test2\",\"id\":2}]"
          parsed (rpc/parse-string json test-serde)]
      (is (= :error (:item-type parsed)))
      (is (= parse/INVALID_REQUEST (:code (:error parsed))))
      (is (nil? (:id parsed)))))

  (testing "Invalid JSON"
    (let [parsed (rpc/parse-string "invalid json{" test-serde)]
      (is (= parse/PARSE_ERROR (:code (:error parsed))))
      (is (= :error (:item-type parsed)))
      (is (nil? (:id parsed)))))

  (testing "Missing jsonrpc field"
    (let [parsed (rpc/parse-string "{\"method\":\"test\",\"id\":123}" test-serde)]
      (is (= parse/INVALID_REQUEST (:code (:error parsed))))
      (is (= :error (:item-type parsed)))
      (is (= 123 (:id parsed)))))

  (testing "Empty batch is rejected"
    (let [parsed (rpc/parse-string "[]" test-serde)]
      (is (= parse/INVALID_REQUEST (:code (:error parsed))))
      (is (= :error (:item-type parsed)))
      (is (nil? (:id parsed))))))

(deftest parse-record-creation-test
  (testing "Request creation"
    (let [req (parse/->request "test-method" {:param 1} 123)]
      (is (= "test-method" (:method req)))
      (is (= {:param 1} (:params req)))
      (is (= 123 (:id req)))
      (is (= :request (:item-type req)))))

  (testing "Notification creation"
    (let [notif (parse/->notification "notify-method" {:data "test"})]
      (is (= "notify-method" (:method notif)))
      (is (= {:data "test"} (:params notif)))
      (is (nil? (:id notif)))
      (is (= :notification (:item-type notif)))))

  (testing "Error creation"
    (let [error (parse/->error -32600 "Invalid Request" "error data" 456)]
      (is (= {:code -32600 :message "Invalid Request" :data "error data"} (:error error)))
      (is (= 456 (:id error)))
      (is (= :error (:item-type error)))))

  (testing "Parse error creation"
    (let [ex (Exception. "JSON parse failed")
          error (parse/parse-error ex)]
      (is (= parse/PARSE_ERROR (:code (:error error))))
      (is (= "Parse error" (:message (:error error))))
      (is (= "JSON parse failed" (:data (:error error))))
      (is (nil? (:id error)))
      (is (= :error (:item-type error)))))

  (testing "Invalid request creation"
    (let [error (parse/invalid-request "missing field" 789)]
      (is (= parse/INVALID_REQUEST (:code (:error error))))
      (is (= "Invalid Request" (:message (:error error))))
      (is (= "missing field" (:data (:error error))))
      (is (= 789 (:id error)))
      (is (= :error (:item-type error))))))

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
      {:error {:code -1 :message "oops"}}))

  (testing "A response needs an ID and cannot mix method, result, and error fields"
    (are [payload id] (= (parse/invalid-request "A response must have an ID and exactly one of result or error, with no method" id)
                         (parse/parse-request (assoc payload :jsonrpc "2.0")))
      {:result nil} nil
      {:id 123 :method "test" :result {}} 123
      {:id 123 :method nil :result {}} 123
      {:id 123 :result nil :error {:code -1 :message "oops"}} 123)))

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
                    :data "test error"
                    :message "Invalid Params"}
            :id 456
            :jsonrpc "2.0"}
           (rpc/make-response (c/invalid-params "test error") 456))))

  (testing "Error response creation"
    (is (= {:error {:code -32600
                    :data "test data"
                    :message "Invalid Request"}
            :id 789
            :jsonrpc "2.0"}
           (rpc/make-error-response -32600 "Invalid Request" "test data" 789))))

  (testing "Invalid request response"
    (is (= {:error {:code -32600
                    :data "missing field"
                    :message "Invalid Request"}
            :id 101
            :jsonrpc "2.0"}
           (rpc/invalid-request "missing field" 101))))

  (testing "Invalid request without a known id carries an explicit null id"
    (is (= {:error {:code -32600
                    :message "Invalid Request"}
            :id nil
            :jsonrpc "2.0"}
           (rpc/invalid-request nil)))))

(deftest handle-parsed-test
  (testing "Valid method dispatch"
    (let [dispatch-table {"test-method" [(fn [context req-meta params] {:success true}) :request]}
          context (atom {})
          request (parse/->request "test-method" {} 1)
          response (rpc/handle-parsed request dispatch-table context nil)]
      (is (= "2.0" (:jsonrpc response)))
      (is (= {:success true} (:result response)))
      (is (= 1 (:id response)))))

  (testing "Unknown method"
    (let [dispatch-table {}
          context (atom {})
          request (parse/->request "unknown-method" {} 1)
          response (rpc/handle-parsed request dispatch-table context nil)]
      (is (= "2.0" (:jsonrpc response)))
      (is (= parse/METHOD_NOT_FOUND (get-in response [:error :code])))
      (is (= 1 (:id response)))))

  (testing "Notification handling"
    (let [handled (atom false)
          dispatch-table {"test-notification" [(fn [context req-meta params] (reset! handled true)) :notification]}
          context (atom {})
          notification (parse/->notification "test-notification" {})]
      (is (nil? (rpc/handle-parsed notification dispatch-table context nil)))
      (is @handled)))

  (testing "CompletableFuture response"
    (let [future-result (CompletableFuture/completedFuture {:async true})
          dispatch-table {"async-method" [(fn [context req-meta params] future-result) :request]}
          context (atom {})
          request (parse/->request "async-method" {} 1)
          response (rpc/handle-parsed request dispatch-table context nil)]
      (is (instance? CompletableFuture response))
      (let [resolved @response]
        (is (= "2.0" (:jsonrpc resolved)))
        (is (= {:async true} (:result resolved)))
        (is (= 1 (:id resolved))))))

  (testing "Error item-type handling"
    (let [error-msg (parse/->error -32600 "Test error" nil 123)
          response (rpc/handle-parsed error-msg {} {} nil)]
      (is (= "2.0" (:jsonrpc response)))
      (is (= -32600 (get-in response [:error :code])))
      (is (= 123 (:id response))))))

(defn- logged-exceptions []
  (into [] (keep (fn [{:keys [level throwable]}] (when throwable [level throwable]))) (log-test/the-log)))

(deftest handler-exception-response-test
  (let [failure (ex-info "Private detail" {:private true})
        request (parse/->request "test" {} "req-1")
        run (fn [context handler]
              (log-test/with-log
                (let [cancelled (CompletableFuture.)
                      resp (rpc/handle-parsed request {"test" [handler :request]} context
                                              {::mcp/cancelled-future cancelled})]
                  {:response (if (instance? CompletableFuture resp) @resp resp)
                   :cancellation-outcome (.getNow cancelled ::pending)
                   :logged (logged-exceptions)})))
        throwing (fn [& _] (throw failure))
        failed (fn [& _] (CompletableFuture/failedFuture (CompletionException. (CompletionException. failure))))]
    (are [expose? handler message]
         (= {:response {:jsonrpc "2.0" :id "req-1" :error {:code -32603 :message message}}
             :cancellation-outcome ::pending
             :logged [[:error failure]]}
            (run (atom {::mcp/expose-error-messages? expose?}) handler))
      nil throwing "Internal server error"
      nil failed "Internal server error"
      true throwing "Private detail"
      true failed "Private detail"
      "true" failed "Internal server error")
    (testing "explicitly returned errors keep their message and data"
      (is (= {:response {:jsonrpc "2.0" :id "req-1"
                         :error {:code -32603 :message "Try again" :data {:retry true}}}
              :cancellation-outcome ::pending
              :logged []}
             (run (atom {}) (constantly (c/internal-error {:retry true} "Try again"))))))))

(deftest failed-notification-and-cancelled-request-test
  (let [failure (ex-info "Handler failed" {})
        context (atom {::mcp/expose-error-messages? true})]
    (testing "notification exceptions are logged without responding"
      (log-test/with-log
        (let [response (rpc/handle-parsed (parse/->notification "test" {})
                                          {"test" [(fn [& _] (throw failure)) :notification]}
                                          context {})]
          (is (= {:response nil :logged [[:error failure]]}
                 {:response response :logged (logged-exceptions)})))))
    (testing "a request that fails after cancellation logs at :debug and suppresses response"
      (log-test/with-log
        (let [pending (CompletableFuture.)
              cancelled (CompletableFuture.)
              reply (rpc/handle-parsed (parse/->request "test" {} 1)
                                       {"test" [(constantly pending) :request]}
                                       context {::mcp/cancelled-future cancelled})]
          (.complete cancelled "gone")
          (.completeExceptionally pending (CompletionException. failure))
          (is (= {:response nil :logged [[:debug failure]]}
                 {:response @reply :logged (logged-exceptions)}))))
      (log-test/with-log
        (let [cancelled (CompletableFuture.)
              reply (rpc/handle-parsed (parse/->request "test" {} 2)
                                       {"test" [(fn [& _]
                                                  (.complete cancelled "gone")
                                                  (throw failure)) :request]}
                                       context {::mcp/cancelled-future cancelled})]
          (is (= {:response nil :logged [[:debug failure]]}
                 {:response reply :logged (logged-exceptions)})))))))

(deftest cancelled-before-dispatch-test
  (let [cancelled (doto (CompletableFuture.) (.complete "disconnected"))
        context (atom {})
        called (atom false)
        response (rpc/handle-parsed (parse/->request "mutate" {} 1)
                                    {"mutate" [(fn [& _] (reset! called true)) :request]}
                                    context {::mcp/cancelled-future cancelled})]
    (is (= {:called? false :response nil}
           {:called? @called :response response}))))

(deftest cancelled-while-queued-test
  (let [task (atom nil)
        executor (reify Executor (execute [_ runnable] (reset! task runnable)))
        cancelled (CompletableFuture.)
        context (atom {})
        called (atom false)
        handler (rpc/wrap-executor (fn [& _] (reset! called true)) executor)
        response (rpc/handle-parsed (parse/->request "mutate" {} 1)
                                    {"mutate" [handler :request]}
                                    context {::mcp/cancelled-future cancelled})]
    (.complete cancelled "disconnected")
    (.run ^Runnable @task)
    (is (= {:called? false :response nil}
           {:called? @called :response @response}))))

(deftest wrap-executor-already-cancelled-test
  (let [submitted? (atom false)
        called? (atom false)
        executor (reify Executor (execute [_ _] (reset! submitted? true)))
        cancelled (doto (CompletableFuture.) (.complete "disconnected"))
        handler (rpc/wrap-executor (fn [& _] (reset! called? true)) executor)
        fut (handler (atom {}) {::mcp/cancelled-future cancelled} {})]
    (is (= {:future? true :done? true :result nil :submitted? false :called? false}
           {:future? (instance? CompletableFuture fut)
            :done? (.isDone ^CompletableFuture fut)
            :result @fut
            :submitted? @submitted?
            :called? @called?}))))

(deftest cancelled-in-flight-and-nil-result-test
  (let [inline-exec (reify Executor (execute [_ r] (.run r)))
        ctx (atom {})]
    (testing "in-flight sync and async handlers suppress response when cancelled before finishing"
      (let [sync-cancelled (CompletableFuture.)
            sync-resp (rpc/handle-parsed (parse/->request "op" {} 1)
                                         {"op" [(fn [& _]
                                                  (.complete sync-cancelled "gone")
                                                  {:ok true}) :request]}
                                         ctx {::mcp/cancelled-future sync-cancelled})
            async-cancelled (CompletableFuture.)
            pending (CompletableFuture.)
            async-resp (rpc/handle-parsed (parse/->request "op" {} 2)
                                          {"op" [(constantly pending) :request]}
                                          ctx {::mcp/cancelled-future async-cancelled})]
        (.complete async-cancelled "gone")
        (.complete pending {:ok true})
        (is (= {:sync nil :async nil}
               {:sync sync-resp :async @async-resp}))))
    (testing "non-cancelled handlers legitimately returning nil still produce a JSON-RPC result"
      (let [sync-resp (rpc/handle-parsed (parse/->request "op" {} 1)
                                         {"op" [(constantly nil) :request]}
                                         ctx {::mcp/cancelled-future (CompletableFuture.)})
            async-resp (rpc/handle-parsed (parse/->request "op" {} 2)
                                          {"op" [(rpc/wrap-executor (constantly nil) inline-exec) :request]}
                                          ctx {::mcp/cancelled-future (CompletableFuture.)})]
        (is (= {:sync {:jsonrpc "2.0" :result nil :id 1}
                :async {:jsonrpc "2.0" :result nil :id 2}}
               {:sync sync-resp :async @async-resp}))))))

(deftest legacy-immediate-response-test
  (let [session (atom {::mcp/serde test-serde})
        sent-id (atom nil)]
    (swap! session assoc ::mcp/send-to-client
           (fn [text]
             (let [id (:id (rpc/json-deserialize test-serde text))]
               (reset! sent-id id)
               (l.rpc/handle-client-response session nil {:id id :result {:immediate true}}))))
    (let [result (l.rpc/send-request session "test" {} identity)]
      (is (= {:result {:immediate true} :pending? false}
             {:result (deref result 1000 ::timeout)
              :pending? (.containsKey l.rpc/client-req-pending (l.rpc/client-req-key session @sent-id))})))))

(deftest legacy-send-failure-cleanup-test
  (doseq [failure-point [:serialize :send]]
    (let [error (ex-info "failed" {:at failure-point})
          serde (reify rpc/JSONSerialization
                  (json-serialize [_ value]
                    (if (= :serialize failure-point) (throw error) (rpc/json-serialize test-serde value))))
          session (atom {::mcp/serde serde ::mcp/send-to-client (fn [_] (throw error))})
          pending-before (set (.keySet l.rpc/client-req-pending))]
      (is (= {:error error :pending pending-before}
             {:error (try (l.rpc/send-request session "test" {} identity)
                          (catch Exception e e))
              :pending (set (.keySet l.rpc/client-req-pending))})))))

(deftest legacy-error-data-test
  (doseq [data ["detail" 42 [1 2] {:detail true} nil]]
    (let [session (atom {})
          id 987654
          key (l.rpc/client-req-key session id)
          result (CompletableFuture.)]
      (.put l.rpc/client-req-pending key (l.rpc/->PendingRequest result (System/currentTimeMillis) nil))
      (l.rpc/handle-client-response session nil {:id id :error {:code -1 :message "oops" :data data}})
      (is (= {:message "oops" :data {:code -1 :type :jsonrpc-client-error :data data} :pending? false}
             (merge (try (.get result 1 java.util.concurrent.TimeUnit/SECONDS)
                         (catch ExecutionException e
                           {:message (ex-message (.getCause e)) :data (ex-data (.getCause e))}))
                    {:pending? (.containsKey l.rpc/client-req-pending key)}))))))

(deftest malformed-legacy-error-completes-the-pending-request-test
  (doseq [payload [nil false "oops" 42 [] {:code -1 :message 42} {:code -1}]]
    (let [sent (atom nil)
          session (atom {::mcp/serde test-serde
                         ::mcp/send-to-client #(reset! sent (rpc/json-deserialize test-serde %))})
          result (l.rpc/send-request session "roots/list" nil nil)
          id (:id @sent)
          parsed (rpc/parse-string (rpc/json-serialize test-serde {:jsonrpc "2.0" :id id :error payload}) test-serde)]
      (try
        (l.rpc/handle-client-response session nil (:params parsed))
        (let [failure (try (.getNow result ::pending)
                           (catch CompletionException e (.getCause e)))]
          (is (= {:message "Malformed client error response" :type :jsonrpc-client-error :pending? false}
                 {:message (when (instance? Throwable failure) (ex-message failure))
                  :type (:type (ex-data failure))
                  :pending? (l.rpc/has-pending-requests? session)})))
        (finally (l.rpc/fail-session-requests! session "Test finished"))))))

(deftest client-request-management-test
  (testing "Cleanup skips the throttle when there are no pending client requests"
    (with-redefs [l.rpc/client-req-pending (ConcurrentHashMap.)
                  l.rpc/last-cleanup (atom 0)]
      (l.rpc/cleanup-requests)
      (is (zero? @l.rpc/last-cleanup))))

  (testing "Client request cleanup expires composite-keyed pending futures"
    (.clear @#'l.rpc/client-req-pending)
    (let [session-key "test-session-cleanup"
          composite-key [999 session-key]
          fut (CompletableFuture.)]
      (.put @#'l.rpc/client-req-pending composite-key
            (l.rpc/->PendingRequest fut (- (System/currentTimeMillis) 200000) nil))
      ;; Bypass the 500ms throttle so cleanup actually runs.
      (reset! @#'l.rpc/last-cleanup 0)
      (l.rpc/cleanup-requests 100000)
      (is (= {:pending nil :done? true :exceptional? true}
             {:pending (.get @#'l.rpc/client-req-pending composite-key)
              :done? (.isDone fut)
              :exceptional? (.isCompletedExceptionally fut)}))))

  (testing "Per-request deadlines prevent servers with different timeouts from cross-timing out"
    (.clear @#'l.rpc/client-req-pending)
    (let [short-session (atom {::mcp/id "short" ::mcp/timeout-ms 50
                               ::mcp/serde test-serde ::mcp/send-to-client (fn [_])})
          long-session (atom {::mcp/id "long" ::mcp/timeout-ms 60000
                              ::mcp/serde test-serde ::mcp/send-to-client (fn [_])})
          now (System/currentTimeMillis)
          short-fut (CompletableFuture.)
          long-fut (CompletableFuture.)
          short-key (l.rpc/client-req-key short-session 1)
          long-key (l.rpc/client-req-key long-session 2)]
      (.put l.rpc/client-req-pending short-key (l.rpc/->PendingRequest short-fut (- now 200) (- now 100)))
      (.put l.rpc/client-req-pending long-key (l.rpc/->PendingRequest long-fut (- now 200) (+ now 60000)))
      (reset! l.rpc/last-cleanup 0)
      (l.rpc/cleanup-requests 50)
      (is (= {:short-done? true :short-pending? false :long-done? false :long-pending? true}
             {:short-done? (.isCompletedExceptionally short-fut)
              :short-pending? (.containsKey l.rpc/client-req-pending short-key)
              :long-done? (.isDone long-fut)
              :long-pending? (.containsKey l.rpc/client-req-pending long-key)}))
      (.remove l.rpc/client-req-pending long-key)))

  (testing "client-req-key uses session id when present, atom identity otherwise"
    (let [http-session (atom {::mcp/id "abc"})
          stream-session (atom {})]
      (is (= [42 "abc"] (l.rpc/client-req-key http-session 42)))
      (is (= [42 stream-session] (l.rpc/client-req-key stream-session 42)))
      ;; Two separate stream sessions get distinct keys via atom identity.
      (is (not= (l.rpc/client-req-key (atom {}) 42)
                (l.rpc/client-req-key (atom {}) 42))))))

(deftest middleware-test
  (testing "Apply single middleware"
    (let [handler (fn [ctx req-meta params] "original")
          middleware (fn [handler] (fn [ctx req-meta params] (str "wrapped-" (handler ctx req-meta params))))
          wrapped (rpc/apply-middleware handler [middleware])]
      (is (= "wrapped-original" (wrapped {} {} {})))))

  (testing "Apply multiple middleware"
    (let [handler (fn [ctx req-meta params] "original")
          middleware1 (fn [handler] (fn [ctx req-meta params] (str "m1-" (handler ctx req-meta params))))
          middleware2 (fn [handler] (fn [ctx req-meta params] (str "m2-" (handler ctx req-meta params))))
          wrapped (rpc/apply-middleware handler [middleware1 middleware2])]
      (is (= "m1-m2-original" (wrapped {} {} {})))))

  (testing "Apply middleware to dispatch table"
    (let [dispatch-table {"method1" [(fn [ctx req-meta params] "result1") :request]
                          "method2" [(fn [ctx req-meta params] "result2") :request]}
          middleware (fn [handler] (fn [ctx req-meta params] (str "wrapped-" (handler ctx req-meta params))))
          wrapped-table (rpc/with-middleware dispatch-table [middleware])]
      (is (= "wrapped-result1" ((first (get wrapped-table "method1")) {} {} {})))
      (is (= "wrapped-result2" ((first (get wrapped-table "method2")) {} {} {})))))

  (testing "Vector-style middleware"
    (let [handler (fn [ctx req-meta params] "original")
          middleware-fn (fn [handler prefix] (fn [ctx req-meta params] (str prefix "-" (handler ctx req-meta params))))
          wrapped (rpc/apply-middleware handler [[middleware-fn "test"]])]
      (is (= "test-original" (wrapped {} {} {}))))))

(deftest era-specific-middleware-test
  (let [handler (fn [& _] "original")
        middleware (fn [handler]
                     (fn [& args] (str "wrapped-" (apply handler args))))
        legacy {"test" [handler :request]}
        modern {"test" [handler :request]}
        dispatch (rpc/->Dispatch legacy modern)
        results (fn [dispatch]
                  (mapv #((first (get (rpc/dispatch-for dispatch %) "test")) nil nil nil) [false true]))]
    (are [actual expected] (= expected (results actual))
      (rpc/with-middleware dispatch [middleware]) ["wrapped-original" "wrapped-original"]
      (rpc/with-middleware dispatch [middleware] :legacy) ["wrapped-original" "original"]
      (rpc/with-middleware dispatch [middleware] :modern) ["original" "wrapped-original"])
    (is (= [true true]
           [(identical? modern (:modern (rpc/with-middleware dispatch [middleware] :legacy)))
            (identical? legacy (:legacy (rpc/with-middleware dispatch [middleware] :modern)))]))
    (is (= "wrapped-original" ((first (get (rpc/with-middleware legacy [middleware] :legacy) "test")) nil nil nil)))
    (are [table era] (thrown? clojure.lang.ExceptionInfo (rpc/with-middleware table [middleware] era))
      legacy :modern
      dispatch :unknown
      legacy :unknown)))

(deftest error-middleware-test
  (let [failure (ex-info "Private detail" {})
        run (fn [handler context opts]
              (log-test/with-log
                (let [wrapped (apply rpc/wrap-error handler :error opts)
                      response (wrapped context {} {})
                      async? (instance? CompletableFuture response)]
                  {:response (if async? @response response) :async? async? :logged (logged-exceptions)})))
        throwing (fn [& _] (throw failure))
        failed (fn [& _] (CompletableFuture/failedFuture (CompletionException. failure)))
        dev {::mcp/expose-error-messages? true}
        generic "Internal server error"]
    (are [handler context options async? message]
         (= {:response (c/internal-error nil message) :async? async? :logged [[:error failure]]}
            (run handler context options))
      throwing {} [] false generic
      failed {} [] true generic
      failed (atom dev) [] true "Private detail"
      throwing {} [{:expose-message? true}] false "Private detail"
      failed dev [{:expose-message? false}] true generic
      throwing dev [{:expose-message? nil}] false generic)
    (testing "the opt-in still returns a generic string for missing or empty exception messages"
      (doseq [cause [(NullPointerException.) (Exception. "") (CompletionException. nil nil)]]
        (is (= {:response (c/internal-error nil generic) :async? false :logged [[:error cause]]}
               (run (fn [& _] (throw cause)) dev [])))))))

(deftest method-not-found-handler-test
  (testing "Method not found handler"
    (let [handler (rpc/method-not-found-handler "unknown-method")
          result (handler {} {} {})]
      (is (instance? org.clojars.roklenarcic.mcp_server.core.JSONRPCError result))
      (is (= parse/METHOD_NOT_FOUND (:code result)))
      (is (.contains (:message result) "unknown-method")))))

(deftest handle-client-response-test
  (testing "Response for an id with no matching pending future is silently ignored"
    (let [session (atom {::mcp/id "no-such-pending"})]
      (is (nil? (l.rpc/handle-client-response session nil {:result {:success true} :id 9999})))
      (is (nil? (l.rpc/handle-client-response session nil {:error {:code -1 :message "oops"} :id 9999})))))

  (testing "Response with missing :id is silently ignored"
    (let [session (atom {::mcp/id "session-A"})]
      (is (nil? (l.rpc/handle-client-response session nil {:result {:success true}})))
      (is (nil? (l.rpc/handle-client-response session nil nil)))))

  (testing "Unknown-id response does not disturb other pending entries on the same session"
    (.clear @#'l.rpc/client-req-pending)
    (let [session (atom {::mcp/id "session-A"})
          fut (CompletableFuture.)
          live-key (l.rpc/client-req-key session 1)]
      (.put @#'l.rpc/client-req-pending live-key fut)
      (is (nil? (l.rpc/handle-client-response session nil {:result {:success true} :id 99})))
      (is (not (.isDone fut)))
      (is (some? (.get @#'l.rpc/client-req-pending live-key)))
      ;; Cleanup
      (.remove @#'l.rpc/client-req-pending live-key)))

  (testing "Response for the originating session completes the pending future"
    (let [session (atom {::mcp/id "session-A"})
          fut (CompletableFuture.)
          composite-key (l.rpc/client-req-key session 4242)]
      (.put @#'l.rpc/client-req-pending composite-key fut)
      (l.rpc/handle-client-response session nil {:result {:value 99} :id 4242})
      (is (.isDone fut))
      (is (= {:value 99} (.get fut)))
      (is (nil? (.get @#'l.rpc/client-req-pending composite-key)))))

  (testing "Response delivered on a different session does not complete the future"
    (let [session-a (atom {::mcp/id "session-A"})
          session-b (atom {::mcp/id "session-B"})
          fut (CompletableFuture.)
          key-a (l.rpc/client-req-key session-a 7777)]
      (.put @#'l.rpc/client-req-pending key-a fut)
      ;; Response arrives on session B with the same id — must be ignored.
      (is (nil? (l.rpc/handle-client-response session-b nil {:result {:hijacked true} :id 7777})))
      (is (not (.isDone fut)))
      (is (some? (.get @#'l.rpc/client-req-pending key-a)))
      ;; Now the legitimate session A response completes it.
      (l.rpc/handle-client-response session-a nil {:result {:legit true} :id 7777})
      (is (.isDone fut))
      (is (= {:legit true} (.get fut))))))

(deftest base-session-test
  (testing "Create base session"
    (let [context {:custom "data"}
          server-info {:name "test" :version "1.0"}
          serde test-serde
          dispatch {"ping" (fn [ctx params] "pong")}
          session (rpc/base-session context server-info serde dispatch)]
      (is (= server-info (::mcp/server-info session)))
      (is (= serde (::mcp/serde session)))
      (is (= dispatch (::mcp/dispatch-table session)))
      (is (= "data" (:custom session)))
      (is (map? (::mcp/handlers session))))))

(deftest notification-and-request-test
  (testing "Send notification"
    (let [notifications (atom [])
          send-fn (fn [json-str] (swap! notifications conj json-str))
          session (atom {::mcp/send-to-client send-fn
                         ::mcp/serde test-serde})]
      (rpc/send-notification session "test/notification" {:data "test"})
      (is (= 1 (count @notifications)))
      (let [sent-json (first @notifications)
            parsed (ser/deserialize test-serde sent-json)]
        (is (= "2.0" (:jsonrpc parsed)))
        (is (= "test/notification" (:method parsed)))
        (is (= {:data "test"} (:params parsed)))
        (is (nil? (:id parsed))))))

  (testing "Send request"
    (let [requests (atom [])
          send-fn (fn [json-str] (swap! requests conj json-str))
          session (atom {::mcp/send-to-client send-fn
                         ::mcp/serde test-serde})
          future-result (l.rpc/send-request session "test/request" {:param "value"} identity)]
      (is (instance? CompletableFuture future-result))
      (is (= 1 (count @requests)))
      (let [sent-json (first @requests)
            parsed (ser/deserialize test-serde sent-json)]
        (is (= "2.0" (:jsonrpc parsed)))
        (is (= "test/request" (:method parsed)))
        (is (= {:param "value"} (:params parsed)))
        (is (number? (:id parsed)))))))

(deftest parse-constants-test
  (testing "Error code constants"
    (is (= -32700 parse/PARSE_ERROR))
    (is (= -32600 parse/INVALID_REQUEST))
    (is (= -32601 parse/METHOD_NOT_FOUND))
    (is (= -32602 parse/INVALID_PARAMS))
    (is (= -32603 parse/INTERNAL_ERROR))
    (is (= -32002 parse/RESOURCE_NOT_FOUND))))

(deftest send-notification-without-transport-test
  (is (nil? (rpc/send-notification (atom {}) "notifications/test" nil))))

(deftest typed-dispatch-entries-test
  (let [calls (atom [])
        req-handler (fn [_ _ params] (swap! calls conj [:req params]) {:ok true})
        notif-handler (fn [_ _ params] (swap! calls conj [:notif params]) nil)
        any-handler (fn [_ _ params] (swap! calls conj [:any params]) {:any true})
        table {"op/run" [req-handler :request]
               "notifications/ping" [notif-handler :notification]
               "op/either" [any-handler nil]}
        run (fn [msg]
              (reset! calls [])
              (let [ctx (atom {})
                    resp (rpc/handle-parsed msg table ctx {})]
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
            mw (fn [h] (fn [ctx meta params] (swap! seen conj (:method (::mcp/operation meta))) (h ctx meta params)))
            wrapped (rpc/with-middleware table [mw])
            ctx (atom {})]
        (rpc/handle-parsed (parse/->request "op/run" {} 1) wrapped ctx {})
        (rpc/handle-parsed (parse/->notification "notifications/ping" {}) wrapped ctx {})
        (rpc/handle-parsed (parse/->notification "op/run" {}) wrapped ctx {})
        (rpc/handle-parsed (parse/->notification "op/either" {}) wrapped ctx {})
        (is (= ["op/run" "notifications/ping" "op/either"] @seen))))))

(deftest handle-request-cancelled-delegates-to-transport-test
  (let [calls (atom [])
        cancel! (fn [id reason] (swap! calls conj [id reason]))]
    (common/handle-request-cancelled (atom {}) {::mcp/cancel-request cancel!} {:requestId 10 :reason "client stopped"})
    (common/handle-request-cancelled (atom {}) {::mcp/cancel-request cancel!} {:requestId 11})
    (common/handle-request-cancelled (atom {}) {} {:requestId 12 :reason "ignored without transport hook"})
    (is (= [[10 "client stopped"] [11 "Client cancelled"]] @calls))))

(deftest transport-cancelled-future-test
  (testing "transport-supplied ::mcp/cancelled-future never mutates context and governs response/cancellation"
    (let [ctx (atom {:other 1})
          watches (atom 0)
          _ (add-watch ctx ::w (fn [_ _ _ _] (swap! watches inc)))
          active-fut (CompletableFuture.)
          failed-fut (CompletableFuture.)
          notification-fut (CompletableFuture.)
          done-fut (doto (CompletableFuture.) (.complete "disconnected"))
          seen-fut (atom nil)
          table {"ok" [(fn [_ req-meta _] (reset! seen-fut (::mcp/cancelled-future req-meta)) {:v 1}) :request]
                 "boom" [(fn [_ _ _] (throw (ex-info "fail" {}))) :request]
                 "note" [(fn [_ req-meta _] (reset! seen-fut (::mcp/cancelled-future req-meta)) {:ignored true}) :notification]}
          ok-resp (rpc/handle-parsed (parse/->request "ok" {} 1) table ctx {::mcp/cancelled-future active-fut})
          same-fut? (identical? active-fut @seen-fut)
          nil-fut-resp (rpc/handle-parsed (parse/->request "ok" {} 5) table ctx {::mcp/cancelled-future nil})
          nil-fut-seen @seen-fut
          absent-fut-resp (rpc/handle-parsed (parse/->request "ok" {} 7) table ctx {})
          absent-fut-seen @seen-fut
          nil-err-resp (rpc/handle-parsed (parse/->request "boom" {} 6) table ctx {::mcp/cancelled-future nil})
          cancelled-resp (rpc/handle-parsed (parse/->request "ok" {} 2) table ctx {::mcp/cancelled-future done-fut})
          err-resp (rpc/handle-parsed (parse/->request "boom" {} 3) table ctx {::mcp/cancelled-future failed-fut})
          cancelled-err-resp (rpc/handle-parsed (parse/->request "boom" {} 4) table ctx {::mcp/cancelled-future done-fut})
          note-resp (rpc/handle-parsed (parse/->notification "note" {}) table ctx {::mcp/cancelled-future notification-fut})]
      (is (= {:ok-resp {:jsonrpc "2.0" :result {:v 1} :id 1}
              :same-fut? true
              :nil-fut-resp {:jsonrpc "2.0" :result {:v 1} :id 5}
              :nil-fut-seen nil
              :absent-fut-resp {:jsonrpc "2.0" :result {:v 1} :id 7}
              :absent-fut-seen nil
              :nil-err-code parse/INTERNAL_ERROR
              :cancelled-resp nil
              :err-code parse/INTERNAL_ERROR
              :cancelled-err-resp nil
              :note-resp nil
              :note-fut nil
              :outcomes [::pending ::pending "disconnected" ::pending]
              :ctx {:other 1}
              :watches 0}
             {:ok-resp ok-resp
              :same-fut? same-fut?
              :nil-fut-resp nil-fut-resp
              :nil-fut-seen nil-fut-seen
              :absent-fut-resp absent-fut-resp
              :absent-fut-seen absent-fut-seen
              :nil-err-code (get-in nil-err-resp [:error :code])
              :cancelled-resp cancelled-resp
              :err-code (get-in err-resp [:error :code])
              :cancelled-err-resp cancelled-err-resp
              :note-resp note-resp
              :note-fut @seen-fut
              :outcomes (mapv #(.getNow ^CompletableFuture % ::pending)
                              [active-fut failed-fut done-fut notification-fut])
              :ctx @ctx
              :watches @watches}))))

  (testing "handle-parsed :error item respects cancellation"
    (let [ctx (atom {})
          active-fut (CompletableFuture.)
          done-fut (doto (CompletableFuture.) (.complete "disconnected"))
          err {:code parse/INVALID_REQUEST :message "Invalid Request"}]
      (is (= {:uncancelled {:jsonrpc "2.0" :error err :id 1}
              :cancelled nil}
             {:uncancelled (rpc/handle-parsed {:item-type :error :error err :id 1}
                                              {} ctx {::mcp/cancelled-future active-fut})
              :cancelled (rpc/handle-parsed {:item-type :error :error err :id 2}
                                            {} ctx {::mcp/cancelled-future done-fut})})))))

(deftest legacy-send-request-cancel-semantics-test
  (let [make-session #(atom {::mcp/serde test-serde ::mcp/send-to-client (fn [_])})]
    (testing "cancel transitions once, removes pending entry, and invokes cancel-handler at most once"
      (let [session (make-session)
            cancelled-ids (atom [])
            fut (l.rpc/send-request session "test/op" {} #(swap! cancelled-ids conj %))
            first-res (.cancel fut true)
            second-res (.cancel fut true)
            req-id (first @cancelled-ids)]
        (is (= {:first true :second false :cancelled? true :calls 1 :pending? false}
               {:first first-res :second second-res
                :cancelled? (.isCancelled fut)
                :calls (count @cancelled-ids)
                :pending? (.containsKey l.rpc/client-req-pending (l.rpc/client-req-key session req-id))}))))

    (testing "cancel(false) removes pending entry without calling cancel-handler"
      (let [sent-id (atom nil)
            session (atom {::mcp/serde test-serde
                           ::mcp/send-to-client (fn [s] (reset! sent-id (:id (rpc/json-deserialize test-serde s))))})
            cancelled-ids (atom [])
            fut (l.rpc/send-request session "test/op" {} #(swap! cancelled-ids conj %))]
        (is (= {:res true :cancelled? true :calls [] :pending? false}
               {:res (.cancel fut false)
                :cancelled? (.isCancelled fut)
                :calls @cancelled-ids
                :pending? (.containsKey l.rpc/client-req-pending (l.rpc/client-req-key session @sent-id))}))))

    (testing "cancelling an already-completed future is a no-op"
      (let [sent-id (atom nil)
            session (atom {::mcp/serde test-serde
                           ::mcp/send-to-client (fn [s] (reset! sent-id (:id (rpc/json-deserialize test-serde s))))})
            cancelled-ids (atom [])
            fut (l.rpc/send-request session "test/op" {} #(swap! cancelled-ids conj %))]
        (l.rpc/handle-client-response session nil {:id @sent-id :result {:done true}})
        (is (= {:res false :cancelled? false :calls [] :value {:done true}}
               {:res (.cancel fut true)
                :cancelled? (.isCancelled fut)
                :calls @cancelled-ids
                :value (.getNow fut ::missing)}))))))

(deftest fail-session-requests-isolation-test
  (let [session-a (atom {::mcp/id "sess-fail-a" ::mcp/serde test-serde ::mcp/send-to-client (fn [_])})
        session-b (atom {::mcp/id "sess-fail-b" ::mcp/serde test-serde ::mcp/send-to-client (fn [_])})
        fut-a (l.rpc/send-request session-a "roots/list" nil nil)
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
