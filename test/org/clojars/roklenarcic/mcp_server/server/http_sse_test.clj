(ns org.clojars.roklenarcic.mcp-server.server.http-sse-test
  (:require [charred.api :as charred]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture CountDownLatch ExecutionException Executors ScheduledFuture ScheduledThreadPoolExecutor TimeUnit)))

(deftest sender-failure-closes-stream-test
  (let [attempts (atom 0)
        cancellations (atom [])
        failure (IOException. "Write failed")
        os (proxy [ByteArrayOutputStream] []
             (flush []
               (swap! attempts inc)
               (throw failure)))
        {:keys [mailbox send!]} (#'http/make-sse-stream os #(swap! cancellations conj %) nil nil)
        caught (try (send! "first") (catch IOException e e))]
    (is (= {:original-error? true :after-failure nil :keep-alive-after false
            :attempts 1 :cancellations ["Response stream closed"]}
           {:original-error? (identical? failure caught)
            :after-failure (send! "second")
            :keep-alive-after (mailbox/offer-if-idle! mailbox)
            :attempts @attempts :cancellations @cancellations}))))

(deftest sync-sse-finish-blocks-late-writes-test
  (let [os (ByteArrayOutputStream.)
        {:keys [mailbox send! closed]} (#'http/make-sse-stream os (fn [_]) nil nil)]
    (send! "{\"event\":1}")
    (#'http/finish-sse! mailbox (json/serde {}) 3 nil
                        {:jsonrpc "2.0" :id 3 :result {:ok true}} nil)
    @closed
    (send! "{\"event\":2}")
    (is (= {:keep-alive-after false
            :events [{:event 1} {:jsonrpc "2.0" :id 3 :result {:ok true}}]}
           {:keep-alive-after (mailbox/offer-if-idle! mailbox)
            :events (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                          (str/split (.toString os "UTF-8") #"\n\n"))}))))

(deftest sync-sse-on-fail-runs-outside-lock-test
  (let [reentered? (promise)
        stream-atom (atom nil)
        os (proxy [ByteArrayOutputStream] []
             (flush [] (throw (IOException. "Broken pipe"))))
        stream (#'http/make-sse-stream
                os
                (fn [_]
                  ;; Another thread can acquire the mailbox lock and wait for closure.
                  (let [other (future
                                (let [{:keys [mailbox closed]} @stream-atom]
                                  (mailbox/close! mailbox)
                                  @closed))]
                    (deliver reentered? (not= ::timeout (deref other 1000 ::timeout)))))
                nil nil)]
    (reset! stream-atom stream)
    (is (thrown? IOException ((:send! stream) "boom")))
    (is (true? (deref reentered? 1000 ::timeout)))))

(deftest async-sse-stream-ordering-and-late-writes-test
  (let [executor (Executors/newFixedThreadPool 2)]
    (try
      (let [os (ByteArrayOutputStream.)
            {:keys [mailbox send! closed]} (#'http/make-sse-stream os (fn [_]) executor 4)]
        (send! "{\"n\":1}")
        (send! "{\"n\":2}")
        (#'http/finish-sse! mailbox (json/serde {}) 7 nil
                            {:jsonrpc "2.0" :id 7 :result {:done true}} nil)
        ;; Late writes after finish-sse! must be ignored.
        (send! "{\"n\":3}")
        (.get ^CompletableFuture closed 2 TimeUnit/SECONDS)
        (is (= [{:n 1} {:n 2} {:jsonrpc "2.0" :id 7 :result {:done true}}]
               (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                     (str/split (.toString os "UTF-8") #"\n\n")))))
      (finally (.shutdownNow executor)))))

(deftest async-sse-buffer-overflow-cancels-stalled-client-test
  (doseq [direct-offer? [false true]]
    (testing (if direct-offer? "direct mailbox offer" "SSE sender")
      (let [executor (Executors/newSingleThreadExecutor)
            write-entered (CountDownLatch. 1)
            release-write (CountDownLatch. 1)
            closed (promise)
            cancelled (promise)
            os (proxy [ByteArrayOutputStream] []
                 (write [^bytes bs]
                   (.countDown write-entered)
                   (.await release-write 5 TimeUnit/SECONDS)
                   (proxy-super write bs))
                 (close []
                   (deliver closed true)))]
        (try
          (let [{:keys [mailbox send!]} (#'http/make-sse-stream os #(deliver cancelled %) executor 2)]
            ;; The first write is active, the next two fill the buffer, and the fourth overflows it.
            (send! "{\"n\":1}")
            (is (.await write-entered 2 TimeUnit/SECONDS))
            (send! "{\"n\":2}")
            (send! "{\"n\":3}")
            (if direct-offer?
              (mailbox/offer! mailbox (fn [] "{\"n\":4}"))
              (send! "{\"n\":4}"))
            (is (= {:reason "SSE buffer overflow" :closed-during-write? false}
                   {:reason (deref cancelled 2000 ::timeout)
                    :closed-during-write? (realized? closed)}))
            (.countDown release-write)
            (is (true? (deref closed 2000 ::timeout))))
          (finally
            (.countDown release-write)
            (.shutdownNow executor)))))))

(deftest async-sse-keep-alive-does-not-block-on-stalled-stream-test
  (let [executor (Executors/newFixedThreadPool 2)]
    (try
      (let [stalled-entered (CountDownLatch. 1)
            release-stalled (CountDownLatch. 1)
            healthy-pinged (CountDownLatch. 2)
            stalled-os (proxy [ByteArrayOutputStream] []
                         (write [^bytes _]
                           (.countDown stalled-entered)
                           (.await release-stalled 5 TimeUnit/SECONDS)))
            healthy-os (proxy [ByteArrayOutputStream] []
                         (flush []
                           (.countDown healthy-pinged)))
            stalled (#'http/make-sse-stream stalled-os (fn [_]) executor 4)
            healthy (#'http/make-sse-stream healthy-os (fn [_]) executor 4)
            t1 (#'http/start-keep-alive! (:mailbox stalled) 10)
            t2 (#'http/start-keep-alive! (:mailbox healthy) 10)]
        ((:set-keep-alive! stalled) t1)
        ((:set-keep-alive! healthy) t2)
        (try
          (is (.await stalled-entered 2 TimeUnit/SECONDS))
          (is (.await healthy-pinged 2 TimeUnit/SECONDS))
          (finally
            (.countDown release-stalled)
            (mailbox/close! (:mailbox stalled))
            @(:closed stalled)
            (mailbox/close! (:mailbox healthy))
            @(:closed healthy))))
      (finally (.shutdownNow executor)))))

(deftest modern-dispatcher-early-cancel-before-dispatch-test
  (let [called (atom false)
        server-context (atom {})
        session-map {:dispatch (rpc/dispatch {} {"ping" [(fn [& _] (reset! called true) {}) :request]})
                     :serde (json/serde {})}
        parsed {:id 5 :method "ping" :item-type :request :params {}}
        {:keys [dispatch cancel cancelled]} (#'http/modern-dispatcher {} parsed session-map server-context)]
    (cancel "Early disconnect")
    (let [result (dispatch nil)]
      (is (= {:cancelled? true :called? false :result nil :server-context {}}
             {:cancelled? (rpc/cancelled? cancelled) :called? @called :result result :server-context @server-context})))))

(deftest async-sse-stalled-subscriber-does-not-block-add-tool-or-healthy-subscriber-test
  (let [executor (Executors/newFixedThreadPool 2)]
    (try
      (let [template (doto (server/create-server {:server-info (server/server-info "Fanout" "1")
                                                  :serde (json/serde {})})
                       (server/add-resource (server/resource-spec "file:///a" "a" (constantly "x")))
                       (server/add-tool (server/tool "t0" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d")))
            handler (http/ring-handler template
                                       {:sse-executor executor :sse-buffer-size 2 :sse-keep-alive-ms nil})
            listen-req (fn [id]
                         {:request-method :post
                          :headers {"content-type" "application/json"
                                    "accept" "text/event-stream"
                                    "mcp-protocol-version" "2026-07-28"
                                    "mcp-method" "subscriptions/listen"}
                          :body (java.io.StringReader.
                                 (charred/write-json-str
                                  {:jsonrpc "2.0" :id id :method "subscriptions/listen"
                                   :params {:notifications {:toolsListChanged true
                                                            :resourceSubscriptions ["file:///a" "file:///b" "file:///c"]}
                                            :_meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
                                                    "io.modelcontextprotocol/clientCapabilities" {}}}}))})
            stalled-entered (CountDownLatch. 1)
            release-stalled (CountDownLatch. 1)
            stalled-resumed-batch (CountDownLatch. 1)
            stalled-flushes (atom 0)
            stalled-closed (promise)
            healthy-notified (CountDownLatch. 2) ;; ack + first list_changed
            stalled-os (proxy [ByteArrayOutputStream] []
                         (write [^bytes bs]
                           ;; Block on the first write after ack
                           (let [s (String. bs "UTF-8")]
                             (when (and (pos? (.getCount stalled-entered))
                                        (str/includes? s "list_changed"))
                               (.countDown stalled-entered)
                               (.await release-stalled 5 TimeUnit/SECONDS))
                             (proxy-super write bs)))
                         (flush []
                           (when (pos? (.size ^ByteArrayOutputStream this))
                             ;; 1 = ack, 2 = first list_changed, 3 = resumed conflated batch
                             (when (= 3 (swap! stalled-flushes inc))
                               (.countDown stalled-resumed-batch))))
                         (close []
                           (deliver stalled-closed true)))
            healthy-os (proxy [ByteArrayOutputStream] []
                         (flush []
                           (when (pos? (.size ^ByteArrayOutputStream this))
                             (.countDown healthy-notified))))
            resp1 (promise)
            resp2 (promise)]
        (handler (listen-req 1) #(deliver resp1 %) #(deliver resp1 %))
        (handler (listen-req 2) #(deliver resp2 %) #(deliver resp2 %))
        (ring/write-body-to-stream (:body (deref resp1 2000 nil)) nil stalled-os)
        (ring/write-body-to-stream (:body (deref resp2 2000 nil)) nil healthy-os)
        (let [add-tool! (fn [n]
                          (server/add-tool template (server/tool (str "t" n) (server/obj-schema nil {} []) (fn [_ _] "x") :description "d")))]
          (add-tool! 1)
          (is (.await stalled-entered 2 TimeUnit/SECONDS))
          (is (.await healthy-notified 2 TimeUnit/SECONDS))
          ;; Repeated list_changed notifications and distinct subscribed URI bursts exceeding
          ;; :sse-buffer-size conflate in the listener's pending map without blocking or overflowing.
          (let [burst (future
                        (add-tool! 2) (add-tool! 3) (add-tool! 4)
                        (server/notify-resource-changed template "file:///a")
                        (server/notify-resource-changed template "file:///b")
                        (server/notify-resource-changed template "file:///c")
                        :done)]
            (is (= {:burst :done :still-open? true}
                   {:burst (deref burst 2000 ::blocked)
                    :still-open? (not (realized? stalled-closed))}))
            (.countDown release-stalled)
            (is (.await stalled-resumed-batch 2 TimeUnit/SECONDS))
            (let [events (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                               (remove str/blank? (str/split (.toString stalled-os "UTF-8") #"\n\n")))]
              (is (= {:still-open? true
                      :events [["notifications/subscriptions/acknowledged" nil]
                               ["notifications/tools/list_changed" nil]
                               ["notifications/tools/list_changed" nil]
                               ["notifications/resources/updated" "file:///a"]
                               ["notifications/resources/updated" "file:///b"]
                               ["notifications/resources/updated" "file:///c"]]}
                     {:still-open? (not (realized? stalled-closed))
                      :events (mapv (juxt :method #(get-in % [:params :uri])) events)}))))
          (server/stop-subscriptions template)
          (is (true? (deref stalled-closed 2000 ::timeout)))))
      (finally (.shutdownNow executor)))))

(deftest sse-subscription-batches-pending-events-into-single-flush-test
  (let [executor (Executors/newSingleThreadExecutor)
        serde (json/serde {})
        template (server/create-server {:server-info (server/server-info "S" "1")
                                        :serde serde})]
    (try
      (server/add-resource template (server/resource-spec "file:///a" "a" (constantly "x")))
      (server/add-tool template (server/tool "t0" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
      (let [handler (http/ring-handler template
                                       {:sse-keep-alive-ms nil
                                        :sse-executor executor
                                        :sse-buffer-size 8})
            ack-entered (CountDownLatch. 1)
            release-ack (CountDownLatch. 1)
            batch-flushed (CountDownLatch. 1)
            flushes (atom 0)
            os (proxy [ByteArrayOutputStream] []
                 (write [^bytes bs]
                   (when (str/includes? (String. bs "UTF-8") "acknowledged")
                     (.countDown ack-entered)
                     (.await release-ack 5 TimeUnit/SECONDS))
                   (proxy-super write bs))
                 (flush []
                   (when (pos? (.size ^ByteArrayOutputStream this))
                     (when (= 2 (swap! flushes inc))
                       (.countDown batch-flushed)))))
            resp (promise)
            req {:request-method :post
                 :headers {"content-type" "application/json"
                           "accept" "text/event-stream"
                           "mcp-protocol-version" "2026-07-28"
                           "mcp-method" "subscriptions/listen"}
                 :body (ByteArrayInputStream.
                        (.getBytes
                         (ser/serialize
                          serde
                          {:jsonrpc "2.0" :id 1 :method "subscriptions/listen"
                           :params {:_meta {era/meta-protocol-version "2026-07-28"
                                            era/meta-client-capabilities {}}
                                    :notifications {:toolsListChanged true
                                                    :resourceSubscriptions ["file:///a" "file:///b"]}}})
                         "UTF-8"))}]
        (handler req #(deliver resp %) #(deliver resp %))
        (ring/write-body-to-stream (:body (deref resp 2000 nil)) nil os)
        (is (.await ack-entered 2 TimeUnit/SECONDS))
        ;; While ack write is in flight, queue 3 distinct events (+ 1 duplicate).
        (server/notify-resource-changed template "file:///a")
        (server/notify-resource-changed template "file:///b")
        (server/notify-resource-changed template "file:///a")
        (server/notify-list-changed template :tools)
        (.countDown release-ack)
        (is (.await batch-flushed 2 TimeUnit/SECONDS))
        ;; All 3 conflated events must have been written in a single flush (1 for ack + 1 for batch = 2).
        (let [flushes-after-batch @flushes
              events (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                           (remove str/blank? (str/split (.toString os "UTF-8") #"\n\n")))]
          (server/stop-subscriptions template)
          (is (= {:flushes 2
                  :methods ["notifications/subscriptions/acknowledged"
                            "notifications/resources/updated"
                            "notifications/resources/updated"
                            "notifications/tools/list_changed"]}
                 {:flushes flushes-after-batch
                  :methods (mapv :method events)}))))
      (finally (.shutdownNow executor)))))

(deftest streaming-dispatch-on-attachment-test
  (let [calls (atom [])
        os (ByteArrayOutputStream.)
        thread (Thread/currentThread)
        response (#'http/streaming-response
                  (fn [send! _]
                    (swap! calls conj (identical? thread (Thread/currentThread)))
                    (send! "{\"notification\":true}")
                    {:jsonrpc "2.0" :id 3 :result {}})
                  (fn [_]) nil 3 (json/serde {}) true 0)]
    (is (= [] @calls))
    (ring/write-body-to-stream (:body response) nil os)
    (is (= {:calls [true] :events [{:notification true}
                                   {:jsonrpc "2.0" :id 3 :result {}}]}
           {:calls @calls
            :events (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                          (str/split (.toString os "UTF-8") #"\n\n"))}))))

(deftest keep-alive-failure-stops-task-test
  (let [attempts (atom 0)
        cancellations (atom [])
        failure (IOException. "Keep-alive write failed")
        os (proxy [ByteArrayOutputStream] []
             (flush []
               (swap! attempts inc)
               (throw failure)))
        {:keys [mailbox]} (#'http/make-sse-stream os #(swap! cancellations conj %) nil nil)
        ;; Leave the timer unregistered so its thrown error is observable through get.
        task (#'http/start-keep-alive! mailbox 1)]
    (try
      (let [caught (try (.get ^ScheduledFuture task 2 TimeUnit/SECONDS)
                        (catch ExecutionException e (.getCause e)))]
        (is (= {:original-error? true :attempts 1 :cancellations ["SSE keep-alive failed"] :done? true}
               {:original-error? (identical? failure caught)
                :attempts @attempts :cancellations @cancellations
                :done? (.isDone ^ScheduledFuture task)})))
      (finally (.cancel ^ScheduledFuture task false)))))

(deftest error-response-transport-failure-test
  (let [writes (atom 0)
        closed (atom false)
        os (proxy [ByteArrayOutputStream] []
             (write [bytes]
               (swap! writes inc)
               (throw (IOException. "Write failed")))
             (close [] (reset! closed true)))
        body (#'http/sse-resp-body
              {:dispatch (fn [_ _] (throw (ex-info "Processing failed" {})))
               :cancel (fn [_]) :id 9 :serde (json/serde {}) :sync? false})]
    (ring/write-body-to-stream body nil os)
    (is (= {:writes 1 :closed true} {:writes @writes :closed @closed}))))

(deftest sse-cancel-before-dispatch-test
  (doseq [timing [:before-attachment :during-flush]]
    (let [cancelled (CompletableFuture.)
          events (atom [])
          os (proxy [ByteArrayOutputStream] []
               (flush []
                 (swap! events conj :flush-started)
                 (.complete cancelled "Disconnected")
                 (swap! events conj :flush-finished))
               (close [] (swap! events conj :closed)))
          body (#'http/sse-resp-body
                {:dispatch (fn [_ _] (swap! events conj :dispatched))
                 :cancelled cancelled :id 7 :sync? true :keep-alive-ms 10})]
      (when (= timing :before-attachment)
        (.complete cancelled "Disconnected"))
      (with-redefs-fn {#'http/start-keep-alive! (fn [_ _] (swap! events conj :timer-started) nil)}
        #(ring/write-body-to-stream body nil os))
      (is (= (if (= timing :during-flush) [:flush-started :flush-finished :closed] [:closed])
             @events)))))

(deftest final-rpc-conversion-failure-test
  (let [context (atom {})
        real rpc/make-response
        failed? (atom false)]
    (with-redefs [rpc/make-response (fn [resp id]
                                      (if (compare-and-set! failed? false true)
                                        (throw (ex-info "Conversion failed" {}))
                                        (real resp id)))]
      (let [result (rpc/handle-parsed
                    {:id 12 :method "test" :item-type :request :params {}}
                    {"test" [(fn [& _] (CompletableFuture/completedFuture {})) :request]}
                    context {})]
        (is (= {:jsonrpc "2.0" :id 12
                :error {:code -32603 :message "Internal server error"}}
               @result))))))

(deftest async-ring-error-callback-test
  (doseq [already-failed? [false true]]
    (let [failure (ex-info "Response preparation failed" {})
          result (CompletableFuture.)
          callbacks (atom [])
          handler (http/ring-handler (atom {}))]
      (when already-failed? (.completeExceptionally result failure))
      (with-redefs [http/handle-common (fn [& _] result)]
        (handler {} #(swap! callbacks conj [:respond %])
                 #(swap! callbacks conj [:raise %])))
      (when-not already-failed? (.completeExceptionally result failure))
      (is (= [[:raise failure]]
             (mapv (fn [[kind error]] [kind (or (.getCause ^Throwable error) error)])
                   @callbacks))))))

(deftest sse-completion-cleanup-test
  (doseq [sync? [false true]
          outcome [:success :failed-future :throw :serialization :initial-flush]]
    (testing (str {:sync sync? :outcome outcome})
      (let [closed (promise)
            stopped (atom 0)
            dispatched (atom 0)
            cancelled (atom 0)
            result (CompletableFuture.)
            timer (reify ScheduledFuture
                    (cancel [_ _] (swap! stopped inc) true))
            os (proxy [ByteArrayOutputStream] []
                 (flush [] (when (= outcome :initial-flush) (throw (IOException. "Disconnected"))))
                 (close [] (deliver closed true)))
            body (#'http/sse-resp-body
                  {:dispatch (fn [_ _]
                               (swap! dispatched inc)
                               (if (= outcome :throw) (throw (ex-info "Dispatch failed" {})) result))
                   :id 7
                   :cancel (fn [_] (swap! cancelled inc))
                   :serde (if (= outcome :serialization)
                            (reify ser/Serializer
                              (serialize [_ response]
                                (if (:error response)
                                  (ser/serialize (json/serde {}) response)
                                  (throw (ex-info "Serialization failed" {}))))
                              (deserialize [_ _]))
                            (json/serde {}))
                   :sync? sync? :keep-alive-ms 10})
            run (fn [] (ring/write-body-to-stream body nil os) nil)]
        (with-redefs-fn {#'http/start-keep-alive! (fn [_ _] timer)}
          (fn []
            (let [writing (future (run))]
              (case outcome
                :success (.complete result {:ok true})
                :failed-future (.completeExceptionally result (ex-info "Async failure" {}))
                :serialization (.complete result {:value (Object.)})
                nil)
              (is (= {:closed true :finished nil
                      :timer-stopped (if (= outcome :initial-flush) 0 1)
                      :dispatched (if (= outcome :initial-flush) 0 1)
                      :cancelled (if (= :initial-flush outcome) 1 0)
                      :error-response (when (#{:throw :failed-future :serialization} outcome)
                                        {:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}})}
                     {:closed (deref closed 2000 ::timeout)
                      :finished (deref writing 2000 ::timeout)
                      :timer-stopped @stopped :dispatched @dispatched :cancelled @cancelled
                      :error-response (when (#{:throw :failed-future :serialization} outcome)
                                        (charred/read-json (subs (.toString os "UTF-8") 6) :key-fn keyword))})))))))))

(deftest sync-sse-returns-after-write-failure-with-dispatch-pending-test
  (let [pending (CompletableFuture.)
        sender (promise)
        closed (promise)
        cancelled (promise)
        failure (IOException. "Disconnected")
        os (proxy [ByteArrayOutputStream] []
             (write [^bytes _] (throw failure))
             (close [] (deliver closed true)))
        body (#'http/sse-resp-body
              {:dispatch (fn [send! _]
                           (deliver sender send!)
                           pending)
               :cancel #(deliver cancelled %)
               :id 7 :serde (json/serde {}) :sync? true})
        writing (future
                  (ring/write-body-to-stream body nil os)
                  :returned)]
    (try
      (let [caught (when-let [send! (deref sender 2000 nil)]
                     (try (send! "{}") (catch IOException e e)))]
        (is (= {:threw? true :closed? true :reason "Response stream closed"
                :body :returned :dispatch-done? false}
               {:threw? (identical? failure caught)
                :closed? (deref closed 2000 ::timeout)
                :reason (deref cancelled 2000 ::timeout)
                :body (deref writing 2000 ::timeout)
                :dispatch-done? (.isDone pending)})))
      (finally (.complete pending nil)))))

(deftest registered-cancel-aborts-sse-with-dispatch-pending-test
  (let [executor (Executors/newSingleThreadExecutor)
        pending (CompletableFuture.)
        registered (promise)
        sender (promise)
        write-started (promise)
        release-write (CountDownLatch. 1)
        closed (promise)
        os (proxy [ByteArrayOutputStream] []
             (write [^bytes bytes]
               (deliver write-started true)
               (.await release-write 5 TimeUnit/SECONDS)
               (proxy-super write bytes))
             (close [] (deliver closed true)))
        handler (fn [_ req-meta _]
                  (deliver sender (::mcp/send-to-client req-meta))
                  pending)
        session-map {:dispatch (rpc/dispatch {} {"test" [handler :request]})
                     ::mcp/register-cancel (fn [_ cancel] (deliver registered cancel))}
        parsed {:id 7 :method "test" :item-type :request :params {}}
        {:keys [dispatch cancel ^CompletableFuture cancelled]} (#'http/modern-dispatcher {} parsed session-map (atom {}))
        response (#'http/streaming-response dispatch cancel cancelled 7 (json/serde {}) true 0 executor 4)
        writing (future
                  (ring/write-body-to-stream (:body response) nil os)
                  :returned)]
    (try
      (when-let [send! (deref sender 2000 nil)]
        (send! "{\"n\":1}")
        (is (true? (deref write-started 2000 ::timeout)))
        (send! "{\"n\":2}"))
      (when-let [cancel! (deref registered 2000 nil)]
        (cancel! "Disconnected"))
      (let [closed-during-write? (realized? closed)]
        (.countDown release-write)
        (is (= {:closed-during-write? false :closed? true :body :returned
                :reason "Disconnected" :dispatch-done? false}
               {:closed-during-write? closed-during-write?
                :closed? (deref closed 2000 ::timeout)
                :body (deref writing 2000 ::timeout)
                :reason (.getNow cancelled nil)
                :dispatch-done? (.isDone pending)})))
      (.complete pending "late result")
      (is (= "data: {\"n\":1}\n\n" (.toString os "UTF-8")))
      (finally
        (.countDown release-write)
        (.complete pending nil)
        (.shutdownNow executor)))))

(deftest registered-cancel-aborts-sse-before-handler-callback-test
  (let [pending (CompletableFuture.)
        registered (promise)
        events (atom [])
        os (proxy [ByteArrayOutputStream] []
             (close [] (swap! events conj :os-closed)))
        handler (fn [_ req-meta _]
                  (let [mb (::mcp/outbound-mailbox req-meta)
                        ^CompletableFuture fut (::mcp/cancelled-future req-meta)]
                    (.thenAccept fut (fn [reason]
                                       (swap! events conj [:handler-callback reason (mailbox/open? mb)]))))
                  pending)
        session-map {:dispatch (rpc/dispatch {} {"test" [handler :request]})
                     ::mcp/register-cancel (fn [_ cancel] (deliver registered cancel))}
        parsed {:id 7 :method "test" :item-type :request :params {}}
        {:keys [dispatch cancel cancelled]} (#'http/modern-dispatcher {} parsed session-map (atom {}))
        response (#'http/streaming-response dispatch cancel cancelled 7 (json/serde {}) false 0)]
    (try
      (ring/write-body-to-stream (:body response) nil os)
      ((deref registered 2000 nil) "Disconnected")
      (is (= [:os-closed [:handler-callback "Disconnected" false]]
             @events))
      (finally (.complete pending nil)))))

(deftest sse-cleanup-failure-test
  (doseq [sync? [true false]]
    (testing (str "sync? " sync?)
      (let [failure (IOException. "Could not cancel keep-alive timer")
            timer (reify ScheduledFuture (cancel [_ _] (throw failure)))
            closes (atom 0)
            os (proxy [ByteArrayOutputStream] [] (close [] (swap! closes inc)))
            response {:jsonrpc "2.0" :id 7 :result {:ok true}}
            pending (when-not sync? (CompletableFuture.))
            body (#'http/sse-resp-body
                  {:dispatch (fn [_ _] (or pending response))
                   :id 7 :cancel (fn [_]) :serde (json/serde {})
                   :sync? sync? :keep-alive-ms 10})]
        (log-test/with-log
          (let [result (with-redefs-fn {#'http/start-keep-alive! (fn [_ _] timer)}
                         #(ring/write-body-to-stream body nil os))]
            (when pending (.complete pending response))
            (is (= {:result nil
                    :closes 1
                    :events [response]
                    :logged [:error]}
                   {:result result
                    :closes @closes
                    :events (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                                  (str/split (.toString os "UTF-8") #"\n\n"))
                    :logged (into [] (comp (filter #(identical? failure (:throwable %))) (map :level))
                                  (log-test/the-log))}))))))))

(deftest keep-alive-scheduler-removes-cancelled-tasks-test
  (let [^ScheduledThreadPoolExecutor exec @@#'http/scheduler
        before (.size (.getQueue exec))
        body (#'http/sse-resp-body
              {:dispatch (fn [_ _] {:jsonrpc "2.0" :id 1 :result {:ok true}})
               :id 1 :cancel (fn [_]) :serde (json/serde {})
               :sync? true :keep-alive-ms 60000})]
    (dotimes [_ 5]
      (ring/write-body-to-stream body nil (ByteArrayOutputStream.)))
    (is (= {:remove-on-cancel? true
            :queue-delta 0}
           {:remove-on-cancel? (.getRemoveOnCancelPolicy exec)
            :queue-delta (- (.size (.getQueue exec)) before)}))))

(deftest write-sse-frame-encoding-test
  (are [msg expected-str expected-flushes]
       (let [flushes (atom 0)
             os (proxy [ByteArrayOutputStream] []
                  (flush [] (swap! flushes inc)))]
         (#'http/write-sse-frame! os msg)
         (= {:body expected-str :flushes expected-flushes}
            {:body (.toString os "UTF-8") :flushes @flushes}))
    nil "" 0
    [] "" 0
    mailbox/idle-item ":\n\n" 1
    "{\"ok\":true}" "data: {\"ok\":true}\n\n" 1
    "{\"text\":\"čšž 日本語 🚀\"}" "data: {\"text\":\"čšž 日本語 🚀\"}\n\n" 1
    ["{\"n\":1}" "{\"n\":\"λ\"}"] "data: {\"n\":1}\n\ndata: {\"n\":\"λ\"}\n\n" 1))
