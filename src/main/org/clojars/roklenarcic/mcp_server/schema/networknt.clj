(ns org.clojars.roklenarcic.mcp-server.schema.networknt
  "Adapter for com.networknt/json-schema-validator.

  Add to your deps.edn:
    com.networknt/json-schema-validator {:mvn/version \"3.0.9\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt])
    (server/create-server {... :params-validator (nnt/validator)})

  With a non-default schema draft:
    (server/create-server {... :params-validator (nnt/validator {:draft :draft-07})})"
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.diagnostics :as diag]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (clojure.lang BigInt)
           (com.networknt.schema AbsoluteIri Schema SchemaLocation SchemaRegistry SchemaRegistry$Builder
                                 SchemaRegistryConfig Specification SpecificationVersion)
           (com.networknt.schema.dialect Dialect)
           (com.networknt.schema.keyword Keyword KeywordType RefValidator)
           (com.networknt.schema.path PathType)
           (com.networknt.schema.resource MetaSchemaIdResolver SchemaLoader$Builder)
           (java.math BigDecimal BigInteger)
           (java.util ArrayDeque)
           (java.util.concurrent.atomic AtomicInteger AtomicLong)
           (java.util.function Consumer Predicate)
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

(def ^:private bundled-metaschema-re
  #"^classpath:draft(?:-0[467]|/20(?:19-09|20-12))/(?:schema|meta/[a-z-]+)#?$")

(def ^:private ^Predicate allow-bundled-metaschema
  (reify Predicate
    (test [_ iri]
      (boolean
       (when-let [resolved (.resolve (MetaSchemaIdResolver/getInstance) ^AbsoluteIri iri)]
         (re-matches bundled-metaschema-re (str resolved)))))))

(def ^:private ^Consumer configure-offline-loader
  (reify Consumer
    (accept [_ sl-builder]
      (.allow ^SchemaLoader$Builder sl-builder allow-bundled-metaschema))))

;; NetworkNT defers the entire $dynamicRef until validation. Preload just
;; the resource through its ordinary offline $ref resolver, after all embedded
;; IDs have been registered. Keep the original validator for dynamic scope.
(defn- dynamic-ref-keyword [pending]
  (reify Keyword
    (getValue [_] "$dynamicRef")
    (newValidator [_ loc node parent context]
      (when-let [^ArrayDeque refs @pending]
        (let [raw (.asString node)
              idx (.indexOf raw (int \#))
              base (if (neg? idx) raw (subs raw 0 idx))]
          (when (seq base)
            (.add refs (RefValidator. loc (.stringNode node-factory base) parent context)))))
      (.newValidator KeywordType/DYNAMIC_REF loc node parent context))))

(defn- with-dynamic-refs [^Dialect dialect pending]
  (if (= SpecificationVersion/DRAFT_2020_12 (.getSpecificationVersion dialect))
    (-> (Dialect/builder dialect) (.keyword (dynamic-ref-keyword pending)) .build)
    dialect))

(defn- error-message [^com.networknt.schema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getMessage error)))

(defn- argument-error [^com.networknt.schema.Error error]
  (let [path (.getInstanceLocation error)]
    (diag/location-error (diag/pointer (map #(.getName path %) (range (.getNameCount path))))
                         (.getMessage error))))

(defn- number->json-node ^JsonNode [x]
  (cond
    (instance? Long x) (.numberNode node-factory ^Long x)
    (instance? Integer x) (.numberNode node-factory ^Integer x)
    (instance? Double x) (.numberNode node-factory ^Double (common/check-finite! x))
    (instance? BigDecimal x) (.numberNode node-factory ^BigDecimal x)
    (instance? BigInteger x) (.numberNode node-factory ^BigInteger x)
    (instance? BigInt x) (.numberNode node-factory (.toBigInteger ^BigInt x))
    (instance? Float x) (.numberNode node-factory ^Float (common/check-finite! x))
    (instance? Short x) (.numberNode node-factory ^Short x)
    (instance? Byte x) (.numberNode node-factory ^Byte x)
    (instance? AtomicLong x) (.numberNode node-factory (.get ^AtomicLong x))
    (instance? AtomicInteger x) (.numberNode node-factory (.get ^AtomicInteger x))
    :else (.numberNode node-factory (common/finite-double x))))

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
                   (let [ks (common/key->string k)]
                     (when (some? (.replace acc ks (clj->json-node v)))
                       (common/duplicate-key! ks))
                     acc))
                 obj x))
    (common/array-like? x)
    (let [^ArrayNode arr (.arrayNode node-factory)]
      (run! #(.add arr (clj->json-node %)) x)
      arr)
    :else (common/unsupported-value! x)))

(defn validator
  "Creates a SchemaValidator backed by com.networknt/json-schema-validator.

  Options:
   - :draft  JSON Schema draft to use when the schema omits $schema. Default: :draft-2020-12.
            Supported: :draft-04 :draft-06 :draft-07 :draft-2019-09 :draft-2020-12

  Only in-document references and bundled metaschemas are allowed; external and
  classpath references are rejected. Converts Clojure schema and argument data
  directly to Jackson JsonNodes."
  ([] (validator {}))
  ([opts]
   (util/check-unknown-keys! opts #{:draft} "networknt/validator")
   (let [draft (get opts :draft :draft-2020-12)
         ^SpecificationVersion version-flag (or (get draft-map draft)
                                                (throw (ex-info "Unknown JSON Schema draft"
                                                                {:draft draft
                                                                 :supported (keys draft-map)})))
         dialects (mapv (fn [^SpecificationVersion version] (Specification/getDialect version))
                        (cons version-flag (remove #{version-flag} (vals draft-map))))
         configure (reify Consumer
                     (accept [_ builder]
                       (doto ^SchemaRegistry$Builder builder
                         (.schemaRegistryConfig pointer-config)
                         (.schemaLoader configure-offline-loader))))]
     (common/validator
      (fn [schema]
        ;; Keep NetworkNT's reference caches scoped to the prepared schema.
        (let [refs (ArrayDeque.)
              pending (volatile! refs)
              registry (SchemaRegistry/withDialects (mapv #(with-dynamic-refs % pending) dialects) configure)
              schema-node (clj->json-node schema)
              dialect-node (.get schema-node "$schema")
              dialect-id (if (and dialect-node (.isString dialect-node))
                           (.asString dialect-node)
                           (.getDialectId version-flag))
              meta-schema (.getSchema registry (SchemaLocation/of (.getId (.getDialect registry dialect-id))))]
          (common/check-schema! (mapv error-message (.validate meta-schema schema-node)))
          (let [compiled (.getSchema registry schema-node)]
            (.initializeValidators compiled)
            (while (not (.isEmpty refs))
              (.preloadSchema ^RefValidator (.remove refs)))
            (vreset! pending nil)
            compiled)))
      (fn [^Schema compiled data]
        (let [errors (.validate compiled (clj->json-node data))]
          (when (seq errors)
            (diag/bounded-errors argument-error errors))))))))
