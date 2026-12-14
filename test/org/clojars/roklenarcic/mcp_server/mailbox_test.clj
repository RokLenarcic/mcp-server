(ns org.clojars.roklenarcic.mcp-server.mailbox-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox])
  (:import (java.util.concurrent CompletableFuture CountDownLatch Executor Executors TimeUnit)))

(deftest fifo-ordering-and-non-nil-validation-test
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
        (is (thrown? NullPointerException (mailbox/offer! mb nil)))
        (mailbox/offer! mb :a1)
        (is (.await entered 2 TimeUnit/SECONDS))
        (let [statuses [(mailbox/offer! mb :a2)
                        (mailbox/offer! mb :a3)
                        (mailbox/offer! mb :b1)]]
          (.countDown release)
          @(mailbox/close! mb)
          (is (= {:statuses [:ok :ok :ok]
                  :written [:a1 :a2 :a3 :b1]}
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
        (mailbox/offer! mb 0)
        (is (.await entered 2 TimeUnit/SECONDS))
        ;; 20 offers while stalled must submit 0 new tasks.
        (dotimes [i 20]
          (mailbox/offer! mb (inc i)))
        (is (= 1 @submitted))
        (.countDown release)
        @(mailbox/abort! mb))
      (finally (.shutdownNow backing)))))

(deftest abort-with-shut-down-executor-test
  (let [executor (Executors/newSingleThreadExecutor)
        new-mailbox #(mailbox/create {:write-fn (constantly nil) :executor executor})
        aborted (new-mailbox)
        rejected (new-mailbox)]
    (.shutdown executor)
    (mailbox/offer! rejected :write)
    (is (= [nil :executor-rejected]
           [@(mailbox/abort! aborted) (:cause @(:closed-fut rejected))]))))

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
          (mailbox/offer! mb-a i)
          (mailbox/offer! mb-b i))
        (.countDown ready)
        @(mailbox/close! mb-a)
        @(mailbox/close! mb-b)
        ;; With max-batch 2, A yields after 2 items so B runs before A finishes all 6.
        (is (= [[:a 0] [:a 1] [:b 0] [:b 1] [:a 2] [:a 3] [:b 2] [:b 3] [:a 4] [:a 5] [:b 4] [:b 5]]
               @order)))
      (finally (.shutdownNow exec)))))

(deftest close-final-item-and-abort-drop-pending-test
  (doseq [mode [:close-with-final :abort-clean]]
    (testing (name mode)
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
            (mailbox/offer! mb :first)
            (is (.await entered 2 TimeUnit/SECONDS))
            (mailbox/offer! mb :stale-1)
            (mailbox/offer! mb :stale-2)
            (let [closed (if (= mode :close-with-final)
                           (mailbox/close! mb :done)
                           (mailbox/abort! mb))]
              (.countDown release)
              (is (= {:outcome nil
                      :written (if (= mode :close-with-final)
                                 [:first :stale-1 :stale-2 :done]
                                 [:first])}
                     {:outcome (deref closed 2000 ::timeout)
                      :written @written}))))
          (finally (.shutdownNow exec)))))))

(deftest overflow-defers-close-and-invokes-on-overflow-immediately-test
  (let [exec (Executors/newSingleThreadExecutor)]
    (try
      (let [entered (CountDownLatch. 1)
            release (CountDownLatch. 1)
            in-write? (atom false)
            overlap? (atom false)
            on-overflow-called? (atom false)
            closed-val (promise)
            mb (mailbox/create {:write-fn (fn [_]
                                            (reset! in-write? true)
                                            (.countDown entered)
                                            (try (.await release 5 TimeUnit/SECONDS)
                                                 (finally (reset! in-write? false))))
                                :on-overflow #(reset! on-overflow-called? true)
                                :executor exec
                                :buffer-size 1})]
        (.whenComplete ^CompletableFuture (:closed-fut mb)
                       (fn [failure _]
                         (when @in-write? (reset! overlap? true))
                         (deliver closed-val failure)))
        (is (= :ok (mailbox/offer! mb :in-flight)))
        (is (.await entered 2 TimeUnit/SECONDS))
        (is (= :ok (mailbox/offer! mb :queued-1)))
        (is (= :overflow (mailbox/offer! mb :overflows)))
        ;; :on-overflow fires immediately while :closed-fut waits for the active write.
        (let [callback-before-release? @on-overflow-called?
              closed-before-release? (realized? closed-val)]
          (.countDown release)
          (is (= {:callback-before-release? true
                  :closed-before-release? false
                  :failure {:cause :overflow :error nil :item nil}
                  :overlap? false}
                 {:callback-before-release? callback-before-release?
                  :closed-before-release? closed-before-release?
                  :failure (deref closed-val 2000 ::timeout)
                  :overlap? @overlap?}))))
      (finally (.shutdownNow exec)))))

(deftest write-error-and-clean-close-outcomes-test
  (let [err (RuntimeException. "boom")
        fail (fn [_] (throw err))
        failing (mailbox/create {:write-fn fail})
        failing-final (mailbox/create {:write-fn fail})
        clean (mailbox/create {:write-fn (fn [_])})]
    (mailbox/offer! failing :bad-item)
    (mailbox/offer! clean :ok-item)
    (is (= {:failed {:cause :write-error :error err :item :bad-item}
            :failed-final {:cause :write-error :error err :item :final}
            :clean nil}
           {:failed (deref (:closed-fut failing) 2000 ::timeout)
            :failed-final (deref (mailbox/close! failing-final :final) 2000 ::timeout)
            :clean (deref (mailbox/close! clean) 2000 ::timeout)}))))

(deftest async-idle-abort-completes-on-executor-test
  (let [exec (Executors/newSingleThreadExecutor)
        caller-thread (Thread/currentThread)]
    (try
      (let [abort-thread (promise)
            mb-abort (mailbox/create {:write-fn (fn [_]) :executor exec})]
        (.whenComplete ^CompletableFuture (:closed-fut mb-abort)
                       (fn [_ _] (deliver abort-thread (Thread/currentThread))))
        (let [abort-res (deref (mailbox/abort! mb-abort :cancelled) 2000 ::timeout)]
          (is (= {:abort-res {:cause :cancelled :error nil :item nil}
                  :abort-off-caller? true}
                 {:abort-res abort-res
                  :abort-off-caller? (not (identical? caller-thread (deref abort-thread 2000 nil)))}))))
      (finally (.shutdownNow exec)))))

(deftest offer-if-idle-test
  (let [written (atom [])
        ready (CountDownLatch. 1)
        exec (Executors/newSingleThreadExecutor)]
    (try
      (let [mb-sync (mailbox/create {:write-fn #(swap! written conj %)})
            mb-async (mailbox/create {:write-fn #(swap! written conj %) :executor exec})]
        ;; Delivered when :open, empty, and idle.
        (is (true? (mailbox/offer-if-idle! mb-sync)))
        @(mailbox/close! mb-sync)
        (is (false? (mailbox/offer-if-idle! mb-sync)))
        ;; Evicted when a real offer arrives before the idle item is popped.
        (.execute exec ^Runnable #(.await ready 5 TimeUnit/SECONDS))
        (is (true? (mailbox/offer-if-idle! mb-async)))
        (is (= :ok (mailbox/offer! mb-async :real)))
        (.countDown ready)
        @(mailbox/close! mb-async)
        (is (= [mailbox/idle-item :real] @written)))
      (finally (.shutdownNow exec)))))

(deftest sync-mode-drains-burst-with-constant-stack-test
  ;; Regression check against Agent + direct-executor StackOverflowError:
  ;; enqueuing thousands of items while draining synchronously uses a flat loop.
  (let [count-written (atom 0)
        mb-ref (atom nil)
        mb (mailbox/create {:write-fn (fn [n]
                                        (swap! count-written inc)
                                        (when (< n 5000)
                                          (mailbox/offer! @mb-ref (inc n))))
                            :buffer-size 16})]
    (reset! mb-ref mb)
    (mailbox/offer! mb 1)
    (is (= 5000 @count-written))))

(deftest async-write-single-flight-fifo-test
  (let [written (atom [])
        pending-callbacks (atom [])
        concurrent (atom 0)
        max-concurrent (atom 0)
        mb (mailbox/create
            {:write-async-fn (fn [item succeed _fail]
                               (let [c (swap! concurrent inc)]
                                 (swap! max-concurrent max c))
                               (swap! written conj item)
                               (swap! pending-callbacks conj
                                      (fn []
                                        (swap! concurrent dec)
                                        (succeed))))
             :buffer-size 3})]
    (is (= :ok (mailbox/offer! mb :a1)))
    (let [statuses [(mailbox/offer! mb :a2)
                    (mailbox/offer! mb :b1)
                    (mailbox/offer! mb :n1)]
          mid-written @written
          closed (mailbox/close! mb :end)]
      (is (false? (.isDone ^CompletableFuture closed)))
      (while (not (.isDone ^CompletableFuture closed))
        (let [cb (first @pending-callbacks)]
          (swap! pending-callbacks subvec 1)
          (cb)))
      (is (= {:statuses [:ok :ok :ok]
              :mid-written [:a1]
              :max-concurrent 1
              :written [:a1 :a2 :b1 :n1 :end]
              :closed-outcome nil}
             {:statuses statuses
              :mid-written mid-written
              :max-concurrent @max-concurrent
              :written @written
              :closed-outcome (deref closed 2000 ::timeout)})))))

(deftest async-write-reentrant-sync-burst-and-batch-fairness-test
  (testing "re-entrant synchronous succeed runs in O(1) stack"
    (let [written (atom 0)
          mb-ref (atom nil)
          mb (mailbox/create {:write-async-fn (fn [n succeed _]
                                                (swap! written inc)
                                                (when (< n 5000)
                                                  (mailbox/offer! @mb-ref (inc n)))
                                                (succeed))
                              :buffer-size 16})]
      (reset! mb-ref mb)
      (mailbox/offer! mb 1)
      (is (= 5000 @written))))

  (testing "re-entrant synchronous succeed respects max-batch yielding on shared executor"
    (let [order (atom [])
          ready (CountDownLatch. 1)
          exec (Executors/newSingleThreadExecutor)]
      (try
        (.execute exec ^Runnable #(.await ready 5 TimeUnit/SECONDS))
        (let [mb-a (mailbox/create {:write-async-fn (fn [v succeed _] (swap! order conj [:a v]) (succeed))
                                    :executor exec :buffer-size 16 :max-batch 2})
              mb-b (mailbox/create {:write-async-fn (fn [v succeed _] (swap! order conj [:b v]) (succeed))
                                    :executor exec :buffer-size 16 :max-batch 2})]
          (dotimes [i 4]
            (mailbox/offer! mb-a i)
            (mailbox/offer! mb-b i))
          (.countDown ready)
          @(mailbox/close! mb-a)
          @(mailbox/close! mb-b)
          (is (= [[:a 0] [:a 1] [:b 0] [:b 1] [:a 2] [:a 3] [:b 2] [:b 3]]
                 @order)))
        (finally (.shutdownNow exec))))))

(deftest async-write-failure-and-double-callback-safety-test
  (let [err (RuntimeException. "socket broken")
        cb-a (atom nil)
        cb-b (atom nil)
        written-a (atom [])
        mb-a (mailbox/create {:write-async-fn (fn [item succeed _]
                                                (swap! written-a conj item)
                                                (reset! cb-a succeed))})
        mb-b (mailbox/create {:write-async-fn (fn [_ _ fail]
                                                (reset! cb-b fail))})]
    (mailbox/offer! mb-a :first)
    (mailbox/offer! mb-a :second)
    (let [closed-a (mailbox/close! mb-a)
          first-succeed @cb-a]
      ;; Calling succeed twice on the same write must be a safe no-op.
      (first-succeed)
      (first-succeed)
      (@cb-a)
      (mailbox/offer! mb-b :bad)
      (let [abort-fut (mailbox/abort! mb-b :cancelled)
            done-before-fail? (.isDone ^CompletableFuture abort-fut)]
        (@cb-b err)
        (@cb-b (RuntimeException. "duplicate"))
        (is (= {:written-a [:first :second]
                :closed-a nil
                :done-before-fail? false
                :abort-outcome {:cause :cancelled :error nil :item nil}}
               {:written-a @written-a
                :closed-a (deref closed-a 2000 ::timeout)
                :done-before-fail? done-before-fail?
                :abort-outcome (deref abort-fut 2000 ::timeout)})))))

  (testing "synchronous throw arbitration with and without prior callback"
    (let [sync-err (RuntimeException. "sync throw")
          fail-err (RuntimeException. "callback fail")]
      (are [writer expected-err]
           (let [mb (mailbox/create {:write-async-fn writer})]
             (mailbox/offer! mb :item)
             (= {:cause :write-error :error expected-err :item :item}
                (deref (:closed-fut mb) 2000 ::timeout)))
        (fn [_ _ _] (throw sync-err)) sync-err
        (fn [_ _ fail] (fail fail-err) (throw sync-err)) fail-err
        (fn [_ succeed _] (succeed) (throw sync-err)) sync-err))))

(deftest create-validation-and-unbounded-buffer-test
  (are [opts] (thrown? clojure.lang.ExceptionInfo (mailbox/create opts))
    {}
    {:write-fn identity :write-async-fn (fn [_ s _] (s))}
    {:write-fn identity :buffer-size 0}
    {:write-fn identity :buffer-size -1}
    {:write-fn identity :max-batch 0}
    {:write-fn identity :max-batch -2}
    {:write-fn identity :max-batch nil})

  (testing ":buffer-size nil allows unbounded queueing beyond default-buffer-size"
    (let [written (atom [])
          entered (CountDownLatch. 1)
          release (CountDownLatch. 1)
          exec (Executors/newSingleThreadExecutor)]
      (try
        (let [mb (mailbox/create {:write-fn (fn [v]
                                              (when (zero? v)
                                                (.countDown entered)
                                                (.await release 5 TimeUnit/SECONDS))
                                              (swap! written conj v))
                                  :executor exec
                                  :buffer-size nil})]
          (mailbox/offer! mb 0)
          (is (.await entered 2 TimeUnit/SECONDS))
          (let [n (+ mailbox/default-buffer-size 20)
                statuses (mapv #(mailbox/offer! mb %) (range 1 n))]
            (.countDown release)
            @(mailbox/close! mb)
            (is (= {:all-ok? true :count n}
                   {:all-ok? (every? #{:ok} statuses) :count (count @written)}))))
        (finally (.shutdownNow exec))))))
