(ns org.clojars.roklenarcic.mcp-server.util
  "This namespace provides utility functions used throughout the MCP server
   implementation. It includes helper functions for functional programming,
   map manipulation, and async operations."
  (:require [clojure.walk :refer [walk]])
  (:import (java.util.concurrent CompletableFuture ExecutorService Executors ThreadFactory)
           (java.util.concurrent.atomic AtomicLong AtomicReference)
           (java.util.function Function)))

(defn- ->sym
  "Extract a symbol from the form.

  They symbol extracted will be:
  - the first symbol not in function name function call position.
  - the first keyword in function call position

  e.g. (->sym '(1 23 (inc {:a a}))) -> 'a'
       (->sym '(:x y)) -> 'x'
       (->sym '(inc y)) -> 'y'"
  [form]
  (walk ->sym
        #(if (coll? %) (first (filter symbol? %)) (when (symbol? %) %))
        (cond (and (seq? form) (symbol? (first form))) (rest form)
              (and (seq? form) (keyword? (first form))) (symbol (name (first form)))
              (map? form) (mapcat identity form)
              :else form)))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/def} defalias
  "Defines `sym` in the current namespace as an alias of the var `target`,
   copying its docstring and arglists. Used to keep public API stable when an
   implementation moves to another namespace."
  [sym target]
  `(do (def ~sym ~target)
       (alter-meta! (var ~sym) merge (select-keys (meta (var ~target)) [:doc :arglists]))
       (var ~sym)))

(defmacro map-of
  "Creates map with symbol names as keywords as keys and
   symbol values as values.

   Example: (map-of id name) => {:id id :name name}"
  [& syms]
  (zipmap (map (comp keyword ->sym) syms) syms))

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

(defn ?assoc
  ([m k v] (if (nil? v) m (assoc m k v)))
  ([m k v & kvs]
   (let [ret (?assoc m k v)]
     (if kvs
       (if (next kvs)
         (recur ret (first kvs) (second kvs) (nnext kvs))
         (throw (IllegalArgumentException.
                 "?assoc expects even number of arguments after map/vector, found odd number")))
       ret))))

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

(defn to-role-list
  "Converts a role, sequential collection, or set of roles to a vector of
   wire strings, or nil. Keywords are converted to their unqualified names."
  [roles]
  (when roles
    (mapv #(if (keyword? %) (name %) (str %))
          (if (or (sequential? roles) (set? roles)) roles [roles]))))

(defn annotations->wire
  "Normalizes :audience to wire role strings, preserving the rest of the annotations."
  [annotations]
  (if-some [audience (:audience annotations)]
    (assoc annotations :audience (to-role-list audience))
    annotations))

(defn papply
  "Apply f to CompletableFuture or a non-future value"
  ([p f]
   (if (instance? CompletableFuture p)
     (.thenApply ^CompletableFuture p (reify Function (apply [_ v] (f v))))
     (f p)))
  ([p f a]
   (if (instance? CompletableFuture p)
     (.thenApply ^CompletableFuture p (reify Function (apply [_ v] (f v a))))
     (f p a)))
  ([p f a b]
   (if (instance? CompletableFuture p)
     (.thenApply ^CompletableFuture p (reify Function (apply [_ v] (f v a b))))
     (f p a b)))
  ([p f a b c]
   (if (instance? CompletableFuture p)
     (.thenApply ^CompletableFuture p (reify Function (apply [_ v] (f v a b c))))
     (f p a b c)))
  ([p f a b c & args]
   (if (instance? CompletableFuture p)
     (.thenApply ^CompletableFuture p (reify Function (apply [_ v] (apply f v a b c args))))
     (apply f p a b c args))))

(defn- compose-result [res]
  (if (instance? CompletableFuture res)
    res
    (CompletableFuture/completedFuture res)))

(defn pcompose
  "Apply f to CompletableFuture or a non-future value, flattening when f
   returns a CompletableFuture."
  ([p f]
   (if (instance? CompletableFuture p)
     (.thenCompose ^CompletableFuture p (reify Function (apply [_ v] (compose-result (f v)))))
     (f p)))
  ([p f a]
   (if (instance? CompletableFuture p)
     (.thenCompose ^CompletableFuture p (reify Function (apply [_ v] (compose-result (f v a)))))
     (f p a)))
  ([p f a b]
   (if (instance? CompletableFuture p)
     (.thenCompose ^CompletableFuture p (reify Function (apply [_ v] (compose-result (f v a b)))))
     (f p a b)))
  ([p f a b c]
   (if (instance? CompletableFuture p)
     (.thenCompose ^CompletableFuture p (reify Function (apply [_ v] (compose-result (f v a b c)))))
     (f p a b c)))
  ([p f a b c & args]
   (if (instance? CompletableFuture p)
     (.thenCompose ^CompletableFuture p
                   (reify Function (apply [_ v] (compose-result (apply f v a b c args)))))
     (apply f p a b c args))))

(defn pcatch
  "Adds catch handler to CompletableFuture, non-future value is left alone."
  ([p f]
   (if (instance? CompletableFuture p)
     (.exceptionally ^CompletableFuture p (reify Function (apply [_ ex] (f ex))))
     p))
  ([p f a]
   (if (instance? CompletableFuture p)
     (.exceptionally ^CompletableFuture p (reify Function (apply [_ ex] (f ex a))))
     p))
  ([p f a b]
   (if (instance? CompletableFuture p)
     (.exceptionally ^CompletableFuture p (reify Function (apply [_ ex] (f ex a b))))
     p))
  ([p f a b c]
   (if (instance? CompletableFuture p)
     (.exceptionally ^CompletableFuture p (reify Function (apply [_ ex] (f ex a b c))))
     p))
  ([p f a b c & args]
   (if (instance? CompletableFuture p)
     (.exceptionally ^CompletableFuture p (reify Function (apply [_ ex] (apply f ex a b c args))))
     p)))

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
  "Creates a virtual-thread executor, or a daemon cached pool on older JDKs."
  ^ExecutorService [^String fallback-thread-prefix]
  (if (runtime-vthreads?)
    (-> (.getDeclaredMethod Executors "newVirtualThreadPerTaskExecutor" (make-array Class 0))
        (.invoke nil (make-array Class 0)))
    (let [n (AtomicLong. 0)]
      (Executors/newCachedThreadPool
       (reify ThreadFactory
         (newThread [_ task]
           (doto (Thread. ^Runnable task (str fallback-thread-prefix (.incrementAndGet n)))
             (.setDaemon true))))))))
