(ns org.clojars.roklenarcic.mcp-server.server.http-sse-test
  (:require [charred.api :as charred]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayOutputStream IOException StringReader)
           (java.util.concurrent CancellationException CompletableFuture CountDownLatch Executor ExecutorService Executors ScheduledExecutorService ScheduledFuture ScheduledThreadPoolExecutor TimeUnit)))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/let} with-executor
  [[sym threads] & body]
  `(let [^ExecutorService ~sym (if (= 1 ~threads)
                                 (Executors/newSingleThreadExecutor)
                                 (Executors/newFixedThreadPool ~threads))]
     (try ~@body (finally (.shutdownNow ~sym)))))

(defn- baos [{:keys [on-write on-flush on-close]}]
  (proxy [ByteArrayOutputStream] []
    (write [^bytes bs] (when on-write (on-write bs)) (proxy-super write bs))
    (flush [] (when on-flush (on-flush this)))
    (close [] (when on-close (on-close)))))

(defn- sse-events [^ByteArrayOutputStream os]
  (test-in/parse-sse-body (.toString os "UTF-8") {:key-fn keyword}))

(defn- sub-listen-req [id notifications]
  {:request-method :post
   :headers {"content-type" "application/json" "accept" "text/event-stream"
             "mcp-protocol-version" "2026-07-28" "mcp-method" "subscriptions/listen"}
   :body (StringReader.
          (charred/write-json-str {:jsonrpc "2.0" :id id :method "subscriptions/listen"
                                   :params {:_meta (test-in/modern-meta) :notifications notifications}}))})

(defn- attach-sse! [handler req os]
  (let [resp (promise)]
    (handler req #(deliver resp %) #(deliver resp %))
    (ring/write-body-to-stream (:body (deref resp 2000 nil)) nil os)))

(defn- sse-request
  ([id] (sse-request id {}))
  ([id server]
   (#'http/modern-request server {} {:id id :method "test" :item-type :request} true {})))

(defn- attached-stream
  ([os] (attached-stream os nil nil))
  ([os executor buffer-size]
   (let [request (sse-request 7 {:outbound-executor executor})]
     (#'sse/attach-stream request (#'sse/make-sse-stream os request buffer-size)))))

(defn- make-cancel-sse [handler {:keys [sync? executor buffer-size]}]
  (let [registered (promise)
        server (test-in/test-server {:outbound-executor executor})
        opts {:register-cancel (fn [_ cancel] (deliver registered cancel))
              :sse-opts {:sse-buffer-size buffer-size}}]
    {:registered registered
     :response (#'http/dispatch-modern-response
                {} {:id 7 :method "test" :item-type :request :params {}}
                {:server-context server :session-map @server :sync? sync? :ring-opts opts}
                :sse {:resolved handler})}))

(deftest sender-failure-closes-stream-test
  (let [attempts (atom 0)
        failure (IOException. "Write failed")
        os (test-in/failing-os {:write-error nil :flush-error failure :on-flush #(swap! attempts inc)})
        {mailbox ::mcp/outbound-mailbox send! ::mcp/send-to-client :keys [signal]} (attached-stream os)
        caught (try (send! "first") (catch IOException e e))]
    (is (= {:original-error? true :after-failure nil :keep-alive-after false
            :attempts 1 :reason "Response stream closed"}
           {:original-error? (identical? failure caught) :after-failure (send! "second")
            :keep-alive-after (mailbox/offer-if-idle! mailbox)
            :attempts @attempts :reason (.getNow ^CompletableFuture signal nil)}))))

(deftest sse-output-vs-pull-failure-test
  (doseq [source [:write :flush :pull]]
    (testing (name source)
      (let [failure (IllegalStateException. "Unavailable")
            fail! (fn [& _] (throw failure))
            os (baos (case source :write {:on-write fail!} :flush {:on-flush fail!} :pull {}))
            mailbox (::mcp/outbound-mailbox (attached-stream os))
            item (if (= source :pull) (mailbox/pull-ticket fail!) "{}")]
        (log-test/with-log
          (let [caught (try (mailbox/offer! mailbox item) (catch Exception e e))]
            (is (= (if (= source :pull)
                     [IllegalStateException failure [failure]]
                     [IOException failure []])
                   [(class caught) (or (ex-cause caught) caught)
                    (mapv :throwable (filter #(= :error (:level %)) (log-test/the-log)))]))))))))

(deftest inline-final-sse-failure-test
  (doseq [[source failure errors] [[:write (IOException. "Disconnected") []]
                                   [:flush (IllegalStateException. "AsyncContext closed") []]
                                   [:write (RuntimeException. "Unexpected write failure") ["Unexpected write failure"]]
                                   [:serialization (IOException. "Cannot serialize fallback") ["Invalid result" "Cannot serialize fallback"]]]]
    (testing (str source " " (ex-message failure))
      (let [closes (atom 0)
            fail! (fn [_] (throw failure))
            os (baos {:on-write (when (= :write source) fail!)
                      :on-flush (when (= :flush source) fail!)
                      :on-close #(swap! closes inc)})
            {mailbox ::mcp/outbound-mailbox :keys [signal]} (attached-stream os)
            serde (if (= :serialization source)
                    (reify ser/Serializer
                      (serialize [_ response]
                        (if (:error response) (throw failure) (throw (ex-info "Invalid result" {}))))
                      (deserialize [_ _]))
                    (json/serde {}))]
        (log-test/with-log
          (#'sse/finish-sse! mailbox serde 1 {:id 1 :result {}} nil)
          (is (= {:closes 1
                  :reason (when-not (= :serialization source) "Response stream closed")
                  :errors errors}
                 {:closes @closes
                  :reason (.getNow ^CompletableFuture signal nil)
                  :errors (mapv (comp ex-message :throwable)
                                (filter #(= :error (:level %)) (log-test/the-log)))})))))))

(deftest sync-sse-finish-blocks-late-writes-test
  (let [os (ByteArrayOutputStream.)
        {mailbox ::mcp/outbound-mailbox send! ::mcp/send-to-client} (attached-stream os)]
    (send! "{\"event\":1}")
    (#'sse/finish-sse! mailbox (json/serde {}) 3 {:jsonrpc "2.0" :id 3 :result {:ok true}} nil)
    (send! "{\"event\":2}")
    (is (= {:keep-alive-after false :events [{:event 1} {:jsonrpc "2.0" :id 3 :result {:ok true}}]}
           {:keep-alive-after (mailbox/offer-if-idle! mailbox) :events (sse-events os)}))))

(deftest sync-sse-waits-for-cancellation-callback-test
  (with-executor [executor 1]
    (let [attached (promise)
          entered (promise)
          release (promise)
          pending (CompletableFuture.)
          closed (atom false)
          os (baos {:on-close #(reset! closed true)})
          request (sse-request 7 {:outbound-executor executor})
          _ (.thenAccept ^CompletableFuture (:signal request)
                         (fn [reason]
                           (deliver entered [reason @closed])
                           (deref release 5000 nil)))
          body (sse/sse-resp-body
                {:sync? true :request request
                 :dispatch (fn [r] (deliver attached (::mcp/outbound-mailbox r)) pending)})
          writing (future (ring/write-body-to-stream body nil os) :returned)]
      (try
        (let [mb (deref attached 2000 nil)]
          (sse/cancel-stream! mb "Disconnected")
          ;; The callback holds up Ring completion, but not the mailbox lock.
          (let [during [(deref entered 2000 ::timeout) (mailbox/offer! mb "{}") (deref writing 100 :waiting)]]
            (deliver release true)
            (is (= [[["Disconnected" true] :closed :waiting] :returned]
                   [during (deref writing 2000 ::timeout)]))))
        (finally (deliver release true) (.complete pending nil))))))

(deftest async-sse-stream-ordering-and-late-writes-test
  (with-executor [executor 2]
    (let [os (ByteArrayOutputStream.)
          {mailbox ::mcp/outbound-mailbox send! ::mcp/send-to-client} (attached-stream os executor 4)]
      (send! "{\"n\":1}")
      (send! "{\"n\":2}")
      (#'sse/finish-sse! mailbox (json/serde {}) 7 {:jsonrpc "2.0" :id 7 :result {:done true}} nil)
      ;; Late writes after finish-sse! must be ignored.
      (send! "{\"n\":3}")
      (.get ^CompletableFuture (:closed-fut mailbox) 2 TimeUnit/SECONDS)
      (is (= [{:n 1} {:n 2} {:jsonrpc "2.0" :id 7 :result {:done true}}]
             (sse-events os))))))

(deftest async-sse-response-serializer-sees-request-bindings-test
  (let [os (ByteArrayOutputStream.)
        pending (CompletableFuture.)
        serializer (reify ser/Serializer
                     (serialize [_ response]
                       (charred/write-json-str (assoc response :tag test-in/*request-tag*)))
                     (deserialize [_ text] (ser/deserialize (json/serde {}) text)))
        response (binding [test-in/*request-tag* "request"]
                   (sse/streaming-response {:dispatch (constantly pending)
                                            :request (sse-request 7) :serde serializer}))]
    (binding [test-in/*request-tag* "attachment"]
      (ring/write-body-to-stream (:body response) nil os))
    (binding [test-in/*request-tag* "worker"]
      (.complete pending {:jsonrpc "2.0" :id 7 :result {:ok true}})
      (is (= [[{:jsonrpc "2.0" :id 7 :result {:ok true} :tag "request"}] "worker"]
             [(sse-events os) test-in/*request-tag*])))))

(deftest async-sse-buffer-overflow-cancels-stalled-client-test
  (doseq [direct-offer? [false true]]
    (testing (if direct-offer? "direct mailbox offer" "SSE sender")
      (with-executor [executor 1]
        (let [write-entered (CountDownLatch. 1)
              release-write (CountDownLatch. 1)
              closed (promise)
              os (baos {:on-write (fn [_] (.countDown write-entered) (.await release-write 5 TimeUnit/SECONDS))
                        :on-close #(deliver closed true)})]
          (try
            (let [{mailbox ::mcp/outbound-mailbox send! ::mcp/send-to-client :keys [signal]}
                  (attached-stream os executor 2)
                  ;; The first write is active, the next two fill the buffer, and the fourth overflows it.
                  _ (send! "{\"n\":1}")
                  entered? (.await write-entered 2 TimeUnit/SECONDS)]
              (send! "{\"n\":2}")
              (send! "{\"n\":3}")
              (if direct-offer? (mailbox/offer! mailbox (mailbox/pull-ticket (fn [] "{\"n\":4}"))) (send! "{\"n\":4}"))
              (let [during [(mailbox/open? mailbox) (.isDone ^CompletableFuture signal) (realized? closed)]]
                (.countDown release-write)
                (is (= [true [false false false] "SSE buffer overflow" true]
                       [entered? during (deref signal 2000 ::timeout) (realized? closed)]))))
            (finally (.countDown release-write))))))))

(deftest async-sse-keep-alive-does-not-block-on-stalled-stream-test
  (with-executor [executor 2]
    (let [stalled-entered (CountDownLatch. 1)
          release-stalled (CountDownLatch. 1)
          healthy-pinged (CountDownLatch. 2)
          stalled-os (baos {:on-write (fn [_] (.countDown stalled-entered) (.await release-stalled 5 TimeUnit/SECONDS))})
          healthy-os (baos {:on-flush (fn [_] (.countDown healthy-pinged))})
          pending (CompletableFuture.)
          body #(sse/sse-resp-body {:dispatch (constantly pending)
                                    :sync? true :request (sse-request % {:outbound-executor executor})
                                    :keep-alive-ms 10})
          stalled (future (ring/write-body-to-stream (body 1) nil stalled-os))
          healthy (future (ring/write-body-to-stream (body 2) nil healthy-os))]
      (try
        (is (= {:stalled-entered? true :healthy-pinged? true}
               {:stalled-entered? (.await stalled-entered 2 TimeUnit/SECONDS)
                :healthy-pinged? (.await healthy-pinged 2 TimeUnit/SECONDS)}))
        (finally
          (.countDown release-stalled)
          (.complete pending nil)
          (.get stalled 2 TimeUnit/SECONDS)
          (.get healthy 2 TimeUnit/SECONDS))))))

(deftest disconnect-during-registration-test
  (doseq [sse? [false true]]
    (let [events (atom [])
          drain (promise)
          lifecycle (cancel/lifecycle "Client disconnected")
          signal (cancel/cancelled-future lifecycle)
          srv (test-in/test-server {:outbound-executor (reify Executor (execute [_ task] (deliver drain task)))
                                    :dispatch (server/assoc-method (server/make-dispatch) "test/probe"
                                                                   (fn [_ _] (swap! events conj :called) {}) :modern)})
          handler (http/ring-handler srv {:sse-keep-alive nil
                                          :register-cancel (fn [_ disconnect!]
                                                             (swap! events conj :registered)
                                                             (disconnect!))})
          req {:request-method :post
               :headers {"content-type" "application/json" "mcp-protocol-version" "2026-07-28"
                         "mcp-method" "test/probe" "accept" (if sse? "text/event-stream" "application/json")}
               :body (charred/write-json-str {:jsonrpc "2.0" :id 0 :method "test/probe"
                                              :params {:_meta (test-in/modern-meta)}})}]
      (with-redefs [cancel/lifecycle (constantly lifecycle)]
        (if sse?
          (do
            (attach-sse! handler req (baos {:on-close #(swap! events conj :closed)}))
            ;; The mailbox stopped accepting work, but only its writer can signal cancellation.
            (is (= [[:registered] false] [@events (.isDone signal)]))
            (.run ^Runnable (deref drain 1000 nil)))
          (is (= 202 (:status (handler req))))))
      (is (= [(if sse? [:registered :closed] [:registered]) "Client disconnected"]
             [@events (.getNow signal nil)])))))

(deftest disconnected-sse-skips-queued-admission-before-writer-cleanup-test
  (let [work (promise)
        drain (promise)
        disconnect (promise)
        events (atom [])
        srv (test-in/test-server {:executor (reify Executor (execute [_ task] (deliver work task)))
                                  :outbound-executor (reify Executor (execute [_ task] (deliver drain task)))
                                  :on-subscribe (fn [_ accepted] (swap! events conj :admission) accepted)})
        handler (http/ring-handler srv {:sse-keep-alive nil
                                        :register-cancel (fn [_ f] (deliver disconnect f))})]
    (attach-sse! handler (sub-listen-req 7 {}) (baos {:on-close #(swap! events conj :closed)}))
    ((deref disconnect 1000 nil) "gone")
    (.run ^Runnable (deref work 1000 nil))
    (.run ^Runnable (deref drain 1000 nil))
    (is (= [[:closed] []] [@events (server/subscription-listeners srv)]))))

(deftest async-sse-stalled-subscriber-does-not-block-add-tool-or-healthy-subscriber-test
  (with-executor [executor 2]
    (let [template (doto (server/create-server {:server-info (server/server-info "Fanout" "1") :serde (json/serde {})
                                                :executor nil
                                                :outbound-executor executor})
                     (server/add-resource (server/resource-spec "file:///a" "a" (constantly "x")))
                     (server/add-tool (server/tool "t0" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d")))
          handler (http/ring-handler template {:sse-buffer-size 2 :sse-keep-alive nil})
          notifs {:toolsListChanged true :resourceSubscriptions ["file:///a" "file:///b" "file:///c"]}
          stalled-entered (CountDownLatch. 1)
          release-stalled (CountDownLatch. 1)
          stalled-resumed-batch (CountDownLatch. 1)
          stalled-closed (promise)
          healthy-notified (CountDownLatch. 1)
          expected-events [["notifications/subscriptions/acknowledged" nil]
                           ["notifications/tools/list_changed" nil]
                           ["notifications/tools/list_changed" nil]
                           ["notifications/resources/updated" "file:///a"]
                           ["notifications/resources/updated" "file:///b"]
                           ["notifications/resources/updated" "file:///c"]]
          stalled-os (baos {:on-write (fn [^bytes bs]
                                        ;; The ack and first list_changed can share a flush.
                                        (when (and (pos? (.getCount stalled-entered))
                                                   (str/includes? (String. bs "UTF-8") "list_changed"))
                                          (.countDown stalled-entered)
                                          (.await release-stalled 5 TimeUnit/SECONDS)))
                            :on-flush (fn [os]
                                        (when (>= (count (sse-events os)) (count expected-events))
                                          (.countDown stalled-resumed-batch)))
                            :on-close #(deliver stalled-closed true)})
          healthy-os (baos {:on-flush (fn [os]
                                        (when (some #(= "notifications/tools/list_changed" (:method %)) (sse-events os))
                                          (.countDown healthy-notified)))})
          add-tool! #(server/add-tool template
                                      (server/tool (str "t" %) (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))]
      (attach-sse! handler (sub-listen-req 1 notifs) stalled-os)
      (attach-sse! handler (sub-listen-req 2 notifs) healthy-os)
      (try
        (add-tool! 1)
        (let [entered? (.await stalled-entered 2 TimeUnit/SECONDS)
              healthy? (.await healthy-notified 2 TimeUnit/SECONDS)
              ;; Repeated list_changed notifications and distinct subscribed URI bursts exceeding
              ;; :sse-buffer-size conflate in the listener's pending map without blocking or overflowing.
              burst (future
                      (run! add-tool! [2 3 4])
                      (run! #(server/notify-resource-changed template %) ["file:///a" "file:///b" "file:///c"])
                      :done)
              burst-res (deref burst 2000 ::blocked)
              open-during-burst? (not (realized? stalled-closed))
              _ (.countDown release-stalled)
              resumed? (.await stalled-resumed-batch 2 TimeUnit/SECONDS)
              open-after-resume? (not (realized? stalled-closed))
              events (mapv (juxt :method #(get-in % [:params :uri])) (sse-events stalled-os))]
          (server/stop-subscriptions template)
          (is (= {:entered? true :healthy? true :burst :done
                  :open-during-burst? true :resumed? true :open-after-resume? true :closed-after-stop? true
                  :events expected-events}
                 {:entered? entered? :healthy? healthy? :burst burst-res
                  :open-during-burst? open-during-burst? :resumed? resumed?
                  :open-after-resume? open-after-resume?
                  :closed-after-stop? (deref stalled-closed 2000 ::timeout) :events events})))
        (finally (.countDown release-stalled))))))

(deftest sse-subscription-batches-pending-events-into-single-flush-test
  (with-executor [executor 1]
    (let [template (doto (server/create-server {:server-info (server/server-info "S" "1") :serde (json/serde {})
                                                :executor nil
                                                :outbound-executor executor})
                     (server/add-resource (server/resource-spec "file:///a" "a" (constantly "x")))
                     (server/add-tool (server/tool "t0" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d")))
          handler (http/ring-handler template {:sse-keep-alive nil :sse-buffer-size 8})
          ack-entered (CountDownLatch. 1)
          release-ack (CountDownLatch. 1)
          batch-flushed (CountDownLatch. 1)
          flushes (atom 0)
          os (baos {:on-write (fn [^bytes bs]
                                (when (str/includes? (String. bs "UTF-8") "acknowledged")
                                  (.countDown ack-entered)
                                  (.await release-ack 5 TimeUnit/SECONDS)))
                    :on-flush (fn [^ByteArrayOutputStream os]
                                (when (and (pos? (.size os)) (= 2 (swap! flushes inc)))
                                  (.countDown batch-flushed)))})]
      (attach-sse! handler
                   (sub-listen-req 1 {:toolsListChanged true :resourceSubscriptions ["file:///a" "file:///b"]})
                   os)
      (try
        (let [ack? (.await ack-entered 2 TimeUnit/SECONDS)]
          ;; While ack write is in flight, queue 3 distinct events (+ 1 duplicate).
          (run! #(server/notify-resource-changed template %) ["file:///a" "file:///b" "file:///a"])
          (server/notify-list-changed template :tools)
          (.countDown release-ack)
          (let [flushed? (.await batch-flushed 2 TimeUnit/SECONDS)
                ;; All 3 conflated events must have been written in a single flush (1 for ack + 1 for batch = 2).
                flushes-after-batch @flushes
                methods (mapv :method (sse-events os))]
            (server/stop-subscriptions template)
            (is (= {:ack? true :flushed? true :flushes 2
                    :methods ["notifications/subscriptions/acknowledged"
                              "notifications/resources/updated"
                              "notifications/resources/updated"
                              "notifications/tools/list_changed"]}
                   {:ack? ack? :flushed? flushed? :flushes flushes-after-batch :methods methods}))))
        (finally (.countDown release-ack))))))

(deftest streaming-dispatch-on-attachment-test
  (let [calls (atom [])
        os (ByteArrayOutputStream.)
        thread (Thread/currentThread)
        response (sse/streaming-response
                  {:dispatch (fn [{send! ::mcp/send-to-client}]
                               (swap! calls conj (identical? thread (Thread/currentThread)))
                               (send! "{\"notification\":true}")
                               {:jsonrpc "2.0" :id 3 :result {}})
                   :request (sse-request 3) :serde (json/serde {}) :sync? true})
        before @calls]
    (ring/write-body-to-stream (:body response) nil os)
    (is (= {:before [] :calls [true] :events [{:notification true} {:jsonrpc "2.0" :id 3 :result {}}]}
           {:before before :calls @calls :events (sse-events os)}))))

(defn- timer-scheduler [timer]
  (reify ScheduledExecutorService
    (scheduleAtFixedRate [_ _ _ _ _] timer)))

(deftest keep-alive-failure-stops-task-test
  (let [attempts (atom 0)
        failure (IOException. "Keep-alive write failed")
        os (test-in/failing-os {:write-error nil :flush-error failure :on-flush #(swap! attempts inc)})
        {mailbox ::mcp/outbound-mailbox :keys [signal]} (attached-stream os)
        tick (atom nil)
        stopped (promise)
        scheduler (reify ScheduledExecutorService
                    (scheduleAtFixedRate [_ task _ _ _]
                      (reset! tick task)
                      (reify ScheduledFuture
                        (cancel [_ interrupt?] (deliver stopped interrupt?) true))))]
    (#'sse/start-keep-alive! {:scheduled-executor scheduler} mailbox 1)
    (let [caught (try (.run ^Runnable @tick) (catch IOException e e))]
      (is (thrown? CancellationException (.run ^Runnable @tick)))
      (is (= [failure 1 "SSE keep-alive failed" false]
             [caught @attempts (.getNow ^CompletableFuture signal nil) (deref stopped 2000 ::timeout)])))))

(deftest error-response-transport-failure-test
  (let [writes (atom 0)
        closed (atom false)
        os (test-in/failing-os {:write-error #(IOException. "Write failed") :flush-error nil
                                :on-write #(swap! writes inc) :on-close #(reset! closed true)})
        body (sse/sse-resp-body
              {:dispatch (fn [_] (throw (ex-info "Processing failed" {})))
               :request (sse-request 9) :serde (json/serde {}) :sync? false})]
    (ring/write-body-to-stream body nil os)
    (is (= {:writes 1 :closed true} {:writes @writes :closed @closed}))))

(deftest sse-handler-error-closes-without-rpc-response-test
  (let [failure (AssertionError. "Handler invariant")]
    (are [dispatch expected]
         (let [closes (atom 0)
               os (baos {:on-close #(swap! closes inc)})
               body (sse/sse-resp-body {:dispatch dispatch :serde (json/serde {}) :request (sse-request 7)})
               thrown (try (ring/write-body-to-stream body nil os)
                           (catch AssertionError e e))]
           (= [expected 1 []] [thrown @closes (sse-events os)]))
      (fn [_] (throw failure)) failure
      (fn [_] (CompletableFuture/failedFuture failure)) nil)))

(deftest sync-sse-handler-error-waits-for-active-write-test
  (with-executor [executor 1]
    (let [started (promise)
          release (promise)
          closed (promise)
          failure (AssertionError. "Handler invariant")
          os (baos {:on-write (fn [_] (deliver started true) (deref release 5000 nil))
                    :on-close #(deliver closed true)})
          body (sse/sse-resp-body
                {:sync? true :request (sse-request 7 {:outbound-executor executor})
                 :dispatch (fn [{send! ::mcp/send-to-client}]
                             (send! "{}")
                             (deref started 2000 nil)
                             (throw failure))})
          writing (future
                    (try (ring/write-body-to-stream body nil os)
                         (catch AssertionError e [e (realized? closed)])))]
      (try
        (let [during [(deref started 2000 ::timeout) (deref writing 100 :waiting)]]
          (deliver release true)
          (is (= [[true :waiting] [failure true]] [during (deref writing 2000 ::timeout)])))
        (finally (deliver release true))))))

(deftest sse-cancel-before-dispatch-test
  (are [timing expected]
       (let [{cancellation :lifecycle :as request} (sse-request 7)
             events (atom [])
             os (baos {:on-flush (fn [_]
                                   (swap! events conj :flush-started)
                                   (cancel/cancel! cancellation "Disconnected")
                                   (swap! events conj :flush-finished))
                       :on-close #(swap! events conj :closed)})
             body (sse/sse-resp-body
                   {:dispatch (fn [_] (swap! events conj :dispatched))
                    :request request :sync? true :keep-alive-ms 10})]
         (when (= timing :before-attachment) (cancel/cancel! cancellation "Disconnected"))
         (with-redefs-fn {#'sse/start-keep-alive! (fn [_ _ _] (swap! events conj :timer-started) nil)}
           #(ring/write-body-to-stream body nil os))
         (= expected @events))
    :before-attachment [:closed]
    :during-flush [:flush-started :flush-finished :closed]))

(deftest final-rpc-conversion-failure-test
  (let [real rpc/make-response
        failed? (atom false)]
    (with-redefs [rpc/make-response (fn [resp id]
                                      (if (compare-and-set! failed? false true)
                                        (throw (ex-info "Conversion failed" {}))
                                        (real resp id)))]
      (let [result (test-in/dispatch (atom {}) {"test" [(fn [& _] (CompletableFuture/completedFuture {})) :request]}
                                     {:id 12 :method "test" :item-type :request :params {}})]
        (is (= {:jsonrpc "2.0" :id 12 :error {:code -32603 :message "Internal server error"}}
               @result))))))

(deftest sse-completion-cleanup-test
  (doseq [sync? [false true]
          outcome [:success :failed-future :throw :throw-io :stack-overflow :serialization :initial-flush]]
    (testing (str {:sync sync? :outcome outcome})
      (let [closed (promise)
            stopped (promise)
            dispatched (atom 0)
            result (CompletableFuture.)
            timer (reify ScheduledFuture (cancel [_ _] (deliver stopped true) true))
            request (sse-request 7 {:scheduled-executor (timer-scheduler timer)})
            os (baos {:on-flush (fn [_] (when (= outcome :initial-flush) (throw (IOException. "Disconnected"))))
                      :on-close #(deliver closed true)})
            body (sse/sse-resp-body
                  {:request request
                   :dispatch (fn [_]
                               (swap! dispatched inc)
                               (case outcome
                                 :throw (throw (IllegalStateException. "Dispatch failed"))
                                 :throw-io (throw (IOException. "Dispatch failed"))
                                 :stack-overflow (throw (StackOverflowError.))
                                 result))
                   :serde (if (= outcome :serialization)
                            (reify ser/Serializer
                              (serialize [_ response]
                                (if (:error response)
                                  (ser/serialize (json/serde {}) response)
                                  (throw (ex-info "Serialization failed" {}))))
                              (deserialize [_ _]))
                            (json/serde {}))
                   :sync? sync? :keep-alive-ms 10})
            writing (future (ring/write-body-to-stream body nil os) nil)]
        (case outcome
          :success (.complete result {:ok true})
          :failed-future (.completeExceptionally result (ex-info "Async failure" {}))
          :serialization (.complete result {:value (Object.)})
          nil)
        (is (= {:closed true :finished nil
                :timer-stopped (not= outcome :initial-flush)
                :dispatched (if (= outcome :initial-flush) 0 1)
                :cancelled (when (= :initial-flush outcome) "SSE response failed")
                :events (case outcome
                          :initial-flush []
                          :success [{:ok true}]
                          [{:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}}])}
               {:closed (deref closed 2000 ::timeout) :finished (deref writing 2000 ::timeout)
                :timer-stopped (if (= outcome :initial-flush) (realized? stopped) (deref stopped 2000 ::timeout))
                :dispatched @dispatched :cancelled (.getNow ^CompletableFuture (:signal request) nil)
                :events (sse-events os)}))))))

(deftest sync-sse-returns-after-write-failure-with-dispatch-pending-test
  (let [pending (CompletableFuture.)
        sender (promise)
        closed (promise)
        request (sse-request 7)
        failure (IOException. "Disconnected")
        os (test-in/failing-os {:write-error failure :flush-error nil :on-close #(deliver closed true)})
        body (sse/sse-resp-body
              {:dispatch (fn [r] (deliver sender (::mcp/send-to-client r)) pending)
               :request request :serde (json/serde {}) :sync? true})
        writing (future (ring/write-body-to-stream body nil os) :returned)]
    (try
      (let [caught (when-let [send! (deref sender 2000 nil)]
                     (try (send! "{}") (catch IOException e e)))]
        (is (= {:threw? true :closed? true :reason "Response stream closed" :body :returned :dispatch-done? false}
               {:threw? (identical? failure caught) :closed? (deref closed 2000 ::timeout)
                :reason (deref (:signal request) 2000 ::timeout) :body (deref writing 2000 ::timeout)
                :dispatch-done? (.isDone pending)})))
      (finally (.complete pending nil)))))

(deftest sync-sse-interrupted-test
  (let [stopped (promise)
        timer (reify ScheduledFuture (cancel [_ _] (deliver stopped true) true))
        srv (server/create-server {:server-info (server/server-info "Test" "1")
                                   :scheduled-executor (timer-scheduler timer)
                                   :serde (json/serde {})})
        handler (http/ring-handler srv {:sse-keep-alive 60})
        response (handler (sub-listen-req 7 {:toolsListChanged true}))
        ack-written (promise)
        finished (promise)
        stream-mailbox (atom nil)
        start! @#'sse/start-keep-alive!
        closes (atom 0)
        os (baos {:on-flush (fn [^ByteArrayOutputStream os]
                              (when (pos? (.size os)) (deliver ack-written true)))
                  :on-close #(swap! closes inc)})
        worker (Thread. (fn []
                          (try
                            (ring/write-body-to-stream (:body response) nil os)
                            (deliver finished (.isInterrupted (Thread/currentThread)))
                            (catch InterruptedException _
                              (deliver finished :threw)))))]
    (with-redefs-fn {#'sse/start-keep-alive! (fn [server mb ms] (reset! stream-mailbox mb) (start! server mb ms))}
      (fn []
        (.start worker)
        (try
          (let [ack? (deref ack-written 2000 ::timeout)
                listeners (server/subscription-listeners srv)
                ^CompletableFuture cancelled (some-> listeners first :request c/cancelled-future)]
            (.interrupt worker)
            (is (= {:ack? true :listeners-before 1 :interrupted? true
                    :reason "SSE stream interrupted" :listeners-after []
                    :mailbox-open? false :timer-stopped true :closes 1
                    :events ["notifications/subscriptions/acknowledged"]}
                   {:ack? ack? :listeners-before (count listeners)
                    :interrupted? (deref finished 2000 ::timeout)
                    :reason (some-> cancelled (.getNow nil))
                    :listeners-after (server/subscription-listeners srv)
                    :mailbox-open? (some-> @stream-mailbox mailbox/open?)
                    :timer-stopped (deref stopped 2000 ::timeout) :closes @closes
                    :events (mapv :method (sse-events os))})))
          (finally
            (server/stop-subscriptions srv)
            (.join worker 2000)))))))

(deftest registered-cancel-aborts-sse-with-dispatch-pending-test
  (with-executor [executor 1]
    (let [pending (CompletableFuture.)
          sender (promise)
          write-started (promise)
          release-write (CountDownLatch. 1)
          closed (promise)
          os (baos {:on-write (fn [_] (deliver write-started true) (.await release-write 5 TimeUnit/SECONDS))
                    :on-close #(deliver closed true)})
          {:keys [registered response]}
          (make-cancel-sse (fn [request _] (deliver sender request) pending)
                           {:sync? true :executor executor :buffer-size 4})
          writing (future (ring/write-body-to-stream (:body response) nil os) :returned)]
      (try
        (let [{send! ::mcp/send-to-client ^CompletableFuture cancelled :signal} (deref sender 2000 nil)
              started? (when send!
                         (send! "{\"n\":1}")
                         (let [s (deref write-started 2000 ::timeout)] (send! "{\"n\":2}") s))
              _ (when-let [cancel! (deref registered 2000 nil)] (cancel! "Disconnected"))
              during [(realized? closed) (.isDone cancelled)]]
          (.countDown release-write)
          (let [snapshot {:started? started? :during during
                          :closed? (deref closed 2000 ::timeout) :body (deref writing 2000 ::timeout)
                          :reason (deref cancelled 2000 ::timeout) :dispatch-done? (.isDone pending)}]
            (.complete pending "late result")
            (is (= {:started? true :during [false false] :closed? true :body :returned
                    :reason "Disconnected" :dispatch-done? false :output "data: {\"n\":1}\n\n"}
                   (assoc snapshot :output (.toString ^ByteArrayOutputStream os "UTF-8"))))))
        (finally (.countDown release-write) (.complete pending nil))))))

(deftest registered-cancel-aborts-sse-before-handler-callback-test
  (let [pending (CompletableFuture.)
        events (atom [])
        os (baos {:on-close #(swap! events conj :os-closed)})
        {:keys [registered response]}
        (make-cancel-sse (fn [request _]
                           (let [mb (::mcp/outbound-mailbox request)
                                 ^CompletableFuture fut (:signal request)]
                             (.thenAccept fut #(swap! events conj [:handler-callback % (mailbox/open? mb)])))
                           pending)
                         {:sync? false})]
    (try
      (ring/write-body-to-stream (:body response) nil os)
      ((deref registered 2000 nil) "Disconnected")
      (is (= [:os-closed [:handler-callback "Disconnected" false]] @events))
      (finally (.complete pending nil)))))

(deftest sse-cleanup-failure-test
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (let [failure (IOException. "Could not cancel keep-alive timer")
            timer (reify ScheduledFuture (cancel [_ _] (throw failure)))
            closes (atom 0)
            os (baos {:on-close #(swap! closes inc)})
            response {:jsonrpc "2.0" :id 7 :result {:ok true}}
            pending (when-not sync? (CompletableFuture.))
            body (sse/sse-resp-body
                  {:request (sse-request 7 {:scheduled-executor (timer-scheduler timer)})
                   :dispatch (constantly (or pending response))
                   :serde (json/serde {}) :sync? sync? :keep-alive-ms 10})]
        (log-test/with-log
          (let [result (ring/write-body-to-stream body nil os)]
            (when pending (.complete pending response))
            (is (= {:result nil :closes 1 :events [response] :logged [:error]}
                   {:result result :closes @closes :events (sse-events os)
                    :logged (into [] (comp (filter #(identical? failure (:throwable %))) (map :level))
                                  (log-test/the-log))}))))))))

(deftest default-scheduler-removes-cancelled-tasks-test
  (is (.getRemoveOnCancelPolicy ^ScheduledThreadPoolExecutor (background/scheduler nil))))

(deftest stream-completion-cancels-keep-alive-test
  (let [exec (ScheduledThreadPoolExecutor. 1)
        response (CompletableFuture.)]
    (try
      (let [body (sse/sse-resp-body
                  {:request (sse-request 1 (test-in/test-server {:scheduled-executor exec}))
                   :dispatch (constantly response)
                   :serde (json/serde {}) :sync? false :keep-alive-ms 60000})]
        (ring/write-body-to-stream body nil (ByteArrayOutputStream.))
        (let [^ScheduledFuture timer (.peek (.getQueue exec))]
          (.complete response {:jsonrpc "2.0" :id 1 :result {:ok true}})
          (is (thrown? CancellationException (.get timer 2 TimeUnit/SECONDS)))))
      (finally (.shutdownNow exec)))))

(deftest write-sse-frame-encoding-test
  (are [msg expected-str expected-flushes]
       (let [flushes (atom 0)
             os (baos {:on-flush (fn [_] (swap! flushes inc))})]
         (#'sse/write-sse-frame! os msg)
         (= {:body expected-str :flushes expected-flushes}
            {:body (.toString ^ByteArrayOutputStream os "UTF-8") :flushes @flushes}))
    nil "" 0
    [] "" 0
    mailbox/idle-item ":\n\n" 1
    "{\"ok\":true}" "data: {\"ok\":true}\n\n" 1
    "{\r\n\"text\":\"a\\nb\"\r}" "data: {  \"text\":\"a\\nb\" }\n\n" 1
    "{\"text\":\"čšž 日本語 🚀\"}" "data: {\"text\":\"čšž 日本語 🚀\"}\n\n" 1
    ["{\"n\":1}" "{\"n\":\"λ\"}"] "data: {\"n\":1}\n\ndata: {\"n\":\"λ\"}\n\n" 1))

(deftest modern-sse-treats-illegal-state-as-expected-disconnect-test
  (doseq [phase [:initial-flush :write]]
    (testing (str "phase " phase)
      (let [dispatched (atom 0)
            cancelled (promise)
            srv (server/create-server
                 {:server-info (server/server-info "Test" "1")
                  ;; Fail the progress write before the handler can claim completion.
                  :outbound-executor nil
                  :serde (json/serde {})
                  :tools [(server/tool "work" (server/obj-schema nil {} [])
                                       (fn [req _]
                                         (swap! dispatched inc)
                                         (.thenAccept (c/cancelled-future req) #(deliver cancelled %))
                                         (c/report-progress req {:progress 1})
                                         "done"))]})
            handler (http/ring-handler srv {:sse-keep-alive nil})
            req {:request-method :post
                 :headers {"content-type" "application/json" "accept" "text/event-stream"
                           "mcp-protocol-version" "2026-07-28"
                           "mcp-method" "tools/call" "mcp-name" "work"}
                 :body (StringReader.
                        (charred/write-json-str {:jsonrpc "2.0" :id 9 :method "tools/call"
                                                 :params {:_meta (assoc (test-in/modern-meta) :progressToken "p1")
                                                          :name "work" :arguments {}}}))}
            resp (handler req)
            os (case phase
                 :initial-flush (baos {:on-flush (fn [_] (throw (IllegalStateException. "AsyncContext closed")))})
                 :write (baos {:on-write (fn [_] (throw (IllegalStateException. "AsyncContext closed")))}))]
        (log-test/with-log
          (ring/write-body-to-stream (:body resp) nil os)
          (is (= {:status 200
                  :dispatched (if (= phase :initial-flush) 0 1)
                  :cancelled (if (= phase :write) "Response stream closed" nil)
                  :error-logs 0}
                 {:status (:status resp)
                  :dispatched @dispatched
                  :cancelled (when (= phase :write) (deref cancelled 1000 ::timeout))
                  :error-logs (count (filter #(= :error (:level %)) (log-test/the-log)))})))))))

(deftest http-strips-request-body-from-transport-meta-test
  (let [register-saw-body? (atom nil)
        handler-saw-body? (atom nil)
        legacy-saw-body? (atom nil)
        srv (server/create-server
             {:server-info (server/server-info "Test" "1")
              :executor nil :outbound-executor nil
              :serde (json/serde {})
              :tools [(server/tool "probe" (server/obj-schema nil {} [])
                                   (fn [req _]
                                     (let [has-body? (contains? (c/transport-meta req) :body)]
                                       (if (contains? (c/transport-meta req) :legacy-flag)
                                         (reset! legacy-saw-body? has-body?)
                                         (reset! handler-saw-body? has-body?)))
                                     "ok"))]})
        handler (http/ring-handler srv {:register-cancel (fn [req _] (reset! register-saw-body? (contains? req :body)))
                                        :sse-keep-alive nil})
        ;; Modern subscription listener
        sub-os (ByteArrayOutputStream.)
        _ (attach-sse! handler (sub-listen-req 1 {:toolsListChanged true}) sub-os)
        listener-has-body? (contains? (c/transport-meta (:request (first (server/subscription-listeners srv)))) :body)
        _ (server/stop-subscriptions srv)
        ;; Modern JSON tool call with register-cancel
        _ (handler {:request-method :post
                    :headers {"content-type" "application/json" "accept" "application/json"
                              "mcp-protocol-version" "2026-07-28"
                              "mcp-method" "tools/call" "mcp-name" "probe"}
                    :body (StringReader.
                           (charred/write-json-str {:jsonrpc "2.0" :id 2 :method "tools/call"
                                                    :params {:_meta (test-in/modern-meta)
                                                             :name "probe" :arguments {}}}))})
        ;; Legacy initialize + tool call
        init-resp (handler {:request-method :post
                            :headers {"content-type" "application/json"
                                      "accept" "application/json, text/event-stream"}
                            :body (StringReader.
                                   (charred/write-json-str {:jsonrpc "2.0" :id 3 :method "initialize"
                                                            :params {:protocolVersion "2025-11-25"
                                                                     :capabilities {}
                                                                     :clientInfo {:name "c" :version "1"}}}))})
        sid (get-in init-resp [:headers "Mcp-Session-Id"])
        _ (handler {:request-method :post
                    :headers {"content-type" "application/json"
                              "accept" "application/json, text/event-stream"
                              "mcp-session-id" sid}
                    :body (StringReader. (charred/write-json-str {:jsonrpc "2.0" :method "notifications/initialized"}))})
        legacy-resp (handler {:request-method :post
                              :legacy-flag true
                              :headers {"content-type" "application/json"
                                        "accept" "application/json, text/event-stream"
                                        "mcp-session-id" sid}
                              :body (StringReader.
                                     (charred/write-json-str {:jsonrpc "2.0" :id 4 :method "tools/call"
                                                              :params {:name "probe" :arguments {}}}))})]
    (ring/write-body-to-stream (:body legacy-resp) nil (ByteArrayOutputStream.))
    (is (= {:listener-has-body? false
            :handler-saw-body? false
            :legacy-saw-body? false
            :register-saw-body? true}
           {:listener-has-body? listener-has-body?
            :handler-saw-body? @handler-saw-body?
            :legacy-saw-body? @legacy-saw-body?
            :register-saw-body? @register-saw-body?}))))

(deftest modern-sse-subscription-close-drops-pending-and-finishes-active-write-test
  (doseq [pending? [false true]]
    (testing (if pending? "ack in flight with a queued notification" "only the ack in flight")
      (with-executor [executor 1]
        (let [srv (server/create-server
                   (cond-> {:server-info (server/server-info "Test" "1") :serde (json/serde {})
                            :executor nil
                            :outbound-executor executor}
                     pending? (assoc :tools [(server/tool "t" (server/obj-schema nil {} []) (constantly "ok"))])))
              handler (http/ring-handler srv {:sse-buffer-size 1 :sse-keep-alive nil})
              ack-started (CountDownLatch. 1)
              release-ack (CountDownLatch. 1)
              closed (promise)
              os (baos {:on-write (fn [_]
                                    (.countDown ack-started)
                                    (.await release-ack 5 TimeUnit/SECONDS))
                        :on-close #(deliver closed true)})]
          (try
            (attach-sse! handler (sub-listen-req 77 {:toolsListChanged true}) os)
            (is (.await ack-started 2 TimeUnit/SECONDS))
            (when pending? (server/notify-list-changed srv :tools))
            (server/close-subscriptions srv (constantly true))
            (is (not (realized? closed)))
            (finally (.countDown release-ack)))
          (is (= true (deref closed 2000 ::timeout)))
          (let [events (sse-events os)]
            (is (= {:event-kinds ["notifications/subscriptions/acknowledged" :response]
                    :final-id 77 :result-type "complete"}
                   {:event-kinds (mapv #(or (:method %) :response) events)
                    :final-id (:id (last events))
                    :result-type (get-in (last events) [:result :resultType])}))))))))
