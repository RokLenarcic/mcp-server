(ns org.clojars.roklenarcic.mcp-server.mailbox-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox])
  (:import (java.util.concurrent CompletableFuture CompletionException CountDownLatch Executor ExecutorService Executors RejectedExecutionException TimeUnit)))

(defn- with-executor
  ([f] (with-executor (Executors/newSingleThreadExecutor) f))
  ([^ExecutorService exec f]
   (try (f exec)
        (finally (.shutdownNow exec)))))

(defn- blocking-gate []
  (let [entered (CountDownLatch. 1)
        release (CountDownLatch. 1)]
    {:block! (fn []
               (.countDown entered)
               (.await release 5 TimeUnit/SECONDS))
     :await-entered! #(.await entered 2 TimeUnit/SECONDS)
     :release! #(.countDown release)}))

(defn- writer-opts [mode f]
  (case mode
    :sync {:write-fn f}
    :async-reentrant {:write-async-fn (fn [v succeed _] (f v) (succeed))}))

(deftest fifo-ordering-and-non-nil-validation-test
  (with-executor
    (fn [exec]
      (let [written (atom [])
            {:keys [block! await-entered! release!]} (blocking-gate)
            mb (mailbox/create
                {:write-fn (fn [v]
                             (swap! written conj v)
                             (when (= v :a1) (block!)))
                 :executor exec
                 :buffer-size 3})]
        (is (thrown? NullPointerException (mailbox/offer! mb nil)))
        (mailbox/offer! mb :a1)
        (is (await-entered!))
        (let [statuses [(mailbox/offer! mb :a2)
                        (mailbox/offer! mb :a3)
                        (mailbox/offer! mb :b1)]]
          (release!)
          @(mailbox/close! mb)
          (is (= {:statuses [:ok :ok :ok]
                  :written [:a1 :a2 :a3 :b1]}
                 {:statuses statuses
                  :written @written})))))))

(deftest single-flight-stalled-mailbox-submits-once-test
  (with-executor (Executors/newFixedThreadPool 2)
    (fn [backing]
      (let [submitted (atom 0)
            {:keys [block! await-entered! release!]} (blocking-gate)
            counting-exec (reify Executor
                            (execute [_ r]
                              (swap! submitted inc)
                              (.execute backing r)))
            mb (mailbox/create
                {:write-fn (fn [_] (block!))
                 :executor counting-exec
                 :buffer-size 32})]
        (mailbox/offer! mb 0)
        (is (await-entered!))
        ;; 20 offers while stalled must submit 0 new tasks.
        (dotimes [i 20]
          (mailbox/offer! mb (inc i)))
        (is (= 1 @submitted))
        (release!)
        @(mailbox/abort! mb)))))

(deftest abort-with-shut-down-executor-test
  (let [executor (Executors/newSingleThreadExecutor)
        caller (Thread/currentThread)
        cleanups (atom [])
        new-mailbox #(mailbox/create {:write-fn (constantly nil) :executor executor
                                      :on-close (fn [_] (swap! cleanups conj (identical? caller (Thread/currentThread))))})
        aborted (new-mailbox)
        rejected (new-mailbox)]
    (.shutdown executor)
    (mailbox/offer! rejected :write)
    (is (= [nil :executor-rejected [false false]]
           [@(mailbox/abort! aborted) (:cause @(:closed-fut rejected)) @cleanups]))))

(deftest emergency-cleanup-backlog-test
  (let [{:keys [block! await-entered! release!]} (blocking-gate)
        rejection (RejectedExecutionException.)
        reject (reify Executor (execute [_ _] (throw rejection)))
        abort! (fn [cleanup]
                 (mailbox/abort! (mailbox/create {:executor reject :write-fn identity :on-close cleanup})))
        daemon? (promise)
        active (abort! (fn [_] (deliver daemon? (.isDaemon (Thread/currentThread))) (block!)))
        cleaned (atom 0)
        n 4097]
    (try
      (is (await-entered!))
      ;; Queue more terminal steps than the old limit while the worker is busy.
      (let [queued (repeatedly n #(abort! (fn [_] (swap! cleaned inc))))
            all (CompletableFuture/allOf (into-array CompletableFuture (cons active queued)))
            before @cleaned]
        (release!)
        (is (= [true 0 nil n]
               [(deref daemon? 1000 ::timeout) before (deref all 5000 ::timeout) @cleaned])))
      (finally (release!)))))

(deftest batch-yielding-fairness-test
  (doseq [mode [:sync :async-reentrant]]
    (testing (name mode)
      (with-executor
        (fn [exec]
          (let [order (atom [])
                ready (CountDownLatch. 1)]
            ;; Hold the single executor thread until both mailboxes are loaded with 6 items each.
            (.execute exec ^Runnable #(.await ready 5 TimeUnit/SECONDS))
            (let [mb-a (mailbox/create (assoc (writer-opts mode #(swap! order conj [:a %]))
                                              :executor exec :buffer-size 16 :max-batch 2))
                  mb-b (mailbox/create (assoc (writer-opts mode #(swap! order conj [:b %]))
                                              :executor exec :buffer-size 16 :max-batch 2))]
              (dotimes [i 6]
                (mailbox/offer! mb-a i)
                (mailbox/offer! mb-b i))
              (.countDown ready)
              @(mailbox/close! mb-a)
              @(mailbox/close! mb-b)
              ;; With max-batch 2, A yields after 2 items so B runs before A finishes all 6.
              (is (= [[:a 0] [:a 1] [:b 0] [:b 1] [:a 2] [:a 3] [:b 2] [:b 3] [:a 4] [:a 5] [:b 4] [:b 5]]
                     @order)))))))))

(deftest close-final-item-and-abort-drop-pending-test
  (doseq [mode [:close-with-final :abort-clean]]
    (testing (name mode)
      (with-executor
        (fn [exec]
          (let [written (atom [])
                {:keys [block! await-entered! release!]} (blocking-gate)
                mb (mailbox/create {:write-fn (fn [v]
                                                (swap! written conj v)
                                                (when (= v :first) (block!)))
                                    :executor exec :buffer-size 2})]
            (mailbox/offer! mb :first)
            (is (await-entered!))
            (mailbox/offer! mb :stale-1)
            (mailbox/offer! mb :stale-2)
            (let [closed (if (= mode :close-with-final)
                           (mailbox/close! mb :done)
                           (mailbox/abort! mb))]
              (release!)
              (is (= {:outcome nil
                      :written (if (= mode :close-with-final)
                                 [:first :stale-1 :stale-2 :done]
                                 [:first])}
                     {:outcome (deref closed 2000 ::timeout)
                      :written @written})))))))))

(deftest overflow-is-the-last-drain-step-test
  (with-executor
    (fn [exec]
      (let [{:keys [block! await-entered! release!]} (blocking-gate)
            trace (atom [])
            caller (Thread/currentThread)
            mb (mailbox/create {:write-fn (fn [item]
                                            (block!)
                                            (swap! trace conj item))
                                :on-close (fn [{:keys [cause]}]
                                            (swap! trace conj [cause (identical? caller (Thread/currentThread))]))
                                :executor exec
                                :buffer-size 1})]
        (let [s1 (mailbox/offer! mb :in-flight)
              entered? (await-entered!)
              s2 (mailbox/offer! mb :queued-1)
              s3 (mailbox/offer! mb :overflows)
              s4 (mailbox/offer! mb :late)
              closed (mailbox/abort! mb :later-abort)
              before [@trace (.isDone ^CompletableFuture closed)]]
          (release!)
          (is (= {:statuses [:ok :ok :overflow :closed]
                  :entered? true
                  :before [[] false]
                  :failure {:cause :overflow :error nil :item nil}
                  :after [:in-flight [:overflow false]]}
                 {:statuses [s1 s2 s3 s4]
                  :entered? entered?
                  :before before
                  :failure (deref closed 2000 ::timeout)
                  :after @trace})))))))

(deftest deferred-completion-returns-to-the-drain-executor-test
  (with-executor
    (fn [exec]
      (doseq [outcome [:success :failure]]
        (let [callbacks (promise)
              trace (atom [])
              record! #(swap! trace conj [% (Thread/currentThread)])
              mb (mailbox/create {:executor exec
                                  :write-async-fn (fn [_ succeed fail]
                                                    (record! :write)
                                                    (deliver callbacks [succeed fail]))
                                  :on-close #(record! (:cause % :closed))})]
          (mailbox/offer! mb (mailbox/pull-ticket (constantly :event) #(record! :written)))
          (let [[succeed fail] (deref callbacks 2000 nil)
                closed (mailbox/close! mb)]
            (if (= outcome :success) (succeed) (fail (Exception. "broken")))
            (is (= [(when (= outcome :failure) :write-error)
                    (if (= outcome :success) [:write :written :closed] [:write :write-error])
                    1]
                   [(:cause (deref closed 2000 ::timeout))
                    (mapv first @trace) (count (set (map second @trace)))]))))))))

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

(deftest pull-ticket-completion-test
  (let [err (Exception. "write failed")]
    (are [mode expected-item expected-trace]
         (let [trace (atom [])
               callback (volatile! nil)
               ticket (mailbox/pull-ticket
                       #(case mode :pull (throw err) :skip nil :payload)
                       #(swap! trace conj :written))
               opts (case mode
                      :inline {:write-async-fn (fn [_ _ fail] (fail err))}
                      :deferred {:write-async-fn (fn [_ _ fail] (vreset! callback fail))}
                      {:write-fn (fn [_] (throw err))})
               mb (mailbox/create (assoc opts :on-close (fn [_] (swap! trace conj :closed))))]
           (mailbox/offer! mb ticket)
           (when (= mode :deferred) (@callback err))
           (= [(when expected-item {:cause :write-error :error err :item expected-item}) expected-trace]
              [(deref (mailbox/close! mb) 2000 ::timeout) @trace]))
      :pull     ticket   [:closed]
      :skip     nil      [:written :closed]
      :sync     :payload [:closed]
      :inline   :payload [:closed]
      :deferred :payload [:closed])))

(deftest rejected-failure-continuation-preserves-write-error-test
  (let [first-task (promise)
        executor (reify Executor
                   (execute [_ task]
                     (when-not (deliver first-task task)
                       (throw (RejectedExecutionException.)))))
        err (Exception. "disconnected")
        callback (promise)
        trace (atom [])
        mb (mailbox/create {:executor executor
                            :write-async-fn (fn [item _ fail]
                                              (swap! trace conj item)
                                              (deliver callback fail))
                            :on-close #(swap! trace conj (:cause %))})]
    (mailbox/offer! mb :active)
    (mailbox/offer! mb :queued)
    (.run ^Runnable (deref first-task 2000 nil))
    ((deref callback 2000 nil) err)
    (is (= [:closed {:cause :write-error :error err :item :active} [:active :write-error]]
           [(mailbox/offer! mb :late) (deref (:closed-fut mb) 2000 ::timeout) @trace]))))

(deftest mailbox-stops-accepting-before-propagating-errors-test
  (let [failure (AssertionError. "Write failed")
        direct (reify Executor (execute [_ task] (.run ^Runnable task)))
        broken (reify Executor (execute [_ _] (throw failure)))
        writer (fn [_] (throw failure))]
    (log-test/with-log
      (are [opts cause item]
           (let [mb (mailbox/create opts)
                 thrown (try (mailbox/offer! mb :item) (catch AssertionError e e))]
             (= [failure {:cause cause :error failure :item item} :closed]
                [thrown (deref (:closed-fut mb) 2000 ::pending) (mailbox/offer! mb :next)]))
        {:write-fn writer} :write-error :item
        {:write-fn writer :executor direct} :write-error :item
        {:write-fn writer :executor broken} :executor-rejected nil
        {:write-async-fn (fn [_ _ fail] (fail failure))} :write-error :item
        {:write-async-fn (fn [_ _ fail] (fail (Exception.)) (throw failure))} :write-error :item))))

(deftest deferred-callback-error-test
  (let [failure (AssertionError. "Write failed")
        wrapped (CompletionException. failure)]
    (doseq [post-write? [false true]]
      (let [callback (promise)
            mb (mailbox/create {:write-async-fn (fn [_ succeed fail]
                                                  (deliver callback (if post-write? succeed #(fail wrapped))))})
            ticket (mailbox/pull-ticket (constantly :item) #(throw wrapped))]
        (mailbox/offer! mb ticket)
        (is (= [failure {:cause :write-error :error wrapped :item :item}]
               [(try (@callback) (catch AssertionError e e))
                (deref (:closed-fut mb) 0 ::pending)]))))))

(deftest async-idle-abort-completes-on-executor-test
  (let [caller-thread (Thread/currentThread)]
    (with-executor
      (fn [exec]
        (let [abort-off-caller? (promise)
              mb-abort (mailbox/create {:write-fn (fn [_]) :executor exec})]
          (.thenRun ^CompletableFuture (:closed-fut mb-abort)
                    #(deliver abort-off-caller? (not (identical? caller-thread (Thread/currentThread)))))
          (let [abort-res (deref (mailbox/abort! mb-abort :cancelled) 2000 ::timeout)]
            (is (= {:abort-res {:cause :cancelled :error nil :item nil}
                    :abort-off-caller? true}
                   {:abort-res abort-res
                    :abort-off-caller? (deref abort-off-caller? 2000 ::timeout)}))))))))

(deftest offer-if-idle-test
  (with-executor
    (fn [exec]
      (let [written (atom [])
            ready (CountDownLatch. 1)
            mb-sync (mailbox/create {:write-fn #(swap! written conj %)})
            mb-async (mailbox/create {:write-fn #(swap! written conj %) :executor exec})
            ;; Delivered when :open, empty, and idle.
            sync-open (mailbox/offer-if-idle! mb-sync)
            _ @(mailbox/close! mb-sync)
            sync-closed (mailbox/offer-if-idle! mb-sync)
            ;; Evicted when a real offer arrives before the idle item is popped.
            _ (.execute exec ^Runnable #(.await ready 5 TimeUnit/SECONDS))
            async-idle (mailbox/offer-if-idle! mb-async)
            async-real (mailbox/offer! mb-async :real)]
        (.countDown ready)
        @(mailbox/close! mb-async)
        (is (= {:sync-open true
                :sync-closed false
                :async-idle true
                :async-real :ok
                :written [mailbox/idle-item :real]}
               {:sync-open sync-open
                :sync-closed sync-closed
                :async-idle async-idle
                :async-real async-real
                :written @written}))))))

(deftest sync-mode-drains-burst-with-constant-stack-test
  ;; Regression check against Agent + direct-executor StackOverflowError:
  ;; enqueuing thousands of items while draining synchronously uses a flat loop.
  (doseq [mode [:sync :async-reentrant]]
    (testing (name mode)
      (let [count-written (atom 0)
            mb-ref (atom nil)
            mb (mailbox/create
                (assoc (writer-opts mode (fn [n]
                                           (swap! count-written inc)
                                           (when (< n 5000)
                                             (mailbox/offer! @mb-ref (inc n)))))
                       :buffer-size 16))]
        (reset! mb-ref mb)
        (mailbox/offer! mb 1)
        (is (= 5000 @count-written))))))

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
             :buffer-size 3})
        statuses (mapv #(mailbox/offer! mb %) [:a1 :a2 :b1 :n1])
        mid-written @written
        closed (mailbox/close! mb :end)
        done-before-drain? (.isDone ^CompletableFuture closed)]
    (while (not (.isDone ^CompletableFuture closed))
      (let [cb (first @pending-callbacks)]
        (swap! pending-callbacks subvec 1)
        (cb)))
    (is (= {:statuses [:ok :ok :ok :ok]
            :done-before-drain? false
            :mid-written [:a1]
            :max-concurrent 1
            :written [:a1 :a2 :b1 :n1 :end]
            :closed-outcome nil}
           {:statuses statuses
            :done-before-drain? done-before-drain?
            :mid-written mid-written
            :max-concurrent @max-concurrent
            :written @written
            :closed-outcome (deref closed 2000 ::timeout)}))))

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
    {:write-fn identity :on-close 42}
    {:write-fn identity :on-overflow identity}
    {:write-fn identity :write-async-fn (fn [_ s _] (s))}
    {:write-fn identity :buffer-size 0}
    {:write-fn identity :buffer-size -1}
    {:write-fn identity :buffer-size (inc' Long/MAX_VALUE)}
    {:write-fn identity :max-batch 0}
    {:write-fn identity :max-batch -2}
    {:write-fn identity :max-batch (inc' Long/MAX_VALUE)}
    {:write-fn identity :max-batch nil})

  (testing "Long/MAX_VALUE is accepted before coercing integer options to long"
    (is (mailbox/open? (mailbox/create {:write-fn identity
                                        :buffer-size (bigint Long/MAX_VALUE)
                                        :max-batch (bigint Long/MAX_VALUE)}))))

  (testing ":buffer-size nil allows unbounded queueing beyond default-buffer-size"
    (with-executor
      (fn [exec]
        (let [written (atom [])
              {:keys [block! await-entered! release!]} (blocking-gate)
              mb (mailbox/create {:write-fn (fn [v]
                                              (when (zero? v) (block!))
                                              (swap! written conj v))
                                  :executor exec
                                  :buffer-size nil})]
          (mailbox/offer! mb 0)
          (is (await-entered!))
          (let [n (+ mailbox/default-buffer-size 20)
                statuses (mapv #(mailbox/offer! mb %) (range 1 n))]
            (release!)
            @(mailbox/close! mb)
            (is (= {:all-ok? true :count n}
                   {:all-ok? (every? #{:ok} statuses) :count (count @written)}))))))))

(deftest withdraw-and-conditional-offer-test
  (let [written (atom [])
        cb (atom nil)
        mb (mailbox/create {:write-async-fn (fn [item succeed _]
                                              (swap! written conj item)
                                              (reset! cb succeed))
                            :buffer-size 1})
        in-flight (Object.)
        queued [1]
        equal-other [1]
        replacement (Object.)
        r-in-flight (mailbox/offer! mb in-flight (constantly true))
        r-queued (mailbox/offer! mb queued)
        r-skip-full (mailbox/offer! mb replacement (constantly false))
        still-open? (mailbox/open? mb)
        w-in-flight (mailbox/withdraw! mb in-flight)
        w-equal-other (mailbox/withdraw! mb equal-other)
        w-queued (mailbox/withdraw! mb queued)
        w-again (mailbox/withdraw! mb queued)
        r-replacement (mailbox/offer! mb replacement (constantly true))
        closed (mailbox/close! mb)]
    (while @cb
      (let [f (first (reset-vals! cb nil))]
        (f)))
    (is (= {:in-flight :ok
            :queued :ok
            :skip-on-full :skipped
            :still-open? true
            :withdraw-in-flight false
            :withdraw-equal-other false
            :withdraw-queued true
            :withdraw-again false
            :replacement :ok
            :closed nil
            :skip-on-closed :skipped
            :written [in-flight replacement]}
           {:in-flight r-in-flight
            :queued r-queued
            :skip-on-full r-skip-full
            :still-open? still-open?
            :withdraw-in-flight w-in-flight
            :withdraw-equal-other w-equal-other
            :withdraw-queued w-queued
            :withdraw-again w-again
            :replacement r-replacement
            :closed (deref closed 2000 ::timeout)
            :skip-on-closed (mailbox/offer! mb (Object.) (constantly false))
            :written @written}))))
