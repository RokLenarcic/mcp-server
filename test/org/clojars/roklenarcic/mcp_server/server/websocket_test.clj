(ns org.clojars.roklenarcic.mcp-server.server.websocket-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as h.subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.util ArrayDeque)
           (java.util.concurrent CancellationException CompletableFuture CountDownLatch ExecutionException Executor Executors RejectedExecutionException ScheduledExecutorService ScheduledFuture ScheduledThreadPoolExecutor TimeUnit TimeoutException)))

(def ^:private serde (charred/serde {}))

(defn- modern-meta
  ([] (test-in/modern-meta))
  ([extra] (test-in/modern-meta {} extra)))

(defn- encode [m] (ser/serialize serde m))
(defn- decode [s] (ser/deserialize serde s))

(defn- wrap-serde [{:keys [on-serialize on-deserialize]}]
  (reify ser/Serializer
    (serialize [_ v]
      (when on-serialize (on-serialize v))
      (encode v))
    (deserialize [_ s]
      (let [msg (decode s)]
        (when on-deserialize (on-deserialize msg))
        msg))))

(defn- unwrap-err [fut]
  (try (deref fut 2000 ::pending)
       (catch ExecutionException e (ex-cause e))))

(defn- tool-req
  ([id tool-name] (tool-req id tool-name {} {}))
  ([id tool-name args] (tool-req id tool-name args {}))
  ([id tool-name args meta-opts]
   {:jsonrpc "2.0" :id id :method "tools/call"
    :params (cond-> {:name tool-name :arguments args}
              (not= meta-opts :legacy) (assoc :_meta (modern-meta meta-opts)))}))

(defn- sub-req [id notifications]
  {:jsonrpc "2.0" :id id :method "subscriptions/listen"
   :params {:_meta (modern-meta) :notifications notifications}})

(defn- add-empty-tool! [ctx tool-name handler]
  (server/add-tool ctx (server/tool tool-name (server/obj-schema nil {} []) handler :description tool-name)))

(defn- make-template
  ([] (make-template {}))
  ([opts]
   (let [ctx (server/create-server (merge {:executor nil :outbound-executor nil
                                           :server-info (server/server-info "WS Server" "1.0"
                                                                            :instructions "ws instr"
                                                                            :logging :debug)
                                           :serde serde}
                                          opts))]
     (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
     (server/add-tool ctx (server/tool "echo"
                                       (server/obj-schema nil {:text (server/str-schema "Text" nil)} ["text"])
                                       (fn [ex {:keys [text]}]
                                         (if (legacy/legacy-exchange? ex)
                                           (str "legacy:" text)
                                           (do (c/report-progress ex {:progress 1 :total 1})
                                               (str "modern:" (:user (c/transport-meta ex)) ":" text))))
                                       :description "Echo"))
     ctx)))

(defn- harness
  ([ctx] (harness ctx {} {}))
  ([ctx transport-overrides opts]
   (let [sent (atom [])
         closed-with (promise)
         pings (atom 0)
         transport (merge {:ping-fn #(swap! pings inc)
                           :close-fn (fn [code reason] (deliver closed-with [code reason]))
                           :transport-meta {:user "alice"}}
                          (when-not (:send-async-fn transport-overrides)
                            {:send-fn #(swap! sent conj %)})
                          transport-overrides)
         conn (ws/connect ctx transport (merge {:ping-interval nil} opts))]
     {:conn conn
      :sent sent
      :decoded #(mapv decode @sent)
      :closed-with closed-with
      :pings pings
      :send! #((:on-text conn) (encode %))})))

(deftest default-execution-test
  (let [caller (Thread/currentThread)
        virtual? (>= (.feature (Runtime/version)) 21)
        thread-kind (fn []
                      (let [thread (Thread/currentThread)]
                        (cond
                          (identical? caller thread) :caller
                          (and virtual? (.isVirtual thread)) :virtual
                          (.isDaemon thread) :daemon)))
        probe (fn [opts]
                (let [srv (server/create-server (merge {:server-info (server/server-info "Threads" "1")
                                                        :serde serde} opts))
                      handled (promise)
                      sent (promise)
                      {:keys [conn send!]} (harness srv {:send-fn #(deliver sent [(:id (decode %)) (thread-kind)])} {})]
                  (add-empty-tool! srv "probe" (fn [_ _] (deliver handled (thread-kind)) "ok"))
                  (try
                    (send! (tool-req 1 "probe"))
                    [(deref handled 2000 ::timeout) (deref sent 2000 ::timeout)]
                    (finally (deref ((:close! conn)) 2000 ::timeout)))))
        worker (if virtual? :virtual :daemon)]
    (are [opts expected] (= expected (probe opts))
      {:scheduling {:max-in-flight 1}} [worker [1 worker]]
      {:executor nil} [:caller [1 worker]]
      {:executor nil :outbound-executor nil} [:caller [1 :caller]])
    (with-redefs [background/virtual-threads (delay nil)]
      (is (= [:daemon [1 :daemon]] (probe {}))))))

(defn- ping-harness [transport opts]
  (let [tick (atom nil)
        scheduler (reify ScheduledExecutorService
                    (scheduleAtFixedRate [_ task initial period unit]
                      (reset! tick {:tick! #(.run ^Runnable task)
                                    :initial-ms (.toMillis ^TimeUnit unit initial)
                                    :period-ms (.toMillis ^TimeUnit unit period)})
                      nil))]
    (merge (harness (make-template {:scheduled-executor scheduler}) transport opts) @tick)))

(defn- holding-harness
  ([ctx] (holding-harness ctx {} {}))
  ([ctx transport-overrides opts]
   (let [sent (atom [])
         cb (atom nil)
         h (harness ctx (merge {:send-async-fn (fn [text succeed _]
                                                 (swap! sent conj text)
                                                 (reset! cb succeed))}
                               transport-overrides)
                    opts)]
     (assoc h
            :sent sent
            :decoded #(mapv decode @sent)
            :drain! (fn []
                      (while @cb
                        (let [f (first (reset-vals! cb nil))]
                          (f))))))))

(deftest mailbox-write-failure-test
  (doseq [err [(RuntimeException. "send failed") (InternalError. "VM failure")]]
    (let [{:keys [conn closed-with send!]} (harness (make-template) {:send-fn (fn [_] (throw err))} {})]
      (log-test/with-log
        (let [thrown (try (send! (tool-req 1 "echo" {:text "test"})) (catch Throwable t t))]
          (is (= {:thrown (when (instance? InternalError err) err)
                  :close [1011 "Outbound write failed"] :closed nil
                  :logged [[:error "WebSocket: Outbound write failed"]]}
                 {:thrown thrown
                  :close (deref closed-with 2000 ::pending)
                  :closed (deref (:closed conn) 2000 ::pending)
                  :logged (into [] (comp (filter #(identical? err (:throwable %)))
                                         (map (juxt :level :message)))
                                (log-test/the-log))})))))))

(deftest response-serialization-failure-test
  (doseq [async? [false true]
          fallback-fails? [false true]]
    (let [failure (ex-info "Cannot serialize fallback" {})
          serialize! (fn [response]
                       (cond
                         (:result response) (throw (ex-info "Bad result" {}))
                         fallback-fails? (throw failure)))
          ctx (make-template {:serde (wrap-serde {:on-serialize serialize!})})
          pending (CompletableFuture.)
          {:keys [conn send! decoded closed-with]} (harness ctx)]
      (add-empty-tool! ctx "test" (fn [_ _] (if async? pending "ok")))
      (try
        (log-test/with-log
          (send! (tool-req 1 "test"))
          (when async? (.complete pending "ok"))
          (if fallback-fails?
            (is (= [[] [ws/close-internal-error "WebSocket frame processing failed"] nil [:error]]
                   [(decoded) (deref closed-with 2000 ::pending) (deref (:closed conn) 2000 ::pending)
                    (mapv :level (filter #(identical? failure (:throwable %)) (log-test/the-log)))]))
            (is (= [[(rpc/internal-error-response 1)] true] [(decoded) ((:open? conn))]))))
        (finally ((:close! conn)))))))

(deftest parse-error-message-exposure-test
  (let [ctx (make-template {:serde (wrap-serde {:on-deserialize (fn [_] (throw (Exception. "bad key")))})})
        {:keys [conn decoded send!]} (harness ctx)
        response {:jsonrpc "2.0" :id nil :error {:code -32700 :message "Parse error"}}]
    (send! {:x 1})
    (server/configure! ctx {:expose-error-messages? true})
    (send! {:x 1})
    @((:close! conn))
    (is (= [response (assoc-in response [:error :data] "bad key")] (decoded)))))

(deftest modern-request-progress-and-transport-meta-test
  (let [ctx (make-template)
        {:keys [conn decoded send!]} (harness ctx)]
    (send! {:jsonrpc "2.0" :id 1 :method "server/discover" :params {:_meta (modern-meta)}})
    (send! (tool-req 2 "echo" {:text "hi"} {:progressToken "p1"}))
    @((:close! conn))
    (let [[discover-resp progress-notif tool-resp] (decoded)]
      (is (= {:discover-id 1
              :discover-name "WS Server"
              :progress-method "notifications/progress"
              :progress-token "p1"
              :tool-id 2
              :tool-text "modern:alice:hi"
              :template-untouched? true}
             {:discover-id (:id discover-resp)
              :discover-name (:name (era/meta-get (get-in discover-resp [:result :_meta]) era/meta-server-info))
              :progress-method (:method progress-notif)
              :progress-token (get-in progress-notif [:params :progressToken])
              :tool-id (:id tool-resp)
              :tool-text (get-in tool-resp [:result :content 0 :text])
              :template-untouched? (nil? (::mcp/send-to-client @ctx))})))))

(defn- controlled-execution []
  (let [tasks (ArrayDeque.)
        executor (reify Executor (execute [_ task] (.add tasks task)))]
    [{:executor executor :scheduling {:max-in-flight 1 :queue-capacity 2}}
     #(.run ^Runnable (.remove tasks))]))

(deftest queued-frames-carry-individual-bindings-test
  (let [serialized-tags (atom [])
        [opts run-next!] (controlled-execution)
        ctx (make-template (assoc opts :serde (wrap-serde
                                               {:on-serialize (fn [_] (swap! serialized-tags conj test-in/*request-tag*))})))
        pending (CompletableFuture.)
        {:keys [conn decoded send!]} (harness ctx)]
    (add-empty-tool! ctx "wait" (fn [_ _] pending))
    (add-empty-tool! ctx "tag" (fn [_ _] test-in/*request-tag*))
    (binding [test-in/*request-tag* "first"]
      (send! (tool-req 1 "wait")))
    (doseq [tag ["a" "b"]]
      (binding [test-in/*request-tag* tag]
        (send! (tool-req tag "tag"))))
    (binding [test-in/*request-tag* "worker"]
      (run-next!)
      (.complete pending "done")
      (run-next!)
      (run-next!))
    @((:close! conn))
    (is (= [["done" "a" "b"] ["first" "a" "b"]]
           [(mapv #(get-in % [:result :content 0 :text]) (decoded)) @serialized-tags]))))

(deftest multiplexed-subscriptions-conflation-and-disconnect-isolation-test
  (let [ctx (make-template)
        reg (:subscriptions ctx)
        ;; Connection A uses async writes that we hold to test conflation under backpressure.
        a (holding-harness ctx {:transport-meta {:user "alice"}} {})
        ;; Connection B is a separate healthy client sharing the same server context.
        b (harness ctx {:transport-meta {:user "bob"}} {})]
    ;; Open two concurrent subscriptions on connection A and one on connection B.
    ((:send! a) (sub-req "a-1" {:toolsListChanged true :resourceSubscriptions ["file:///shared"]}))
    ((:send! a) (sub-req "a-2" {:resourceSubscriptions ["file:///shared"]}))
    ((:send! b) (sub-req "b-1" {:resourceSubscriptions ["file:///shared"]}))
    ;; a-1's ack is in flight; burst 3 resource updates -> each of a-1 and a-2 conflates to 1!
    (dotimes [_ 3]
      (server/notify-resource-changed ctx "file:///shared"))
    ((:drain! a))
    ;; Disconnect connection A via peer close: must clean up A's 2 listeners without touching B!
    ((:on-close (:conn a)) ws/close-normal "bye")
    @(:closed (:conn a))
    (server/notify-resource-changed ctx "file:///shared")
    (let [a-events (mapv (fn [m] [(:method m) (era/meta-get (get-in m [:params :_meta]) era/meta-subscription-id)])
                         ((:decoded a)))
          active-after-a (count (h.subscriptions/listeners reg))]
      @((:close! (:conn b)))
      (is (= {:a-acks [["notifications/subscriptions/acknowledged" "a-1"]
                       ["notifications/subscriptions/acknowledged" "a-2"]]
              :a-updates #{["notifications/resources/updated" "a-1"]
                           ["notifications/resources/updated" "a-2"]}
              :a-update-count 2
              :active-after-a 1
              :b-updates 4
              :active-after-b 0}
             {:a-acks (vec (take 2 a-events))
              :a-updates (set (drop 2 a-events))
              :a-update-count (count (drop 2 a-events))
              :active-after-a active-after-a
              :b-updates (count (filter #(= "notifications/resources/updated" (:method %)) ((:decoded b))))
              :active-after-b (count (h.subscriptions/listeners reg))})))))

(defn- add-roots-tool! [ctx roots-fut-ref]
  (add-empty-tool! ctx "ask-roots"
                   (fn [ex _]
                     (let [f (legacy/list-roots ex)]
                       (reset! roots-fut-ref f)
                       (.thenApply f (fn [rs] (str "roots:" (count rs))))))))

(def ^:private initialize
  {:jsonrpc "2.0" :id 1 :method "initialize"
   :params {:protocolVersion era/latest-legacy-version
            :capabilities {:roots {}}
            :clientInfo {:name "legacy-ws" :version "1"}}})

(defn- initialize-legacy! [send!]
  (send! initialize)
  (send! {:jsonrpc "2.0" :method "notifications/initialized"}))

(deftest unsolicited-replies-before-legacy-traffic-test
  (let [replies (atom [])
        dispatch (server/assoc-notification (server/make-dispatch) :client-resp
                                            (fn [_ params] (swap! replies conj (:id params))))
        {:keys [conn send!]} (harness (make-template {:dispatch dispatch}))
        reply! #(send! {:jsonrpc "2.0" :id % :result {}})]
    (try
      (send! (tool-req 1 "echo" {:text "modern"}))
      (reply! 2)
      (send! {:jsonrpc "2.0" :id 3 :method "ping"})
      (reply! 4)
      (is (= [4] @replies))
      (finally @((:close! conn))))))

(deftest late-handshake-acknowledgement-test
  (let [[opts run-next!] (controlled-execution)
        acknowledge! (atom nil)
        defer-ack (fn [handler method]
                    (if (= "notifications/initialized" method)
                      (fn [request params]
                        (reset! acknowledge! #(handler request params))
                        nil)
                      handler))
        ctx (make-template (assoc opts :dispatch (server/make-dispatch [{::rpc/wrap-method defer-ack}])))
        {:keys [conn send! decoded]} (harness ctx)]
    (send! initialize)
    ;; initialize is untracked even while queued.
    (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId (:id initialize)}})
    (run-next!)
    (send! {:jsonrpc "2.0" :method "notifications/initialized"})
    @((:close! conn))
    (@acknowledge!)
    (is (= [[era/latest-legacy-version] []]
           [(mapv #(get-in % [:result :protocolVersion]) (decoded)) (legacy/session-ids ctx)]))))

(deftest websocket-session-context-is-protocol-scoped-test
  (let [created (atom 0)
        context (Object.)
        server (make-template {:context context :session-context-fn #(swap! created inc)})
        seen (atom [])
        {:keys [conn send!]} (harness server)]
    (try
      (send! {:jsonrpc "2.0" :id 0 :method "ping"})
      (is (zero? @created))
      (initialize-legacy! send!)
      ;; The live legacy session must also see registrations made after initialize.
      (add-empty-tool! server "probe"
                       (fn [req _]
                         (swap! seen conj [(identical? server (c/server req))
                                           (identical? context (c/context req))
                                           (:user (c/transport-meta req))
                                           (if (satisfies? c/SessionScoped req)
                                             (c/session-context req)
                                             :stateless)])
                         "ok"))
      (send! (tool-req 2 "probe" {} :legacy))
      (send! (tool-req 3 "probe"))
      (send! (tool-req 4 "probe" {} :legacy))
      (let [ids (legacy/session-ids server)]
        (is (= [1 [1] [[true true "alice" 1] [true true "alice" :stateless] [true true "alice" 1]]]
               [@created (mapv #(c/session-context (legacy/session-exchange server %)) ids) @seen])))
      (finally
        ((:on-close conn) ws/close-normal "done")
        @(:closed conn)))
    (is (empty? (legacy/session-ids server)))))

(deftest legacy-handshake-client-request-and-disconnect-cleanup-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn decoded send!]} (harness ctx)]
    (add-roots-tool! ctx roots-fut-ref)
    (initialize-legacy! send!)
    (send! (tool-req 2 "ask-roots" {} :legacy))
    ;; Server sent a roots/list request to the client; reply with a client response.
    (let [roots-req (last (decoded))]
      (send! {:jsonrpc "2.0" :id (:id roots-req)
              :result {:roots [{:uri "file:///repo" :name "repo"}]}})
      (let [msgs (decoded)
            init-resp (first msgs)
            tool-resp (last msgs)]
        ;; Trigger a second server-to-client request and close socket before client responds.
        (send! (tool-req 3 "ask-roots" {} :legacy))
        (let [pending-fut @roots-fut-ref]
          ((:on-close conn) ws/close-normal "gone")
          @(:closed conn)
          (is (= {:init-version era/latest-legacy-version
                  :roots-method "roots/list"
                  :tool-text "roots:1"
                  :pending-failed? true}
                 {:init-version (get-in init-resp [:result :protocolVersion])
                  :roots-method (:method roots-req)
                  :tool-text (get-in tool-resp [:result :content 0 :text])
                  :pending-failed? (.isCompletedExceptionally ^CompletableFuture pending-fut)})))))))

(deftest websocket-peer-close-reason-test
  (doseq [[reason expected] [["" "Peer closed"] [nil "Peer closed"] ["gone" "gone"]]]
    (let [ctx (make-template)
          roots (atom nil)
          cancelled (promise)
          {:keys [conn send!]} (harness ctx)]
      (add-empty-tool! ctx "pending"
                       (fn [req _]
                         (.thenAccept (c/cancelled-future req)
                                      (fn [cause] (deliver cancelled [cause (legacy/session-ids ctx)])))
                         (reset! roots (legacy/list-roots req))))
      (initialize-legacy! send!)
      (send! (tool-req 2 "pending" {} :legacy))
      (is (= 1 (count (legacy/session-ids ctx))))
      ((:on-close conn) ws/close-normal reason)
      (is (= [[expected []] expected]
             [(deref cancelled 2000 ::pending) (ex-message (unwrap-err @roots))])))))

(deftest legacy-client-request-deadline-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn send!]} (harness ctx)]
    (try
      (add-empty-tool! ctx "ask-roots" (fn [ex _] (reset! roots-fut-ref (legacy/list-roots ex {:timeout 1}))))
      (initialize-legacy! send!)
      (send! (tool-req 2 "ask-roots" {} :legacy))
      ;; The peer never replies, and there is no further traffic to drive cleanup.
      (is (instance? TimeoutException (unwrap-err @roots-fut-ref)))
      (finally @((:close! conn))))))

(deftest legacy-client-request-close-during-serialization-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn decoded send!]} (harness ctx)]
    (swap! (:definition ctx) assoc :serde
           (wrap-serde {:on-serialize (fn [v]
                                        (when (= "roots/list" (:method v))
                                          ((:on-close conn))))}))
    (add-roots-tool! ctx roots-fut-ref)
    (initialize-legacy! send!)
    (send! (tool-req 2 "ask-roots" {} :legacy))
    (is (= {:error-type :session-closed :closed nil :sent-ids [1]}
           {:error-type (:type (ex-data (unwrap-err @roots-fut-ref)))
            :closed (deref (:closed conn) 2000 ::pending)
            :sent-ids (mapv :id (decoded))}))))

(deftest inline-cancellation-unblocks-saturated-dispatch-test
  (let [worker (Executors/newSingleThreadExecutor)
        entered (CountDownLatch. 1)
        cancelled-reason (promise)
        callback-thread (promise)
        middleware-thread (promise)
        custom-handler (promise)
        caller (Thread/currentThread)
        dispatch (-> (server/make-dispatch)
                     (assoc-in [:modern "notifications/cancelled"]
                               [(fn [request {:keys [requestId reason]}]
                                  (deliver custom-handler reason)
                                  ((::mcp/cancel-request request) requestId reason))
                                :notification])
                     (rpc/with-middleware
                       [(fn [handler]
                          (fn [request params]
                            (when (= "notifications/cancelled" (:method request))
                              (deliver middleware-thread (Thread/currentThread)))
                            (handler request params)))]))
        ctx (make-template {:dispatch dispatch :executor worker :scheduling {:max-in-flight 1}})]
    (try
      (add-empty-tool! ctx "slow"
                       (fn [ex _]
                         (let [fut (c/cancelled-future ex)]
                           (.thenAccept fut (fn [reason]
                                              (deliver callback-thread (Thread/currentThread))
                                              (deliver cancelled-reason reason)))
                           (.countDown entered)
                           (deref cancelled-reason 3000 ::timeout)
                           "done")))
      (let [{:keys [conn decoded send!]} (harness ctx)]
        (send! (tool-req 99 "slow"))
        (is (.await entered 2 TimeUnit/SECONDS))
        ;; The only worker and scheduler slot are both occupied by `slow`.
        (send! {:jsonrpc "2.0" :method "notifications/cancelled"
                :params {:requestId 99 :reason "user stopped"}})
        (.get (.submit worker ^Runnable (fn [])) 2 TimeUnit/SECONDS)
        (let [reason (deref cancelled-reason 2000 ::timeout)]
          @((:close! conn))
          ;; Cancelled request response is suppressed.
          (is (= {:reason "user stopped" :custom "user stopped"
                  :middleware caller :callback caller :decoded []}
                 {:reason reason
                  :custom (deref custom-handler 2000 ::timeout)
                  :middleware (deref middleware-thread 2000 nil)
                  :callback (deref callback-thread 2000 nil)
                  :decoded (decoded)}))))
      (finally (.shutdownNow worker)))))

(deftest synchronous-error-during-cancellation-test
  (let [tracker (cancel/make-tracker)
        {:keys [conn decoded send!]} (with-redefs [cancel/make-tracker (constantly tracker)]
                                       (harness (make-template)))]
    (try
      (with-redefs [rpc/handle-parsed (fn [{:keys [id]} _ _]
                                        (when (= 1 id) (cancel/cancel-id! tracker id))
                                        (throw (ex-info "dispatch failed" {})))]
        (send! (tool-req 1 "echo"))
        (send! (tool-req 2 "echo"))
        (is (= [[(rpc/internal-error-response 2)] {}]
               [(decoded) (cancel/in-flight tracker)])))
      (finally ((:close! conn))))))

(deftest cancellation-during-legacy-handshake-test
  (let [[opts run-next!] (controlled-execution)
        ctx (make-template opts)
        {:keys [conn decoded send!]} (harness ctx)]
    (try
      (send! initialize)
      (run-next!)
      ;; A modern request is cancellable before the legacy client acknowledges initialization.
      (send! (tool-req 2 "echo" {:text "cancel me"}))
      (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 2}})
      (send! {:jsonrpc "2.0" :method "notifications/initialized"})
      (is (= 1 (count (legacy/session-ids ctx))))
      (send! (tool-req 3 "echo" {:text "after"} :legacy))
      (run-next!)
      (run-next!)
      (is (= [[1 era/latest-legacy-version] [3 "legacy:after"]]
             (mapv (fn [{:keys [id result]}]
                     [id (or (:protocolVersion result) (get-in result [:content 0 :text]))])
                   (decoded))))
      (finally ((:close! conn))))))

(deftest close-before-request-registration-test
  (let [ctx (make-template)
        {:keys [conn send!]} (harness ctx)
        calls (atom 0)
        tracker (atom nil)
        track! cancel/track!]
    (add-empty-tool! ctx "async-op" (fn [_ _] (swap! calls inc) (CompletableFuture.)))
    (with-redefs [cancel/track! (fn [t id]
                                  (reset! tracker t)
                                  ((:close! conn))
                                  (track! t id))]
      (send! (tool-req 1 "async-op")))
    (is (= {:calls 0 :closed nil :tracked {}}
           {:calls @calls :closed (deref (:closed conn) 2000 ::timeout)
            :tracked (cancel/in-flight @tracker)}))))

(deftest shared-http-websocket-scheduler-test
  (let [started (atom [])
        hold (CompletableFuture.)
        acknowledged (promise)
        replies (atom [])
        worker (Executors/newSingleThreadExecutor)
        dispatch (-> (server/make-dispatch)
                     (server/assoc-method "work" (fn [request _]
                                                   (let [id (:id request)]
                                                     (swap! started conj id)
                                                     (if (zero? id) hold {})))))
        ctx (make-template {:dispatch dispatch :executor worker
                            :scheduling {:bucket-fn :user :max-in-flight 1
                                         :queue-capacity 9 :queue-capacity-per-bucket 8}})
        on-send (fn [payload]
                  (let [msg (decode payload)]
                    (swap! replies conj (or (get-in msg [:error :code]) (:method msg) (:id msg)))
                    (when (= "notifications/subscriptions/acknowledged" (:method msg))
                      (deliver acknowledged @started))))
        {:keys [conn send!]} (harness ctx {:send-fn on-send} {})
        message (fn [id] {:jsonrpc "2.0" :id id :method "work" :params {:_meta (modern-meta)}})
        post (http/ring-handler ctx)
        call-http (fn [id user]
                    (let [reply (promise)]
                      (post {:request-method :post :user user :body (encode (message id))
                             :headers {"accept" "application/json" "content-type" "application/json"
                                       "mcp-protocol-version" "2026-07-28" "mcp-method" "work"}}
                            #(deliver reply (decode (:body %))) #(deliver reply %))
                      reply))]
    (try
      (let [first-call (call-http 0 "bob")]
        ;; The ninth WebSocket call exceeds Alice's queue capacity.
        (doseq [id (range 1 10)] (send! (message id)))
        (let [same-user (call-http 10 "alice")
              other-user (call-http 11 "bob")
              full (call-http 12 "carol")]
          (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 2}})
          (send! (sub-req "sub" {:toolsListChanged true}))
          ;; Registration takes the freed queue position behind Alice's other calls.
          (.get (.submit worker ^Runnable (fn [])) 2 TimeUnit/SECONDS)
          (let [before [@started @replies]]
            (.complete hold {})
            (is (= [[[0] [429]]
                    [0 1 11 3 4 5 6 7 8] [0 429 11 429] true]
                   [before (deref acknowledged 2000 ::timeout)
                    (mapv #(let [r (deref % 2000 nil)] (or (get-in r [:error :code]) (:id r)))
                          [first-call same-user other-user full])
                    ((:open? conn))])))))
      (finally (.complete hold {}) @((:close! conn)) (.shutdownNow worker)))))

(deftest live-dispatch-replacement-preserves-scheduling-test
  (let [[opts run-next!] (controlled-execution)
        pending (CompletableFuture.)
        original (server/assoc-method (server/make-dispatch) "work" (constantly pending))
        replacement (server/assoc-method (server/make-dispatch) "work" (constantly {:version "new"}))
        ctx (make-template (assoc opts :dispatch original))
        conns (ws/connections)
        connect #(harness ctx {} {:connections conns})
        call (fn [socket id] ((:send! socket) {:jsonrpc "2.0" :id id :method "work" :params {:_meta (modern-meta)}}))
        replies (fn [socket] (mapv (juxt :id #(or (get-in % [:error :code]) (get-in % [:result :version])))
                                   ((:decoded socket))))
        a (connect)]
    (try
      (call a 1)
      (run-next!)
      (call a 2)
      (server/configure! ctx {:dispatch replacement})
      (let [b (connect)]
        (call a 3)
        (call b 4)
        ;; Both connections share the old backlog. Already queued work
        ;; retains its resolved handler, while later requests use the new one.
        (let [before (mapv replies [a b])]
          (.complete pending {:version "old"})
          (dotimes [_ 2] (run-next!))
          (call b 5)
          (run-next!)
          (is (= [[[] [[4 429]]]
                  [[1 "old"] [2 "old"] [3 "new"]] [[4 429] [5 "new"]]]
                 [before (replies a) (replies b)]))))
      (finally (.complete pending {}) @(ws/close-all! conns)))))

(deftest closed-socket-skips-queued-handler-before-writer-cleanup-test
  (let [[opts run-handler!] (controlled-execution)
        [writer run-drain!] (controlled-execution)
        ctx (make-template (assoc opts :outbound-executor (:executor writer)))
        calls (atom [])
        {:keys [conn send! decoded]} (harness ctx)]
    (add-empty-tool! ctx "work" (fn [_ _] (swap! calls conj :started) "ok"))
    (send! (tool-req 1 "work"))
    ((:on-close conn))
    (run-handler!)
    (run-drain!)
    (is (= [[] [] nil] [@calls (decoded) (deref (:closed conn) 1000 ::timeout)]))))

(deftest cancel-queued-request-test
  (let [[opts run-next!] (controlled-execution)
        ctx (make-template opts)
        a (CompletableFuture.)
        started (atom [])
        {:keys [conn decoded send!]} (harness ctx)]
    (add-empty-tool! ctx "first" (fn [_ _] a))
    (add-empty-tool! ctx "queued" (fn [_ _] (swap! started conj :queued) (CompletableFuture.)))
    (try
      (send! (tool-req "a" "first"))
      (run-next!)
      (send! (tool-req "b" "queued"))
      (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId "b"}})
      (send! (tool-req "c" "echo" {:text "after"}))
      (.complete a "done")
      (run-next!)
      (is (= {:started [] :responses [["a" "done"] ["c" "modern:alice:after"]]}
             {:started @started
              :responses (mapv (juxt :id #(get-in % [:result :content 0 :text])) (decoded))}))
      (finally ((:close! conn))))))

(deftest cancel-after-disabling-legacy-on-websocket-test
  (let [ctx (make-template)
        {:keys [conn send!]} (harness ctx)
        listeners #(count (h.subscriptions/listeners (:subscriptions ctx)))]
    (try
      (initialize-legacy! send!)
      (server/configure! ctx {:supported-versions [era/latest-modern-version]})
      (send! (sub-req 7 {:toolsListChanged true}))
      (is (= 1 (listeners)))
      (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 7}})
      (is (zero? (listeners)))
      (finally @((:close! conn))))))

(deftest versionless-notifications-on-websocket-test
  (let [calls (atom [])
        handler (fn [_ params] (swap! calls conj params))
        dispatch (server/assoc-notification (server/make-dispatch) "x/updated" handler :modern)
        ctx (make-template {:supported-versions [era/latest-legacy-version] :dispatch dispatch})
        {:keys [conn decoded send!]} (harness ctx)
        notify #(send! {:jsonrpc "2.0" :method "x/updated" :params {:value %}})]
    (notify 1)
    (server/configure! ctx {:supported-versions [era/latest-modern-version]})
    (notify 2)
    @((:close! conn))
    (is (= {:calls [{:value 2}] :replies []}
           {:calls @calls :replies (decoded)}))))

(deftest bad-client-limits-and-protections-test
  (testing "oversized text frame closes with 1009 and binary frame closes with 1003"
    (let [ctx (make-template)
          big (harness ctx {} {:max-message-bytes 32})
          bin (harness ctx)]
      ((:on-text (:conn big)) (apply str (repeat 40 "a")))
      ((:on-binary (:conn bin)) (byte-array [1 2 3]))
      (is (= {:big-close [ws/close-message-too-big "Message exceeds max-message-bytes"]
              :big-open? false
              :bin-close [ws/close-unsupported-data "Binary WebSocket frames are not supported"]
              :bin-open? false}
             {:big-close (deref (:closed-with big) 2000 ::timeout)
              :big-open? ((:open? (:conn big)))
              :bin-close (deref (:closed-with bin) 2000 ::timeout)
              :bin-open? ((:open? (:conn bin)))}))))

  (testing "outbound buffer overflow closes connection with 1008"
    (let [ctx (make-template)
          {:keys [conn closed-with send! drain!]}
          (holding-harness ctx {} {:outbound-buffer-size 1})]
      ;; 1st response sits in flight; 2nd fills buffer (size 1); 3rd overflows.
      (dotimes [i 3]
        (send! (tool-req i "echo" {:text "x"})))
      (is (= [false false] [((:open? conn)) (realized? closed-with)]))
      (drain!)
      (is (= {:close [ws/close-policy-violation "Outbound buffer overflow"]
              :open? false}
             {:close (deref closed-with 2000 ::timeout)
              :open? ((:open? conn))}))))

  (testing "single subscription distinct URI burst beyond outbound-buffer-size does not overflow"
    (let [ctx (make-template)
          {:keys [conn decoded drain! send!]} (holding-harness ctx {} {:outbound-buffer-size 1})]
      (send! (sub-req "sub" {:resourceSubscriptions ["file:///1" "file:///2" "file:///3"]}))
      ;; ack is in flight; 3 distinct URI updates queue inside the listener's conflated pending map
      ;; using only 1 pull-ticket in out-mb, so outbound-buffer-size 1 does not overflow.
      (doseq [uri ["file:///1" "file:///2" "file:///3"]]
        (server/notify-resource-changed ctx uri))
      (let [open-mid? ((:open? conn))]
        (drain!)
        @((:close! conn))
        (is (= {:open-mid? true
                :uris ["file:///1" "file:///2" "file:///3"]}
               {:open-mid? open-mid?
                :uris (mapv #(get-in % [:params :uri]) (rest (decoded)))})))))

  (testing "cancelled subscriptions free outbound capacity while the first ack is stalled"
    (let [ctx (make-template)
          {:keys [conn decoded send! drain!]}
          (holding-harness ctx {} {:max-subscriptions 2 :outbound-buffer-size 2})]
      (try
        (send! (sub-req "first" {:toolsListChanged true}))
        (dotimes [i 20]
          (send! (sub-req i {:toolsListChanged true}))
          (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId i}}))
        (is (= [true ["first"]]
               [((:open? conn)) (mapv :subscription-id (h.subscriptions/listeners (:subscriptions ctx)))]))
        (server/notify-list-changed ctx :tools)
        (drain!)
        (is (= [["first" "notifications/subscriptions/acknowledged"]
                ["first" "notifications/tools/list_changed"]]
               (mapv (fn [{:keys [params method]}]
                       [(era/meta-get (:_meta params) era/meta-subscription-id) method])
                     (decoded))))
        (finally
          (drain!)
          @((:close! conn))))))

  (testing "subscription ticket overflow closes stalled socket with 1008 and removes listeners"
    (let [ctx (make-template)
          reg (:subscriptions ctx)
          {:keys [conn closed-with send! drain!]}
          (holding-harness ctx {} {:outbound-buffer-size 1})]
      (send! (sub-req "sub-1" {:resourceSubscriptions ["file:///1"]}))
      (send! (sub-req "sub-2" {:resourceSubscriptions ["file:///2"]}))
      ;; sub-1 ack is in flight, sub-2 ack fills out-mb (size 1); sub-1 update stays in its
      ;; conflated pending map without consuming another out-mb slot, while sub-3 overflows out-mb.
      (server/notify-resource-changed ctx "file:///1")
      (let [open-before-sub-3? ((:open? conn))]
        (send! (sub-req "sub-3" {:resourceSubscriptions ["file:///3"]}))
        (is (= [false false 3] [((:open? conn)) (realized? closed-with) (count (h.subscriptions/listeners reg))]))
        (drain!)
        (is (= {:open-before-sub-3? true
                :close [ws/close-policy-violation "Outbound buffer overflow"]
                :open? false
                :active-listeners 0}
               {:open-before-sub-3? open-before-sub-3?
                :close (deref closed-with 2000 ::timeout)
                :open? ((:open? conn))
                :active-listeners (count (h.subscriptions/listeners reg))})))))

  (testing "modern-only server rejects legacy requests on WebSocket"
    (let [ctx (make-template {mcp/supported-versions #{era/latest-modern-version}})
          {:keys [conn decoded send!]} (harness ctx)]
      (send! (tool-req 1 "echo" {:text "x"} :legacy))
      (send! (tool-req 2 "echo" {:text "ok"}))
      @((:close! conn))
      (let [[legacy-resp modern-resp] (decoded)]
        (is (= {:legacy-code -32600
                :legacy-msg "Legacy protocol versions are disabled"
                :modern-text "modern:alice:ok"}
               {:legacy-code (get-in legacy-resp [:error :code])
                :legacy-msg (get-in legacy-resp [:error :message])
                :modern-text (get-in modern-resp [:result :content 0 :text])})))))

  (testing "subscription capacity is independent of tools and returns on failure or cancellation"
    (let [ctx (make-template)
          {:keys [conn decoded send!]} (harness ctx {} {:max-subscriptions 1})
          listen! #(send! (sub-req % {:toolsListChanged true}))]
      (try
        (send! (sub-req "invalid" {:resourceSubscriptions [42]}))
        (listen! "s1")
        (listen! "full")
        (send! (tool-req "r1" "echo" {:text "ok"}))
        (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId "s1"}})
        (listen! "s2")
        (listen! "full-again")
        (is (= [true [-32602 "s1" -32000 "modern:alice:ok" "s2" -32000]]
               [((:open? conn))
                (mapv #(or (get-in % [:error :code])
                           (era/meta-get (get-in % [:params :_meta]) era/meta-subscription-id)
                           (get-in % [:result :content 0 :text]))
                      (decoded))]))
        (finally @((:close! conn))))))

  (testing "ping timeout closes unresponsive dead connections with 1011"
    (let [now (atom 0)
          {:keys [closed-with pings tick! initial-ms period-ms]}
          (ping-harness {} {:ping-interval 2 :ping-timeout 4})]
      (with-redefs [ws/mono-ns (fn ^long [] (.toNanos TimeUnit/MILLISECONDS @now))]
        (tick!)
        (reset! now 2000)
        (tick!)
        (reset! now 4000)
        (is (thrown? CancellationException (tick!)))
        (is (= [2000 2000 2 [ws/close-internal-error "WebSocket ping timeout"]]
               [initial-ms period-ms @pings (deref closed-with 2000 ::timeout)]))))))

(deftest connection-cleanup-belongs-to-the-outbound-writer-test
  (let [executor (Executors/newSingleThreadExecutor)
        ctx (make-template {:outbound-executor executor})
        threads (atom [])
        record! #(swap! threads conj [% (Thread/currentThread)])
        callback (promise)
        pending (CompletableFuture.)
        {:keys [conn send!]} (harness ctx {:send-async-fn (fn [_ succeed _]
                                                            (record! :send)
                                                            (deliver callback succeed))
                                           :close-fn (fn [_ _] (record! :close))}
                                      {})]
    (add-empty-tool! ctx "pending"
                     (fn [ex _]
                       (.thenAccept (c/cancelled-future ex) (fn [_] (record! :cancel)))
                       pending))
    (try
      (send! (tool-req 1 "pending"))
      (send! (tool-req 2 "echo" {:text "x"}))
      (let [finish (deref callback 2000 nil)
            closed ((:close! conn))]
        (is (= [false [:send] false]
               [((:open? conn)) (mapv first @threads) (.isDone ^CompletableFuture closed)]))
        (finish)
        (is (= [nil [:send :cancel :close] 1]
               [(deref closed 2000 ::timeout) (mapv first @threads) (count (set (map second @threads)))])))
      (finally
        (.complete pending nil)
        (.shutdownNow executor)))))

(deftest keep-alive-fifo-test
  (let [writes (atom [])
        resume! (atom nil)
        {:keys [conn send! tick!]}
        (ping-harness {:send-async-fn (fn [text succeed _]
                                        (let [id (:id (decode text))]
                                          (swap! writes conj id)
                                          (if (= 1 id) (reset! resume! succeed) (succeed))))
                       :ping-async-fn (fn [succeed _]
                                        (swap! writes conj :ping)
                                        (reset! resume! succeed))}
                      {:ping-interval 1 :ping-timeout nil :outbound-buffer-size 3})]
    (try
      (send! (tool-req 1 "echo" {:text "first"}))
      (send! (tool-req 2 "echo" {:text "before ping"}))
      (tick!)
      (tick!)
      (send! (tool-req 3 "echo" {:text "after ping"}))
      (let [while-sending @writes]
        (@resume!)
        (tick!)
        (let [while-pinging @writes]
          (@resume!)
          (is (= [[1] [1 2 :ping] [1 2 :ping 3]]
                 [while-sending while-pinging @writes]))))
      (finally ((:close! conn))))))

(deftest keep-alive-stalled-write-test
  (let [now (atom 0)
        finish (promise)
        {:keys [conn send! tick! pings closed-with]}
        (ping-harness {:send-async-fn (fn [_ succeed _] (deliver finish succeed))}
                      {:ping-interval 2 :ping-timeout 4 :outbound-buffer-size 2})]
    (try
      (with-redefs [ws/mono-ns (fn ^long [] (.toNanos TimeUnit/SECONDS @now))]
        (send! (tool-req 1 "echo" {:text "blocked"}))
        (tick!)
        ;; Both forms of inbound activity reset the timeout without adding
        ;; another ping to the now full queue.
        (reset! now 4)
        (send! (tool-req 2 "echo" {:text "queued"}))
        (tick!)
        (reset! now 8)
        ((:on-pong conn))
        (tick!)
        (reset! now 10)
        (tick!)
        (reset! now 12)
        (is (thrown? CancellationException (tick!)))
        (is (= [false false] [((:open? conn)) (realized? closed-with)]))
        (@finish)
        (is (= [0 [ws/close-internal-error "WebSocket ping timeout"]]
               [@pings (deref closed-with 0 nil)])))
      (finally
        ((:close! conn))
        (when (realized? finish) (@finish))))))

(deftest keep-alive-full-buffer-test
  (let [finish (promise)
        {:keys [conn send! tick! closed-with]}
        (ping-harness {:send-async-fn (fn [_ succeed _] (deliver finish succeed))}
                      {:ping-interval 1 :outbound-buffer-size 1})]
    (try
      (send! (tool-req 1 "echo" {:text "blocked"}))
      (send! (tool-req 2 "echo" {:text "queued"}))
      (is (thrown? CancellationException (tick!)))
      (is (= [false false] [((:open? conn)) (realized? closed-with)]))
      (@finish)
      (is (= [ws/close-policy-violation "Outbound buffer overflow"]
             (deref closed-with 0 nil)))
      (finally
        ((:close! conn))
        (when (realized? finish) (@finish))))))

(deftest blocking-send-with-async-keep-alive-test
  (let [ping-started (promise)
        sent (promise)
        {:keys [conn send! tick!]}
        (ping-harness {:ping-fn nil
                       :ping-async-fn (fn [succeed _]
                                        (if (realized? ping-started)
                                          (succeed)
                                          (deliver ping-started succeed)))
                       :send-fn #(deliver sent (decode %))}
                      {:ping-interval 1})]
    (try
      (tick!)
      (let [finish-ping (deref ping-started 2000 nil)
            _ (when finish-ping
                (send! {:jsonrpc "2.0" :id 1 :method "server/discover" :params {:_meta (modern-meta)}}))
            blocked-while-pinging? (and (some? finish-ping) (not (realized? sent)))]
        (when finish-ping (finish-ping))
        (is (= {:ping-started? true
                :blocked-while-pinging? true
                :sent-id 1}
               {:ping-started? (some? finish-ping)
                :blocked-while-pinging? blocked-while-pinging?
                :sent-id (:id (deref sent 2000 nil))})))
      (finally
        ((:close! conn))))))

(deftest close-futures-isolate-caller-timeouts-test
  (let [conns (ws/connections)
        {:keys [conn send! drain!]} (holding-harness (make-template) {} {:connections conns})]
    (send! (tool-req 1 "echo" {:text "held"}))
    (let [timed-out (unwrap-err (.orTimeout ^CompletableFuture (:closed conn) 0 TimeUnit/MILLISECONDS))
          cancelled? (.cancel ^CompletableFuture ((:close! conn)) false)
          retry ((:close! conn))
          shutdown (ws/close-all! conns)
          done-before-drain [(.isDone ^CompletableFuture retry) (.isDone ^CompletableFuture shutdown)]]
      (drain!)
      (is (= {:closed-error TimeoutException :cancelled? true :done-before-drain [false false]
              :retry nil :shutdown nil :remaining 0}
             {:closed-error (class timed-out) :cancelled? cancelled? :done-before-drain done-before-drain
              :retry (unwrap-err retry) :shutdown (unwrap-err shutdown) :remaining (count conns)})))))

(deftest close-all-waits-for-ongoing-teardown-test
  (let [executor (Executors/newSingleThreadExecutor)
        ctx (make-template {:outbound-executor executor})
        conns (ws/connections)
        entered (promise)
        release (promise)
        {:keys [conn]} (harness ctx {:close-fn (fn [_ _] (deliver entered true) @release)}
                                {:connections conns})]
    (try
      (let [closing ((:close! conn))]
        (is (deref entered 2000 false))
        (let [shutdown (ws/close-all! conns)]
          (is (= [1 false false]
                 [(count conns) (.isDone ^CompletableFuture closing) (.isDone ^CompletableFuture shutdown)]))
          (deliver release true)
          (is (= [nil nil 0]
                 [(unwrap-err closing) (unwrap-err shutdown) (count conns)]))))
      (finally
        (deliver release true)
        (.shutdownNow executor)))))

(deftest server-connections-close-all-and-validation-test
  (let [ctx (make-template)
        conns (ws/connections)
        a (harness ctx {} {:connections conns})
        b (harness ctx {} {:connections conns})
        before-count (count conns)]
    @(ws/close-all! conns)
    (is (= {:before 2
            :remaining 0
            :a-close [ws/close-going-away "Server shutting down"]
            :b-close [ws/close-going-away "Server shutting down"]}
           {:before before-count
            :remaining (count conns)
            :a-close (deref (:closed-with a) 2000 ::timeout)
            :b-close (deref (:closed-with b) 2000 ::timeout)})))

  (testing "invalid transport callbacks fail before registration"
    (let [ctx (make-template)
          conns (ws/connections)]
      (are [transport] (thrown? clojure.lang.ExceptionInfo (ws/connect ctx transport {:connections conns}))
        {}
        {:send-fn identity :send-async-fn (fn [_ succeed _] (succeed))}
        {:send-fn identity :ping-fnn identity}
        {:send-fn "send"}
        {:send-fn identity :close-fn false})
      (is (empty? conns))))

  (testing "invalid options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (ws/validate-opts opts))
      {:max-message-bytes 0}
      {:outbound-buffer-size 0}
      {:outbound-buffer-size -1}
      {:inbound-buffer-size 256}
      {:max-in-flight 8}
      {:subscriptions? false}
      {:max-subscriptions 0}
      {:max-subscriptions -1}
      {:inbound-executor nil}
      {:outbound-executor nil}
      {:ping-interval 0}
      {:ping-interval -1}
      {:ping-interval "15"}
      {:ping-interval 1.5}
      {:ping-timeout 0}
      {:ping-timeout-ms 1000}
      {:connections []}
      {:connections #{}}))

  (testing "server-level :subscriptions? controls both discovery and listen"
    (let [{:keys [conn decoded send!]} (harness (make-template {:subscriptions? false}))]
      (send! {:jsonrpc "2.0" :id "d1" :method "server/discover" :params {:_meta (modern-meta)}})
      (send! (sub-req "s1" {:toolsListChanged true}))
      (send! (tool-req "r1" "echo" {:text "ok"}))
      @((:close! conn))
      (let [[discover-resp sub-resp tool-resp] (decoded)]
        (is (= {:capabilities {:logging {} :tools {} :resources {}}
                :sub-error {:code -32000 :message "Subscriptions are disabled"}
                :tool-text "modern:alice:ok"}
               {:capabilities (get-in discover-resp [:result :capabilities])
                :sub-error (:error sub-resp)
                :tool-text (get-in tool-resp [:result :content 0 :text])})))))

  (testing "nil disables/unbounds options uniformly while omitted uses defaults"
    (let [nullable-keys [:outbound-buffer-size
                         :ping-interval :ping-timeout
                         :max-subscriptions]
          disabled-map (zipmap nullable-keys (repeat nil))]
      (is (= {:defaults {:outbound-buffer-size 256
                         :ping-interval 15
                         :ping-timeout 45
                         :max-subscriptions ws/default-max-subscriptions}
              :disabled disabled-map}
             {:defaults (select-keys (ws/validate-opts {}) nullable-keys)
              :disabled (select-keys (ws/validate-opts disabled-map) nullable-keys)})))))

(deftest delayed-cancellation-ignores-reused-id-test
  (let [[opts run-next!] (controlled-execution)
        callback (atom nil)
        dispatch (server/assoc-notification (server/make-dispatch) "notifications/cancelled"
                                            (fn [request _] (reset! callback (::mcp/cancel-request request))))
        {:keys [conn decoded send!]} (harness (make-template (assoc opts :dispatch dispatch)))]
    (try
      (send! (tool-req 1 "echo" {:text "original"}))
      ((:on-text conn) "{\"jsonrpc\":\"2.0\",\"method\":\"notifications\\u002Fcancelled\",\"params\":{\"requestId\":1}}")
      (run-next!)
      (send! (tool-req 1 "echo" {:text "reuse"}))
      (is (false? (@callback 1 "stop")))
      (run-next!)
      (is (= ["modern:alice:original" "modern:alice:reuse"]
             (mapv #(get-in % [:result :content 0 :text]) (decoded))))
      (finally @((:close! conn))))))

(deftest client-reply-unblocks-saturated-dispatch-test
  (let [[opts run-next!] (controlled-execution)
        parsed (atom [])
        ctx (make-template (assoc opts :serde (wrap-serde {:on-deserialize (fn [_] (swap! parsed conj (Thread/currentThread)))})))
        {:keys [conn send! decoded]} (harness ctx)]
    (try
      (add-roots-tool! ctx (atom nil))
      (send! initialize)
      (run-next!)
      (send! {:jsonrpc "2.0" :method "notifications/initialized"})
      (send! (tool-req 2 "ask-roots" {} :legacy))
      (run-next!)
      (let [request (last (decoded))]
        ;; The only slot is waiting for roots/list, and both queue entries are full.
        (doseq [id [3 4]] (send! {:jsonrpc "2.0" :id id :method "ping"}))
        (reset! parsed [])
        ((:on-text conn) (str "{\"jsonrpc\":\"2.0\",\"id\":" (encode (:id request)) ",\"\\u0072esult\":"
                              (encode {:roots [{:uri "file:///repo" :name (apply str (repeat 70000 "r"))}]}) "}"))
        (is (= [[(Thread/currentThread)] "roots:1"]
               [@parsed (get-in (last (decoded)) [:result :content 0 :text])]))
        (run-next!)
        (run-next!)
        (is (= [3 4] (mapv :id (take-last 2 (decoded))))))
      (finally @((:close! conn))))))

(deftest duplicate-wire-id-rejects-subscription-before-registration-test
  (let [ctx (make-template)
        slow-started (CountDownLatch. 1)
        slow-gate (CompletableFuture.)
        _ (add-empty-tool! ctx "slow" (fn [_ _] (.countDown slow-started) slow-gate))
        {:keys [conn send! decoded]} (harness ctx)]
    (try
      (send! (tool-req 1 "slow"))
      (is (true? (.await slow-started 2 TimeUnit/SECONDS)))
      (send! (sub-req 1 {:toolsListChanged true}))
      (is (= [[{:jsonrpc "2.0" :id 1 :error {:code -32600 :message "Request ID already in use"}}] 0]
             [(decoded) (count (server/subscription-listeners ctx))]))
      (.complete slow-gate "slow-done")
      (is (= [1 "slow-done"] [(:id (second (decoded))) (get-in (decoded) [1 :result :content 0 :text])]))
      (finally @((:close! conn))))))

(deftest rejected-keep-alive-releases-connection-test
  (let [scheduler (doto (ScheduledThreadPoolExecutor. 1) (.shutdown))
        ctx (make-template {:scheduled-executor scheduler})
        conns (ws/connections)
        closes (atom [])]
    (is (thrown? RejectedExecutionException
                 (harness ctx {:close-fn #(swap! closes conj [%1 %2])}
                          {:connections conns :ping-interval 10})))
    (is (= [0 [[1011 "Connection setup failed"]]] [(count conns) @closes]))))

(deftest rejected-outbound-cleanup-test
  (let [caller (Thread/currentThread)
        reject (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))
        ctx (make-template {:scheduled-executor (doto (ScheduledThreadPoolExecutor. 1) (.shutdown))
                            :outbound-executor reject})
        closed (promise)
        close-fn (fn [code reason]
                   (deliver closed [code reason (identical? caller (Thread/currentThread))]))
        {:keys [conn send! sent]} (harness ctx {:close-fn close-fn} {})]
    (send! (tool-req 1 "echo" {:text "undeliverable"}))
    (is (= [[1011 "Outbound executor rejected task" false] [] nil]
           [(deref closed 2000 ::pending) @sent (deref (:closed conn) 2000 ::pending)]))))

(deftest close-during-keep-alive-scheduling-test
  (let [conns (ws/connections)
        tick (atom nil)
        stopped (promise)
        scheduler (reify ScheduledExecutorService
                    (scheduleAtFixedRate [_ task _ _ _]
                      (reset! tick task)
                      ;; The connection is already published, but scheduling hasn't returned yet.
                      @(ws/close-all! conns)
                      (reify ScheduledFuture
                        (cancel [_ interrupt?] (deliver stopped interrupt?) true))))
        {:keys [conn pings]} (harness (make-template {:scheduled-executor scheduler})
                                      {} {:connections conns :ping-interval 60})]
    (is (thrown? CancellationException (.run ^Runnable @tick)))
    (is (= [false false 0] [((:open? conn)) (deref stopped 2000 ::timeout) @pings]))))

(deftest connection-close-cancels-keep-alive-test
  (let [exec (ScheduledThreadPoolExecutor. 1)]
    (try
      (let [ctx (make-template {:scheduled-executor exec})
            {:keys [conn]} (harness ctx {} {:ping-interval 60 :ping-timeout 120})
            ^ScheduledFuture timer (.peek (.getQueue exec))]
        @((:close! conn))
        (is (thrown? CancellationException (.get timer 2 TimeUnit/SECONDS))))
      (finally (.shutdownNow exec)))))
