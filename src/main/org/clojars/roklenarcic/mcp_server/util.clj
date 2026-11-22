(ns org.clojars.roklenarcic.mcp-server.util
  "This namespace provides utility functions used throughout the MCP server
   implementation. It includes helper functions for functional programming,
   map manipulation, async operations, and naming conventions."
  (:require [clojure.walk :refer [walk]])
  (:import (java.util.concurrent CompletableFuture)))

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
  `(zipmap ~(vec (map (comp keyword ->sym) syms)) ~(vec syms)))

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

(defn to-role-list
  "Converts a role or sequence of roles to a vector of wire strings, or nil."
  [roles]
  (when roles
    (mapv #(case %
             :user "user"
             :assistant "assistant"
             (str %))
          (if (sequential? roles) roles [roles]))))

(defn annotations->wire
  "Normalizes :audience to wire role strings, preserving the rest of the annotations."
  [annotations]
  (if-some [audience (:audience annotations)]
    (assoc annotations :audience (to-role-list audience))
    annotations))

(defn papply
  "Apply f to CompletableFuture or a non-future value"
  [p f & args]
  (if (instance? CompletableFuture p)
    (.thenApply ^CompletableFuture p #(apply f % args))
    (apply f p args)))

(defn pcatch
  "Adds catch handler to CompletableFuture, non-future value is left alone."
  [p f & args]
  (if (instance? CompletableFuture p)
    (.exceptionally ^CompletableFuture p #(apply f % args))
    p))

(def runtime-vthreads?
  (memoize
   (fn []
     (and (not clojure.core/*compile-files*)
          (try
            (Class/forName "java.lang.Thread$Builder$OfVirtual")
            true
            (catch ClassNotFoundException _
              false))))))

(defn camelCaseKey
  "Converts a kebab-case keyword to camelCase keyword.
   
   This function converts Clojure-style kebab-case keywords to JavaScript-style
   camelCase keywords, which is useful for JSON serialization.
   
   Parameters:
   - k: keyword to convert
   
   Returns a camelCase keyword.
   
   Examples:
   (camelCaseKey :hello-world) => :helloWorld
   (camelCaseKey :some-long-name) => :someLongName
   (camelCaseKey :simple) => :simple"
  [k]
  (let [sb (StringBuilder.)]
    (loop [[c & more] (name k)
           upper-next false]
      (if c
        (if (= c \-)
          (recur more true)
          (do (.append sb (if upper-next (Character/toUpperCase (char c)) ^Character c)) (recur more false)))
        (keyword (.toString sb))))))

(defn camelcase-keys
  "Recursively transforms all map keys from kebab-case to camelCase.

   This function walks through nested data structures and converts all map keys
   from Clojure-style kebab-case to JavaScript-style camelCase. This is useful
   when preparing data for JSON serialization.

   Special case: the value under the `:_meta` key is left untouched (no key
   transformation, no nested walk). The MCP spec treats `_meta` keys as
   user-defined identifiers (often reverse-DNS or custom formats) and their
   shape must be preserved on the wire.

   Parameters:
   - m: data structure to transform

   Returns the data structure with all map keys converted to camelCase.

   Examples:
   (camelcase-keys {:hello-world 1 :nested-map {:some-key 2}})
   => {:helloWorld 1 :nestedMap {:someKey 2}}

   (camelcase-keys {:_meta {:com.example/tag-name \"v\" :other-key 1}})
   => {:_meta {:com.example/tag-name \"v\" :other-key 1}}"
  {:added "1.1"}
  [m]
  (cond
    (map? m) (reduce-kv
              (fn [acc k v]
                (let [k' (camelCaseKey k)]
                  (assoc acc k' (if (= :_meta k') v (camelcase-keys v)))))
              {}
              m)
    (vector? m) (mapv camelcase-keys m)
    (sequential? m) (doall (map camelcase-keys m))
    :else m))
