(ns org.clojars.roklenarcic.mcp-server.schema.json-skema
  "Adapter for com.github.erosb/json-sKema.

  Add to your deps.edn:
    com.github.erosb/json-sKema {:mvn/version \"0.33.0\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema])
    (server/create-server {... :params-validator (skema/validator)})"
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.diagnostics :as diag])
  (:import (com.github.erosb.jsonsKema FormatValidationPolicy IJsonValue JsonArray JsonBoolean
                                       JsonNull JsonNumber JsonObject JsonPointer JsonString
                                       PrepopulatedSchemaClient SchemaClient SchemaLoader
                                       SchemaLoaderConfig SourceLocation ValidationFailure
                                       Validator ValidatorConfig)
           (java.math BigDecimal)
           (java.net URI)
           (java.util Collections LinkedHashMap)))

(def ^:private ^SchemaClient offline-client
  (let [bundled (PrepopulatedSchemaClient.
                 (reify SchemaClient
                   (get [_ uri]
                     (throw (ex-info (str "External JSON Schema URI is not allowed: " uri)
                                     {:uri uri}))))
                 {})]
    (reify SchemaClient
      (get [_ uri]
        ;; The bundled metaschemas are keyed by URI without an empty fragment.
        (.get bundled (if (= "" (.getRawFragment uri))
                        (URI/create (str/replace (str uri) #"#\z" ""))
                        uri))))))

(def ^:private ^SchemaLoaderConfig loader-config (SchemaLoaderConfig. offline-client))

(def ^:private ^ValidatorConfig validator-config (ValidatorConfig. FormatValidationPolicy/NEVER))

(defn- pointer-error? [^Error e]
  ;; json-sKema 0.33.0 throws plain Error for these pointer failures.
  (and (= Error (class e))
       (some #(str/starts-with? (str (ex-message e)) %)
             ["invalid json pointer:" "json pointer evaluation error:"])))

(defn- load-schema [^IJsonValue schema]
  (try
    (.load (SchemaLoader. schema loader-config))
    (catch Error e
      (if (pointer-error? e)
        (throw (ex-info (str "Invalid JSON Schema: " (ex-message e))
                        {::common/schema-errors [(ex-message e)]} e))
        (throw e)))))

(def ^:private meta-schema
  (delay (load-schema (.getParsed offline-client (URI/create "https://json-schema.org/draft/2020-12/schema")))))

(defn- failures [failure]
  (let [causes #(.getCauses ^ValidationFailure %)
        branch? #(not (.isEmpty (.getCauses ^ValidationFailure %)))]
    (remove branch? (tree-seq branch? causes failure))))

(defn- error-message [^ValidationFailure failure]
  (str (.. failure getInstance getLocation getPointer) ": " (.getMessage failure)))

(defn- argument-error [^ValidationFailure failure]
  (diag/location-error (diag/pointer (.. failure getInstance getLocation getPointer getSegments))
                       (.getMessage failure)))

(def ^:private ^JsonPointer root-pointer
  (JsonPointer. (Collections/emptyList)))

(def ^:private ^URI empty-uri (URI/create ""))

(defn- location ^SourceLocation [^JsonPointer ptr]
  (SourceLocation. 0 0 ptr empty-uri))

(defn- max-scale-fraction ^BigDecimal [^BigDecimal n]
  ;; At maximum scale we can't append a zero. Move the point left instead:
  ;; 1E-2147483647 becomes 0.1E-2147483646, with the same value and hash.
  (let [digit (.unscaledValue n)]
    (proxy [BigDecimal] [digit Integer/MAX_VALUE]
      (toString []
        (str (if (neg? (.signum digit)) "-0." "0.") (.abs digit) "E-" (dec Integer/MAX_VALUE))))))

(defn- normalize-number ^Number [x]
  ;; json-sKema detects integers from the decimal point in Number.toString.
  ;; A single-digit fraction in scientific notation needs one trailing zero
  ;; (1.0E-8 instead of 1E-8). Don't expand the exponent to plain notation.
  (let [n (common/canonical-number x)]
    (if (and (instance? BigDecimal n) (= 1 (.precision ^BigDecimal n)) (> (.scale ^BigDecimal n) 6))
      (let [scale (.scale ^BigDecimal n)]
        (if (= scale Integer/MAX_VALUE)
          (max-scale-fraction n)
          (.setScale ^BigDecimal n (inc scale))))
      n)))

(declare clj->json-value)

(defn- object-properties [x ^JsonPointer ptr]
  (reduce-kv (fn [m k v]
               (let [ks (common/key->string k)
                     child-ptr (.plus ptr ks)]
                 (common/put-child! m (JsonString. ks (location child-ptr))
                                    (clj->json-value v child-ptr) ks)))
             (LinkedHashMap.) x))

(defn- clj->json-value ^IJsonValue [x ^JsonPointer ptr]
  (let [loc (location ptr)]
    (cond
      (nil? x) (JsonNull. loc)
      (boolean? x) (JsonBoolean. (boolean x) loc)
      (string? x) (JsonString. ^String x loc)
      (ident? x) (JsonString. (common/ident->string x) loc)
      (number? x) (JsonNumber. (normalize-number x) loc)
      (map? x) (JsonObject. (object-properties x ptr) loc)
      (common/array-like? x)
      (JsonArray. (common/array-children x #(clj->json-value %2 (.plus ptr (str %1)))) loc)
      :else (common/unsupported-value! x))))

(defn validator
  "Creates a SchemaValidator backed by com.github.erosb/json-sKema.

  Uses Draft 2020-12 with `format` treated as annotation-only. Only in-document
  references and bundled metaschemas are available; external schemas are never
  fetched. Converts Clojure schema and argument data directly to json-sKema
  IJsonValue nodes.

  Note: json-sKema compares `minimum`/`maximum` bounds using `doubleValue()`,
  which loses precision for integers above 2^53."
  []
  (common/validator
   (fn [schema]
     (let [schema-val (clj->json-value schema root-pointer)]
       (when-let [failure (.validate (Validator/forSchema @meta-schema) schema-val)]
         (common/check-schema! (mapv error-message (failures failure))))
       (load-schema schema-val)))
   (fn [compiled data]
     ;; Validation mutates the visitor, so reuse the schema, not the visitor.
     (when-let [failure (.validate (Validator/create compiled validator-config)
                                   (clj->json-value data root-pointer))]
       (diag/bounded-errors argument-error (failures failure))))))
