(ns org.clojars.roklenarcic.mcp-server.mailbox-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox])
  (:import (java.util.concurrent CompletableFuture CountDownLatch Executor Executors TimeUnit)))

(deftest conflation-and-fifo-ordering-test
  (let [written (atom [])
        entered (CountDownLatch. 1)
        release (CountDownLatch. 1)
        exec (Executors/newSingleThreadExecutor)]
    (try
      (let [mb (mailbox/create
                {:write-fn (fn [v]
                             (swap! written conj v)
                             (when (= v :a1)
                               (.countDown entered)
                               (.await release 5 TimeUnit/SECONDS)))
                 :executor exec
                 :buffer-size 3})]
        ;; :a1 pops and starts writing immediately; while blocked, queue fills with
        ;; 3 distinct keys (:a, :b, nil) and repeated updates to :a and :b conflate
        ;; in place without overflowing buffer-size 3.
        (mailbox/offer! mb :a :a1)
        (is (.await entered 2 TimeUnit/SECONDS))
        (let [statuses [(mailbox/offer! mb :a :a2)
                        (mailbox/offer! mb :b :b1)
                        (mailbox/offer! mb nil :n1)
                        (mailbox/offer! mb :a :a3)
                        (mailbox/offer! mb :b :b2)
                        (mailbox/offer! mb :a :a4)]]
          (.countDown release)
          @(mailbox/close! mb {:drop-pending? false})
          (is (= {:statuses [:ok :ok :ok :ok :ok :ok]
                  ;; :a popped before write so :a4 is delivered after :a1, preserving FIFO position
                  :written [:a1 :a4 :b2 :n1]}
                 {:statuses statuses
                  :written @written}))))
      (finally (.shutdownNow exec)))))

(deftest single-flight-stalled-mailbox-submits-once-test
  (let [submitted (atom 0)
        entered (CountDownLatch. 1)
        release (CountDownLatch. 1)
        backing (Executors/newFixedThreadPool 2)
        counting-exec (reify Executor
                        (execute [_ r]
                          (swap! submitted inc)
                          (.execute backing r)))]
    (try
      (let [mb (mailbox/create
                {:write-fn (fn [_]
                             (.countDown entered)
                             (.await release 5 TimeUnit/SECONDS))
                 :executor counting-exec
                 :buffer-size 32})]
        (mailbox/offer! mb :k 0)
        (is (.await entered 2 TimeUnit/SECONDS))
        ;; 20 offers (both same key and distinct keys) while stalled must submit 0 new tasks.
        (dotimes [i 20]
          (mailbox/offer! mb (if (even? i) :same [:k i]) i))
        (is (= 1 @submitted))
        (.countDown release)
        @(mailbox/close! mb {:drop-pending? true}))
      (finally (.shutdownNow backing)))))

(deftest batch-yielding-fairness-test
  (let [order (atom [])
        ready (CountDownLatch. 1)
        exec (Executors/newSingleThreadExecutor)]
    (try
      ;; Hold the single executor thread until both mailboxes are loaded with 6 items each.
      (.execute exec ^Runnable #(.await ready 5 TimeUnit/SECONDS))
      (let [mb-a (mailbox/create {:write-fn #(swap! order conj [:a %])
                                  :executor exec :buffer-size 16 :max-batch 2})
            mb-b (mailbox/create {:write-fn #(swap! order conj [:b %])
                                  :executor exec :buffer-size 16 :max-batch 2})]
        (dotimes [i 6]
          (mailbox/offer! mb-a nil i)
          (mailbox/offer! mb-b nil i))
        (.countDown ready)
        @(mailbox/close! mb-a {:drop-pending? false})
        @(mailbox/close! mb-b {:drop-pending? false})
        ;; With max-batch 2, A yields after 2 items so B runs before A finishes all 6.
        (is (= [[:a 0] [:a 1] [:b 0] [:b 1] [:a 2] [:a 3] [:b 2] [:b 3] [:a 4] [:a 5] [:b 4] [:b 5]]
               @order)))
      (finally (.shutdownNow exec)))))

(deftest opening-hold-and-drop-pending-on-close-test
  (testing "hold! pauses draining until start!"
    (let [written (atom [])
          mb (doto (mailbox/create {:write-fn #(swap! written conj %)})
               mailbox/hold!)]
      (mailbox/offer! mb nil :ack)
      (mailbox/offer! mb :tools :t1)
      (mailbox/offer! mb :tools :t2)
      (is (= [] @written))
      (mailbox/start! mb)
      @(mailbox/close! mb {:final-item :done})
      (is (= [:ack :t2 :done] @written))))

  (testing "hold! during an in-flight write pauses draining until start!"
    (let [written (atom [])
          entered (CountDownLatch. 1)
          release (CountDownLatch. 1)
          exec (Executors/newSingleThreadExecutor)]
      (try
        (let [mb (mailbox/create {:write-fn (fn [v]
                                              (swap! written conj v)
                                              (when (= v :ka)
                                                (.countDown entered)
                                                (.await release 5 TimeUnit/SECONDS)))
                                  :executor exec})]
          (is (true? (mailbox/offer-if-idle! mb :ka)))
          (is (.await entered 2 TimeUnit/SECONDS))
          (is (true? (mailbox/hold! mb)))
          (is (= :ok (mailbox/offer! mb nil :ack)))
          (.countDown release)
          ;; Barrier on the single-thread executor ensures drain! has finished its turn.
          @(.submit exec ^Runnable (fn []))
          (let [written-while-held @written]
            (mailbox/start! mb)
            @(mailbox/close! mb {:drop-pending? false})
            (is (= {:while-held [:ka] :after-start [:ka :ack]}
                   {:while-held written-while-held :after-start @written}))))
        (finally (.shutdownNow exec)))))

  (doseq [pending [:drain :drop :clear]]
    (testing (str "the final item survives " pending " with a full queue")
      (let [written (atom [])
            entered (CountDownLatch. 1)
            release (CountDownLatch. 1)
            exec (Executors/newSingleThreadExecutor)]
        (try
          (let [mb (mailbox/create {:write-fn (fn [v]
                                                (swap! written conj v)
                                                (when (= v :first)
                                                  (.countDown entered)
                                                  (.await release 5 TimeUnit/SECONDS)))
                                    :executor exec :buffer-size 2})]
            (mailbox/offer! mb nil :first)
            (is (.await entered 2 TimeUnit/SECONDS))
            (mailbox/offer! mb nil :stale-1)
            (mailbox/offer! mb nil :stale-2)
            (let [closed (mailbox/close! mb {:drop-pending? (= pending :drop)
                                             :final-item :done})]
              (when (= pending :clear)
                (mailbox/clear-pending! mb))
              (.countDown release)
              (is (= {:outcome nil
                      :written (if (= pending :drain) [:first :stale-1 :stale-2 :done] [:first :done])}
                     {:outcome (deref closed 2000 ::timeout)
                      :written @written}))))
          (finally (.shutdownNow exec)))))))

(deftest overflow-defers-close-and-reports-failure-on-closed-fut-test
  (let [exec (Executors/newSingleThreadExecutor)]
    (try
      (let [entered (CountDownLatch. 1)
            release (CountDownLatch. 1)
            in-write? (atom false)
            overlap? (atom false)
            closed-val (promise)
            mb (mailbox/create {:write-fn (fn [_]
                                            (reset! in-write? true)
                                            (.countDown entered)
                                            (try (.await release 5 TimeUnit/SECONDS)
                                                 (finally (reset! in-write? false))))
                                :executor exec
                                :buffer-size 1})]
        (.whenComplete ^CompletableFuture (:closed-fut mb)
                       (fn [failure _]
                         (when @in-write? (reset! overlap? true))
                         (deliver closed-val failure)))
        (is (= :ok (mailbox/offer! mb nil :in-flight)))
        (is (.await entered 2 TimeUnit/SECONDS))
        (is (= :ok (mailbox/offer! mb nil :queued-1)))
        (is (= :overflow (mailbox/offer! mb nil :overflows)))
        ;; :closed-fut waits until the in-flight write returns, then reports :overflow.
        (is (false? (realized? closed-val)))
        (.countDown release)
        (is (= {:failure {:cause :overflow :error nil :item nil}
                :overlap? false}
               {:failure (deref closed-val 2000 ::timeout)
                :overlap? @overlap?})))
      (finally (.shutdownNow exec)))))

(deftest write-error-and-clean-close-outcomes-test
  (let [err (RuntimeException. "boom")
        fail (fn [_] (throw err))
        failing (mailbox/create {:write-fn fail})
        failing-final (mailbox/create {:write-fn fail})
        clean (mailbox/create {:write-fn (fn [_])})]
    (mailbox/offer! failing nil :bad-item)
    (mailbox/offer! clean nil :ok-item)
    (is (= {:failed {:cause :write-error :error err :item :bad-item}
            :failed-final {:cause :write-error :error err :item :final}
            :clean nil}
           {:failed (deref (:closed-fut failing) 2000 ::timeout)
            :failed-final (deref (mailbox/close! failing-final {:final-item :final}) 2000 ::timeout)
            :clean (deref (mailbox/close! clean) 2000 ::timeout)}))))

(deftest async-idle-abort-and-opening-overflow-complete-on-executor-test
  (let [exec (Executors/newSingleThreadExecutor)
        caller-thread (Thread/currentThread)]
    (try
      (let [abort-thread (promise)
            overflow-thread (promise)
            mb-abort (mailbox/create {:write-fn (fn [_]) :executor exec})
            mb-overflow (doto (mailbox/create {:write-fn (fn [_]) :executor exec :buffer-size 1})
                          mailbox/hold!)]
        (.whenComplete ^CompletableFuture (:closed-fut mb-abort)
                       (fn [_ _] (deliver abort-thread (Thread/currentThread))))
        (.whenComplete ^CompletableFuture (:closed-fut mb-overflow)
                       (fn [_ _] (deliver overflow-thread (Thread/currentThread))))
        (let [abort-res (deref (mailbox/abort! mb-abort :cancelled) 2000 ::timeout)]
          (is (= :ok (mailbox/offer! mb-overflow nil :first)))
          (is (= :overflow (mailbox/offer! mb-overflow nil :second)))
          (let [overflow-res (deref (:closed-fut mb-overflow) 2000 ::timeout)]
            (is (= {:abort-res {:cause :cancelled :error nil :item nil}
                    :overflow-res {:cause :overflow :error nil :item nil}
                    :abort-off-caller? true
                    :overflow-off-caller? true}
                   {:abort-res abort-res
                    :overflow-res overflow-res
                    :abort-off-caller? (not (identical? caller-thread (deref abort-thread 2000 nil)))
                    :overflow-off-caller? (not (identical? caller-thread (deref overflow-thread 2000 nil)))})))))
      (finally (.shutdownNow exec)))))

(deftest offer-if-idle-test
  (let [written (atom [])
        mb (doto (mailbox/create {:write-fn #(swap! written conj %)})
             mailbox/hold!)]
    ;; Ignored (returns true) while held in :opening.
    (is (true? (mailbox/offer-if-idle! mb :ka-while-held)))
    (mailbox/start! mb)
    ;; Delivered when :open, empty, and idle.
    (is (true? (mailbox/offer-if-idle! mb :ka-1)))
    (is (= [:ka-1] @written))
    @(mailbox/close! mb)
    ;; Returns false once closed.
    (is (false? (mailbox/offer-if-idle! mb :ka-after-close)))
    (is (= [:ka-1] @written))))

(deftest sync-mode-drains-burst-with-constant-stack-test
  ;; Regression check against Agent + direct-executor StackOverflowError:
  ;; enqueuing thousands of items while draining synchronously uses a flat loop.
  (let [count-written (atom 0)
        mb-ref (atom nil)
        mb (mailbox/create {:write-fn (fn [n]
                                        (swap! count-written inc)
                                        (when (< n 5000)
                                          (mailbox/offer! @mb-ref nil (inc n))))
                            :buffer-size 16})]
    (reset! mb-ref mb)
    (mailbox/offer! mb nil 1)
    (is (= 5000 @count-written))))
