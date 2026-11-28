(ns org.clojars.roklenarcic.mcp-server.schema.harrel
  "Adapter for dev.harrel/json-schema.

  Add to your deps.edn:
    dev.harrel/json-schema {:mvn/version \"1.9.1\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel])
    (server/set-params-validator session (harrel/validator))"
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common])
  (:import (dev.harrel.jsonschema InvalidSchemaException ValidatorFactory Validator)
           (java.net URI)))

(defn- error-message [^dev.harrel.jsonschema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getError error)))

(defn validator
  "Creates a SchemaValidator backed by dev.harrel/json-schema.

  Defaults to Draft 2020-12. The session's JSONSerialization instance is used
  to convert the schema and arguments to JSON strings."
  []
  (let [factory (ValidatorFactory.)]
    (common/validator
     "harrel"
     (fn [^String schema-json]
       (let [v (.createValidator factory)]
         (try
           [v (.registerSchema v schema-json)]
           (catch InvalidSchemaException e
             (common/check-schema! (mapv error-message (.getErrors e)))
             (throw e)))))
     (fn [[^Validator v ^URI schema-uri] ^String data-json]
        ;; The validator's registry may be updated while resolving references.
       (locking v
         (let [result (.validate v schema-uri data-json)]
           (when-not (.isValid result)
             (mapv error-message (.getErrors result)))))))))
