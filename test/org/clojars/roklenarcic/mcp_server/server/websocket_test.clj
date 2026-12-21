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
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util.concurrent CancellationException CompletableFuture CountDownLatch ExecutionException Executor Executors ScheduledExecutorService ScheduledThreadPoolExecutor TimeUnit TimeoutException)))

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
   (let [ctx (server/create-server (merge {:server-info (server/server-info "WS Server" "1.0"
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
         transport (merge {:send-fn #(swap! sent conj %)
                           :ping-fn #(swap! pings inc)
                           :close-fn (fn [code reason] (deliver closed-with [code reason]))
                           :transport-meta {:user "alice"}}
                          transport-overrides)
         conn (ws/connect ctx transport (merge {:ping-interval nil} opts))]
     {:conn conn
      :sent sent
      :decoded #(mapv decode @sent)
      :closed-with closed-with
      :pings pings
      :send! #((:on-text conn) (encode %))})))

(defn- ping-harness [transport opts]
  (let [tick (atom nil)
        scheduler (reify ScheduledExecutorService
                    (scheduleAtFixedRate [_ task initial period unit]
                      (reset! tick {:tick! #(.run ^Runnable task)
                                    :initial-ms (.toMillis ^TimeUnit unit initial)
                                    :period-ms (.toMillis ^TimeUnit unit period)})
                      nil))]
    (with-redefs [ws/scheduler (delay scheduler)]
      (merge (harness (make-template) transport opts) @tick))))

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

(deftest queued-frames-carry-individual-bindings-test
  (let [serialized-tags (atom [])
        ctx (make-template {:serde (wrap-serde
                                    {:on-serialize (fn [_] (swap! serialized-tags conj test-in/*request-tag*))})})
        pending (CompletableFuture.)
        {:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1})]
    (add-empty-tool! ctx "wait" (fn [_ _] pending))
    (add-empty-tool! ctx "tag" (fn [_ _] test-in/*request-tag*))
    (binding [test-in/*request-tag* "first"]
      (send! (tool-req 1 "wait")))
    (doseq [tag ["a" "b"]]
      (binding [test-in/*request-tag* tag]
        (send! (tool-req tag "tag"))))
    (binding [test-in/*request-tag* "worker"]
      (.complete pending "done"))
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

(defn- initialize-legacy! [send!]
  (send! {:jsonrpc "2.0" :id 1 :method "initialize"
          :params {:protocolVersion era/latest-legacy-version
                   :capabilities {:roots {}}
                   :clientInfo {:name "legacy-ws" :version "1"}}})
  (send! {:jsonrpc "2.0" :method "notifications/initialized"}))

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
          cancelled (atom nil)
          {:keys [conn send!]} (harness ctx)]
      (add-empty-tool! ctx "pending"
                       (fn [req _]
                         (reset! cancelled (c/cancelled-future req))
                         (reset! roots (legacy/list-roots req))))
      (initialize-legacy! send!)
      (send! (tool-req 2 "pending" {} :legacy))
      ((:on-close conn) ws/close-normal reason)
      (is (= [expected expected]
             [(deref @cancelled 2000 ::pending) (ex-message (unwrap-err @roots))])))))

(deftest legacy-client-request-deadline-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn send!]} (harness ctx {} {:max-in-flight 1})]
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

(deftest cancel-fast-path-unblocks-synchronous-handler-test
  (let [in-exec (Executors/newSingleThreadExecutor)
        entered (CountDownLatch. 1)
        cancelled-reason (promise)
        callback-thread (promise)
        middleware-thread (promise)
        custom-handler (promise)
        caller (Thread/currentThread)
        dispatch (-> (server/make-dispatch)
                     (assoc-in [:modern "notifications/cancelled"]
                               [(fn [_ req-meta {:keys [requestId reason]}]
                                  (deliver custom-handler reason)
                                  ((::mcp/cancel-request req-meta) requestId reason))
                                :notification])
                     (rpc/with-middleware
                       [(fn [handler]
                          (fn [ctx req-meta params]
                            (when (= "notifications/cancelled" (get-in req-meta [mcp/operation :method]))
                              (deliver middleware-thread (Thread/currentThread)))
                            (handler ctx req-meta params)))]))
        ctx (make-template {:dispatch dispatch})]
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
      (let [{:keys [conn decoded send!]} (harness ctx {} {:inbound-executor in-exec})]
        (send! (tool-req 99 "slow"))
        (is (.await entered 2 TimeUnit/SECONDS))
        ;; Inbound single-flight mailbox is blocked inside `slow`; cancel must bypass it!
        (send! {:jsonrpc "2.0" :method "notifications/cancelled"
                :params {:requestId 99 :reason "user stopped"}})
        (let [worker (deref middleware-thread 2000 nil)
              reason (deref cancelled-reason 2000 ::timeout)]
          @((:close! conn))
          ;; Cancelled request response is suppressed.
          (is (= {:reason "user stopped" :custom "user stopped"
                  :off-caller? true :same-worker? true :decoded []}
                 {:reason reason
                  :custom (deref custom-handler 2000 ::timeout)
                  :off-caller? (and (some? worker) (not (identical? caller worker)))
                  :same-worker? (identical? worker (deref callback-thread 2000 ::timeout))
                  :decoded (decoded)}))))
      (finally (.shutdownNow in-exec)))))

(deftest fast-path-fallback-saturation-closes-rejected-connection-test
  (let [fast-exec (with-redefs [util/runtime-vthreads? (constantly false)]
                    (util/new-daemon-task-executor "test-ws-fast-path-" 1 1))
        in-exec (Executors/newSingleThreadExecutor)
        worker-occupied (promise)
        release-worker (promise)
        handled (promise)
        dispatch (assoc-in (server/make-dispatch) [:modern "notifications/cancelled"]
                           [(fn [_ _ {:keys [requestId]}]
                              (deliver handled [requestId (.isDaemon (Thread/currentThread))]))
                            :notification])
        ctx (make-template {:dispatch dispatch})
        opts {:inbound-executor in-exec}
        [queued rejected] (with-redefs [ws/fast-path-executor (delay fast-exec)]
                            [(harness ctx {} opts) (harness ctx {} opts)])
        notification {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 1}}]
    (try
      (.execute fast-exec (fn []
                            (deliver worker-occupied true)
                            (deref release-worker 5000 nil)))
      (is (true? (deref worker-occupied 2000 nil)))
      ((:send! queued) notification)
      ((:send! rejected) (assoc-in notification [:params :requestId] 2))
      (let [before-release {:close (deref (:closed-with rejected) 2000 ::pending)
                            :closed (deref (get-in rejected [:conn :closed]) 2000 ::pending)
                            :queued-open? ((get-in queued [:conn :open?]))
                            :handled? (realized? handled)}]
        (deliver release-worker true)
        (is (= {:close [1011 "Inbound dispatch failed"] :closed nil
                :queued-open? true :handled? false :handled [1 true]}
               (assoc before-release :handled (deref handled 2000 ::pending)))))
      (finally
        (deliver release-worker true)
        (doseq [{:keys [conn]} [queued rejected]]
          (deref ((:close! conn)) 2000 ::pending))
        (.shutdownNow in-exec)
        (.shutdownNow fast-exec)))))

(deftest synchronous-error-during-cancellation-test
  (let [tracker (cancel/make-tracker)
        task (atom nil)
        executor (reify Executor (execute [_ runnable] (reset! task runnable)))
        drain! #(.run ^Runnable (first (reset-vals! task nil)))
        invoked (atom [])
        {:keys [conn decoded send!]} (with-redefs [cancel/make-tracker (constantly tracker)]
                                       (harness (make-template) {} {:inbound-executor executor :max-in-flight 1}))]
    (try
      (with-redefs [rpc/handle-parsed (fn [{:keys [id]} _ _ _]
                                        (swap! invoked conj id)
                                        (throw (ex-info "dispatch failed" {})))]
        (send! (tool-req 1 "echo"))
        ;; Run dispatch after tracker removal but before the cancellation future completes.
        (cancel/on-cancel! (.get tracker 1) drain!)
        (cancel/cancel-id! tracker 1)
        (send! (tool-req 2 "echo"))
        (drain!)
        (is (= {:invoked [1 2] :responses [(rpc/internal-error-response 2)] :in-flight {}}
               {:invoked @invoked :responses (decoded) :in-flight (cancel/in-flight tracker)})))
      (finally ((:close! conn))))))

(deftest cancel-queued-request-during-legacy-handshake-test
  (let [inbound-task (atom nil)
        drain-inbound! #(.run ^Runnable (first (reset-vals! inbound-task nil)))
        executor (reify Executor
                   (execute [_ task] (reset! inbound-task task)))
        cancellation-handled (promise)
        dispatch (rpc/with-middleware
                   (server/make-dispatch)
                   [(fn [handler]
                      (fn [session req-meta params]
                        (let [result (handler session req-meta params)]
                          (when (= "notifications/cancelled" (get-in req-meta [mcp/operation :method]))
                            (deliver cancellation-handled (::mcp/initialized? @session)))
                          result)))])
        {:keys [conn decoded send!]} (harness (make-template {:dispatch dispatch})
                                              {} {:inbound-executor executor})]
    (try
      (send! {:jsonrpc "2.0" :id 1 :method "initialize"
              :params {:protocolVersion era/latest-legacy-version
                       :capabilities {}
                       :clientInfo {:name "legacy-ws" :version "1"}}})
      (drain-inbound!)
      (send! {:jsonrpc "2.0" :method "notifications/initialized"})
      (send! (tool-req 2 "echo" {:text "cancel me"} :legacy))
      (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 2}})
      (let [initialized-at-cancel? (deref cancellation-handled 2000 ::timeout)]
        (send! (tool-req 3 "echo" {:text "after"} :legacy))
        (drain-inbound!)
        (is (= {:initialized-at-cancel? false
                :responses [[1 era/latest-legacy-version] [3 "legacy:after"]]}
               {:initialized-at-cancel? initialized-at-cancel?
                :responses (mapv (fn [{:keys [id result]}]
                                   [id (or (:protocolVersion result) (get-in result [:content 0 :text]))])
                                 (decoded))})))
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

(deftest cancel-queued-request-test
  (let [ctx (make-template)
        a (CompletableFuture.)
        started (atom [])
        {:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1})]
    (add-empty-tool! ctx "first" (fn [_ _] a))
    (add-empty-tool! ctx "queued" (fn [_ _] (swap! started conj :queued) (CompletableFuture.)))
    (try
      (send! (tool-req "a" "first"))
      (send! (tool-req "b" "queued"))
      (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId "b"}})
      (send! (tool-req "c" "echo" {:text "after"}))
      (.complete a "done")
      (is (= {:started [] :responses [["a" "done"] ["c" "modern:alice:after"]]}
             {:started @started
              :responses (mapv (juxt :id #(get-in % [:result :content 0 :text])) (decoded))}))
      (finally ((:close! conn))))))

(deftest versionless-notifications-on-websocket-test
  (let [calls (atom [])
        handler (fn [_ _ params] (swap! calls conj params))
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
          {:keys [conn closed-with send!]}
          (harness ctx {:send-async-fn (fn [_ _ _] nil)} {:outbound-buffer-size 1})]
      ;; 1st response sits in flight; 2nd fills buffer (size 1); 3rd overflows.
      (dotimes [i 3]
        (send! (tool-req i "echo" {:text "x"})))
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

  (testing "subscription ticket overflow closes stalled socket with 1008 and removes listeners"
    (let [ctx (make-template)
          reg (:subscriptions ctx)
          {:keys [conn closed-with send!]}
          (harness ctx {:send-async-fn (fn [_ _ _] nil)} {:outbound-buffer-size 1})]
      (send! (sub-req "sub-1" {:resourceSubscriptions ["file:///1"]}))
      (send! (sub-req "sub-2" {:resourceSubscriptions ["file:///2"]}))
      ;; sub-1 ack is in flight, sub-2 ack fills out-mb (size 1); sub-1 update stays in its
      ;; conflated pending map without consuming another out-mb slot, while sub-3 overflows out-mb.
      (server/notify-resource-changed ctx "file:///1")
      (let [open-before-sub-3? ((:open? conn))]
        (send! (sub-req "sub-3" {:resourceSubscriptions ["file:///3"]}))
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

  (testing "inbound buffer overflow closes connection with 1008"
    (let [in-exec (Executors/newSingleThreadExecutor)
          entered (CountDownLatch. 1)
          release (CountDownLatch. 1)
          ctx (make-template)]
      (try
        (add-empty-tool! ctx "block"
                         (fn [_ _]
                           (.countDown entered)
                           (.await release 5 TimeUnit/SECONDS)
                           "ok"))
        (let [{:keys [closed-with send!]} (harness ctx {} {:inbound-executor in-exec
                                                           :inbound-buffer-size 1})]
          (send! (tool-req 1 "block"))
          (is (.await entered 2 TimeUnit/SECONDS))
          (send! (tool-req 2 "block"))
          (send! (tool-req 3 "block"))
          (.countDown release)
          (is (= [ws/close-policy-violation "Inbound buffer overflow"]
                 (deref closed-with 2000 ::timeout))))
        (finally (.shutdownNow in-exec)))))

  (testing "max-in-flight pauses inbound draining while max-subscriptions rejects independently"
    (let [pending (atom [])
          ctx (make-template)]
      (add-empty-tool! ctx "async-op"
                       (fn [_ _]
                         (let [f (CompletableFuture.)]
                           (swap! pending conj f)
                           f)))
      (let [{:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1 :max-subscriptions 1})]
        ;; 1st subscription occupies the subscription slot; 2nd is rejected.
        (send! (sub-req "s1" {:toolsListChanged true}))
        (send! (sub-req "s2" {:toolsListChanged true}))
        ;; Regular RPC slot is still available; r1 starts and pauses inbound draining so r2 & r3 wait in in-mb.
        (send! (tool-req "r1" "async-op"))
        (send! (tool-req "r2" "async-op"))
        (send! (tool-req "r3" "echo" {:text "after"}))
        (let [started-while-r1-running (count @pending)
              ;; Completing r1 resumes in-mb to start r2 (which pauses in-mb again).
              _ (.complete ^CompletableFuture (first @pending) "r1-done")
              started-after-r1 (count @pending)]
          ;; Completing r2 resumes in-mb to run r3 synchronously.
          (.complete ^CompletableFuture (second @pending) "r2-done")
          @((:close! conn))
          (let [by-id (into {} (keep (fn [m] (when (contains? m :id) [(:id m) m]))) (decoded))]
            (is (= {:started-while-r1-running 1
                    :started-after-r1 2
                    :s2-error {:code -32000 :message "Subscription listener capacity reached" :data {:limit 1}}
                    :r1-text "r1-done"
                    :r2-text "r2-done"
                    :r3-text "modern:alice:after"}
                   {:started-while-r1-running started-while-r1-running
                    :started-after-r1 started-after-r1
                    :s2-error (:error (get by-id "s2"))
                    :r1-text (get-in by-id ["r1" :result :content 0 :text])
                    :r2-text (get-in by-id ["r2" :result :content 0 :text])
                    :r3-text (get-in by-id ["r3" :result :content 0 :text])})))))))

  (testing "async notifications count against max-in-flight and release on success or failure"
    (let [pending (atom [])
          ctx (make-template)]
      (swap! (:definition ctx) update-in [:dispatch :modern]
             assoc "notifications/custom"
             [(fn [_ _ _]
                (let [f (CompletableFuture.)]
                  (swap! pending conj f)
                  f))
              :notification])
      (let [{:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1})]
        (dotimes [_ 2]
          (send! {:jsonrpc "2.0" :method "notifications/custom" :params {:_meta (modern-meta)}}))
        (send! (tool-req "after" "echo" {:text "unblocked"}))
        (let [started-while-first-running (count @pending)
              _ (.complete ^CompletableFuture (first @pending) nil)
              started-after-first (count @pending)
              responses-while-second-running (count (decoded))]
          (.completeExceptionally ^CompletableFuture (second @pending) (ex-info "boom" {}))
          @((:close! conn))
          (is (= {:started-while-first-running 1
                  :started-after-first 2
                  :responses-while-second-running 0
                  :after-text "modern:alice:unblocked"}
                 {:started-while-first-running started-while-first-running
                  :started-after-first started-after-first
                  :responses-while-second-running responses-while-second-running
                  :after-text (get-in (some #(when (= "after" (:id %)) %) (decoded))
                                      [:result :content 0 :text])}))))))

  (testing "paused inbound mailbox supports fast-path cancel, overflow, and clean close"
    (let [ctx (make-template)]
      (add-empty-tool! ctx "cancellable"
                       (fn [ex _]
                         (let [f (CompletableFuture.)]
                           (.thenAccept (c/cancelled-future ex)
                                        (fn [_] (.complete f "cancelled")))
                           f)))
      (add-empty-tool! ctx "stuck" (fn [_ _] (CompletableFuture.)))
      (testing "Long, slash-escaped, and Unicode-escaped cancellations all bypass the paused mailbox"
        (doseq [frame [(str "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":"
                            (encode {:requestId 1 :reason "stop" :padding (apply str (repeat 70000 "a"))}) "}")
                       (str "{\"jsonrpc\":\"2.0\",\"method\":\"notifications\\/cancelled\",\"params\":"
                            (encode {:requestId 1 :reason "stop"}) "}")
                       (str "{\"jsonrpc\":\"2.0\",\"method\":\"notifications\\u002fcancelled\",\"params\":"
                            (encode {:requestId 1 :reason "stop"}) "}")
                       (str "{\"jsonrpc\":\"2.0\",\"method\":\"notifications\\u002Fcancelled\",\"params\":"
                            (encode {:requestId 1 :reason "stop"}) "}")
                       (str "{\"jsonrpc\":\"2.0\",\"params\":"
                            (encode {:requestId 1 :reason "notifications before method"})
                            ",\"method\":\"notifications/cancelled\"}")]]
          (let [{:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1})]
            (send! (tool-req 1 "cancellable"))
            (send! (tool-req 2 "echo" {:text "queued"}))
            ((:on-text conn) frame)
            @((:close! conn))
            (is (= [[2 "modern:alice:queued"]]
                   (mapv (juxt :id #(get-in % [:result :content 0 :text])) (decoded)))))))
      ;; Flooding past inbound-buffer-size while paused closes with 1008; closing with a stuck
      ;; handler still settles :closed promptly.
      (let [flood (harness ctx {} {:max-in-flight 1 :inbound-buffer-size 1})
            closing (harness ctx {} {:max-in-flight 1})]
        ((:send! flood) (tool-req 1 "stuck"))
        ((:send! flood) (tool-req 2 "echo" {:text "q1"}))
        ((:send! flood) (tool-req 3 "echo" {:text "overflow"}))
        ((:send! closing) (tool-req 1 "stuck"))
        (is (= {:flood-close [ws/close-policy-violation "Inbound buffer overflow"]
                :flood-settled nil
                :manual-close-settled nil}
               {:flood-close (deref (:closed-with flood) 2000 ::timeout)
                :flood-settled (deref (:closed (:conn flood)) 2000 ::timeout)
                :manual-close-settled (deref ((:close! (:conn closing))) 2000 ::timeout)})))))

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

  (testing "invalid options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (ws/validate-opts opts))
      {:max-message-bytes 0}
      {:outbound-buffer-size 0}
      {:outbound-buffer-size -1}
      {:inbound-buffer-size 0}
      {:max-in-flight 0}
      {:subscriptions? false}
      {:max-subscriptions 0}
      {:max-subscriptions -1}
      {:inbound-executor "not-an-executor"}
      {:outbound-executor 123}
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
    (let [nullable-keys [:outbound-buffer-size :inbound-buffer-size
                         :ping-interval :ping-timeout
                         :max-subscriptions]
          disabled-map (zipmap nullable-keys (repeat nil))]
      (is (= {:defaults {:outbound-buffer-size 256
                         :inbound-buffer-size 256
                         :ping-interval 15
                         :ping-timeout 45
                         :max-subscriptions ws/default-max-subscriptions}
              :disabled disabled-map}
             {:defaults (select-keys (ws/validate-opts {}) nullable-keys)
              :disabled (select-keys (ws/validate-opts disabled-map) nullable-keys)})))))

(deftest cancellation-before-inbound-worker-starts-test
  (let [in-exec (Executors/newSingleThreadExecutor)
        release-worker (promise)
        cancel-entered (promise)
        release-cancel (promise)
        cancelled (promise)
        response (promise)
        dispatch (assoc-in (server/make-dispatch) [:modern "notifications/cancelled"]
                           [(fn [_ req-meta {:keys [requestId reason]}]
                              (deliver cancel-entered true)
                              (deref release-cancel 5000 nil)
                              (deliver cancelled ((::mcp/cancel-request req-meta) requestId reason)))
                            :notification])
        ctx (make-template {:dispatch dispatch})
        {:keys [conn send!]} (harness ctx {:send-fn #(deliver response (decode %))}
                                      {:inbound-executor in-exec :max-in-flight 1})]
    (try
      (.execute in-exec #(deref release-worker 5000 nil))
      (send! (tool-req 1 "echo" {:text "cancel me"}))
      (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId 1}})
      (is (true? (deref cancel-entered 2000 nil)))
      ;; A delayed callback must only cancel requests received before its frame.
      (send! (tool-req 1 "echo" {:text "reuse"}))
      (deliver release-cancel true)
      (let [cancelled? (deref cancelled 2000 ::timeout)]
        (deliver release-worker true)
        (is (= [true "modern:alice:reuse"]
               [cancelled? (get-in (deref response 2000 nil) [:result :content 0 :text])])))
      (finally
        (deliver release-cancel true)
        (deliver release-worker true)
        (deref ((:close! conn)) 2000 ::timeout)
        (.shutdownNow in-exec)))))

(deftest parse-on-receipt-and-dispatch-on-workers-test
  (let [in-exec (Executors/newSingleThreadExecutor)
        parse-threads (atom [])
        reply-dispatch-thread (promise)
        tracking-serde (wrap-serde {:on-deserialize (fn [_] (swap! parse-threads conj (Thread/currentThread)))})
        dispatch (server/make-dispatch
                  [(fn [handler]
                     (fn [ctx req-meta params]
                       (when (= :client-resp (get-in req-meta [mcp/operation :method]))
                         (deliver reply-dispatch-thread (Thread/currentThread)))
                       (handler ctx req-meta params)))])
        ctx (make-template {:serde tracking-serde :dispatch dispatch})
        caller-thread (Thread/currentThread)]
    (try
      (let [stuck-entered (CountDownLatch. 1)
            stuck-fut (CompletableFuture.)
            echo-done (promise)
            roots-fut (atom nil)]
        (add-empty-tool! ctx "stuck" (fn [_ _] (.countDown stuck-entered) stuck-fut))
        (server/add-tool ctx (server/tool "echo" (server/obj-schema nil {:text (server/str-schema "T" nil)} ["text"])
                                          (fn [_ {:keys [text]}]
                                            (when (= "from-b" text) (deliver echo-done true))
                                            text)
                                          :description "Echo"))
        (add-roots-tool! ctx roots-fut)
        (testing "a large ordinary frame mentioning cancellation is parsed once on the caller"
          (let [big-done (promise)
                {:keys [conn send!]} (harness ctx {:send-fn (fn [s]
                                                              (when (= 2 (:id (decode s)))
                                                                (deliver big-done true)))}
                                              {:inbound-executor in-exec :max-in-flight 4})]
            (send! (tool-req 1 "stuck"))
            (is (.await stuck-entered 2 TimeUnit/SECONDS))
            (reset! parse-threads [])
            (send! (tool-req 2 "echo" {:text (str "notifications/cancelled " (apply str (repeat 70000 "x")))}))
            (let [big-ok? (deref big-done 2000 ::timeout)]
              (.complete stuck-fut "ok")
              @((:close! conn))
              (is (= [true [caller-thread]] [big-ok? @parse-threads])))))

        (testing "a paused connection still processes large replies and leaves the worker available to other connections"
          (let [roots-sent (promise)
                a (harness ctx {:send-fn (fn [s]
                                           (let [m (decode s)]
                                             (when (= "roots/list" (:method m))
                                               (deliver roots-sent m))))}
                           {:inbound-executor in-exec :max-in-flight 1})
                b (harness ctx {} {:inbound-executor in-exec :max-in-flight 4})]
            (initialize-legacy! (:send! a))
            (initialize-legacy! (:send! b))
            ;; Start a server-to-client roots/list request on conn A (pausing A's inbound mailbox at max-in-flight 1).
            ((:send! a) (tool-req 10 "ask-roots" {} :legacy))
            (let [roots-req (deref roots-sent 2000 nil)]
              (is (some? roots-req))
              ((:send! b) (tool-req 20 "echo" {:text "from-b"} :legacy))
              (is (true? (deref echo-done 2000 ::timeout)))
              @((:close! (:conn b)))
              (let [callback-thread (promise)
                    large-text (apply str (repeat 70000 "r"))]
                ;; Queue an unrelated frame before the reply.
                ((:on-text (:conn a)) (str "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"ping\",\"params\":{\"text\":\""
                                           large-text "\\u0061\"}}"))
                (let [reply (str "{\"jsonrpc\":\"2.0\",\"id\":" (:id roots-req) ",\"\\u0072esult\":"
                                 (encode {:roots [{:uri "file:///repo" :name large-text}]}) "}")]
                  (.thenAccept ^CompletableFuture @roots-fut (fn [_] (deliver callback-thread (Thread/currentThread))))
                  ;; Large replies with escaped keys still unblock the paused inbound mailbox.
                  ((:on-text (:conn a)) reply)
                  (let [worker (deref reply-dispatch-thread 2000 nil)
                        callback-worker (deref callback-thread 2000 ::timeout)]
                    (is (= {:roots-count 1
                            :off-caller? true :same-worker? true}
                           {:roots-count (count (deref @roots-fut 2000 []))
                            :off-caller? (and (some? worker) (not (identical? caller-thread worker)))
                            :same-worker? (identical? worker callback-worker)}))))))
            @((:close! (:conn a))))))
      (finally (.shutdownNow in-exec)))))

(deftest client-replies-bypass-busy-inbound-executor-test
  (doseq [large? [false true]]
    (testing (if large? "large reply" "small reply")
      (let [in-exec (Executors/newSingleThreadExecutor)
            worker-occupied (promise)
            release-worker (promise)
            roots-sent (promise)
            roots-fut (atom nil)
            parse-thread (promise)
            caller (Thread/currentThread)
            tracking-serde (wrap-serde {:on-deserialize (fn [m]
                                                          (when (contains? (:result m) :roots)
                                                            (deliver parse-thread (Thread/currentThread))))})
            ctx (make-template {:serde tracking-serde})
            {:keys [conn send!]} (harness ctx {:send-fn (fn [s]
                                                          (let [message (decode s)]
                                                            (when (= "roots/list" (:method message))
                                                              (deliver roots-sent message))))}
                                          {:inbound-executor in-exec})]
        (try
          (add-roots-tool! ctx roots-fut)
          (initialize-legacy! send!)
          (send! (tool-req 2 "ask-roots" {} :legacy))
          (let [request (deref roots-sent 2000 nil)]
            ;; The mailbox is idle once unrelated work can start on its executor.
            (.execute in-exec (fn [] (deliver worker-occupied true) (deref release-worker 5000 nil)))
            (is (true? (deref worker-occupied 2000 nil)))
            (send! {:jsonrpc "2.0" :id (:id request)
                    :result {:roots [{:uri "file:///repo" :name (if large? (apply str (repeat 70000 "r")) "repo")}]}})
            (is (= {:roots-count 1 :parsed-on-caller? true}
                   {:roots-count (count (deref @roots-fut 2000 []))
                    :parsed-on-caller? (identical? caller (deref parse-thread 2000 nil))})))
          (finally
            (deliver release-worker true)
            (deref ((:close! conn)) 2000 ::timeout)
            (.shutdownNow in-exec)))))))

(deftest duplicate-wire-id-does-not-leak-subscription-on-disconnect-test
  (let [ctx (make-template)
        slow-started (CountDownLatch. 1)
        slow-gate (CompletableFuture.)
        _ (add-empty-tool! ctx "slow" (fn [_ _] (.countDown slow-started) slow-gate))
        {:keys [conn send! decoded]} (harness ctx)]
    ;; Start an async request with wire id 1, then a subscriptions/listen with the same wire id 1.
    (send! (tool-req 1 "slow"))
    (is (true? (.await slow-started 2 TimeUnit/SECONDS)))
    (send! (sub-req 1 {:toolsListChanged true}))
    (let [listeners-while-open (count (server/subscription-listeners ctx))]
      ;; Finish the first request (id 1); the subscription (also id 1) must stay tracked.
      (.complete slow-gate "slow-done")
      ((:on-close conn) 1000 "done")
      @(:closed conn)
      (is (= {:listeners-while-open 1
              :listeners-after-close 0
              :slow-reply-text "slow-done"}
             {:listeners-while-open listeners-while-open
              :listeners-after-close (count (server/subscription-listeners ctx))
              :slow-reply-text (->> (decoded)
                                    (filter #(and (= 1 (:id %)) (:result %)))
                                    first
                                    :result :content first :text)})))))

(deftest keep-alive-scheduler-removes-cancelled-tasks-test
  (let [^ScheduledThreadPoolExecutor exec @@#'ws/scheduler
        before (.size (.getQueue exec))
        ctx (make-template)]
    (dotimes [_ 5]
      (let [{:keys [conn]} (harness ctx {} {:ping-interval 60 :ping-timeout 120})]
        @((:close! conn))))
    (is (= {:remove-on-cancel? true
            :queue-delta 0}
           {:remove-on-cancel? (.getRemoveOnCancelPolicy exec)
            :queue-delta (- (.size (.getQueue exec)) before)}))))
