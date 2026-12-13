(ns org.clojars.roklenarcic.mcp-server.schema.harrel
  "Adapter for dev.harrel/json-schema.

  Add to your deps.edn:
    dev.harrel/json-schema {:mvn/version \"1.9.1\"}
    com.fasterxml.jackson.core/jackson-databind {:mvn/version \"2.21.1\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel])
    (server/create-server {:server-info info :serde serde :params-validator (harrel/validator)})"
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common])
  (:import (dev.harrel.jsonschema InvalidSchemaException JsonNode ValidatorFactory Validator Validator$Result)
           (dev.harrel.jsonschema.providers JacksonNode$Factory)
           (java.net URI)))

(defn- error-message [^dev.harrel.jsonschema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getError error)))

(defn validator
  "Creates a SchemaValidator backed by dev.harrel/json-schema.

  Defaults to Draft 2020-12. The session's JSONSerialization instance is used
  to convert the schema and arguments to JSON strings."
  []
  (let [nodes (JacksonNode$Factory.)
        factory (.withJsonNodeFactory (ValidatorFactory.) nodes)]
    (common/validator
     (fn [^String schema-json]
       (let [v (.createValidator factory)]
         (try
           [v (.registerSchema v schema-json)]
           (catch InvalidSchemaException e
             (common/check-schema! (mapv error-message (.getErrors e)))
             (throw e)))))
     (fn [[^Validator v ^URI schema-uri] ^String data-json]
       (let [^JsonNode data (.create nodes data-json)
             ;; Evaluation may update the validator's registry when resolving references.
             ^Validator$Result result (locking v (.validate v schema-uri data))]
         (when-not (.isValid result)
           (mapv error-message (.getErrors result))))))))
