(ns org.clojars.roklenarcic.mcp-server.schema.networknt
  "Adapter for com.networknt/json-schema-validator.

  Add to your deps.edn:
    com.networknt/json-schema-validator {:mvn/version \"3.0.9\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt])
    (server/create-server {:server-info info :serde serde :params-validator (nnt/validator)})

  With a non-default schema draft:
    (server/configure! server {:params-validator (nnt/validator {:draft :draft-07})})"
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common])
  (:import (com.networknt.schema Schema SchemaLocation SchemaRegistry SchemaRegistry$Builder
                                 SchemaRegistryConfig Specification SpecificationVersion)
           (com.networknt.schema.path PathType)
           (java.util.function Consumer)
           (tools.jackson.databind.json JsonMapper)))

(def ^:private draft-map
  {:draft-04 SpecificationVersion/DRAFT_4
   :draft-06 SpecificationVersion/DRAFT_6
   :draft-07 SpecificationVersion/DRAFT_7
   :draft-2019-09 SpecificationVersion/DRAFT_2019_09
   :draft-2020-12 SpecificationVersion/DRAFT_2020_12})

(def ^:private ^JsonMapper default-om (JsonMapper.))

(def ^:private pointer-config
  (let [builder (SchemaRegistryConfig/builder)]
    (.pathType builder PathType/JSON_POINTER)
    (.build builder)))

(defn- error-message [^com.networknt.schema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getMessage error)))

(defn validator
  "Creates a SchemaValidator backed by com.networknt/json-schema-validator.

  Options:
   - :draft  JSON Schema draft to use when the schema omits $schema. Default: :draft-2020-12.
            Supported: :draft-04 :draft-06 :draft-07 :draft-2019-09 :draft-2020-12

  The session's JSONSerialization instance is used to convert the schema and
  arguments to JSON strings. Jackson's ObjectMapper then parses those strings
  into JsonNodes for validation."
  ([] (validator {}))
  ([{:keys [draft] :or {draft :draft-2020-12}}]
   (let [^SpecificationVersion version-flag (or (get draft-map draft)
                                                (throw (ex-info "Unknown JSON Schema draft"
                                                                {:draft draft
                                                                 :supported (keys draft-map)})))
         dialects (mapv (fn [^SpecificationVersion version] (Specification/getDialect version))
                        (cons version-flag (remove #{version-flag} (vals draft-map))))
         configure (reify Consumer
                     (accept [_ builder]
                       (.schemaRegistryConfig ^SchemaRegistry$Builder builder pointer-config)))]
     (common/validator
      (fn [^String schema-json]
        ;; Keep NetworkNT's reference caches scoped to the compiled schema so
        ;; they go away when that schema is evicted from the bounded cache.
        (let [registry (SchemaRegistry/withDialects dialects configure)
              schema-node (.readTree default-om schema-json)
              dialect-node (.get schema-node "$schema")
              dialect-id (if (and dialect-node (.isString dialect-node))
                           (.asString dialect-node)
                           (.getDialectId version-flag))
              meta-schema (.getSchema registry (SchemaLocation/of (.getId (.getDialect registry dialect-id))))]
          (common/check-schema! (mapv error-message (.validate meta-schema schema-node)))
          (.getSchema registry schema-node)))
      (fn [^Schema compiled ^String data-json]
        (let [errors (.validate compiled (.readTree default-om data-json))]
          (when (seq errors)
            (mapv error-message errors))))))))
