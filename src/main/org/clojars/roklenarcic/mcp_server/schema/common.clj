(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.common
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-schema :as schema])
  (:import (java.util LinkedHashMap)))

(def ^:private cache-limit 128)

(defn ident->string ^String [x]
  (if-let [ns-name (namespace x)]
    (str ns-name "/" (name x))
    (name x)))

(defn key->string ^String [k]
  (cond
    (string? k) k
    (ident? k) (ident->string k)
    :else (str k)))

(defn- cached-schema [^LinkedHashMap cache compile-schema schema]
  (let [compiled (locking cache
                   (or (.get cache schema)
                       (let [pending (delay (compile-schema schema))]
                         (.put cache schema pending)
                         (when (> (.size cache) cache-limit)
                           (let [entries (.iterator (.keySet cache))]
                             (.next entries)
                             (.remove entries)))
                         pending)))]
    (try
      @compiled
      (catch Exception e
        (locking cache
          (.remove cache schema compiled))
        (throw e)))))

(defn check-schema! [errors]
  (when (seq errors)
    (throw (ex-info (str "Invalid JSON Schema: " (str/join "; " errors))
                    {::schema-errors errors}))))

(defn validator [compile-schema validate-data]
  (let [cache (LinkedHashMap. 16 0.75 true)]
    (reify schema/SchemaValidator
      (-validate [_ schema data]
        (let [compiled (cached-schema cache compile-schema schema)]
          (validate-data compiled data))))))
