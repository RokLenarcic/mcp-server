(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.background
  "Library-owned execution defaults and timers for keep-alives and legacy deadlines."
  (:require [clojure.tools.logging :as log])
  (:import (java.util.concurrent ArrayBlockingQueue CompletableFuture Executor Executors ScheduledExecutorService
                                 ScheduledFuture ScheduledThreadPoolExecutor ThreadFactory ThreadPoolExecutor
                                 ThreadPoolExecutor$AbortPolicy TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

(defn- daemon-factory ^ThreadFactory [prefix]
  (let [n (AtomicLong.)]
    (reify ThreadFactory
      (newThread [_ task]
        (doto (Thread. ^Runnable task (str prefix (.incrementAndGet n)))
          (.setDaemon true))))))

;; Keep the Java 15 baseline and avoid the preview API on Java 19 and 20.
(defonce ^:private virtual-threads
  (delay
    (when (>= (.feature (Runtime/version)) 21)
      (try
        (.invoke (.getMethod Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))
                 nil (object-array 0))
        (catch NoSuchMethodException _ nil)))))

(defn- platform-pool [prefix size]
  ;; Grow on submission before queuing, but retain no idle workers indefinitely.
  (doto (ThreadPoolExecutor. size size 60 TimeUnit/SECONDS (ArrayBlockingQueue. 4096)
                             (daemon-factory prefix) (ThreadPoolExecutor$AbortPolicy.))
    (.allowCoreThreadTimeOut true)))

(defn- default-executor [prefix size]
  ;; The fallback belongs to one role on one server. Expose only Executor so
  ;; shutting down an application pool cannot shut down the shared executor.
  (let [pool (delay (or @virtual-threads (platform-pool prefix size)))]
    (reify Executor
      (execute [_ task] (.execute ^Executor @pool task)))))

(defn with-defaults [opts]
  (cond-> opts
    (not (contains? opts :executor)) (assoc :executor (default-executor "mcp-handler-" 32))
    (not (contains? opts :outbound-executor)) (assoc :outbound-executor (default-executor "mcp-outbound-" 50))))

(def ^:private default-scheduler
  (delay
    (doto (ScheduledThreadPoolExecutor. 2 (daemon-factory "mcp-background-"))
      (.setRemoveOnCancelPolicy true))))

(defn scheduler ^ScheduledExecutorService [server]
  (or (:scheduled-executor server) @default-scheduler))

(defn- cancel-when-done! [^CompletableFuture done ^ScheduledFuture timer label]
  ;; Also runs if completion raced the scheduler returning the timer.
  (when timer
    (.whenComplete done
                   (fn [_ _]
                     (try (.cancel timer false)
                          (catch Exception e (log/error e (str label " timer cancellation failed")))))))
  nil)

(defn schedule-until!
  "Cancel the deadline when done settles. The task must arbitrate concurrent completion."
  [server done seconds ^Runnable task]
  (cancel-when-done! done (.schedule (scheduler server) task (long seconds) TimeUnit/SECONDS) "Deadline"))

(defn schedule-periodic-until!
  "Run at fixed rate starting after one interval. A tick racing completion
   must check whether its transport is still open."
  [server done interval unit ^Runnable task]
  (let [period (long interval)]
    (cancel-when-done! done (.scheduleAtFixedRate (scheduler server) task period period unit) "Keep-alive")))
