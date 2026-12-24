(ns org.clojars.roklenarcic.mcp-server.server.sse-test
  (:require [clojure.test :refer :all]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.sse-fixtures :refer [attach-get! get-os post-outputs session-sender start-post!]]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayOutputStream IOException)
           (java.util.concurrent Executor LinkedBlockingDeque TimeUnit)))

;; --- helpers ---------------------------------------------------------------

(defn- streamable-session
  "Builds a fresh StreamableSession for testing."
  ([] (streamable-session 16 16))
  ([q-capacity replay-capacity]
   (sse/make-streamable-session (atom {})
                                {:capacity q-capacity
                                 :replay-cap replay-capacity
                                 :sse-retention 60})))

(defn- events [q]
  (mapv (juxt first peek) q))

(defn- os-text [os]
  (when (instance? ByteArrayOutputStream os)
    (.toString ^ByteArrayOutputStream os "UTF-8")))

(deftest get-delivery-test
  (let [ss (streamable-session 16 2)
        send! (session-sender ss)
        os (ByteArrayOutputStream.)]
    (run! send! ["first" "second"])
    (attach-get! ss os)
    (send! "{\r\n\"text\":\"a\\nb\"\n}")
    (is (= ["id: 1\ndata: first\n\nid: 2\ndata: second\n\nid: 3\ndata: {  \"text\":\"a\\nb\" }\n\n"
            [] [[2 "second"] [3 "{\r\n\"text\":\"a\\nb\"\n}"]]]
           [(os-text os) (events (:q ss)) (events (:replay-buffer ss))]))))

(deftest failed-backlog-drain-test
  (testing "Only attempted events move into replay; reentrant sends follow the remaining backlog"
    (are [fail-after expected]
         (let [ss (streamable-session)
               send! (session-sender ss)
               os (test-in/failing-os {:fail-after fail-after :flush-error nil
                                       :write-error #(do (send! "tail") (IOException. "broken"))})]
           (run! send! ["a" "b" "c" "d"])
           (attach-get! ss os)
           (= expected [(get-os ss) (events (:replay-buffer ss)) (events (:q ss))]))
      0 [nil [[1 "a"]] [[2 "b"] [3 "c"] [4 "d"] [5 "tail"]]]
      2 [nil [[1 "a"] [2 "b"] [3 "c"]] [[4 "d"] [5 "tail"]]]))
  (testing "Flush failure leaves the entire attempted batch in replay"
    (let [ss (streamable-session)
          os (proxy [ByteArrayOutputStream] []
               (flush [] (when (pos? (.size this)) (throw (IOException. "flush failed")))))]
      (run! (session-sender ss) ["a" "b"])
      (attach-get! ss os)
      (is (= [nil [] [[1 "a"] [2 "b"]]]
             [(get-os ss) (events (:q ss)) (events (:replay-buffer ss))])))))

(deftest replay-events-test
  (are [buffered last-event-id os-fn expected]
       (let [ss (streamable-session)
             replay (:replay-buffer ss)
             os (os-fn)]
         (run! (session-sender ss) buffered)
         (ring/write-body-to-stream (sse/get-resp ss true nil) nil (ByteArrayOutputStream.))
         (ring/write-body-to-stream (sse/get-resp ss false last-event-id) nil os)
         (= expected {:attached? (some? (get-os ss))
                      :out (os-text os)
                      :replay-size (count replay)}))
    ["a" "b" "c"] 1   #(ByteArrayOutputStream.) {:attached? true :out "id: 2\ndata: b\n\nid: 3\ndata: c\n\n" :replay-size 3}
    ["a" "b"]     5   #(ByteArrayOutputStream.) {:attached? true :out "" :replay-size 2}
    ["a"]         nil #(ByteArrayOutputStream.) {:attached? true :out "" :replay-size 1}
    ["a" "b"]     0   #(test-in/failing-os {:flush-error nil}) {:attached? false :out nil :replay-size 2}))

;; --- send-to-client-fn basics ----------------------------------------------

(deftest send-to-client-fn-basics-test
  (testing "assigns monotonic event ids when queued"
    (let [ss (streamable-session)
          send! (session-sender ss)]
      (run! send! [nil "a" "b" "c"])
      (is (= [[1 "a"] [2 "b"] [3 "c"]] (events (:q ss))))))

  (testing "drops oldest entry when bounded queue is full"
    (let [ss (streamable-session 2 16)
          send! (session-sender ss)]
      (run! send! ["a" "b" "c"])
      (is (= [[2 "b"] [3 "c"]] (events (:q ss))))))

  (testing "writes immediately to attached GET stream and appends to replay buffer"
    (let [ss (streamable-session)
          os (ByteArrayOutputStream.)
          _ (attach-get! ss os)
          send! (session-sender ss)]
      (send! "live")
      (is (= {:q [] :out "id: 1\ndata: live\n\n" :replay [[1 "live"]]}
             {:q (events (:q ss))
              :out (os-text os)
              :replay (events (:replay-buffer ss))})))))

(deftest event-retention-uses-elapsed-time-test
  (let [ss (streamable-session)
        q (:q ss)
        replay (:replay-buffer ss)
        send! (session-sender ss)
        initial-stream (ByteArrayOutputStream.)
        reconnect-stream (ByteArrayOutputStream.)
        now-ns (atom 0)
        retention-ns (.toNanos TimeUnit/SECONDS 60)]
    (with-redefs [sse/mono-ns (fn ^long [] @now-ns)]
      (send! "replay")
      (ring/write-body-to-stream (sse/get-resp ss true nil) nil initial-stream)
      (send! "queued")
      (reset! now-ns retention-ns)
      (send! "fresh")
      (let [at-boundary [(events q) (events replay)]]
        (swap! now-ns inc)
        (ring/write-body-to-stream (sse/get-resp ss true 0) nil reconnect-stream)
        (is (= {:at-boundary [[[2 "queued"] [3 "fresh"]] [[1 "replay"]]]
                :out "id: 3\ndata: fresh\n\n"
                :replay [[3 "fresh"]]}
               {:at-boundary at-boundary
                :out (os-text reconnect-stream)
                :replay (events replay)}))))))

;; --- send-to-client-fn routing priority ------------------------------------

(defn- make-test-os [kind]
  (case kind
    :ok (ByteArrayOutputStream.)
    :fail (test-in/failing-os {:flush-error nil})))

(defn- run-routing [{:keys [get? posts preferred deregister?]}]
  (let [ss (streamable-session)
        get-os (when get? (make-test-os get?))
        post-oses (into {} (map (fn [[k kind]] [k (make-test-os kind)])) posts)
        os->label (into {} (map (fn [[k v]] [v k])) post-oses)
        _ (when get-os (attach-get! ss get-os))
        attached (update-vals post-oses #(start-post! ss %))
        {:keys [send! finish!]} (get attached preferred {:send! (session-sender ss)})]
    (when deregister? (finish! nil))
    (send! "msg")
    {:get (os-text get-os)
     :posts (into {} (keep (fn [[k os]] (when-let [t (os-text os)] [k t]))) post-oses)
     :registered (into #{} (map os->label) (post-outputs ss))
     :q (events (:q ss))
     :replay (events (:replay-buffer ss))}))

(deftest send-to-client-routing-test
  (let [get-frame "id: 1\ndata: msg\n\n"
        post-frame "data: msg\n\n"]
    (are [scenario expected] (= expected (run-routing scenario))
      ;; GET beats a fallback POST
      {:get? :ok :posts {:p :ok}}
      {:get get-frame :posts {:p ""} :registered #{:p} :q [] :replay [[1 "msg"]]}

      ;; POST fallback (ephemeral: no queue, no replay)
      {:posts {:p :ok}}
      {:get nil :posts {:p post-frame} :registered #{:p} :q [] :replay []}

      ;; Failing fallback POST deregisters and queues
      {:posts {:p :fail}}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; No streams -> queue
      {}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; Preferred POST beats GET
      {:get? :ok :posts {:b :ok} :preferred :b}
      {:get "" :posts {:b post-frame} :registered #{:b} :q [] :replay []}

      ;; Preferred POST beats sibling POST without GET
      {:posts {:b :ok :s :ok} :preferred :b}
      {:get nil :posts {:b post-frame :s ""} :registered #{:b :s} :q [] :replay []}

      ;; Preferred POST failure falls through to GET
      {:get? :ok :posts {:b :fail} :preferred :b}
      {:get get-frame :posts {} :registered #{} :q [] :replay [[1 "msg"]]}

      ;; Preferred POST failure falls through to sibling POST
      {:posts {:b :fail :s :ok} :preferred :b}
      {:get nil :posts {:s post-frame} :registered #{:s} :q [] :replay []}

      ;; Preferred + sibling POSTs all fail -> queue
      {:posts {:b :fail :s :fail} :preferred :b}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; Multiple failing fallback POSTs all deregister -> queue
      {:posts {:p1 :fail :p2 :fail}}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; Sole preferred POST delivers directly without queue/replay
      {:posts {:b :ok} :preferred :b}
      {:get nil :posts {:b post-frame} :registered #{:b} :q [] :replay []}

      ;; Already-deregistered preferred POST is ignored in favor of GET
      {:get? :ok :posts {:b :ok} :preferred :b :deregister? true}
      {:get get-frame :posts {:b ""} :registered #{} :q [] :replay [[1 "msg"]]})

    (testing "multiple healthy fallback POST streams short-circuit after delivering to one"
      (let [{:keys [posts registered]} (run-routing {:posts {:p1 :ok :p2 :ok}})]
        (is (= {:delivered #{"" post-frame} :registered #{:p1 :p2}}
               {:delivered (set (vals posts)) :registered registered}))))))

(defn- with-stalled-write [send! f]
  (let [entered (promise)
        release (promise)
        os (proxy [ByteArrayOutputStream] []
             (write [bytes]
               (when (deliver entered true)
                 (deref release 5000 nil))
               (proxy-super write bytes)))
        writer (future (send! os) :done)]
    (try
      (is (= true (deref entered 2000 :timeout)))
      (f os)
      (finally
        (deliver release true)
        (is (= :done (deref writer 2000 :timeout)))))))

(deftest reconnect-during-get-backlog-drain-test
  (let [ss (streamable-session)
        fresh (ByteArrayOutputStream.)]
    (run! (session-sender ss) ["first" "second" "third"])
    ;; Reconnect without a replay cursor while the first write is in flight.
    (let [old (with-stalled-write #(attach-get! ss %)
                (fn [os]
                  (attach-get! ss fresh)
                  os))]
      (is (= ["id: 1\ndata: first\n\n"
              "id: 2\ndata: second\n\nid: 3\ndata: third\n\n"]
             [(os-text old) (os-text fresh)])))))

(deftest reconnect-during-get-replay-test
  (let [ss (streamable-session)
        fresh (ByteArrayOutputStream.)
        replay! #(ring/write-body-to-stream (sse/get-resp ss false %1) nil %2)]
    (run! (session-sender ss) ["first" "second" "third"])
    (attach-get! ss (ByteArrayOutputStream.))
    (let [old (with-stalled-write #(replay! 0 %)
                (fn [os]
                  (replay! 1 fresh)
                  os))]
      (is (= ["id: 1\ndata: first\n\n"
              "id: 2\ndata: second\n\nid: 3\ndata: third\n\n"]
             [(os-text old) (os-text fresh)])))))

(deftest stalled-get-queues-post-writes-without-blocking-producers-test
  (let [ss (streamable-session)
        post (ByteArrayOutputStream.)
        {:keys [send! finish!]} (start-post! ss post)]
    (with-stalled-write
      (fn [os]
        (attach-get! ss os)
        ((session-sender ss) "live"))
      (fn [_]
        (let [response (future
                         (send! "progress")
                         (finish! "result")
                         (os-text post))]
          (is (= "" (deref response 2000 :timeout))))))
    (is (= "data: progress\n\ndata: result\n\n" (os-text post)))))

(deftest stalled-post-queues-other-stream-writes-and-routes-at-drain-time-test
  (let [ss (streamable-session)
        get-os (ByteArrayOutputStream.)
        sibling (ByteArrayOutputStream.)]
    (with-stalled-write
      (fn [os]
        ((:send! (start-post! ss os)) "slow"))
      (fn [_]
        (let [{:keys [finish!]} (start-post! ss sibling)
              other-writes (future
                             ((session-sender ss) "fallback")
                             (finish! "result")
                             (attach-get! ss get-os)
                             ((session-sender ss) "live")
                             [(os-text sibling) (os-text get-os)])]
          (is (= ["" ""] (deref other-writes 2000 :timeout))))))
    (is (= ["data: result\n\n" "id: 1\ndata: fallback\n\nid: 2\ndata: live\n\n"]
           [(os-text sibling) (os-text get-os)]))))

(deftest busy-only-post-drains-fallback-before-final-response-test
  (let [ss (streamable-session)
        finish (promise)
        post (with-stalled-write
               (fn [os]
                 (let [{:keys [send! finish!]} (start-post! ss os)]
                   (deliver finish finish!)
                   (send! "slow")))
               (fn [os]
                 (let [sending (future
                                 (run! (session-sender ss) ["one" "two"])
                                 (@finish "result")
                                 :done)]
                   (is (= :done (deref sending 2000 :timeout)))
                   os)))]
    (is (= ["data: slow\n\ndata: one\n\ndata: two\n\ndata: result\n\n" #{} [] []]
           [(os-text post) (post-outputs ss) (events (:q ss)) (events (:replay-buffer ss))]))))

(deftest post-final-response-excludes-late-events-test
  (let [ss (streamable-session)
        sender (promise)
        post (with-stalled-write
               (fn [os]
                 (let [{:keys [send! finish!]} (start-post! ss os)]
                   (deliver sender send!)
                   (finish! "result")))
               (fn [os]
                 (let [writer (future (@sender "late") :done)]
                   (is (= :done (deref writer 2000 :timeout)))
                   os)))]
    (is (= {:out "data: result\n\n" :queued [[1 "late"]]}
           {:out (os-text post) :queued (events (:q ss))}))))

(deftest failed-async-post-retries-current-event-and-keeps-draining-test
  (let [tasks (LinkedBlockingDeque.)
        executor (reify Executor (execute [_ task] (.add tasks task)))
        ss (legacy/create-session (test-in/test-server {:outbound-executor executor}))
        os (test-in/failing-os {:flush-error nil})
        sibling (ByteArrayOutputStream.)
        send! (session-sender ss)
        failed (start-post! ss os)
        other (start-post! ss sibling)]
    ((:send! failed) "preferred")
    (send! "queued")
    ((:finish! failed) "result")
    ((:finish! other) "other result")
    (is (= 1 (.size tasks)))
    (.run ^Runnable (.remove tasks))
    (send! "later")
    (.run ^Runnable (.remove tasks))
    (is (= ["data: preferred\n\ndata: queued\n\ndata: other result\n\n" #{} [[1 "later"]] 0]
           [(os-text sibling) (post-outputs ss) (events (:q ss)) (.size tasks)]))))

(deftest failed-get-and-final-response-are-stream-local-test
  (let [ss (streamable-session)
        send! (session-sender ss)
        broken-get (proxy [ByteArrayOutputStream] []
                     (flush [] (when (pos? (.size this)) (throw (RuntimeException. "closed")))))
        broken-post (start-post! ss (test-in/failing-os {:flush-error nil :write-error #(IllegalStateException. "closed")}))
        healthy (ByteArrayOutputStream.)
        reconnect (ByteArrayOutputStream.)]
    (attach-get! ss broken-get)
    (start-post! ss healthy)
    (send! "ambiguous")
    ((:finish! broken-post) "private")
    (send! "later")
    (ring/write-body-to-stream (sse/get-resp ss false 0) nil reconnect)
    (send! "live")
    (is (= [false #{healthy} "data: later\n\n"
            "id: 1\ndata: ambiguous\n\nid: 2\ndata: live\n\n"]
           [(sse/closed? ss) (post-outputs ss) (os-text healthy) (os-text reconnect)]))))

(deftest async-get-reconnect-drains-queued-events-after-replay-test
  (let [tasks (LinkedBlockingDeque.)
        executor (reify Executor (execute [_ task] (.add tasks task)))
        ss (legacy/create-session (test-in/test-server {:outbound-executor executor}) {:capacity 2 :replay-cap nil})
        send! (session-sender ss)
        old (ByteArrayOutputStream.)
        fresh (ByteArrayOutputStream.)]
    (ring/write-body-to-stream (sse/get-resp ss false nil) nil old)
    (send! "first")
    (.run ^Runnable (.remove tasks))
    (run! send! ["evicted" "a" "b"])
    (ring/write-body-to-stream (sse/get-resp ss false 0) nil fresh)
    ;; Replacing the GET before its pending drain runs must not lose events.
    (is (= 1 (.size tasks)))
    (while (seq tasks) (.run ^Runnable (.remove tasks)))
    (is (= ["id: 1\ndata: first\n\n"
            "id: 1\ndata: first\n\nid: 3\ndata: a\n\nid: 4\ndata: b\n\n"
            [] [[1 "first"] [3 "a"] [4 "b"]]]
           [(os-text old) (os-text fresh) (events (:q ss)) (events (:replay-buffer ss))]))))

(deftest cancellation-during-failed-post-write-test
  (let [ss (streamable-session)
        sender (promise)
        closes (atom 0)
        post (test-in/failing-os {:flush-error nil
                                  :on-write #(do (@sender "queued")
                                                 (cancel/cancel-all! (:cancel-tracker ss) "stop"))
                                  :on-close #(swap! closes inc)})]
    (deliver sender (:send! (start-post! ss post)))
    (@sender "active")
    (@sender "after detach")
    (is (= [1 #{} [[1 "after detach"]]]
           [@closes (post-outputs ss) (events (:q ss))]))))

(deftest failed-post-fallback-preserves-get-replay-order-test
  (let [ss (streamable-session)
        get-os (ByteArrayOutputStream.)
        reconnect (ByteArrayOutputStream.)
        post (test-in/failing-os {:flush-error nil :on-write #((session-sender ss) "live")})]
    (attach-get! ss get-os)
    ((:send! (start-post! ss post)) "retry")
    (ring/write-body-to-stream (sse/get-resp ss true 1) nil reconnect)
    ;; Reentrant sends queue behind the event being retried.
    (is (= {:live "id: 1\ndata: retry\n\nid: 2\ndata: live\n\n"
            :replay "id: 2\ndata: live\n\n"}
           {:live (os-text get-os) :replay (os-text reconnect)}))))

(deftest final-post-response-test
  (are [os-fn msg expected]
       (let [ss (streamable-session)
             os (os-fn)]
         ((:finish! (start-post! ss os)) msg)
         ((session-sender ss) "next")
         (= expected [(os-text os) (post-outputs ss) (events (:replay-buffer ss)) (events (:q ss))]))
    #(ByteArrayOutputStream.) "{\"jsonrpc\":\"2.0\"}" ["data: {\"jsonrpc\":\"2.0\"}\n\n" #{} [] [[1 "next"]]]
    #(ByteArrayOutputStream.) nil ["" #{} [] [[1 "next"]]]
    #(test-in/failing-os {:flush-error nil}) "{\"r\":1}" [nil #{} [] [[1 "next"]]]))

(deftest async-get-stream-closes-on-write-replay-and-initial-flush-failure-test
  (let [tracking-failing-os (fn [ex-fn closed?]
                              (test-in/failing-os {:write-error ex-fn
                                                   :flush-error nil
                                                   :on-close #(reset! closed? true)}))]
    (testing "writes and replay close detached streams on IOException and IllegalStateException"
      (let [ss (streamable-session)
            send! (session-sender ss)
            c1 (atom false)
            c2 (atom false)
            c3 (atom false)
            os1 (tracking-failing-os #(IOException. "broken") c1)
            os2 (tracking-failing-os #(IllegalStateException. "async timeout") c2)
            os3 (tracking-failing-os #(IOException. "replay broken") c3)]
        (attach-get! ss os1)
        (send! "m1")
        (attach-get! ss os2)
        (send! "m2")
        (ring/write-body-to-stream (sse/get-resp ss false 0) nil os3)
        (is (= {:os nil :c1 true :c2 true :c3 true}
               {:os (get-os ss) :c1 @c1 :c2 @c2 :c3 @c3}))))

    (testing "get-resp closes failing stream on initial flush error without clobbering an existing stream"
      (let [ss (streamable-session)
            existing-os (ByteArrayOutputStream.)
            failed-closed? (atom false)
            failing-new-os (test-in/failing-os {:on-close #(reset! failed-closed? true)})]
        (attach-get! ss existing-os)
        (ring/write-body-to-stream (sse/get-resp ss false nil) {} failing-new-os)
        (is (= {:existing-preserved? true :failed-closed? true}
               {:existing-preserved? (identical? existing-os (get-os ss))
                :failed-closed? @failed-closed?}))))

    (testing "GET replacement swallows IllegalStateException from closing a timed-out async stream"
      (let [ss (streamable-session)
            timed-out-os (proxy [ByteArrayOutputStream] []
                           (close [] (throw (IllegalStateException. "AsyncContext timed out"))))
            fresh-os (ByteArrayOutputStream.)]
        (attach-get! ss timed-out-os)
        (attach-get! ss fresh-os)
        (is (identical? fresh-os (get-os ss)))))))

(deftest write-event-single-write-utf8-test
  (let [writes (atom 0)
        os (proxy [ByteArrayOutputStream] []
             (write [^bytes bs]
               (swap! writes inc)
               (proxy-super write bs)))]
    (let [ss (streamable-session)]
      (attach-get! ss os)
      ((session-sender ss) "{\"text\":\"čšž 日本語 🚀\"}"))
    (is (= {:writes 1
            :body "id: 1\ndata: {\"text\":\"čšž 日本語 🚀\"}\n\n"}
           {:writes @writes
            :body (os-text os)}))))
