(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.background
  "Library-owned execution defaults and timers for keep-alives and legacy deadlines."
  (:require [clojure.tools.logging :as log])
  (:import (java.util.concurrent ArrayBlockingQueue CompletableFuture Executor Executors ScheduledExecutorService
                                 ScheduledFuture ScheduledThreadPoolExecutor ThreadFactory ThreadPoolExecutor TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

(defn- daemon-factory ^ThreadFactory [name-format]
  (let [n (AtomicLong.)]
    (reify ThreadFactory
      (newThread [_ task]
        (doto (Thread. ^Runnable task (format name-format (.incrementAndGet n)))
          (.setDaemon true))))))

;; Keep the Java 15 baseline and avoid the preview API on Java 19 and 20.
(defonce ^:private virtual-threads
  (delay
    (when (>= (.feature (Runtime/version)) 21)
      (try
        (.invoke (.getMethod Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))
                 nil (object-array 0))
        (catch NoSuchMethodException _ nil)))))

(defn- bounded-pool [name-format size]
  (let [size (int size)]
    (doto (ThreadPoolExecutor. size size 60 TimeUnit/SECONDS (ArrayBlockingQueue. 4096)
                               (daemon-factory name-format))
      (.allowCoreThreadTimeOut true))))

;; Only a rejected writer needs this worker. Each terminating mailbox queues
;; at most one cleanup; rejecting it could strand the resources it must release.
(defonce ^:private emergency-cleanup
  (delay (Executors/newSingleThreadExecutor (daemon-factory "mcp-emergency-cleanup"))))

(defn submit-cleanup! [^Runnable task]
  (.execute ^Executor @emergency-cleanup task))

(defn- default-executor [name-format size]
  ;; The fallback belongs to one role on one server. Expose only Executor so
  ;; shutting down an application pool cannot shut down the shared executor.
  (let [pool (delay (or @virtual-threads (bounded-pool name-format size)))]
    (reify Executor
      (execute [_ task] (.execute ^Executor @pool task)))))

(defn with-defaults [opts]
  (cond-> opts
    (not (contains? opts :executor)) (assoc :executor (default-executor "mcp-handler-%d" 32))
    (not (contains? opts :outbound-executor)) (assoc :outbound-executor (default-executor "mcp-outbound-%d" 50))))

(defonce ^:private default-scheduler
  (delay
    (doto (ScheduledThreadPoolExecutor. 2 (daemon-factory "mcp-background-%d"))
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
