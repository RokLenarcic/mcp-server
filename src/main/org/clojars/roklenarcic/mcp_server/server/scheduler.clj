(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.scheduler
  "Bounded handler execution shared by all methods and transports of one server."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util HashMap LinkedHashSet)
           (java.util.concurrent CompletableFuture Executor ExecutorService RejectedExecutionException
                                 ThreadPoolExecutor ThreadPoolExecutor$CallerRunsPolicy
                                 ThreadPoolExecutor$DiscardOldestPolicy ThreadPoolExecutor$DiscardPolicy)
           (java.util.concurrent.locks ReentrantLock)))

(defn- capacity [opts k default]
  (let [n (get opts k default)]
    (if (= 0 n) 0 (bounded/validate-limit k n))))

(defn- check-pool! [^ThreadPoolExecutor pool max-in-flight]
  (let [policy (.getRejectedExecutionHandler pool)
        queue (.getQueue pool)
        ;; Workers can all submit successors before returning to the pool.
        capacity (+ (.size queue) (.remainingCapacity queue))]
    (when (or (instance? ThreadPoolExecutor$CallerRunsPolicy policy)
              (instance? ThreadPoolExecutor$DiscardPolicy policy)
              (instance? ThreadPoolExecutor$DiscardOldestPolicy policy))
      (throw (ex-info ":executor must throw RejectedExecutionException on rejection; use AbortPolicy"
                      {:rejection-policy (class policy)})))
    (when (< capacity (or max-in-flight Integer/MAX_VALUE))
      (throw (ex-info (if max-in-flight
                        ":executor queue capacity must be at least :max-in-flight"
                        ":executor queue must be unbounded when :max-in-flight is nil")
                      {:executor-queue-capacity capacity :max-in-flight max-in-flight})))))

(defn- checked-executor [^Executor executor max-in-flight]
  (when-not (instance? Executor executor)
    (throw (ex-info ":executor must be a java.util.concurrent.Executor" {:executor executor})))
  (when (and (instance? ExecutorService executor) (.isShutdown ^ExecutorService executor))
    (throw (ex-info ":executor is already shut down" {:executor executor})))
  (when (instance? ThreadPoolExecutor executor)
    (check-pool! executor max-in-flight))
  (reify Executor
    (execute [_ task]
      ;; The same worker may legally run its successor after execute returns.
      (let [caller (volatile! (Thread/currentThread))]
        (.execute executor #(if (identical? @caller (Thread/currentThread))
                              (vreset! caller :inline)
                              (.run task)))
        (when (identical? :inline @caller)
          (throw (ex-info ":executor must offload tasks, not run them inline" {:executor executor})))
        (vreset! caller nil)))))

(defn- scheduler [executor {:keys [bucket-fn] :as opts}]
  (util/check-unknown-keys! opts #{:bucket-fn :max-in-flight :queue-capacity
                                   :max-in-flight-per-bucket :queue-capacity-per-bucket}
                            ":scheduling" true)
  (util/check-optional-fn! :bucket-fn bucket-fn)
  (let [max-in-flight (bounded/validate-limit-opt opts :max-in-flight 32)]
    {:executor (checked-executor executor max-in-flight)
     :bucket-fn (or bucket-fn (constantly nil))
     :max-in-flight max-in-flight
     :max-in-flight-per-bucket (bounded/validate-limit-opt opts :max-in-flight-per-bucket nil)
     :queue-capacity (capacity opts :queue-capacity 1024)
     :queue-capacity-per-bucket (capacity opts :queue-capacity-per-bucket nil)
     :lock (ReentrantLock.)
     :running (volatile! 0)
     :queued (volatile! 0)
     :buckets (HashMap.)
     :ready (LinkedHashSet.)}))

;; Linked sets give FIFO order and constant-time removal on cancellation.
;; Both buckets and tasks have identity equality. All mutations are under lock.
(deftype Bucket [key running ^LinkedHashSet pending])
(deftype Task [key invoke ^CompletableFuture result])

(defn- pending ^LinkedHashSet [^Bucket bucket] (.-pending bucket))
(defn- result ^CompletableFuture [^Task task] (.-result task))

(defn- full? [limit n]
  (and limit (>= (long n) (long limit))))

(defn- pop-first! [^LinkedHashSet items]
  (let [it (.iterator items)
        item (.next it)]
    (.remove it)
    item))

(defn- eligible? [{:keys [max-in-flight-per-bucket]} ^Bucket bucket]
  (and (not (.isEmpty (pending bucket)))
       (not (full? max-in-flight-per-bucket @(.-running bucket)))))

(defn- reserve! [{:keys [running ^LinkedHashSet ready] :as scheduler} ^Bucket bucket task]
  (vswap! running inc)
  (vswap! (.-running bucket) inc)
  (when (eligible? scheduler bucket)
    (.add ready bucket))
  task)

(defn- admit!
  "An available slot with no earlier eligible work needs no queue space."
  [{:keys [^HashMap buckets ^LinkedHashSet ready running queued lock max-in-flight
           max-in-flight-per-bucket queue-capacity queue-capacity-per-bucket] :as scheduler}
   ^Task task]
  (util/with-lock lock
    (let [key (.-key task)
          ^Bucket bucket (.get buckets key)
          wait? (or (full? max-in-flight @running)
                    (and bucket (full? max-in-flight-per-bucket @(.-running bucket))))]
      (if (and wait? (or (full? queue-capacity @queued)
                         (full? queue-capacity-per-bucket (if bucket (.size (pending bucket)) 0))))
        :full
        (let [^Bucket bucket (or bucket
                                 (let [b (Bucket. key (volatile! 0) (LinkedHashSet. 2))]
                                   (.put buckets key b)
                                   b))]
          (if wait?
            (do (.add (pending bucket) task)
                (vswap! queued inc)
                (when (eligible? scheduler bucket) (.add ready bucket))
                :queued)
            (do (reserve! scheduler bucket task) :start)))))))

(defn- forget-idle! [^HashMap buckets ^Bucket bucket]
  (when (and (zero? @(.-running bucket)) (.isEmpty (pending bucket)))
    (.remove buckets (.-key bucket))))

(defn- cancel-queued!
  [{:keys [^HashMap buckets ^LinkedHashSet ready queued lock]} ^Task task]
  (when (util/with-lock lock
          (when-let [^Bucket bucket (.get buckets (.-key task))]
            (when (.remove (pending bucket) task)
              (vswap! queued dec)
              (when (.isEmpty (pending bucket)) (.remove ready bucket))
              (forget-idle! buckets bucket)
              true)))
    (.complete (result task) nil)))

(defn- release!
  "One completion can make at most one more task runnable. Reserve it in
   the same critical section, so new arrivals cannot jump the ready queue."
  [{:keys [^HashMap buckets ^LinkedHashSet ready running queued lock] :as scheduler} ^Task task]
  (util/with-lock lock
    (let [^Bucket bucket (.get buckets (.-key task))]
      (vswap! running dec)
      (vswap! (.-running bucket) dec)
      (when (eligible? scheduler bucket) (.add ready bucket))
      (forget-idle! buckets bucket))
    (when-not (.isEmpty ready)
      (let [^Bucket next-bucket (pop-first! ready)]
        (vswap! queued dec)
        (reserve! scheduler next-bucket (pop-first! (pending next-bucket)))))))

(defn- run-task! [^Task task finish!]
  (try
    (let [ret ((.-invoke task))]
      (if (instance? CompletableFuture ret)
        (.whenComplete ^CompletableFuture ret (fn [value error] (finish! value error)))
        (finish! ret nil)))
    (catch Throwable t (finish! nil t))))

(defn- start! [{:keys [^Executor executor] :as scheduler} task]
  ;; checked-executor never runs accepted work inline. Only submission
  ;; failures can drain the backlog on this stack.
  (loop [^Task task task]
    (let [finish! (util/fn-once [value error]
                    ;; Response callbacks can block on transport I/O.
                                (when-let [next-task (release! scheduler task)]
                                  (start! scheduler next-task))
                                (if error
                                  (.completeExceptionally (result task) error)
                                  (.complete (result task) value)))
          failure (try (.execute executor #(run-task! task finish!))
                       (catch Throwable t t))]
      (when failure
        (let [next-task (release! scheduler task)]
          (if (instance? RejectedExecutionException failure)
            (.complete (result task) rpc/executor-rejected)
            (.completeExceptionally (result task) failure))
          (when next-task (recur next-task)))))))

(defn- submitter [{:keys [bucket-fn] :as scheduler}]
  (fn [req-meta ^CompletableFuture cancelled invoke]
    (let [result (CompletableFuture.)
          task (Task. (bucket-fn req-meta) invoke result)]
      (case (admit! scheduler task)
        :start (start! scheduler task)
        :queued (when cancelled
                  (.whenComplete cancelled (fn [_ _] (cancel-queued! scheduler task))))
        :full (.complete result rpc/queue-full))
      result)))

(defn- submit-listener [executor invoke]
  ;; A listener can live for the whole connection. Its own admission limits
  ;; apply instead of reserving a request slot for that lifetime.
  (try
    (-> (CompletableFuture/supplyAsync invoke executor)
        (.thenCompose (fn [ret]
                        (if (instance? CompletableFuture ret)
                          ret
                          (CompletableFuture/completedFuture ret)))))
    (catch RejectedExecutionException _
      (CompletableFuture/completedFuture rpc/executor-rejected))))

(defn create
  "Build the server's execution policy for resolved handlers, or nil for inline
   execution. The resolved handler already includes all dispatch middleware."
  [executor opts]
  (when (and (some? opts) (nil? executor))
    (throw (ex-info ":scheduling requires :executor" {:scheduling opts})))
  (when (some? executor)
    (let [sched (scheduler executor opts)
          submit (submitter sched)]
      (fn execute-handler [method handler context req-meta params]
        (case method
          ;; These must make progress even when every worker is blocked.
          (:client-resp "notifications/cancelled" "notifications/initialized")
          (handler context req-meta params)

          ;; Resolve progress callbacks and invalidate roots before admission.
          ("notifications/roots/list_changed" "notifications/progress")
          (handler context (assoc req-meta ::mcp/submit-callback submit) params)

          (let [cancelled (rpc/cancelled-future req-meta)
                invoke (bound-fn []
                         (when-not (rpc/cancelled? cancelled)
                           (handler context req-meta params)))]
            (cond
              (rpc/cancelled? cancelled) (CompletableFuture/completedFuture nil)
              (= method "subscriptions/listen") (submit-listener (:executor sched) invoke)
              :else (submit req-meta cancelled invoke))))))))
