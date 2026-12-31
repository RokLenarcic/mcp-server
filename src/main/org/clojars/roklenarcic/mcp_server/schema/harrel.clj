(ns org.clojars.roklenarcic.mcp-server.schema.harrel
  "Adapter for dev.harrel/json-schema.

  Add to your deps.edn:
    dev.harrel/json-schema {:mvn/version \"1.9.1\"}

  No Jackson dependency is required: this adapter wraps Clojure data directly
  as dev.harrel.jsonschema.JsonNode values and uses your JSON serializer only
  to parse Harrel's bundled metaschemas.

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel])
    (let [serde (json/serde {})]
      (server/create-server {:serde serde
                             :params-validator (harrel/validator serde)
                             ...}))"
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.diagnostics :as diag]
            [org.clojars.roklenarcic.mcp-server.schema.harrel.nodes :as nodes]
            [org.clojars.roklenarcic.mcp-server.schema.harrel.references :as refs]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (dev.harrel.jsonschema InvalidSchemaException JsonNode Validator Validator$Result ValidatorFactory)
           (java.net URI)))

(defn- error-message [^dev.harrel.jsonschema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getError error)))

(defn- argument-error [^dev.harrel.jsonschema.Error error]
  (diag/location-error (.getInstanceLocation error) (.getError error)))

(def ^:private metaschema-probe-json
  "{\"$schema\":\"https://json-schema.org/draft/2020-12/schema\",\"$dynamicRef\":\"#meta\",\"minLength\":1,\"additionalProperties\":true,\"patternProperties\":{\"a\":true}}")

(def ^:private metaschema-probe-keys
  #{"$schema" "$dynamicRef" "minLength" "additionalProperties" "patternProperties"})

(defn- check-metaschema-serde! [serde]
  (ser/check-json-serializer! serde "harrel/validator serde")
  (let [parsed (ser/deserialize serde metaschema-probe-json)
        keys-out (when (map? parsed) (into #{} (map common/key->string) (keys parsed)))]
    (when-not (= metaschema-probe-keys keys-out)
      (throw (ex-info "harrel/validator requires a JSON serializer that preserves object key names"
                      {:expected metaschema-probe-keys :actual keys-out}))))
  serde)

(defn validator
  "Creates a SchemaValidator backed by dev.harrel/json-schema.

  Supports Draft 2020-12 only. `serde` is a JSON `serialization/Serializer` that
  preserves object key names and is used to parse Harrel's bundled metaschemas;
  Clojure schema and argument maps are wrapped directly as JsonNodes without
  serializing to JSON strings. Each validation can materialize up to 4,194,304
  UTF-16 code units of instance paths; exceeding this returns a validation error."
  [serde]
  (check-metaschema-serde! serde)
  (let [schema-nodes (nodes/schema-factory serde)
        instance-nodes (nodes/instance-factory serde)]
    (common/validator
     (fn [schema]
       (let [factory (.withJsonNodeFactories (ValidatorFactory.) schema-nodes instance-nodes)]
         (try
           (refs/prepare factory (.wrap schema-nodes schema))
           (catch InvalidSchemaException e
             (common/check-schema! (mapv error-message (.getErrors e)))
             (throw e)))))
     (fn [[^Validator v ^URI schema-uri] data]
       (let [^JsonNode data-node (.wrap instance-nodes data)]
         (try
           (let [^Validator$Result result (.validate v schema-uri data-node)]
             (when-not (.isValid result)
               (diag/bounded-errors argument-error (.getErrors result))))
           (catch clojure.lang.ExceptionInfo e
             (if (= ::nodes/pointer-limit (:type (ex-data e)))
               [(ex-message e)]
               (throw e)))))))))
