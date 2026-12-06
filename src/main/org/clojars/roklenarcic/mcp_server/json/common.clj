(ns ^:no-doc org.clojars.roklenarcic.mcp-server.json.common
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import (java.io EOFException)
           (java.util.concurrent ConcurrentHashMap)))

(def ^:private ^:const default-max-key-cache-entries 4096)

(defn- valid-keyword-key? [^String s]
  (let [n (.length s)]
    (when (pos? n)
      (let [c0 (int (.charAt s 0))]
        (when (or (and (>= c0 (int \a)) (<= c0 (int \z)))
                  (and (>= c0 (int \A)) (<= c0 (int \Z)))
                  (== c0 (int \_)))
          (loop [i 1]
            (if (== i n)
              true
              (let [c (int (.charAt s i))]
                (if (or (and (>= c (int \a)) (<= c (int \z)))
                        (and (>= c (int \A)) (<= c (int \Z)))
                        (and (>= c (int \0)) (<= c (int \9)))
                        (== c (int \_))
                        (== c (int \-)))
                  (recur (unchecked-inc i))
                  false)))))))))

(defn safe-key-fn
  "Returns a JSON key-fn that converts simple ASCII identifiers
   ([A-Za-z_][A-Za-z0-9_-]*) to keywords and leaves all other keys as strings.
   Accepted keywords are cached in a bounded ConcurrentHashMap."
  ([] (safe-key-fn default-max-key-cache-entries))
  ([^long max-entries]
   (let [^ConcurrentHashMap cache (ConcurrentHashMap.)]
     (fn [s]
       (if (string? s)
         (or (.get cache s)
             (if (valid-keyword-key? s)
               (let [k (keyword nil s)]
                 (when (pos? max-entries)
                   (when (>= (.size cache) max-entries)
                     (.clear cache))
                   (.putIfAbsent cache s k))
                 k)
               s))
         s)))))

(defn read-json [parse s]
  (try
    (when (or (nil? s) (and (instance? CharSequence s) (str/blank? s)))
      (throw (EOFException. "Expected a JSON value")))
    (parse s)
    (catch Exception e
      (log/debug "JSON Parse error" (ex-message e))
      e)
    (catch StackOverflowError e
      (log/debug "JSON Parse error: maximum nesting depth exceeded")
      (ex-info "JSON nesting depth exceeded" {:type :json-nesting-depth-exceeded} e))))
