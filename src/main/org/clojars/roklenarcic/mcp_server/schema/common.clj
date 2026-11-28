(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.common
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.protocol :as p])
  (:import (java.util LinkedHashMap)))

(def ^:private cache-limit 128)

(defn- cached-schema [^LinkedHashMap cache compile-schema json-impl schema]
  ;; The same Clojure schema can encode differently with different JSON codecs.
  (let [k [json-impl schema]]
    (locking cache
      (or (.get cache k)
          (let [compiled (compile-schema (rpc/json-serialize json-impl schema))]
            (.put cache k compiled)
            (when (> (.size cache) cache-limit)
              (let [entries (.iterator (.keySet cache))]
                (.next entries)
                (.remove entries)))
            compiled)))))

(defn check-schema! [errors]
  (when (seq errors)
    (throw (ex-info "Invalid JSON Schema" {::schema-errors errors}))))

(defn validator [adapter compile-schema validate-data]
  (let [cache (LinkedHashMap. 16 0.75 true)]
    (reify p/SchemaValidator
      (-validate [_ json-impl schema data]
        (let [compiled (try
                         (cached-schema cache compile-schema json-impl schema)
                         (catch Exception e e))]
          (if (instance? Exception compiled)
            (mapv #(str "Invalid JSON Schema: " %)
                  (or (::schema-errors (ex-data compiled)) [(ex-message compiled)]))
            (try
              (validate-data compiled (rpc/json-serialize json-impl data))
              (catch Exception e
                (log/warn e (str adapter " schema validation threw an exception"))
                [(str "Schema validation error: " (ex-message e))]))))))))
