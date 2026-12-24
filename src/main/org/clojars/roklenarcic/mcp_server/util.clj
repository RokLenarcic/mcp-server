(ns org.clojars.roklenarcic.mcp-server.util
  "This namespace provides utility functions used throughout the MCP server
   implementation. It includes helper functions for functional programming,
   map manipulation, and async operations."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate])
  (:import (java.lang ReflectiveOperationException)
           (java.util.concurrent ArrayBlockingQueue CompletableFuture CompletionException ExecutionException Executor ExecutorService Executors ScheduledExecutorService ScheduledFuture ScheduledThreadPoolExecutor ThreadFactory ThreadPoolExecutor TimeUnit)
           (java.util.concurrent.atomic AtomicLong AtomicReference)
           (java.util.concurrent.locks Lock)
           (java.util.function BiConsumer Function)))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/def} defalias
  "Defines `sym` in the current namespace as an alias of the var `target`,
   copying its docstring and arglists. Used to keep public API stable when an
   implementation moves to another namespace."
  [sym target]
  `(do (def ~sym ~target)
       (alter-meta! (var ~sym) merge (select-keys (meta (var ~target)) [:doc :arglists]))
       (var ~sym)))

(defmacro ^:no-doc with-lock
  "Evaluate lock once and hold it for body. Keep executor submission,
   callbacks, future completion and I/O outside the critical section."
  [lock & body]
  `(let [^Lock lock# ~lock]
     (.lock lock#)
     (try ~@body
          (finally (.unlock lock#)))))

(defn once-fn
  "Wraps `f` so it runs at most once across threads; subsequent calls return nil.
   Drops the reference to `f` after the first invocation so captured locals can
   be garbage-collected."
  [f]
  (let [ref (AtomicReference. f)]
    (fn
      ([] (when-let [f (.getAndSet ref nil)] (f)))
      ([a] (when-let [f (.getAndSet ref nil)] (f a)))
      ([a b] (when-let [f (.getAndSet ref nil)] (f a b)))
      ([a b c] (when-let [f (.getAndSet ref nil)] (f a b c)))
      ([a b c & more] (when-let [f (.getAndSet ref nil)] (apply f a b c more))))))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/fn} fn-once
  "Like `fn`, but executes at most once across threads; subsequent calls return nil."
  [& sigs]
  `(once-fn (fn ~@sigs)))

(defalias ?assoc mc/?assoc)

(defn ^:no-doc wire-id-key
  "Canonicalize integer IDs for Java maps, where equal numbers of different
   classes are distinct keys. Keep large IDs exact and string IDs separate."
  [id]
  (if (integer? id)
    (if (<= Long/MIN_VALUE id Long/MAX_VALUE) (long id) (bigint id))
    id))

(defn get-key
  "Reads key k from map m, trying the exact key first, then its string or
   keyword equivalent (or the precomputed `alt-k` in the 3-arity form).
   The equivalent retains any namespace. A present false or nil value is
   returned as is. Returns nil when m is not a map."
  ([m k]
   (when (map? m)
     (let [v (get m k ::none)]
       (if (identical? ::none v)
         (cond
           (string? k) (get m (keyword k))
           (keyword? k) (get m (subs (str k) 1)))
         v))))
  ([m k alt-k]
   (when (map? m)
     (let [v (get m k ::none)]
       (if (identical? ::none v)
         (get m alt-k)
         v)))))

(defn stringify-meta-keys
  "Normalizes top-level keys of a `_meta` map to strings (preserving keyword
   namespaces, e.g. `:com.example/trace-id` -> `\"com.example/trace-id\"`,
   `:progressToken` -> `\"progressToken\"`). Nested values are left untouched.
   Returns `m` as-is when `m` is nil or not a map."
  [m]
  (if (map? m)
    (persistent!
     (reduce-kv (fn [acc k v]
                  (assoc! acc (if (keyword? k) (subs (str k) 1) (str k)) v))
                (transient {})
                m))
    m))

(defn ^:no-doc check-boolean!
  ([k v] (check-boolean! k v false))
  ([k v nilable?]
   (when-not (or (boolean? v) (and nilable? (nil? v)))
     (throw (ex-info (str k " must be a boolean" (when nilable? " or nil")) {k v})))
   v))

(defn ^:no-doc seconds-opt
  "Reads an optional duration in seconds."
  [opts k default]
  (let [v (get opts k default)]
    (when (some? v)
      (when-not (and (integer? v) (<= 1 v Long/MAX_VALUE))
        (throw (ex-info (str k " must be a positive integer in seconds or nil") {k v})))
      (long v))))

(defn ^:no-doc check-optional-fn! [k v]
  (when (and (some? v) (not (ifn? v)))
    (throw (ex-info (str k " must be a function or nil") {k v})))
  v)

(defn ^:no-doc check-optional-executor! [k v]
  (when (and (some? v) (not (instance? Executor v)))
    (throw (ex-info (str k " must be a java.util.concurrent.Executor or nil") {k v})))
  v)

(def ^:private renamed-durations
  {:idle-timeout-ms :idle-timeout
   :init-timeout-ms :init-timeout
   :sse-retention-ms :sse-retention
   :sse-keep-alive-ms :sse-keep-alive
   :ping-interval-ms :ping-interval
   :ping-timeout-ms :ping-timeout
   :ttl-ms :ttl})

(defn ^:no-doc check-unknown-keys!
  ([opts allowed label] (check-unknown-keys! opts allowed label false))
  ([opts allowed label nilable?]
   (when-not (and nilable? (nil? opts))
     (when-not (map? opts)
       (throw (ex-info (str label " expects an options map" (when nilable? " or nil")) {:opts opts})))
     (when-let [unknown (validate/unknown-option-keys opts allowed)]
       (run! (fn [old-key]
               (when-let [k (allowed (renamed-durations old-key))]
                 (throw (ex-info (str "Replace " old-key " with " k " in seconds") {old-key (get opts old-key)}))))
             unknown)
       (throw (ex-info (str "Unknown " label " option(s): " (pr-str unknown))
                       {:unknown unknown}))))))

(defn ^:no-doc unwrap-exception
  "Unwraps CompletionException and ExecutionException layers that have a cause."
  ^Throwable [^Throwable error]
  (if-let [cause (when (or (instance? CompletionException error)
                           (instance? ExecutionException error))
                   (ex-cause error))]
    (recur cause)
    error))

(defn ^:no-doc recoverable-cause
  "Applies the same catch Exception policy to failures wrapped by futures."
  ^Exception [error]
  (let [cause (unwrap-exception error)]
    (if (instance? Exception cause) cause (throw cause))))

(defn ^:no-doc bound-function
  "Like bound-fn* for java.util.function.Function. Reify explicitly so SAM
   proxy conversion doesn't wrap checked exceptions in UndeclaredThrowableException."
  ^Function [f]
  (let [callback (bound-fn* f)]
    (reify Function
      (apply [_ value] (callback value)))))

(defn ^:no-doc bound-bi-consumer
  "Like bound-fn* for java.util.function.BiConsumer."
  ^BiConsumer [f]
  (let [callback (bound-fn* f)]
    (reify BiConsumer
      (accept [_ a b] (callback a b)))))

(defmacro ^:private cf-op
  [fn-name cf-method apply-sync?]
  (let [p 'p
        f 'f
        v 'v
        method-sym (symbol (str "." (name cf-method)))
        arity (fn [extras varargs?]
                (let [params (if varargs?
                               (into [p f] (concat extras '[& args]))
                               (into [p f] extras))
                      call (fn [x]
                             (if varargs?
                               `(apply ~f ~x ~@extras ~'args)
                               `(~f ~x ~@extras)))]
                  `(~params
                    (if (instance? CompletableFuture ~p)
                      (~method-sym ~(with-meta p {:tag `CompletableFuture})
                                   (bound-function (fn [~v] ~(call v))))
                      ~(if apply-sync? (call p) p)))))]
    `(fn ~(symbol (name fn-name))
       ~@(map #(arity % false) [[] '[a] '[a b] '[a b c]])
       ~(arity '[a b c] true))))

(def ^{:arglists '([p f] [p f a] [p f a b] [p f a b c] [p f a b c & args])} papply
  "Apply f to CompletableFuture or a non-future value"
  (cf-op :papply :thenApply true))

(def ^{:arglists '([p f] [p f a] [p f a b] [p f a b c] [p f a b c & args])} pcatch
  "Adds catch handler to CompletableFuture, non-future value is left alone."
  (cf-op :pcatch :exceptionally false))

(def ^:private virtual-threads-available?
  (delay
    (try
      (Class/forName "java.lang.Thread$Builder$OfVirtual")
      true
      (catch ClassNotFoundException _
        false))))

(defn runtime-vthreads? []
  (and (not *compile-files*) @virtual-threads-available?))

(defn ^:no-doc new-daemon-task-executor
  "Creates a virtual-thread executor, or a bounded daemon pool when virtual
   threads are unavailable. The fallback rejects tasks when its queue is full."
  ^ExecutorService [^String fallback-thread-prefix fallback-workers fallback-queue-capacity]
  (or (when (runtime-vthreads?)
        (try
          (-> (.getDeclaredMethod Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))
              (.invoke nil (make-array Class 0)))
          (catch ReflectiveOperationException _
            nil)))
      (let [n (AtomicLong. 0)
            workers (int fallback-workers)
            thread-factory (reify ThreadFactory
                             (newThread [_ task]
                               (doto (Thread. ^Runnable task (str fallback-thread-prefix (.incrementAndGet n)))
                                 (.setDaemon true))))]
        (doto (ThreadPoolExecutor. workers workers 60 TimeUnit/SECONDS
                                   (ArrayBlockingQueue. (int fallback-queue-capacity))
                                   thread-factory)
          (.allowCoreThreadTimeOut true)))))

(defn ^:no-doc new-daemon-scheduler
  "Creates a single-threaded daemon ScheduledExecutorService with
   remove-on-cancel enabled."
  ^ScheduledExecutorService [^String thread-name]
  (doto (ScheduledThreadPoolExecutor.
         1
         (reify ThreadFactory
           (newThread [_ r]
             (doto (Thread. ^Runnable r thread-name) (.setDaemon true)))))
    (.setRemoveOnCancelPolicy true)))

(defn ^:no-doc cancel-timer!
  "Best-effort cancels a ScheduledFuture without interrupting, logging any error."
  [^ScheduledFuture sf label]
  (when sf
    (try (.cancel sf false)
         (catch Exception e (log/error e (str label " timer cancellation failed"))))))

(defn ^:no-doc cancel-timer-atom!
  "Atomically clears a timer atom and cancels any previously installed ScheduledFuture."
  [timer-atom label]
  (cancel-timer! (first (reset-vals! timer-atom nil)) label))

(defn ^:no-doc install-timer!
  "Publish a scheduled timer, then check for closure that raced installation."
  [timer-atom sf open? label]
  (when sf
    (reset! timer-atom sf)
    (when-not (open?)
      (cancel-timer-atom! timer-atom label))))
