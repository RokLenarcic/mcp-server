(ns org.clojars.roklenarcic.mcp-server.server.sse-test
  (:require [clojure.test :refer :all]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayOutputStream IOException)
           (java.util.concurrent LinkedBlockingDeque TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

;; --- helpers ---------------------------------------------------------------

(defn- streamable-session
  "Builds a fresh StreamableSession for testing."
  ([] (streamable-session 16 16))
  ([q-capacity replay-capacity]
   (let [session (atom {::mcp/q (LinkedBlockingDeque. (int q-capacity))
                        ::mcp/sse-retention-ms 60000})]
     (sse/make-streamable-session session replay-capacity))))

(defn- record [event-id msg] [event-id 0 msg])

(defn- events [^LinkedBlockingDeque q]
  (mapv (juxt first #(nth % 2)) (.toArray q)))

(defn- os-text [os]
  (when (instance? ByteArrayOutputStream os)
    (.toString ^ByteArrayOutputStream os "UTF-8")))

;; --- write-responses -------------------------------------------------------

(defn- run-write-responses [q-items new-item os-fn]
  (let [ss (streamable-session)
        q (::mcp/q @(:session ss))
        os (os-fn q)]
    (doseq [[id msg] q-items] (.offer q (record id msg)))
    (sse/set-os! ss os)
    (sse/write-responses ss os q (when new-item (apply record new-item)))
    {:attached? (some? @(:os ss))
     :out (os-text os)
     :q (events q)
     :replay (events (:replay-buffer ss))}))

(deftest write-responses-test
  (testing "queue drain, replay buffering, and failure partitioning"
    (are [q-items new-item os-fn expected]
         (= expected (run-write-responses q-items new-item os-fn))
      [[1 "first"] [2 "second"]] [3 "third"] (fn [_] (ByteArrayOutputStream.))
      {:attached? true
       :out "id: 1\ndata: first\n\nid: 2\ndata: second\n\nid: 3\ndata: third\n\n"
       :q []
       :replay [[1 "first"] [2 "second"] [3 "third"]]}

      [[7 "only"]] nil (fn [_] (ByteArrayOutputStream.))
      {:attached? true
       :out "id: 7\ndata: only\n\n"
       :q []
       :replay [[7 "only"]]}

      [] [8 "{\r\n\"text\":\"a\\nb\"\n}"] (fn [_] (ByteArrayOutputStream.))
      {:attached? true
       :out "id: 8\ndata: {  \"text\":\"a\\nb\" }\n\n"
       :q []
       :replay [[8 "{\r\n\"text\":\"a\\nb\"\n}"]]}

      [[1 "queued-msg"]] [2 "new-msg"] (fn [_] (test-in/failing-os))
      {:attached? false
       :out nil
       :q [[2 "new-msg"]]
       :replay [[1 "queued-msg"]]}

      [[1 "queued-msg"]] [2 "new-msg"]
      (fn [_] (test-in/failing-os {:write-error nil :flush-error #(IOException. "flush failed")}))
      {:attached? false
       :out nil
       :q []
       :replay [[1 "queued-msg"] [2 "new-msg"]]}

      [[1 "a"] [2 "b"]] nil (fn [_] (test-in/failing-os))
      {:attached? false
       :out nil
       :q [[2 "b"]]
       :replay [[1 "a"]]}

      [[1 "a"] [2 "b"]] nil
      (fn [q] (test-in/failing-os {:on-write #(.offer ^LinkedBlockingDeque q (record 99 "tail"))}))
      {:attached? false
       :out nil
       :q [[2 "b"] [99 "tail"]]
       :replay [[1 "a"]]}

      [[1 "a"] [2 "b"] [3 "c"] [4 "d"]] nil
      (fn [_] (test-in/failing-os {:fail-after 2 :flush-error nil}))
      {:attached? false
       :out nil
       :q [[4 "d"]]
       :replay [[1 "a"] [2 "b"] [3 "c"]]}))

  (testing "Replay buffer at capacity drops oldest to make room for newest written events"
    (let [ss (streamable-session 16 2)
          q (::mcp/q @(:session ss))
          replay (:replay-buffer ss)
          os (ByteArrayOutputStream.)]
      (.offer replay (record 1 "old"))
      (sse/set-os! ss os)
      (sse/write-responses ss os q (record 2 "x"))
      (sse/write-responses ss os q (record 3 "y"))
      (is (= [[2 "x"] [3 "y"]] (events replay))))))

;; --- replay-events ---------------------------------------------------------

(deftest replay-events-test
  (are [buffered last-event-id os-fn expected]
       (let [ss (streamable-session)
             replay (:replay-buffer ss)
             os (os-fn)]
         (doseq [[id msg] buffered] (.offer replay (record id msg)))
         (sse/set-os! ss os)
         (sse/replay-events ss os last-event-id)
         (= expected {:attached? (some? @(:os ss))
                      :out (os-text os)
                      :replay-size (.size replay)}))
    [[1 "a"] [2 "b"] [3 "c"]] 1   #(ByteArrayOutputStream.) {:attached? true :out "id: 2\ndata: b\n\nid: 3\ndata: c\n\n" :replay-size 3}
    [[1 "a"] [2 "b"]]         5   #(ByteArrayOutputStream.) {:attached? true :out "" :replay-size 2}
    [[1 "a"]]                 nil #(ByteArrayOutputStream.) {:attached? true :out "" :replay-size 1}
    [[1 "a"] [2 "b"]]         0   #(test-in/failing-os)     {:attached? false :out nil :replay-size 2}))

;; --- send-to-client-fn basics ----------------------------------------------

(deftest send-to-client-fn-basics-test
  (testing "assigns monotonic event ids when queued"
    (let [ss (streamable-session)
          send! (sse/send-to-client-fn ss)]
      (run! send! ["a" "b" "c"])
      (is (= [[1 "a"] [2 "b"] [3 "c"]] (events (::mcp/q @(:session ss)))))))

  (testing "drops oldest entry when bounded queue is full"
    (let [ss (streamable-session 2 16)
          send! (sse/send-to-client-fn ss)]
      (run! send! ["a" "b" "c"])
      (is (= [[2 "b"] [3 "c"]] (events (::mcp/q @(:session ss)))))))

  (testing "writes immediately to attached GET stream and appends to replay buffer"
    (let [ss (streamable-session)
          os (ByteArrayOutputStream.)
          _ (sse/set-os! ss os)
          send! (sse/send-to-client-fn ss)]
      (send! "live")
      (is (= {:q [] :out "id: 1\ndata: live\n\n" :replay [[1 "live"]]}
             {:q (events (::mcp/q @(:session ss)))
              :out (os-text os)
              :replay (events (:replay-buffer ss))}))))

  (testing "nil message is a no-op and does not increment counter"
    (let [ss (streamable-session)
          send! (sse/send-to-client-fn ss)]
      (send! nil)
      (is (= {:q [] :counter 0}
             {:q (events (::mcp/q @(:session ss)))
              :counter (.get ^AtomicLong (:sse-next-event-id ss))})))))

(deftest event-retention-uses-elapsed-time-test
  (let [ss (streamable-session)
        q (::mcp/q @(:session ss))
        replay (:replay-buffer ss)
        send! (sse/send-to-client-fn ss)
        initial-stream (ByteArrayOutputStream.)
        reconnect-stream (ByteArrayOutputStream.)
        now-ns (atom 0)
        retention-ns (.toNanos TimeUnit/SECONDS 60)]
    (with-redefs [sse/mono-ns (fn ^long [] @now-ns)]
      (sse/set-os! ss initial-stream)
      (send! "replay")
      (sse/close-os ss initial-stream)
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

;; --- post-stream registration ---------------------------------------------

(deftest post-stream-registration-test
  (let [ss (streamable-session)
        os1 (ByteArrayOutputStream.)
        os2 (ByteArrayOutputStream.)
        registered #(set (keys @(:post-streams ss)))
        _ (sse/deregister-post-stream ss os1)
        s0 (registered)
        _ (sse/register-post-stream ss os1)
        s1 (registered)
        _ (sse/register-post-stream ss os2)
        s2 (registered)
        _ (sse/deregister-post-stream ss os1)
        s3 (registered)
        _ (sse/deregister-post-stream ss os2)
        s4 (registered)]
    (is (= [#{} #{os1} #{os1 os2} #{os2} #{}]
           [s0 s1 s2 s3 s4]))))

;; --- send-to-client-fn routing priority ------------------------------------

(defn- make-test-os [kind]
  (case kind
    :ok (ByteArrayOutputStream.)
    :fail (test-in/failing-os)))

(defn- run-routing [{:keys [get? posts preferred deregister?]}]
  (let [ss (streamable-session)
        get-os (when get? (make-test-os get?))
        post-oses (into {} (map (fn [[k kind]] [k (make-test-os kind)])) posts)
        os->label (into {} (map (fn [[k v]] [v k])) post-oses)
        _ (when get-os (sse/set-os! ss get-os))
        _ (doseq [os (vals post-oses)] (sse/register-post-stream ss os))
        send! (sse/send-to-client-fn ss (get post-oses preferred))]
    (when deregister? (sse/deregister-post-stream ss (get post-oses preferred)))
    (send! "msg")
    {:get (os-text get-os)
     :posts (into {} (keep (fn [[k os]] (when-let [t (os-text os)] [k t]))) post-oses)
     :registered (into #{} (map os->label) (keys @(:post-streams ss)))
     :q (events (::mcp/q @(:session ss)))
     :replay (events (:replay-buffer ss))}))

(deftest send-to-client-routing-test
  (let [delivered "id: 1\ndata: msg\n\n"]
    (are [scenario expected] (= expected (run-routing scenario))
      ;; GET beats a fallback POST
      {:get? :ok :posts {:p :ok}}
      {:get delivered :posts {:p ""} :registered #{:p} :q [] :replay [[1 "msg"]]}

      ;; POST fallback (ephemeral: no queue, no replay)
      {:posts {:p :ok}}
      {:get nil :posts {:p delivered} :registered #{:p} :q [] :replay []}

      ;; Failing fallback POST deregisters and queues
      {:posts {:p :fail}}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; No streams -> queue
      {}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; Preferred POST beats GET
      {:get? :ok :posts {:b :ok} :preferred :b}
      {:get "" :posts {:b delivered} :registered #{:b} :q [] :replay []}

      ;; Preferred POST beats sibling POST without GET
      {:posts {:b :ok :s :ok} :preferred :b}
      {:get nil :posts {:b delivered :s ""} :registered #{:b :s} :q [] :replay []}

      ;; Preferred POST failure falls through to GET
      {:get? :ok :posts {:b :fail} :preferred :b}
      {:get delivered :posts {} :registered #{} :q [] :replay [[1 "msg"]]}

      ;; Preferred POST failure falls through to sibling POST
      {:posts {:b :fail :s :ok} :preferred :b}
      {:get nil :posts {:s delivered} :registered #{:s} :q [] :replay []}

      ;; Preferred + sibling POSTs all fail -> queue
      {:posts {:b :fail :s :fail} :preferred :b}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; Multiple failing fallback POSTs all deregister -> queue
      {:posts {:p1 :fail :p2 :fail}}
      {:get nil :posts {} :registered #{} :q [[1 "msg"]] :replay []}

      ;; Sole preferred POST delivers directly without queue/replay
      {:posts {:b :ok} :preferred :b}
      {:get nil :posts {:b delivered} :registered #{:b} :q [] :replay []}

      ;; Already-deregistered preferred POST is ignored in favor of GET
      {:get? :ok :posts {:b :ok} :preferred :b :deregister? true}
      {:get delivered :posts {:b ""} :registered #{} :q [] :replay [[1 "msg"]]})

    (testing "multiple healthy fallback POST streams short-circuit after delivering to one"
      (let [{:keys [posts registered]} (run-routing {:posts {:p1 :ok :p2 :ok}})]
        (is (= {:delivered #{"" delivered} :registered #{:p1 :p2}}
               {:delivered (set (vals posts)) :registered registered}))))))

;; --- write-post-response-and-deregister -----------------------------------

(deftest write-post-response-and-deregister-test
  (are [os-fn msg expected]
       (let [ss (streamable-session)
             os (os-fn)]
         (sse/register-post-stream ss os)
         (sse/write-post-response-and-deregister ss os msg)
         (= expected {:out (os-text os)
                      :post-streams @(:post-streams ss)
                      :replay (events (:replay-buffer ss))
                      :counter (.get ^AtomicLong (:sse-next-event-id ss))}))
    #(ByteArrayOutputStream.) "{\"jsonrpc\":\"2.0\"}"
    {:out "id: 1\ndata: {\"jsonrpc\":\"2.0\"}\n\n" :post-streams {} :replay [] :counter 1}

    #(ByteArrayOutputStream.) nil
    {:out "" :post-streams {} :replay [] :counter 0}

    #(test-in/failing-os) "{\"r\":1}"
    {:out nil :post-streams {} :replay [] :counter 1}))

(deftest async-get-stream-closes-on-write-replay-and-initial-flush-failure-test
  (let [tracking-failing-os (fn [ex-fn closed?]
                              (test-in/failing-os {:write-error ex-fn
                                                   :flush-error ex-fn
                                                   :on-close #(reset! closed? true)}))]
    (testing "write-responses and replay-events close detached streams on IOException and IllegalStateException"
      (let [ss (streamable-session)
            q (::mcp/q @(:session ss))
            replay (:replay-buffer ss)
            c1 (atom false)
            c2 (atom false)
            c3 (atom false)
            os1 (tracking-failing-os #(IOException. "broken") c1)
            os2 (tracking-failing-os #(IllegalStateException. "async timeout") c2)
            os3 (tracking-failing-os #(IOException. "replay broken") c3)]
        (sse/set-os! ss os1)
        (sse/write-responses ss os1 q (record 1 "m1"))
        (sse/set-os! ss os2)
        (sse/write-responses ss os2 q (record 2 "m2"))
        (.offer replay (record 3 "m3"))
        (sse/set-os! ss os3)
        (sse/replay-events ss os3 0)
        (is (= {:os nil :c1 true :c2 true :c3 true}
               {:os @(:os ss) :c1 @c1 :c2 @c2 :c3 @c3}))))

    (testing "get-resp closes failing stream on initial flush error without clobbering an existing stream"
      (let [ss (streamable-session)
            existing-os (ByteArrayOutputStream.)
            failed-closed? (atom false)
            failing-new-os (tracking-failing-os #(IOException. "flush fail") failed-closed?)]
        (sse/set-os! ss existing-os)
        (ring/write-body-to-stream (sse/get-resp ss false nil) {} failing-new-os)
        (is (= {:existing-preserved? true :failed-closed? true}
               {:existing-preserved? (identical? existing-os @(:os ss))
                :failed-closed? @failed-closed?}))))

    (testing "set-os! swallows IllegalStateException from closing a timed-out async stream"
      (let [ss (streamable-session)
            timed-out-os (proxy [ByteArrayOutputStream] []
                           (close [] (throw (IllegalStateException. "AsyncContext timed out"))))
            fresh-os (ByteArrayOutputStream.)]
        (sse/set-os! ss timed-out-os)
        (sse/set-os! ss fresh-os)
        (is (identical? fresh-os @(:os ss)))))))

(deftest write-event-single-write-utf8-test
  (let [writes (atom 0)
        os (proxy [ByteArrayOutputStream] []
             (write [^bytes bs]
               (swap! writes inc)
               (proxy-super write bs)))]
    (#'sse/write-event os (record 42 "{\"text\":\"čšž 日本語 🚀\"}"))
    (is (= {:writes 1
            :body "id: 42\ndata: {\"text\":\"čšž 日本語 🚀\"}\n\n"}
           {:writes @writes
            :body (os-text os)}))))
