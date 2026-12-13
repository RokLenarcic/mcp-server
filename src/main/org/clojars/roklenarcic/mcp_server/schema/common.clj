(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.common
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.protocol :as p])
  (:import (java.util LinkedHashMap)))

(def ^:private cache-limit 128)

(defn- cached-schema [^LinkedHashMap cache compile-schema json-impl schema]
  ;; The same Clojure schema can encode differently with different JSON codecs.
  (let [k [json-impl schema]
        compiled (locking cache
                   (or (.get cache k)
                       (let [pending (delay (compile-schema (rpc/json-serialize json-impl schema)))]
                         (.put cache k pending)
                         (when (> (.size cache) cache-limit)
                           (let [entries (.iterator (.keySet cache))]
                             (.next entries)
                             (.remove entries)))
                         pending)))]
    (try
      @compiled
      (catch Exception e
        (locking cache
          (.remove cache k compiled))
        (throw e)))))

(defn check-schema! [errors]
  (when (seq errors)
    (throw (ex-info (str "Invalid JSON Schema: " (str/join "; " errors))
                    {::schema-errors errors}))))

(defn validator [compile-schema validate-data]
  (let [cache (LinkedHashMap. 16 0.75 true)]
    (reify p/SchemaValidator
      (-validate [_ json-impl schema data]
        (let [compiled (cached-schema cache compile-schema json-impl schema)]
          (validate-data compiled (rpc/json-serialize json-impl data)))))))
