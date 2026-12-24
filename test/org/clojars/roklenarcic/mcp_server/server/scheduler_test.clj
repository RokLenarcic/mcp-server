(ns org.clojars.roklenarcic.mcp-server.server.scheduler-test
  (:require [clojure.test :refer [are deftest is testing use-fixtures]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.scheduler :as scheduler]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.util.concurrent ArrayBlockingQueue CompletableFuture CountDownLatch ExecutionException
                                 Executor ExecutorService Executors RejectedExecutionException SynchronousQueue
                                 ThreadPoolExecutor ThreadPoolExecutor$CallerRunsPolicy
                                 ThreadPoolExecutor$DiscardOldestPolicy ThreadPoolExecutor$DiscardPolicy TimeUnit)))

(def ^:dynamic ^ExecutorService *worker*)

(use-fixtures :once
  (fn [tests]
    (binding [*worker* (Executors/newSingleThreadExecutor)]
      (try (tests) (finally (.shutdownNow *worker*))))))

(defn- await-worker! []
  ;; Wait for submissions so far, not for the futures their handlers returned.
  (.get (.submit *worker* ^Runnable (fn [])) 2 TimeUnit/SECONDS))

(defn- scheduled [opts handler]
  (let [scheduler (scheduler/create (merge {:executor *worker* :bucket-fn :user} opts))]
    (rpc/wrap-async handler (scheduler/submitter scheduler))))

(defn- outcome [f]
  (try (deref f 2000 ::timeout)
       (catch ExecutionException e (ex-cause e))))

(deftest scheduler-options-test
  (are [opts] (thrown? clojure.lang.ExceptionInfo
                       (server/add-async-to-dispatch (server/make-dispatch) (merge {:executor *worker*} opts)))
    {:executor nil}
    {:bucket-fn 2}
    {:max-in-flight 0}
    {:max-in-flight-per-bucket -1}
    {:queue-capacity -1}
    {:queue-capacity-per-bucket 1.5}
    {:queue-size 8}))

(deftest executor-configuration-test
  (let [pool (ThreadPoolExecutor. 1 1 0 TimeUnit/SECONDS (ArrayBlockingQueue. 2))
        unbuffered (ThreadPoolExecutor. 1 1 0 TimeUnit/SECONDS (SynchronousQueue.))
        setup #(scheduled {:executor %1 :max-in-flight %2} (fn [_ _ v] v))]
    (try
      (is (= :ok (outcome ((setup pool 2) nil {} :ok))))
      (are [executor limit] (thrown-with-msg? clojure.lang.ExceptionInfo #":executor queue"
                                              (setup executor limit))
        pool 3
        pool nil
        unbuffered 1)
      (doseq [policy [(ThreadPoolExecutor$CallerRunsPolicy.)
                      (ThreadPoolExecutor$DiscardPolicy.)
                      (ThreadPoolExecutor$DiscardOldestPolicy.)]]
        (.setRejectedExecutionHandler pool policy)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"AbortPolicy" (setup pool 2))))
      (finally (.shutdownNow pool) (.shutdownNow unbuffered)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"shut down" (setup pool 2)))))

(deftest inline-execution-fails-without-leaking-a-slot-test
  (let [inline? (atom true)
        worker *worker*
        executor (reify Executor
                   (execute [_ task]
                     (if @inline? (.run task) (.execute worker task))))
        started (atom [])
        run (scheduled {:executor executor :max-in-flight 1 :queue-capacity 0}
                       (fn [_ _ v] (swap! started conj v) v))
        failure (outcome (run nil {} :inline))]
    (reset! inline? false)
    (is (re-find #"inline" (ex-message failure)))
    (is (= [:ok [:ok]] [(outcome (run nil {} :ok)) @started]))))

(deftest fair-selection-and-bindings-test
  (let [hold (CompletableFuture.)
        started (atom [])
        run (scheduled {:max-in-flight 1}
                       (fn [_ {:keys [user]} n]
                         (swap! started conj [user n test-in/*request-tag*])
                         (if (zero? n) hold n)))
        calls (mapv (fn [n user]
                      (binding [test-in/*request-tag* n] (run nil {:user user} n)))
                    (range) [:a :a :a :a :b :b :c])
        _ (await-worker!)
        before @started]
    (binding [test-in/*request-tag* :worker]
      (.complete hold 0)
      (is (= [[[:a 0 0]] [0 1 2 3 4 5 6]
              [[:a 0 0] [:a 1 1] [:b 4 4] [:c 6 6] [:a 2 2] [:b 5 5] [:a 3 3]] :worker]
             [before (mapv outcome calls) @started test-in/*request-tag*])))))

(deftest cancellation-after-admission-test
  (let [task (atom nil)
        executor (reify Executor (execute [_ runnable] (reset! task runnable)))
        cancelled (CompletableFuture.)
        started (atom [])
        run (scheduled {:executor executor :max-in-flight 1 :queue-capacity 0}
                       (fn [_ _ v] (swap! started conj v) v))
        pending (run nil {::mcp/cancelled-future cancelled} :cancelled)]
    (.complete cancelled :stop)
    (let [busy (outcome (run nil {} :busy))]
      (.run ^Runnable @task)
      (let [next-call (run nil {} :next)]
        (.run ^Runnable @task)
        (is (= [429 nil :next [:next]]
               [(:code busy) (outcome pending) (outcome next-call) @started]))))))

(deftest per-bucket-limits-and-cancellation-test
  (let [hold (CompletableFuture.)
        running (CompletableFuture.)
        waiting (CompletableFuture.)
        started (atom [])
        run (scheduled {:max-in-flight 2 :max-in-flight-per-bucket 1
                        :queue-capacity 1 :queue-capacity-per-bucket 1}
                       (fn [_ _ n] (swap! started conj n) (if (= n 1) hold n)))
        call (fn [user n cancel] (run nil {:user user ::mcp/cancelled-future cancel} n))
        a (call :a 1 running)
        b (call :a 2 waiting)
        full (call :a 3 nil)
        ;; A full waiting queue must not block an immediately runnable bucket.
        other (outcome (call :b 4 nil))]
    (.complete waiting "skip queued")
    (.complete running "still running")
    (let [replacement (call :a 5 nil)
          during [(outcome b) (:code (outcome full)) other @started]]
      (.complete hold :finished)
      (is (= [[nil 429 4 [1 4]] :finished 5 [1 4 5]]
             [during (outcome a) (outcome replacement) @started])))))

(deftest zero-wait-and-failure-release-test
  (let [failure (ex-info "broken" {})
        hold (CompletableFuture.)
        run (scheduled {:max-in-flight 1 :queue-capacity 0}
                       (fn [_ _ v] (if (= v :throw) (throw failure) v)))
        first-call (run nil {} hold)
        rejected (run nil {} :overflow)]
    (.completeExceptionally hold failure)
    (is (= [failure 429 failure :ok]
           [(outcome first-call) (:code (outcome rejected))
            (outcome (run nil {} :throw)) (outcome (run nil {} :ok))]))))

(deftest completion-callback-does-not-hold-dispatch-slot-test
  (let [pool (Executors/newFixedThreadPool 2)
        hold (CompletableFuture.)
        release (promise)
        second-started (promise)
        callback-entered (promise)
        run (scheduled {:executor pool :max-in-flight 1}
                       (fn [_ _ n]
                         (if (= n 1) hold (do (deliver second-started true) n))))
        first-call (run nil {} 1)
        second-call (run nil {} 2)]
    (try
      (.thenAccept ^CompletableFuture first-call
                   (fn [_]
                     (deliver callback-entered true)
                     (deref release 5000 nil)))
      (let [finish (future (.complete hold 1))
            during [(deref callback-entered 2000 false) (deref second-started 2000 false)]]
        (deliver release true)
        (is (= [[true true] true 2] [during (outcome finish) (outcome second-call)])))
      (finally (deliver release true) (.shutdownNow pool)))))

(deftest shared-era-admission-and-control-bypass-test
  (let [hold (CompletableFuture.)
        dispatch (-> (server/make-dispatch)
                     (server/assoc-method "hold" (fn [& _] hold) :legacy)
                     (server/add-async-to-dispatch {:executor *worker* :max-in-flight 1 :queue-capacity 0})
                     (server/assoc-notification :client-resp (fn [& _] :reply))
                     (server/assoc-notification "notifications/cancelled" (fn [& _] :cancel)))
        invoke (fn [era method] ((first (get-in dispatch [era method])) (atom {::mcp/initialized? true}) {} {}))
        pending (invoke :legacy "hold")]
    (try
      (is (= [429 :reply :cancel :cancel]
             [(:code (outcome (invoke :modern "tools/list")))
              (invoke :legacy :client-resp)
              (invoke :legacy "notifications/cancelled")
              (invoke :modern "notifications/cancelled")]))
      (finally (.complete hold {}) (outcome pending)))))

(deftest executor-rejection-response-test
  (let [reject (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))
        response (fn [opts method]
                   (let [dispatch (server/add-async-to-dispatch (server/make-dispatch) opts)]
                     (outcome (rpc/handle-parsed (parse/->request method 7) (:modern dispatch) (atom {}) {}))))]
    (are [opts method] (= {:jsonrpc "2.0" :id 7
                           :error {:code 429
                                   :message "Too many concurrent requests. Retry after outstanding requests finish."
                                   :data {:reason "executor_rejected" :retryable true}}}
                          (response opts method))
      {:executor reject} "tools/list"
      {:executor reject} "subscriptions/listen"
      reject "tools/list")))

(deftest legacy-notification-callback-admission-test
  (let [hold (CompletableFuture.)
        calls (atom [])
        seen (atom [])
        user (fn [m]
               (swap! seen conj [(:user m) (get-in m [mcp/operation :method])])
               (:user m))
        dispatch (-> (server/make-dispatch)
                     (server/assoc-method "hold" (constantly hold) :legacy)
                     (server/add-async-to-dispatch {:executor *worker* :bucket-fn user
                                                    :max-in-flight-per-bucket 1}))
        session (atom {::mcp/initialized? true ::mcp/roots :cached
                       :handlers {:roots-changed-callback
                                  #(swap! calls conj (select-keys (c/transport-meta %) [:user ::mcp/submit-callback]))}})
        handle #(rpc/handle-parsed % (:legacy dispatch) session {:user :alice})
        pending (handle (parse/->request "hold" 1))]
    (try
      (let [changed (handle (parse/->notification "notifications/roots/list_changed"))
            unknown (handle (parse/->notification "notifications/progress" {:progressToken "unknown"}))
            before [(contains? @session ::mcp/roots) @calls unknown @seen]]
        (.complete hold {})
        (is (= [[false [] nil [[:alice "hold"] [:alice "notifications/roots/list_changed"]]]
                nil [{:user :alice}]]
               [before (outcome changed) @calls])))
      (finally (.complete hold {}) (outcome pending)))))

(deftest custom-notification-scheduling-test
  (let [methods ["notifications/progress" "notifications/roots/list_changed" "custom"]
        handler (fn [_ _ _] (Thread/currentThread))
        register #(reduce (fn [d method] (server/assoc-notification d method handler)) % methods)
        reject (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))
        async #(server/add-async-to-dispatch % {:executor reject})]
    (doseq [dispatch [(async (register (server/make-dispatch)))
                      (register (async (server/make-dispatch)))]
            era [:legacy :modern]]
      (let [session (atom {::mcp/initialized? true})
            run (fn [method]
                  (let [result ((rpc/resolve-method (get dispatch era) :notification method) session {} {})]
                    (if (instance? CompletableFuture result) (outcome result) result)))]
        (is (= [(Thread/currentThread) (Thread/currentThread) rpc/executor-rejected]
               (mapv run methods)))))))

(deftest rejected-notification-logging-test
  (let [reject (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))]
    (doseq [[executor reason] [[*worker* "queue_full"] [reject "executor_rejected"]]]
      (let [hold (CompletableFuture.)
            dispatch (-> (server/make-dispatch)
                         (server/assoc-method "hold" (constantly hold) :legacy)
                         (server/add-async-to-dispatch {:executor executor :max-in-flight 1 :queue-capacity 0}))
            called? (atom false)
            session (atom {::mcp/initialized? true
                           ::mcp/client-progress {"tok" (fn [_] (reset! called? true))}})
            handle #(rpc/handle-parsed % (:legacy dispatch) session {})
            pending (handle (parse/->request "hold" 1))]
        (try
          (log-test/with-log
            (let [request (outcome (handle (parse/->request "ping" 2)))
                  notification (outcome (handle (parse/->notification "notifications/progress"
                                                                      {:progressToken "tok" :message "private"})))]
              (is (= [429 nil false [(str "Dropped JSON-RPC notification notifications/progress " reason)]]
                     [(get-in request [:error :code]) notification @called?
                      (mapv :message (filter #(= :info (:level %)) (log-test/the-log)))]))))
          (finally (.complete hold {}) (outcome pending)))))))

(deftest nonrecursive-drain-test
  (doseq [reject? [false true]]
    (testing (if reject? "executor rejection" "same worker reuse")
      (let [hold (CompletableFuture.)
            reject (atom false)
            worker *worker*
            executor (reify Executor
                       (execute [_ task]
                         (if @reject (throw (RejectedExecutionException.)) (.execute worker task))))
            run (scheduled {:executor executor :max-in-flight 1 :queue-capacity 3000}
                           (fn [_ _ v] v))
            _ (run nil {} hold)
            queued (mapv #(run nil {:user %} :done) (range 3000))]
        (await-worker!)
        (reset! reject reject?)
        (.complete hold nil)
        (outcome (peek queued))
        (reset! reject false)
        (is (= [{(if reject? "executor_rejected" :done) 3000} :ok]
               [(frequencies (map #(let [v (deref % 0 :stuck)] (get-in v [:data :reason] v)) queued))
                (outcome (run nil {} :ok))]))))))

(deftest concurrent-admission-test
  (let [pool (Executors/newFixedThreadPool 8)
        start (CountDownLatch. 1)
        hold (CompletableFuture.)
        started (atom [])
        run (scheduled {:max-in-flight 8 :max-in-flight-per-bucket 2 :queue-capacity 24}
                       (fn [_ {:keys [user]} _] (swap! started conj user) hold))]
    (try
      (let [attempts (mapv (fn [i]
                             (CompletableFuture/supplyAsync
                              (fn [] (.await start) (run nil {:user (mod i 4)} i)) pool))
                           (range 128))]
        (.countDown start)
        (let [calls (mapv outcome attempts)
              _ (await-worker!)
              before (frequencies @started)]
          (.complete hold :done)
          (is (= [{0 2 1 2 2 2 3 2} {:done 32 429 96} 32]
                 [before (frequencies (map #(let [v (outcome %)] (:code v v)) calls))
                  (count @started)]))))
      (finally (.countDown start) (.complete hold nil) (.shutdownNow pool)))))
