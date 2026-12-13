(ns org.clojars.roklenarcic.mcp-server.schema.networknt
  "Adapter for com.networknt/json-schema-validator.

  Add to your deps.edn:
    com.networknt/json-schema-validator {:mvn/version \"3.0.9\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt])
    (server/create-server {... :params-validator (nnt/validator)})

  With a non-default schema draft:
    (server/create-server {... :params-validator (nnt/validator {:draft :draft-07})})"
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common])
  (:import (clojure.lang BigInt Ratio)
           (com.networknt.schema Schema SchemaLocation SchemaRegistry SchemaRegistry$Builder
                                 SchemaRegistryConfig Specification SpecificationVersion)
           (com.networknt.schema.path PathType)
           (java.math BigDecimal BigInteger)
           (java.util.function Consumer)
           (tools.jackson.databind JsonNode)
           (tools.jackson.databind.node ArrayNode JsonNodeFactory ObjectNode)))

(def ^:private draft-map
  {:draft-04 SpecificationVersion/DRAFT_4
   :draft-06 SpecificationVersion/DRAFT_6
   :draft-07 SpecificationVersion/DRAFT_7
   :draft-2019-09 SpecificationVersion/DRAFT_2019_09
   :draft-2020-12 SpecificationVersion/DRAFT_2020_12})

(def ^:private ^JsonNodeFactory node-factory JsonNodeFactory/instance)

(def ^:private pointer-config
  (let [builder (SchemaRegistryConfig/builder)]
    (.pathType builder PathType/JSON_POINTER)
    (.build builder)))

(defn- error-message [^com.networknt.schema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getMessage error)))

(defn- number->json-node ^JsonNode [x]
  (cond
    (instance? Long x) (.numberNode node-factory ^Long x)
    (instance? Integer x) (.numberNode node-factory ^Integer x)
    (instance? Double x) (if (Double/isFinite ^Double x)
                           (.numberNode node-factory ^Double x)
                           (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    (instance? BigDecimal x) (.numberNode node-factory ^BigDecimal x)
    (instance? BigInteger x) (.numberNode node-factory ^BigInteger x)
    (instance? BigInt x) (.numberNode node-factory (.toBigInteger ^BigInt x))
    (instance? Float x) (if (Float/isFinite ^Float x)
                          (.numberNode node-factory ^Float x)
                          (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    (instance? Short x) (.numberNode node-factory ^Short x)
    (instance? Byte x) (.numberNode node-factory ^Byte x)
    (instance? Ratio x) (.numberNode node-factory (double x))
    :else (.numberNode node-factory (double x))))

(defn- clj->json-node ^JsonNode [x]
  (cond
    (nil? x) (.nullNode node-factory)
    (boolean? x) (.booleanNode node-factory (boolean x))
    (string? x) (.stringNode node-factory ^String x)
    (ident? x) (.stringNode node-factory (common/ident->string x))
    (number? x) (number->json-node x)
    (map? x)
    (let [^ObjectNode obj (.objectNode node-factory)]
      (reduce-kv (fn [^ObjectNode acc k v]
                   (.set acc (common/key->string k) (clj->json-node v))
                   acc)
                 obj x))
    (or (sequential? x) (set? x))
    (let [^ArrayNode arr (.arrayNode node-factory)]
      (doseq [item x]
        (.add arr (clj->json-node item)))
      arr)
    (.isArray (class x))
    (let [^ArrayNode arr (.arrayNode node-factory)]
      (doseq [item (seq x)]
        (.add arr (clj->json-node item)))
      arr)
    :else (throw (ex-info (str "Unsupported JSON value: " (type x)) {:value x}))))

(defn validator
  "Creates a SchemaValidator backed by com.networknt/json-schema-validator.

  Options:
   - :draft  JSON Schema draft to use when the schema omits $schema. Default: :draft-2020-12.
            Supported: :draft-04 :draft-06 :draft-07 :draft-2019-09 :draft-2020-12

  Converts Clojure schema and argument data directly to Jackson JsonNodes."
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
      (fn [schema]
        ;; Keep NetworkNT's reference caches scoped to the compiled schema so
        ;; they go away when that schema is evicted from the bounded cache.
        (let [registry (SchemaRegistry/withDialects dialects configure)
              schema-node (clj->json-node schema)
              dialect-node (.get schema-node "$schema")
              dialect-id (if (and dialect-node (.isString dialect-node))
                           (.asString dialect-node)
                           (.getDialectId version-flag))
              meta-schema (.getSchema registry (SchemaLocation/of (.getId (.getDialect registry dialect-id))))]
          (common/check-schema! (mapv error-message (.validate meta-schema schema-node)))
          (.getSchema registry schema-node)))
      (fn [^Schema compiled data]
        (let [errors (.validate compiled (clj->json-node data))]
          (when (seq errors)
            (mapv error-message errors))))))))
