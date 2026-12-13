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
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (clojure.lang BigInt Ratio)
           (dev.harrel.jsonschema InvalidSchemaException JsonNode JsonNodeFactory SimpleType
                                  Validator Validator$Result ValidatorFactory)
           (java.math BigDecimal BigInteger)
           (java.net URI)
           (java.util ArrayList LinkedHashMap)))

(defn- error-message [^dev.harrel.jsonschema.Error error]
  (str "#" (.getInstanceLocation error) ": " (.getError error)))

(defn- decimal-integer? [^BigDecimal bd]
  (or (zero? (.signum bd))
      (<= (.scale (.stripTrailingZeros bd)) 0)))

(defn- ->big-decimal ^BigDecimal [x]
  (cond
    (instance? BigDecimal x) x
    (instance? Long x) (BigDecimal/valueOf ^long x)
    (instance? Integer x) (BigDecimal/valueOf (long x))
    (instance? BigInteger x) (BigDecimal. ^BigInteger x)
    (instance? BigInt x) (BigDecimal. (.toBigInteger ^BigInt x))
    (instance? Double x) (if (Double/isFinite ^Double x)
                           (BigDecimal/valueOf ^double x)
                           (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    (instance? Float x) (if (Float/isFinite ^Float x)
                          (BigDecimal/valueOf (double x))
                          (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    (instance? Short x) (BigDecimal/valueOf (long x))
    (instance? Byte x) (BigDecimal/valueOf (long x))
    (instance? Ratio x) (BigDecimal/valueOf (double x))
    :else (BigDecimal/valueOf (double x))))

(defn- ->big-integer ^BigInteger [x]
  (cond
    (instance? Long x) (BigInteger/valueOf ^long x)
    (instance? Integer x) (BigInteger/valueOf (long x))
    (instance? BigInteger x) x
    (instance? BigInt x) (.toBigInteger ^BigInt x)
    (instance? Short x) (BigInteger/valueOf (long x))
    (instance? Byte x) (BigInteger/valueOf (long x))
    :else (.toBigIntegerExact (->big-decimal x))))

(defn- node-type ^SimpleType [x]
  (cond
    (nil? x) SimpleType/NULL
    (boolean? x) SimpleType/BOOLEAN
    (or (string? x) (ident? x)) SimpleType/STRING
    (or (instance? Long x) (instance? Integer x) (instance? Short x)
        (instance? Byte x) (instance? BigInteger x) (instance? BigInt x))
    SimpleType/INTEGER
    (number? x) (if (decimal-integer? (->big-decimal x))
                  SimpleType/INTEGER
                  SimpleType/NUMBER)
    (map? x) SimpleType/OBJECT
    (or (sequential? x) (set? x) (.isArray (class x))) SimpleType/ARRAY
    :else (throw (ex-info (str "Unsupported JSON value: " (type x)) {:value x}))))

(defn- clj->harrel-node ^JsonNode [x ^String ptr]
  (let [t (node-type x)
        children (delay
                   (cond
                     (= t SimpleType/OBJECT)
                     (let [m (LinkedHashMap.)]
                       (reduce-kv (fn [^LinkedHashMap acc k v]
                                    (let [ks (common/key->string k)]
                                      (.put acc ks (clj->harrel-node v (str ptr "/" (JsonNode/encodeJsonPointer ks))))
                                      acc))
                                  m x))
                     (= t SimpleType/ARRAY)
                     (let [xs (if (or (sequential? x) (set? x)) (seq x) (seq x))
                           l (ArrayList.)]
                       (loop [i 0, s xs]
                         (when s
                           (.add l (clj->harrel-node (first s) (str ptr "/" i)))
                           (recur (inc i) (next s))))
                       l)))]
    (reify JsonNode
      (getJsonPointer [_] ptr)
      (getNodeType [_] t)
      (asBoolean [_] (boolean x))
      (asString [_] (if (ident? x) (common/ident->string x) ^String x))
      (asInteger [_] (->big-integer x))
      (asNumber [_] (->big-decimal x))
      (asArray [_] @children)
      (asObject [_] @children))))

(defn- clj-node-factory ^JsonNodeFactory [serde]
  (reify JsonNodeFactory
    (wrap [_ obj]
      (if (instance? JsonNode obj)
        obj
        (clj->harrel-node obj "")))
    (create [this raw]
      (.wrap this (ser/deserialize serde raw)))))

(defn validator
  "Creates a SchemaValidator backed by dev.harrel/json-schema.

  Defaults to Draft 2020-12. `serde` is a JSON `serialization/Serializer` used
  to parse Harrel's bundled metaschemas; Clojure schema and argument maps are
  wrapped directly as JsonNodes without serializing to JSON strings."
  [serde]
  (ser/check-json-serializer! serde "harrel/validator serde")
  (let [nodes (clj-node-factory serde)
        factory (.withJsonNodeFactory (ValidatorFactory.) nodes)]
    (common/validator
     (fn [schema]
       (let [v (.createValidator factory)]
         (try
           [v (.registerSchema v (.wrap nodes schema))]
           (catch InvalidSchemaException e
             (common/check-schema! (mapv error-message (.getErrors e)))
             (throw e)))))
     (fn [[^Validator v ^URI schema-uri] data]
       (let [^JsonNode data-node (.wrap nodes data)
             ;; Evaluation may update the validator's registry when resolving references.
             ^Validator$Result result (locking v (.validate v schema-uri data-node))]
         (when-not (.isValid result)
           (mapv error-message (.getErrors result))))))))
