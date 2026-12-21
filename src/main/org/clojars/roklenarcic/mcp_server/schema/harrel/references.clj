(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.harrel.references
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.harrel.nodes :as nodes])
  (:import (dev.harrel.jsonschema EvaluationContext Evaluator Evaluator$Result EvaluatorFactory
                                  JsonNode SchemaNotFoundException SchemaParsingContext
                                  SpecificationVersion Validator ValidatorFactory)
           (java.net URI)
           (java.util IdentityHashMap Optional)
           (java.util.regex Pattern PatternSyntaxException)))

(defn- invalid! [^JsonNode node message cause]
  (let [msg (str "#" (.getJsonPointer node) ": " message)]
    (throw (ex-info (str "Invalid JSON Schema: " msg) {::common/schema-errors [msg]} cause))))

(defn- unresolved! [node kw ^SchemaNotFoundException e]
  (invalid! node (str "Resolution of " kw " " (.getRef e) " failed") e))

(defn- try-resolve-ref ^String [^URI parent ^String raw]
  (try
    (let [idx (.indexOf raw (int \#))
          path (if (neg? idx) raw (subs raw 0 idx))
          base (if (empty? path) parent (.resolve parent path))
          fragment (.getFragment (URI/create raw))]
      (if (empty? fragment)
        (str base)
        (str base "#" (nodes/encode-fragment fragment))))
    (catch IllegalArgumentException _ nil)))

(defn- resolve-and-validate [kw ^String target ^EvaluationContext ctx ^JsonNode node]
  (case kw
    "$ref" (.resolveRefAndValidate ctx target node)
    "$dynamicRef" (.resolveDynamicRefAndValidate ctx target node)
    "$recursiveRef" (.resolveRecursiveRefAndValidate ctx target node)))

(defn- strict-evaluator [kw target]
  (Optional/of
   (reify Evaluator
     (evaluate [_ ctx node]
       (try
         ;; A preparation probe only needs to find its target. Don't follow
         ;; cycles or attempt dynamic resolution outside the instance scope.
         (if (or (identical? node nodes/probe-node)
                 (resolve-and-validate kw target ctx node))
           (Evaluator$Result/success)
           (Evaluator$Result/failure))
         (catch SchemaNotFoundException e
           (unresolved! node kw e)))))))

(defn- probe [^String target]
  (fn [{:keys [^Validator validator]} node]
    (try
      (.validate validator (URI/create target) nodes/probe-node)
      (catch SchemaNotFoundException e
        (unresolved! node "$ref" e)))))

(defn- check-pattern! [node ^String pattern]
  (try
    (Pattern/compile pattern)
    (catch PatternSyntaxException e
      (invalid! node (str "Invalid regex pattern " (pr-str pattern) ": " (.getDescription e)) e))))

;; Harrel's parser visits arbitrary JSON (including const and examples).
;; Record checks by field identity, then execute only those reached through
;; schema-bearing keywords, starting from the user's root schema.
(defn- check-schema! [{:keys [^IdentityHashMap checks] :as env} ^JsonNode node]
  (when (.isObject node)
    (doseq [field (.values (.asObject node))]
      (when-let [check (.get checks field)]
        (check env field)))))

(defn- check-map! [env ^JsonNode node]
  (when (.isObject node)
    (doseq [child (.values (.asObject node))]
      ;; Draft 4–7 dependencies also allows property-name arrays.
      (check-schema! env child))))

(defn- check-array! [env ^JsonNode node]
  (when (.isArray node)
    (doseq [child (.asArray node)]
      (check-schema! env child))))

(defn- check-items! [env ^JsonNode node]
  (if (.isArray node) (check-array! env node) (check-schema! env node)))

(defn- check-pattern-properties! [env ^JsonNode node]
  (when (.isObject node)
    (doseq [key (.keySet (.asObject node))]
      (check-pattern! node key))
    (check-map! env node)))

(def ^:private draft4
  {"properties" check-map! "definitions" check-map! "dependencies" check-map!
   "pattern" (fn [_ ^JsonNode node] (when (.isString node) (check-pattern! node (.asString node))))
   "patternProperties" check-pattern-properties!
   "additionalProperties" check-schema! "additionalItems" check-schema! "not" check-schema!
   "items" check-items!
   "allOf" check-array! "anyOf" check-array! "oneOf" check-array!})

(def ^:private draft6
  (assoc draft4 "contains" check-schema! "propertyNames" check-schema!))

(def ^:private draft7
  (assoc draft6 "if" check-schema! "then" check-schema! "else" check-schema!))

(def ^:private draft2019
  (assoc (dissoc draft7 "dependencies")
         "$defs" check-map! "dependentSchemas" check-map! "contentSchema" check-schema!
         "unevaluatedItems" check-schema! "unevaluatedProperties" check-schema!))

(def ^:private draft2020
  (assoc (dissoc draft2019 "additionalItems") "items" check-schema! "prefixItems" check-array!))

(def ^:private checks-by-draft
  {SpecificationVersion/DRAFT4 draft4
   SpecificationVersion/DRAFT6 draft6
   SpecificationVersion/DRAFT7 draft7
   SpecificationVersion/DRAFT2019_09 draft2019
   SpecificationVersion/DRAFT2020_12 draft2020})

(defn- reference? [draft kw]
  (case kw
    "$ref" true
    "$dynamicRef" (= draft SpecificationVersion/DRAFT2020_12)
    "$recursiveRef" (= draft SpecificationVersion/DRAFT2019_09)
    false))

(defn- record-check! [pending node check]
  (when-let [^IdentityHashMap checks @pending]
    (.put checks node check)))

(defn- reference-evaluator [pending ^SchemaParsingContext ctx kw ^JsonNode node]
  (let [raw (.asString node)
        target (try-resolve-ref (.getParentUri ctx) raw)]
    (if target
      (do
        (when (= "$ref" kw)
          (record-check! pending node (probe target)))
        (strict-evaluator kw (if (= "$recursiveRef" kw) raw target)))
      (do
        (record-check! pending node (fn [_ field]
                                      (invalid! field (str "Invalid " kw " URI: " (pr-str raw)) nil)))
        (Optional/empty)))))

(defn- evaluator-factory ^EvaluatorFactory [pending]
  (reify EvaluatorFactory
    (create [_ ctx kw node]
      (let [draft (.. ^SchemaParsingContext ctx getDialect getSpecificationVersion)]
        (if (and (.isString node) (reference? draft kw))
          (reference-evaluator pending ctx kw node)
          (do
            (when-let [check (get-in checks-by-draft [draft kw])]
              (record-check! pending node check))
            (Optional/empty)))))))

(defn prepare [^ValidatorFactory factory ^JsonNode root]
  (let [checks (IdentityHashMap.)
        pending (volatile! checks)
        validator (-> factory (.withEvaluatorFactory (evaluator-factory pending)) .createValidator)
        uri (.registerSchema validator root)]
    ;; The validator retains its evaluator factory for lazy parsing. Detach
    ;; the registration table before probing or sharing it between threads.
    (vreset! pending nil)
    (check-schema! {:checks checks :validator validator} root)
    [validator uri]))
