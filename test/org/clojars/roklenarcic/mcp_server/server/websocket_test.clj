(ns org.clojars.roklenarcic.mcp-server.server.websocket-test
  (:require [clojure.test :refer [are deftest is testing]]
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
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws])
  (:import (java.util.concurrent CompletableFuture CountDownLatch ExecutionException Executors ScheduledThreadPoolExecutor TimeUnit TimeoutException)))

(def ^:private serde (charred/serde {}))

(defn- modern-meta
  ([] (modern-meta {}))
  ([extra]
   (merge {era/meta-protocol-version era/latest-modern-version
           era/meta-client-capabilities {}}
          extra)))

(defn- encode [m] (ser/serialize serde m))
(defn- decode [s] (ser/deserialize serde s))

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
         conn (ws/connect ctx transport (merge {:ping-interval-ms nil} opts))]
     {:conn conn
      :sent sent
      :decoded #(mapv decode @sent)
      :closed-with closed-with
      :pings pings
      :send! #((:on-text conn) (encode %))})))

(deftest modern-request-progress-and-transport-meta-test
  (let [ctx (make-template)
        {:keys [conn decoded send!]} (harness ctx)]
    (send! {:jsonrpc "2.0" :id 1 :method "server/discover"
            :params {:_meta (modern-meta)}})
    (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
            :params {:name "echo" :arguments {:text "hi"}
                     :_meta (modern-meta {:progressToken "p1"})}})
    @((:close! conn))
    (let [msgs (decoded)
          [discover-resp progress-notif tool-resp] msgs]
      (is (= {:discover-id 1
              :discover-name "WS Server"
              :progress-method "notifications/progress"
              :progress-token "p1"
              :tool-id 2
              :tool-text "modern:alice:hi"
              :template-untouched? (nil? (::mcp/send-to-client @ctx))}
             {:discover-id (:id discover-resp)
              :discover-name (:name (era/meta-get (get-in discover-resp [:result :_meta]) era/meta-server-info))
              :progress-method (:method progress-notif)
              :progress-token (get-in progress-notif [:params :progressToken])
              :tool-id (:id tool-resp)
              :tool-text (get-in tool-resp [:result :content 0 :text])
              :template-untouched? (nil? (::mcp/send-to-client @ctx))})))))

(deftest multiplexed-subscriptions-conflation-and-disconnect-isolation-test
  (let [ctx (make-template)
        reg (::mcp/subscriptions @ctx)
        ;; Connection A uses async writes that we hold to test conflation under backpressure.
        sent-a (atom [])
        cb-a (atom nil)
        drain-a! (fn []
                   (while @cb-a
                     (let [cb (first (reset-vals! cb-a nil))]
                       (cb))))
        a (harness ctx {:send-async-fn (fn [text succeed _]
                                         (swap! sent-a conj text)
                                         (reset! cb-a succeed))
                        :transport-meta {:user "alice"}}
                   {:ping-interval-ms nil})
        ;; Connection B is a separate healthy client sharing the same server context.
        b (harness ctx {:transport-meta {:user "bob"}} {:ping-interval-ms nil})]
    ;; Open two concurrent subscriptions on connection A and one on connection B.
    ((:send! a) {:jsonrpc "2.0" :id "a-1" :method "subscriptions/listen"
                 :params {:_meta (modern-meta)
                          :notifications {:toolsListChanged true
                                          :resourceSubscriptions ["file:///shared"]}}})
    ((:send! a) {:jsonrpc "2.0" :id "a-2" :method "subscriptions/listen"
                 :params {:_meta (modern-meta)
                          :notifications {:resourceSubscriptions ["file:///shared"]}}})
    ((:send! b) {:jsonrpc "2.0" :id "b-1" :method "subscriptions/listen"
                 :params {:_meta (modern-meta)
                          :notifications {:resourceSubscriptions ["file:///shared"]}}})
    ;; a-1's ack is in flight; burst 3 resource updates -> each of a-1 and a-2 conflates to 1!
    (dotimes [_ 3]
      (server/notify-resource-changed ctx "file:///shared"))
    (drain-a!)
    ;; Disconnect connection A via peer close: must clean up A's 2 listeners without touching B!
    ((:on-close (:conn a)) ws/close-normal "bye")
    @(deref (future (:closed (:conn a))))
    (server/notify-resource-changed ctx "file:///shared")
    (let [a-events (mapv (fn [s]
                           (let [m (decode s)]
                             [(:method m) (era/meta-get (get-in m [:params :_meta]) era/meta-subscription-id)]))
                         @sent-a)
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
  (server/add-tool ctx (server/tool "ask-roots" (server/obj-schema nil {} [])
                                    (fn [ex _]
                                      (let [f (legacy/list-roots ex)]
                                        (reset! roots-fut-ref f)
                                        (.thenApply f (fn [rs] (str "roots:" (count rs))))))
                                    :description "Ask roots")))

(defn- initialize-legacy! [send!]
  (send! {:jsonrpc "2.0" :id 1 :method "initialize"
          :params {:protocolVersion era/latest-legacy-version
                   :capabilities {:roots {}}
                   :clientInfo {:name "legacy-ws" :version "1"}}})
  (send! {:jsonrpc "2.0" :method "notifications/initialized"}))

(deftest legacy-handshake-client-request-and-disconnect-cleanup-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn decoded send!]} (harness ctx)]
    (add-roots-tool! ctx roots-fut-ref)
    (initialize-legacy! send!)
    (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
            :params {:name "ask-roots" :arguments {}}})
    ;; Server sent a roots/list request to the client; reply with a client response.
    (let [roots-req (last (decoded))]
      (send! {:jsonrpc "2.0" :id (:id roots-req)
              :result {:roots [{:uri "file:///repo" :name "repo"}]}})
      (let [msgs (decoded)
            init-resp (first msgs)
            tool-resp (last msgs)]
        ;; Trigger a second server-to-client request and close socket before client responds.
        (send! {:jsonrpc "2.0" :id 3 :method "tools/call"
                :params {:name "ask-roots" :arguments {}}})
        (let [pending-fut @roots-fut-ref]
          ((:on-close conn) ws/close-normal "gone")
          @(:closed conn)
          (is (= {:init-version era/latest-legacy-version
                  :roots-method "roots/list"
                  :tool-text "roots:1"
                  :pending-failed? (.isCompletedExceptionally ^CompletableFuture pending-fut)}
                 {:init-version (get-in init-resp [:result :protocolVersion])
                  :roots-method (:method roots-req)
                  :tool-text (get-in tool-resp [:result :content 0 :text])
                  :pending-failed? (.isCompletedExceptionally ^CompletableFuture pending-fut)})))))))

(deftest legacy-client-request-deadline-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn send!]} (harness ctx {} {:max-in-flight 1 :client-req-timeout-ms 25})]
    (try
      (add-roots-tool! ctx roots-fut-ref)
      (initialize-legacy! send!)
      (send! {:jsonrpc "2.0" :id 2 :method "tools/call" :params {:name "ask-roots" :arguments {}}})
      ;; The peer never replies, and there is no further traffic to drive cleanup.
      (is (instance? TimeoutException
                     (try (deref @roots-fut-ref 2000 ::pending)
                          (catch ExecutionException e (ex-cause e)))))
      (finally @((:close! conn))))))

(deftest legacy-client-request-close-during-serialization-test
  (let [ctx (make-template)
        roots-fut-ref (atom nil)
        {:keys [conn decoded send!]} (harness ctx)]
    (swap! ctx assoc :serde
           (reify ser/Serializer
             (serialize [_ value]
               (when (= "roots/list" (:method value))
                 ((:on-close conn)))
               (encode value))
             (deserialize [_ text] (decode text))))
    (add-roots-tool! ctx roots-fut-ref)
    (initialize-legacy! send!)
    (send! {:jsonrpc "2.0" :id 2 :method "tools/call" :params {:name "ask-roots" :arguments {}}})
    (let [error (try (deref @roots-fut-ref 2000 ::pending)
                     (catch ExecutionException e (ex-cause e)))]
      (is (= {:error-type :session-closed :closed nil :sent-ids [1]}
             {:error-type (:type (ex-data error))
              :closed (deref (:closed conn) 2000 ::pending)
              :sent-ids (mapv :id (decoded))})))))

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
        ctx (server/create-server {:server-info (server/server-info "WS" "1")
                                   :serde serde
                                   :dispatch dispatch})]
    (try
      (server/add-tool ctx (server/tool "slow"
                                        (server/obj-schema nil {} [])
                                        (fn [ex _]
                                          (let [fut (c/cancelled-future ex)]
                                            (.thenAccept fut (fn [reason]
                                                               (deliver callback-thread (Thread/currentThread))
                                                               (deliver cancelled-reason reason)))
                                            (.countDown entered)
                                            (deref cancelled-reason 3000 ::timeout)
                                            "done"))
                                        :description "Slow"))
      (let [{:keys [conn decoded send!]} (harness ctx {} {:inbound-executor in-exec})]
        (send! {:jsonrpc "2.0" :id 99 :method "tools/call"
                :params {:name "slow" :arguments {} :_meta (modern-meta)}})
        (is (.await entered 2 TimeUnit/SECONDS))
        ;; Inbound single-flight mailbox is blocked inside `slow`; cancel must bypass it!
        (send! {:jsonrpc "2.0" :method "notifications/cancelled"
                :params {:requestId 99 :reason "user stopped"}})
        (let [worker (deref middleware-thread 2000 nil)]
          (is (= {:reason "user stopped" :custom "user stopped" :off-caller? true :same-worker? true}
                 {:reason (deref cancelled-reason 2000 ::timeout)
                  :custom (deref custom-handler 2000 ::timeout)
                  :off-caller? (and (some? worker) (not (identical? caller worker)))
                  :same-worker? (identical? worker (deref callback-thread 2000 ::timeout))})))
        @((:close! conn))
        ;; Cancelled request response is suppressed.
        (is (= [] (decoded))))
      (finally (.shutdownNow in-exec)))))

(deftest close-before-request-registration-test
  (let [ctx (make-template)
        {:keys [conn send!]} (harness ctx)
        calls (atom 0)
        track-dispatch cancel/track-dispatch]
    (server/add-tool ctx (server/tool "async-op" (server/obj-schema nil {} [])
                                      (fn [_ _]
                                        (swap! calls inc)
                                        (CompletableFuture.))
                                      :description "Async"))
    (with-redefs [cancel/track-dispatch (fn [tracker id dispatch]
                                          ((:close! conn))
                                          (track-dispatch tracker id dispatch))]
      (send! {:jsonrpc "2.0" :id 1 :method "tools/call"
              :params {:name "async-op" :arguments {} :_meta (modern-meta)}}))
    (is (= {:calls 0 :closed nil}
           {:calls @calls :closed (deref (:closed conn) 2000 ::timeout)}))))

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
        (send! {:jsonrpc "2.0" :id i :method "tools/call"
                :params {:name "echo" :arguments {:text "x"} :_meta (modern-meta)}}))
      (is (= [ws/close-policy-violation "Outbound buffer overflow"]
             (deref closed-with 2000 ::timeout)))
      (is (false? ((:open? conn))))))

  (testing "single subscription distinct URI burst beyond outbound-buffer-size does not overflow"
    (let [ctx (make-template)
          sent (atom [])
          cb (atom nil)
          drain! (fn []
                   (while @cb
                     (let [f (first (reset-vals! cb nil))]
                       (f))))
          {:keys [conn send!]}
          (harness ctx {:send-async-fn (fn [text succeed _]
                                         (swap! sent conj text)
                                         (reset! cb succeed))}
                   {:outbound-buffer-size 1})]
      (send! {:jsonrpc "2.0" :id "sub" :method "subscriptions/listen"
              :params {:_meta (modern-meta)
                       :notifications {:resourceSubscriptions ["file:///1" "file:///2" "file:///3"]}}})
      ;; ack is in flight; 3 distinct URI updates queue inside the listener's conflated pending map
      ;; using only 1 pull-ticket in out-mb, so outbound-buffer-size 1 does not overflow.
      (server/notify-resource-changed ctx "file:///1")
      (server/notify-resource-changed ctx "file:///2")
      (server/notify-resource-changed ctx "file:///3")
      (let [open-mid? ((:open? conn))]
        (drain!)
        @((:close! conn))
        (is (= {:open-mid? true
                :uris ["file:///1" "file:///2" "file:///3"]}
               {:open-mid? open-mid?
                :uris (mapv #(get-in (decode %) [:params :uri]) (rest @sent))})))))

  (testing "subscription ticket overflow closes stalled socket with 1008 and removes listeners"
    (let [ctx (make-template)
          reg (::mcp/subscriptions @ctx)
          {:keys [conn closed-with send!]}
          (harness ctx {:send-async-fn (fn [_ _ _] nil)} {:outbound-buffer-size 1})]
      (send! {:jsonrpc "2.0" :id "sub-1" :method "subscriptions/listen"
              :params {:_meta (modern-meta)
                       :notifications {:resourceSubscriptions ["file:///1"]}}})
      (send! {:jsonrpc "2.0" :id "sub-2" :method "subscriptions/listen"
              :params {:_meta (modern-meta)
                       :notifications {:resourceSubscriptions ["file:///2"]}}})
      ;; sub-1 ack is in flight, sub-2 ack fills out-mb (size 1); sub-1 update overflows out-mb.
      (server/notify-resource-changed ctx "file:///1")
      (is (= {:close [ws/close-policy-violation "Outbound buffer overflow"]
              :open? false
              :active-listeners 0}
             {:close (deref closed-with 2000 ::timeout)
              :open? ((:open? conn))
              :active-listeners (count (h.subscriptions/listeners reg))}))))

  (testing "modern-only server rejects legacy requests on WebSocket"
    (let [ctx (make-template {mcp/supported-versions #{era/latest-modern-version}})
          {:keys [conn decoded send!]} (harness ctx)]
      (send! {:jsonrpc "2.0" :id 1 :method "tools/call" :params {:name "echo" :arguments {:text "x"}}})
      (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
              :params {:name "echo" :arguments {:text "ok"} :_meta (modern-meta)}})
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
          ctx (server/create-server {:server-info (server/server-info "WS" "1")
                                     :serde serde})]
      (try
        (server/add-tool ctx (server/tool "block" (server/obj-schema nil {} [])
                                          (fn [_ _]
                                            (.countDown entered)
                                            (.await release 5 TimeUnit/SECONDS)
                                            "ok")
                                          :description "Block"))
        (let [{:keys [closed-with send!]} (harness ctx {} {:inbound-executor in-exec
                                                           :inbound-buffer-size 1})]
          (send! {:jsonrpc "2.0" :id 1 :method "tools/call"
                  :params {:name "block" :arguments {} :_meta (modern-meta)}})
          (is (.await entered 2 TimeUnit/SECONDS))
          (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
                  :params {:name "block" :arguments {} :_meta (modern-meta)}})
          (send! {:jsonrpc "2.0" :id 3 :method "tools/call"
                  :params {:name "block" :arguments {} :_meta (modern-meta)}})
          (.countDown release)
          (is (= [ws/close-policy-violation "Inbound buffer overflow"]
                 (deref closed-with 2000 ::timeout))))
        (finally (.shutdownNow in-exec)))))

  (testing "max-in-flight pauses inbound draining while max-subscriptions rejects independently"
    (let [pending (atom [])
          ctx (make-template)]
      (server/add-tool ctx (server/tool "async-op" (server/obj-schema nil {} [])
                                        (fn [_ _]
                                          (let [f (CompletableFuture.)]
                                            (swap! pending conj f)
                                            f))
                                        :description "Async"))
      (let [{:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1 :max-subscriptions 1})]
        ;; 1st subscription occupies the subscription slot; 2nd is rejected.
        (send! {:jsonrpc "2.0" :id "s1" :method "subscriptions/listen"
                :params {:_meta (modern-meta) :notifications {:toolsListChanged true}}})
        (send! {:jsonrpc "2.0" :id "s2" :method "subscriptions/listen"
                :params {:_meta (modern-meta) :notifications {:toolsListChanged true}}})
        ;; Regular RPC slot is still available; r1 starts and pauses inbound draining so r2 & r3 wait in in-mb.
        (send! {:jsonrpc "2.0" :id "r1" :method "tools/call"
                :params {:name "async-op" :arguments {} :_meta (modern-meta)}})
        (send! {:jsonrpc "2.0" :id "r2" :method "tools/call"
                :params {:name "async-op" :arguments {} :_meta (modern-meta)}})
        (send! {:jsonrpc "2.0" :id "r3" :method "tools/call"
                :params {:name "echo" :arguments {:text "after"} :_meta (modern-meta)}})
        (let [started-while-r1-running (count @pending)]
          ;; Completing r1 resumes in-mb to start r2 (which pauses in-mb again).
          (.complete ^CompletableFuture (first @pending) "r1-done")
          (let [started-after-r1 (count @pending)]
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
                      :r3-text (get-in by-id ["r3" :result :content 0 :text])}))))))))

  (testing "async notifications count against max-in-flight and release on success or failure"
    (let [pending (atom [])
          ctx (make-template)]
      (swap! ctx update-in [:dispatch :modern]
             assoc "notifications/custom"
             [(fn [_ _ _]
                (let [f (CompletableFuture.)]
                  (swap! pending conj f)
                  f))
              :notification])
      (let [{:keys [conn decoded send!]} (harness ctx {} {:max-in-flight 1})]
        (send! {:jsonrpc "2.0" :method "notifications/custom" :params {:_meta (modern-meta)}})
        (send! {:jsonrpc "2.0" :method "notifications/custom" :params {:_meta (modern-meta)}})
        (send! {:jsonrpc "2.0" :id "after" :method "tools/call"
                :params {:name "echo" :arguments {:text "unblocked"} :_meta (modern-meta)}})
        (let [started-while-first-running (count @pending)]
          (.complete ^CompletableFuture (first @pending) nil)
          (let [started-after-first (count @pending)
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
                                        [:result :content 0 :text])})))))))

  (testing "paused inbound mailbox supports fast-path cancel, overflow, and clean close"
    (let [ctx (make-template)]
      (server/add-tool ctx (server/tool "cancellable" (server/obj-schema nil {} [])
                                        (fn [ex _]
                                          (let [f (CompletableFuture.)]
                                            (.thenAccept (c/cancelled-future ex)
                                                         (fn [_] (.complete f "cancelled")))
                                            f))
                                        :description "Cancellable"))
      (server/add-tool ctx (server/tool "stuck" (server/obj-schema nil {} [])
                                        (fn [_ _] (CompletableFuture.))
                                        :description "Stuck"))
      (testing "Long, slash-escaped, and Unicode-escaped cancellations all bypass the paused mailbox"
        (doseq [frame [(str "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":"
                            (encode {:requestId 1 :reason (apply str (repeat 4096 "a"))}) "}")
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
            (send! {:jsonrpc "2.0" :id 1 :method "tools/call"
                    :params {:name "cancellable" :arguments {} :_meta (modern-meta)}})
            (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
                    :params {:name "echo" :arguments {:text "queued"} :_meta (modern-meta)}})
            ((:on-text conn) frame)
            @((:close! conn))
            (is (= [[2 "modern:alice:queued"]]
                   (mapv (juxt :id #(get-in % [:result :content 0 :text])) (decoded)))))))
      ;; Flooding past inbound-buffer-size while paused closes with 1008; closing with a stuck
      ;;    handler still settles :closed promptly.
      (let [flood (harness ctx {} {:max-in-flight 1 :inbound-buffer-size 1})
            closing (harness ctx {} {:max-in-flight 1})]
        ((:send! flood) {:jsonrpc "2.0" :id 1 :method "tools/call"
                         :params {:name "stuck" :arguments {} :_meta (modern-meta)}})
        ((:send! flood) {:jsonrpc "2.0" :id 2 :method "tools/call"
                         :params {:name "echo" :arguments {:text "q1"} :_meta (modern-meta)}})
        ((:send! flood) {:jsonrpc "2.0" :id 3 :method "tools/call"
                         :params {:name "echo" :arguments {:text "overflow"} :_meta (modern-meta)}})
        ((:send! closing) {:jsonrpc "2.0" :id 1 :method "tools/call"
                           :params {:name "stuck" :arguments {} :_meta (modern-meta)}})
        (is (= {:flood-close [ws/close-policy-violation "Inbound buffer overflow"]
                :flood-settled nil
                :manual-close-settled nil}
               {:flood-close (deref (:closed-with flood) 2000 ::timeout)
                :flood-settled (deref (:closed (:conn flood)) 2000 ::timeout)
                :manual-close-settled (deref ((:close! (:conn closing))) 2000 ::timeout)})))))

  (testing "ping timeout closes unresponsive dead connections with 1011"
    (let [ctx (make-template)
          {:keys [closed-with pings]} (harness ctx {} {:ping-interval-ms 25 :ping-timeout-ms 60})]
      (is (= [ws/close-internal-error "WebSocket ping timeout"]
             (deref closed-with 2000 ::timeout)))
      (is (pos? @pings)))))

(deftest blocking-send-with-async-keep-alive-test
  (let [ping-started (promise)
        sent (promise)
        {:keys [conn send!]}
        (harness (make-template)
                 {:ping-fn nil
                  :ping-async-fn (fn [succeed _]
                                   (if (realized? ping-started)
                                     (succeed)
                                     (deliver ping-started succeed)))
                  :send-fn #(deliver sent (decode %))}
                 {:ping-interval-ms 25})]
    (try
      (let [finish-ping (deref ping-started 2000 nil)]
        (is (some? finish-ping))
        (when finish-ping
          (send! {:jsonrpc "2.0" :id 1 :method "server/discover"
                  :params {:_meta (modern-meta)}})
          (is (not (realized? sent)))
          (finish-ping)
          (is (= 1 (:id (deref sent 2000 nil))))))
      (finally
        ((:close! conn))))))

(deftest server-connections-close-all-and-validation-test
  (let [ctx (make-template)
        conns (ws/connections)
        a (harness ctx {} {:connections conns})
        b (harness ctx {} {:connections conns})]
    (is (= 2 (count conns)))
    @(ws/close-all! conns)
    (is (= {:remaining 0
            :a-close [ws/close-going-away "Server shutting down"]
            :b-close [ws/close-going-away "Server shutting down"]}
           {:remaining (count conns)
            :a-close (deref (:closed-with a) 2000 ::timeout)
            :b-close (deref (:closed-with b) 2000 ::timeout)})))

  (testing "invalid options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (ws/validate-opts opts))
      {:max-message-bytes 0}
      {:outbound-buffer-size 0}
      {:outbound-buffer-size -1}
      {:inbound-buffer-size 0}
      {:max-in-flight 0}
      {:subscriptions? nil}
      {:subscriptions? "no"}
      {:max-subscriptions 0}
      {:max-subscriptions -1}
      {:inbound-executor "not-an-executor"}
      {:outbound-executor 123}
      {:ping-interval-ms 0}
      {:ping-interval-ms -1}
      {:ping-interval-ms "15"}
      {:ping-interval-ms 1.5}
      {:ping-timeout-ms 0}
      {:client-req-timeout-ms 0}
      {:client-req-timeout-ms (inc (bigint Long/MAX_VALUE))}
      {:connections []}
      {:connections #{}}))

  (testing ":subscriptions? false disables subscriptions while allowing normal requests"
    (let [{:keys [conn decoded send!]} (harness (make-template) {} {:subscriptions? false})]
      (send! {:jsonrpc "2.0" :id "s1" :method "subscriptions/listen"
              :params {:_meta (modern-meta) :notifications {:toolsListChanged true}}})
      (send! {:jsonrpc "2.0" :id "r1" :method "tools/call"
              :params {:name "echo" :arguments {:text "ok"} :_meta (modern-meta)}})
      @((:close! conn))
      (let [[sub-resp tool-resp] (decoded)]
        (is (= {:sub-error {:code -32000 :message "Subscriptions are disabled"}
                :tool-text "modern:alice:ok"}
               {:sub-error (:error sub-resp)
                :tool-text (get-in tool-resp [:result :content 0 :text])})))))

  (testing "nil disables/unbounds options uniformly while omitted uses defaults"
    (is (= {:defaults {:outbound-buffer-size 256
                       :inbound-buffer-size 256
                       :ping-interval-ms ws/default-ping-interval-ms
                       :ping-timeout-ms ws/default-ping-timeout-ms
                       :client-req-timeout-ms ws/default-client-req-timeout-ms
                       :subscriptions? true
                       :max-subscriptions ws/default-max-subscriptions}
            :disabled {:outbound-buffer-size nil
                       :inbound-buffer-size nil
                       :ping-interval-ms nil
                       :ping-timeout-ms nil
                       :client-req-timeout-ms nil
                       :max-subscriptions nil}}
           {:defaults (select-keys (ws/validate-opts {})
                                   [:outbound-buffer-size :inbound-buffer-size
                                    :ping-interval-ms :ping-timeout-ms :client-req-timeout-ms
                                    :subscriptions? :max-subscriptions])
            :disabled (select-keys (ws/validate-opts {:outbound-buffer-size nil
                                                      :inbound-buffer-size nil
                                                      :ping-interval-ms nil
                                                      :ping-timeout-ms nil
                                                      :client-req-timeout-ms nil
                                                      :max-subscriptions nil})
                                   [:outbound-buffer-size :inbound-buffer-size
                                    :ping-interval-ms :ping-timeout-ms :client-req-timeout-ms
                                    :max-subscriptions])}))))

(deftest fast-path-io-thread-isolation-test
  (let [in-exec (Executors/newSingleThreadExecutor)
        parse-threads (atom [])
        reply-dispatch-thread (promise)
        tracking-serde (reify ser/Serializer
                         (serialize [_ v] (encode v))
                         (deserialize [_ s]
                           (swap! parse-threads conj (Thread/currentThread))
                           (decode s)))
        dispatch (server/make-dispatch
                  [(fn [handler]
                     (fn [ctx req-meta params]
                       (when (= :client-resp (get-in req-meta [mcp/operation :method]))
                         (deliver reply-dispatch-thread (Thread/currentThread)))
                       (handler ctx req-meta params)))])
        ctx (server/create-server {:server-info (server/server-info "WS" "1")
                                   :serde tracking-serde
                                   :dispatch dispatch})
        caller-thread (Thread/currentThread)]
    (try
      (let [stuck-entered (CountDownLatch. 1)
            stuck-fut (CompletableFuture.)
            echo-done (promise)
            roots-fut (atom nil)]
        (server/add-tool ctx (server/tool "stuck" (server/obj-schema nil {} [])
                                          (fn [_ _]
                                            (.countDown stuck-entered)
                                            stuck-fut)
                                          :description "Stuck"))
        (server/add-tool ctx (server/tool "echo" (server/obj-schema nil {:text (server/str-schema "T" nil)} ["text"])
                                          (fn [_ {:keys [text]}]
                                            (when (= "from-b" text) (deliver echo-done true))
                                            text)
                                          :description "Echo"))
        (add-roots-tool! ctx roots-fut)
        (testing "oversized frame containing notifications/cancelled skips I/O-thread fast-path parse"
          (let [big-done (promise)
                {:keys [conn send!]} (harness ctx {:send-fn (fn [s]
                                                              (when (= 2 (:id (decode s)))
                                                                (deliver big-done true)))}
                                              {:inbound-executor in-exec :max-in-flight 4})]
            (send! {:jsonrpc "2.0" :id 1 :method "tools/call"
                    :params {:name "stuck" :arguments {} :_meta (modern-meta)}})
            (is (.await stuck-entered 2 TimeUnit/SECONDS))
            (reset! parse-threads [])
            (let [big-text (str "notifications/cancelled " (apply str (repeat 70000 "x")))]
              (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
                      :params {:name "echo" :arguments {:text big-text} :_meta (modern-meta)}}))
            (is (true? (deref big-done 2000 ::timeout)))
            (.complete stuck-fut "ok")
            @((:close! conn))
            (is (= {:parsed-count 1 :parsed-on-caller? false}
                   {:parsed-count (count @parse-threads)
                    :parsed-on-caller? (boolean (some #(identical? caller-thread %) @parse-threads))}))))

        (testing "pending legacy request on conn A does not force I/O-thread parsing on conn B, and large client responses still fast-path on conn A"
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
            ((:send! a) {:jsonrpc "2.0" :id 10 :method "tools/call" :params {:name "ask-roots" :arguments {}}})
            (let [roots-req (deref roots-sent 2000 nil)]
              (is (some? roots-req))
              ;; Flush b's initialize messages before measuring parse-threads.
              (reset! parse-threads [])
              ;; Normal request on conn B must NOT parse on caller-thread even though A has a pending request.
              ((:send! b) {:jsonrpc "2.0" :id 20 :method "tools/call"
                           :params {:name "echo" :arguments {:text "from-b"}}})
              (is (true? (deref echo-done 2000 ::timeout)))
              @((:close! (:conn b)))
              (let [callback-thread (promise)
                    large-text (apply str (repeat 70000 "r"))]
               ;; Unrelated Unicode escapes don't make a large frame a reply candidate.
                ((:on-text (:conn a)) (str "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"ping\",\"params\":{\"text\":\""
                                           large-text "\\u0061\"}}"))
                (let [parsed-on-caller? (boolean (some #(identical? caller-thread %) @parse-threads))]
                  (.thenAccept ^CompletableFuture @roots-fut (fn [_] (deliver callback-thread (Thread/currentThread))))
                 ;; Large replies with escaped keys still unblock the paused inbound mailbox.
                  ((:on-text (:conn a)) (str "{\"jsonrpc\":\"2.0\",\"id\":" (:id roots-req) ",\"\\u0072esult\":"
                                             (encode {:roots [{:uri "file:///repo" :name large-text}]}) "}"))
                  (let [worker (deref reply-dispatch-thread 2000 nil)
                        callback-worker (deref callback-thread 2000 ::timeout)]
                    (is (= {:ordinary-frames-parsed-on-caller? false :roots-count 1
                            :off-caller? true :same-worker? true}
                           {:ordinary-frames-parsed-on-caller? parsed-on-caller?
                            :roots-count (count (deref @roots-fut 2000 []))
                            :off-caller? (and (some? worker) (not (identical? caller-thread worker)))
                            :same-worker? (identical? worker callback-worker)}))))))
            @((:close! (:conn a))))))
      (finally (.shutdownNow in-exec)))))

(deftest idle-inbound-mailbox-only-fast-paths-small-replies-test
  (doseq [large? [false true]]
    (testing (if large? "large reply queues" "small reply bypasses a busy shared executor")
      (let [in-exec (Executors/newSingleThreadExecutor)
            worker-occupied (promise)
            release-worker (promise)
            roots-sent (promise)
            roots-fut (atom nil)
            parse-thread (promise)
            caller (Thread/currentThread)
            tracking-serde (reify ser/Serializer
                             (serialize [_ v] (encode v))
                             (deserialize [_ s]
                               (let [message (decode s)]
                                 (when (contains? (:result message) :roots)
                                   (deliver parse-thread (Thread/currentThread)))
                                 message)))
            ctx (server/create-server {:server-info (server/server-info "WS" "1")
                                       :serde tracking-serde})
            {:keys [conn send!]} (harness ctx {:send-fn (fn [s]
                                                          (let [message (decode s)]
                                                            (when (= "roots/list" (:method message))
                                                              (deliver roots-sent message))))}
                                          {:inbound-executor in-exec})]
        (try
          (add-roots-tool! ctx roots-fut)
          (initialize-legacy! send!)
          (send! {:jsonrpc "2.0" :id 2 :method "tools/call" :params {:name "ask-roots" :arguments {}}})
          (let [request (deref roots-sent 2000 nil)]
            ;; The mailbox is idle once unrelated work can start on its executor.
            (.execute in-exec (fn [] (deliver worker-occupied true) (deref release-worker 5000 nil)))
            (is (true? (deref worker-occupied 2000 nil)))
            (send! {:jsonrpc "2.0" :id (:id request)
                    :result {:roots [{:uri "file:///repo" :name (if large? (apply str (repeat 70000 "r")) "repo")}]}})
            (when large? (deliver release-worker true))
            (is (= {:roots-count 1 :parsed-on-caller? (not large?)}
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
        _ (server/add-tool ctx (server/tool "slow" (server/obj-schema nil {} [])
                                            (fn [_ _]
                                              (.countDown slow-started)
                                              slow-gate)
                                            :description "Slow"))
        {:keys [conn send! decoded]} (harness ctx)]
    ;; Start an async request with wire id 1, then a subscriptions/listen with the same wire id 1.
    (send! {:jsonrpc "2.0" :id 1 :method "tools/call"
            :params {:_meta (modern-meta) :name "slow" :arguments {}}})
    (is (true? (.await slow-started 2 TimeUnit/SECONDS)))
    (send! {:jsonrpc "2.0" :id 1 :method "subscriptions/listen"
            :params {:_meta (modern-meta) :notifications {:toolsListChanged true}}})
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
      (let [{:keys [conn]} (harness ctx {} {:ping-interval-ms 60000 :ping-timeout-ms 120000})]
        @((:close! conn))))
    (is (= {:remove-on-cancel? true
            :queue-delta 0}
           {:remove-on-cancel? (.getRemoveOnCancelPolicy exec)
            :queue-delta (- (.size (.getQueue exec)) before)}))))
