(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.common
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-schema :as schema])
  (:import (java.math BigDecimal BigInteger)
           (java.util ArrayList Map)
           (java.util.concurrent.atomic AtomicInteger AtomicLong)))

(defn ident->string ^String [x]
  (if-let [ns-name (namespace x)]
    (str ns-name "/" (name x))
    (name x)))

(defn key->string ^String [k]
  (cond
    (string? k) k
    (ident? k) (ident->string k)
    :else (str k)))

(defn duplicate-key! [k]
  (throw (ex-info (str "Duplicate JSON object key: " k) {:key k})))

(defn put-child! [^Map parent key child key-string]
  (when (some? (.put parent key child))
    (duplicate-key! key-string))
  parent)

(defn array-children ^ArrayList [xs child]
  (let [result (ArrayList.)]
    (loop [i 0, xs (seq xs)]
      (when xs
        (.add result (child i (first xs)))
        (recur (inc i) (next xs))))
    result))

(defn exact-long? [x]
  (or (int? x) (instance? AtomicLong x) (instance? AtomicInteger x)))

(defn check-finite! [x]
  (when-not (if (instance? Double x)
              (Double/isFinite ^Double x)
              (Float/isFinite ^Float x))
    (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
  x)

(defn finite-double ^double [x]
  (let [d (double x)]
    (when-not (Double/isFinite d)
      (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    d))

(defn- decimal ^BigDecimal [x]
  (cond
    (instance? BigDecimal x) x
    (instance? Float x) (BigDecimal. (str (check-finite! x)))
    :else (BigDecimal/valueOf (finite-double x))))

(def ^:private max-integer-expansion 10000)

(defn- decimal-number ^Number [^BigDecimal n]
  ;; A short exponent literal can otherwise allocate a huge BigInteger.
  (let [scale (.scale n)]
    (cond
      (zero? (.signum n)) BigInteger/ZERO
      (< scale (- max-integer-expansion))
      (throw (ex-info "JSON integer expansion exceeds limit"
                      {:scale scale :max-expansion max-integer-expansion}))
      (not (pos? scale)) (.toBigIntegerExact n)
      :else (let [fraction (.stripTrailingZeros n)]
              (if (pos? (.scale fraction)) fraction (.toBigIntegerExact n))))))

(defn canonical-number ^Number [x]
  ;; Harrel uses BigDecimal.equals; json-sKema hashes the underlying Number.
  ;; Use BigInteger for integral values and strip scale from fractions.
  (cond
    (exact-long? x) (BigInteger/valueOf (.longValue ^Number x))
    (integer? x) (biginteger x)
    :else (decimal-number (decimal x))))

(defn array-like? [x]
  (or (sequential? x) (set? x) (and (some? x) (.isArray (class x)))))

(defn unsupported-value! [x]
  (throw (ex-info (str "Unsupported JSON value: " (type x)) {:value x})))

(defn check-schema! [errors]
  (when (seq errors)
    (throw (ex-info (str "Invalid JSON Schema: " (str/join "; " errors))
                    {::schema-errors errors}))))

(def dialect-uri "https://json-schema.org/draft/2020-12/schema")

(defn check-dialect! [uri]
  (when-not (or (= dialect-uri uri) (= (str dialect-uri "#") uri))
    (check-schema! [(str "Unsupported JSON Schema dialect " (pr-str uri) "; only Draft 2020-12 is supported")])))

(defn schema-field [k]
  ;; Only descend into schema positions, never literal data such as const or examples.
  (case k
    "$schema" :dialect
    ("$defs" "definitions" "properties" "patternProperties" "dependentSchemas") :map
    ;; Deprecated in 2020-12. Inspect dialects without activating validation
    ;; keywords in otherwise unreachable schemas in the Harrel adapter.
    "dependencies" :dependencies
    ("prefixItems" "allOf" "anyOf" "oneOf") :array
    ("items" "contains" "additionalProperties" "propertyNames" "unevaluatedItems"
             "unevaluatedProperties" "not" "if" "then" "else" "contentSchema") :single
    nil))

(defn- check-dialects! [schema]
  (when (map? schema)
    (doseq [[k v] schema]
      (case (schema-field (key->string k))
        :dialect (check-dialect! v)
        :single (check-dialects! v)
        (:map :dependencies) (when (map? v) (run! check-dialects! (vals v)))
        :array (when (array-like? v) (run! check-dialects! v))
        nil))))

(defn validator [compile-schema validate-data]
  (reify schema/SchemaValidator
    (-prepare [_ schema]
      (check-dialects! schema)
      (compile-schema schema))
    (-validate [_ prepared-schema data] (validate-data prepared-schema data))))
