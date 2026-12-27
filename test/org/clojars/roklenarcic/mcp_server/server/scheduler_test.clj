(ns org.clojars.roklenarcic.mcp-server.server.scheduler-test
  (:require [clojure.test :refer [are deftest is testing use-fixtures]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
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
  (let [execute (scheduler/create (get opts :executor *worker*)
                                  (merge {:bucket-fn :user} (dissoc opts :executor)))]
    (fn [request params] (execute handler (assoc request :method "work") params))))

(defn- outcome [f]
  (try (deref f 2000 ::timeout)
       (catch ExecutionException e (ex-cause e))))

(deftest scheduler-options-test
  (are [opts] (thrown? clojure.lang.ExceptionInfo
                       (test-in/test-server {:executor *worker* :scheduling opts}))
    false
    {:executor *worker*}
    {:bucket-fn 2}
    {:max-in-flight 0}
    {:max-in-flight-per-bucket -1}
    {:queue-capacity -1}
    {:queue-capacity-per-bucket 1.5}
    {:queue-size 8}))

(deftest executor-configuration-test
  (let [pool (ThreadPoolExecutor. 1 1 0 TimeUnit/SECONDS (ArrayBlockingQueue. 2))
        unbuffered (ThreadPoolExecutor. 1 1 0 TimeUnit/SECONDS (SynchronousQueue.))
        setup #(scheduled {:executor %1 :max-in-flight %2} (fn [_ v] v))]
    (try
      (are [executor limit] (= :ok (outcome ((setup executor limit) {} :ok)))
        pool 3
        pool nil
        unbuffered 1)
      (is (identical? pool (:outbound-executor (test-in/test-server {:outbound-executor pool}))))
      (doseq [policy [(ThreadPoolExecutor$CallerRunsPolicy.)
                      (ThreadPoolExecutor$DiscardPolicy.)
                      (ThreadPoolExecutor$DiscardOldestPolicy.)]]
        (.setRejectedExecutionHandler pool policy)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"AbortPolicy" (setup pool 2)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #":outbound-executor.*AbortPolicy"
                              (test-in/test-server {:outbound-executor pool}))))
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
                       (fn [_ v] (swap! started conj v) v))
        failure (outcome (run {} :inline))]
    (reset! inline? false)
    (is (re-find #"inline" (ex-message failure)))
    (is (= [:ok [:ok]] [(outcome (run {} :ok)) @started]))))

(deftest fair-selection-and-bindings-test
  (let [hold (CompletableFuture.)
        started (atom [])
        run (scheduled {:max-in-flight 1}
                       (fn [{{:keys [user]} :transport-meta} n]
                         (swap! started conj [user n test-in/*request-tag*])
                         (if (zero? n) hold n)))
        calls (mapv (fn [n user]
                      (binding [test-in/*request-tag* n] (run {:transport-meta {:user user}} n)))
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
        cancellation (cancel/lifecycle)
        started (atom [])
        run (scheduled {:executor executor :max-in-flight 1 :queue-capacity 0}
                       (fn [_ v] (swap! started conj v) v))
        pending (run {:lifecycle cancellation} :cancelled)]
    (let [busy (outcome (run {} :busy))]
      ;; The executor starts the admitted task during transport cleanup,
      ;; before the application cancellation signal has been delivered.
      (cancel/on-cancel! cancellation #(.run ^Runnable @task))
      (cancel/cancel! cancellation :stop)
      (let [next-call (run {} :next)]
        (.run ^Runnable @task)
        (is (= [429 nil :next [:next]]
               [(:code busy) (outcome pending) (outcome next-call) @started]))))))

(deftest per-bucket-limits-and-cancellation-test
  (let [hold (CompletableFuture.)
        running (cancel/lifecycle)
        waiting (cancel/lifecycle)
        started (atom [])
        run (scheduled {:max-in-flight 2 :max-in-flight-per-bucket 1
                        :queue-capacity 1 :queue-capacity-per-bucket 1}
                       (fn [_ n] (swap! started conj n) (if (= n 1) hold n)))
        call (fn [user n cancel] (run {:transport-meta {:user user} :lifecycle cancel} n))
        a (call :a 1 running)
        b (call :a 2 waiting)
        full (call :a 3 nil)
        ;; A full waiting queue must not block an immediately runnable bucket.
        other (outcome (call :b 4 nil))]
    (cancel/cancel! waiting "skip queued")
    (cancel/cancel! running "still running")
    (let [replacement (call :a 5 nil)
          during [(outcome b) (:code (outcome full)) other @started]]
      (.complete hold :finished)
      (is (= [[nil 429 4 [1 4]] :finished 5 [1 4 5]]
             [during (outcome a) (outcome replacement) @started])))))

(deftest zero-wait-and-failure-release-test
  (let [failure (ex-info "broken" {})
        hold (CompletableFuture.)
        run (scheduled {:max-in-flight 1 :queue-capacity 0}
                       (fn [_ v] (if (= v :throw) (throw failure) v)))
        first-call (run {} hold)
        rejected (run {} :overflow)]
    (.completeExceptionally hold failure)
    (is (= [failure 429 failure :ok]
           [(outcome first-call) (:code (outcome rejected))
            (outcome (run {} :throw)) (outcome (run {} :ok))]))))

(deftest completion-callback-does-not-hold-dispatch-slot-test
  (let [pool (Executors/newFixedThreadPool 2)
        hold (CompletableFuture.)
        release (promise)
        second-started (promise)
        callback-entered (promise)
        run (scheduled {:executor pool :max-in-flight 1}
                       (fn [_ n]
                         (if (= n 1) hold (do (deliver second-started true) n))))
        first-call (run {} 1)
        second-call (run {} 2)]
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
        calls (atom [])
        dispatch (-> (server/make-dispatch)
                     (server/assoc-method "hold" (fn [& _] hold) :legacy)
                     (server/assoc-notification :client-resp (fn [& _] (swap! calls conj :reply)))
                     (server/assoc-notification "notifications/cancelled" (fn [& _] (swap! calls conj :cancel))))
        srv (test-in/test-server {:executor *worker* :dispatch dispatch
                                  :scheduling {:max-in-flight 1 :queue-capacity 0}})
        session (runtime/new-session srv {::mcp/initialized? true})
        invoke (fn [era parsed] (test-in/dispatch (if (= era :legacy) session srv) (get dispatch era) parsed))
        pending (invoke :legacy (parse/->request "hold" 1))]
    (try
      (is (= [429 nil nil nil [:reply :cancel :cancel]]
             [(get-in (outcome (invoke :modern (parse/->request "tools/list" 2))) [:error :code])
              (invoke :legacy (parse/->notification :client-resp))
              (invoke :legacy (parse/->notification "notifications/cancelled"))
              (invoke :modern (parse/->notification "notifications/cancelled"))
              @calls]))
      (finally (.complete hold {}) (outcome pending)))))

(deftest listener-registration-holds-slot-only-until-handler-returns-test
  (let [entered (promise)
        release (promise)
        srv (test-in/test-server {:executor *worker*
                                  :scheduling {:max-in-flight 1 :queue-capacity 0}
                                  :max-subscription-listeners 1
                                  :on-subscribe (fn [_ accepted]
                                                  (deliver entered true)
                                                  (deref release 5000 nil)
                                                  accepted)})
        mb (mailbox/create {:write-fn identity})
        listen (fn [id]
                 (test-in/dispatch srv (:modern (:dispatch @srv))
                                   (parse/->request "subscriptions/listen" {:_meta (test-in/modern-meta)} id) {::mcp/outbound-mailbox mb}))
        pending (listen 1)]
    (try
      (is (deref entered 2000 false))
      (let [busy (deref (listen 2) 0 nil)]
        (deliver release true)
        (await-worker!)
        (let [full (outcome (listen 3))
              open? (not (.isDone ^CompletableFuture pending))]
          (server/stop-subscriptions srv)
          (is (= [429 "queue_full" -32000 true "complete"]
                 [(get-in busy [:error :code]) (get-in busy [:error :data :reason])
                  (get-in full [:error :code]) open? (get-in (outcome pending) [:result :resultType])]))))
      (finally
        (deliver release true)
        (server/stop-subscriptions srv)))))

(deftest listener-failure-does-not-release-another-requests-slot-test
  (let [execute (scheduler/create *worker* {:max-in-flight 1 :queue-capacity 0})
        listener (CompletableFuture.)
        work (CompletableFuture.)
        failure (ex-info "Delivery failed" {})
        listen (execute (constantly listener) {:method "subscriptions/listen"} nil)]
    (await-worker!)
    (let [running (execute (constantly work) {:method "work"} nil)]
      (.completeExceptionally listener failure)
      (let [busy (execute (constantly :unexpected) {:method "work"} nil)]
        (.complete work :done)
        (is (= [failure rpc/queue-full :done]
               (mapv outcome [listen busy running])))))))

(deftest queued-listener-cancellation-test
  (let [execute (scheduler/create *worker* {:max-in-flight 1 :queue-capacity 1})
        hold (CompletableFuture.)
        cancellation (cancel/lifecycle)
        calls (atom [])
        listen (fn [id cancel]
                 (execute (fn [_ n] (swap! calls conj n) n) {:lifecycle cancel :method "subscriptions/listen"} id))
        work (execute (constantly hold) {:method "work"} nil)
        waiting (listen 1 cancellation)
        replacement (.thenCompose (cancel/cancelled-future cancellation) (fn [_] (listen 2 nil)))]
    (try
      (await-worker!)
      (cancel/cancel! cancellation :stop)
      (.complete hold :ok)
      (is (= [:ok nil 2 [2]]
             [(outcome work) (outcome waiting) (outcome replacement) @calls]))
      (finally (.complete hold :ok)))))

(deftest executor-rejection-response-test
  (let [reject (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))
        srv (test-in/test-server {:executor reject})
        response #(outcome (test-in/dispatch srv (:modern (:dispatch @srv))
                                             (parse/->request % 7)))]
    (are [method] (= {:jsonrpc "2.0" :id 7
                      :error {:code 429
                              :message "Too many concurrent requests. Retry after outstanding requests finish."
                              :data {:reason "executor_rejected" :retryable true}}}
                     (response method))
      "tools/list"
      "subscriptions/listen")))

(deftest legacy-notification-callback-admission-test
  (let [hold (CompletableFuture.)
        calls (atom [])
        seen (atom [])
        user (fn [m]
               (swap! seen conj [(:user m) (get-in m [mcp/operation :method])])
               (:user m))
        dispatch (server/assoc-method (server/make-dispatch) "hold" (constantly hold) :legacy)
        srv (test-in/test-server {:executor *worker* :dispatch dispatch
                                  :scheduling {:bucket-fn user :max-in-flight-per-bucket 1}})
        _ (legacy/set-roots-changed-callback srv
                                             #(swap! calls conj (select-keys (c/transport-meta %) [:user ::mcp/submit-callback])))
        session (runtime/new-session srv {::mcp/initialized? true ::mcp/roots :cached})
        handle #(test-in/dispatch session (:legacy dispatch)
                                  % {:transport-meta {:user :alice}})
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
        caller (Thread/currentThread)
        threads (atom [])
        handler (fn [& _] (swap! threads conj (identical? caller (Thread/currentThread))))
        dispatch (reduce #(server/assoc-notification %1 %2 handler) (server/make-dispatch) methods)
        srv (test-in/test-server {:dispatch dispatch :executor *worker*})
        session (runtime/new-session srv {::mcp/initialized? true})]
    (doseq [[era target] [[:legacy session] [:modern srv]]
            method methods]
      (when-let [f (test-in/dispatch target (get dispatch era)
                                     (parse/->notification method))]
        (outcome f)))
    (is (= [true true false true true false] @threads))))

(deftest rejected-notification-logging-test
  (let [reject (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))]
    (doseq [[executor reason] [[*worker* "queue_full"] [reject "executor_rejected"]]]
      (let [hold (CompletableFuture.)
            dispatch (server/assoc-method (server/make-dispatch) "hold" (constantly hold) :legacy)
            srv (test-in/test-server {:dispatch dispatch :executor executor
                                      :scheduling {:max-in-flight 1 :queue-capacity 0}})
            called? (atom false)
            session (runtime/new-session srv {::mcp/initialized? true
                                              ::mcp/client-progress {"tok" (fn [_] (reset! called? true))}})
            handle #(test-in/dispatch session (:legacy dispatch) %)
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
                           (fn [_ v] v))
            _ (run {} hold)
            queued (mapv #(run {:transport-meta {:user %}} :done) (range 3000))]
        (await-worker!)
        (reset! reject reject?)
        (.complete hold nil)
        (outcome (peek queued))
        (reset! reject false)
        (is (= [{(if reject? "executor_rejected" :done) 3000} :ok]
               [(frequencies (map #(let [v (deref % 0 :stuck)] (get-in v [:data :reason] v)) queued))
                (outcome (run {} :ok))]))))))

(deftest concurrent-admission-test
  (let [pool (Executors/newFixedThreadPool 8)
        start (CountDownLatch. 1)
        hold (CompletableFuture.)
        started (atom [])
        run (scheduled {:max-in-flight 8 :max-in-flight-per-bucket 2 :queue-capacity 24}
                       (fn [{{:keys [user]} :transport-meta} _] (swap! started conj user) hold))]
    (try
      (let [attempts (mapv (fn [i]
                             (CompletableFuture/supplyAsync
                              (fn [] (.await start) (run {:transport-meta {:user (mod i 4)}} i)) pool))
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
