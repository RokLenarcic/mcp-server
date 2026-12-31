(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.harrel.references
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.harrel.nodes :as nodes])
  (:import (dev.harrel.jsonschema EvaluationContext Evaluator Evaluator$Result EvaluatorFactory
                                  JsonNode SchemaNotFoundException SchemaParsingContext
                                  Validator ValidatorFactory)
           (java.net URI)
           (java.util ArrayDeque HashMap IdentityHashMap Map Optional)
           (java.util.regex Pattern PatternSyntaxException)))

(defn- invalid! [^JsonNode node message cause]
  (let [msg (str "#" (.getJsonPointer node) ": " message)]
    (throw (ex-info (str "Invalid JSON Schema: " msg) {::common/schema-errors [msg]} cause))))

(defn- unresolved! [node kw ^SchemaNotFoundException e]
  (invalid! node (str "Resolution of " kw " " (.getRef e) " failed") e))

(defn- try-resolve-ref [^URI parent ^String raw]
  (try
    (let [idx (.indexOf raw (int \#))
          path (if (neg? idx) raw (subs raw 0 idx))
          base (if (empty? path) parent (.resolve parent path))
          fragment (.getFragment (URI/create raw))]
      [(str base) (when (seq fragment) (nodes/encode-fragment fragment))])
    (catch IllegalArgumentException _ nil)))

(defn- resolve-and-validate [kw ^String target ^EvaluationContext ctx ^JsonNode node]
  (case kw
    "$ref" (.resolveRefAndValidate ctx target node)
    "$dynamicRef" (try
                    (.resolveDynamicRefAndValidate ctx target node)
                    (catch SchemaNotFoundException e
                      ;; Harrel searches the active scope for dynamic anchors.
                      ;; The initial target can also be in an embedded resource
                      ;; outside that scope, which its ordinary resolver handles.
                      (if (= target (.getRef e))
                        (.resolveRefAndValidate ctx target node)
                        (throw e))))))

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

(defn- probe [kw target base ^String fragment]
  (let [anchor? (and fragment (not (.startsWith fragment "/")))]
    (fn [{:keys [^Validator validator ^Map locations ^Map aliases ^Map dynamic-anchors ^ArrayDeque queue]} node]
      (let [dynamic-location (when anchor? (.get dynamic-anchors target))
            location (if anchor?
                       (or dynamic-location (.get aliases target))
                       (str (.getOrDefault aliases base (str base "#")) fragment))
            ;; Validator.validate cannot look up a dynamic anchor. Probe its
            ;; resource for $dynamicRef, or its document pointer for $ref.
            ;; Ordinary aliases are for traversal only: probe the runtime URI.
            uri (cond
                  (and anchor? (= kw "$dynamicRef")) base
                  dynamic-location dynamic-location
                  :else target)]
        (try
          (.validate validator (URI/create uri) nodes/probe-node)
          (catch SchemaNotFoundException e
            (unresolved! node kw e)))
        (when-let [fields (.remove locations location)]
          (.add queue fields))))))

(defn- check-pattern! [node ^String pattern]
  (try
    (Pattern/compile pattern)
    (catch PatternSyntaxException e
      (invalid! node (str "Invalid regex pattern " (pr-str pattern) ": " (.getDescription e)) e))))

;; Harrel's parser visits arbitrary JSON (including const and examples).
;; Consume each field's check once, even when several references or a cycle
;; lead to the same schema. The queue keeps reference chains off the stack.
(defn- check-schema! [{:keys [^ArrayDeque queue]} ^JsonNode node]
  (when (.isObject node)
    (.add queue (.asObject node))))

(defn- check-reachable! [{:keys [^IdentityHashMap checks ^ArrayDeque queue] :as env} root]
  (check-schema! env root)
  (while (not (.isEmpty queue))
    (doseq [field (.values ^Map (.remove queue))]
      (when-let [check (.remove checks field)]
        (check env field)))))

(defn- check-map! [env ^JsonNode node]
  (when (.isObject node)
    (doseq [child (.values (.asObject node))]
      (check-schema! env child))))

(defn- check-array! [env ^JsonNode node]
  (when (.isArray node)
    (doseq [child (.asArray node)]
      (check-schema! env child))))

(defn- check-pattern-properties! [env ^JsonNode node]
  (when-not (.isObject node)
    (invalid! node "patternProperties must be an object" nil))
  (doseq [key (.keySet (.asObject node))]
    (check-pattern! node key))
  (check-map! env node))

(defn- check-string-pattern! [_ ^JsonNode node]
  (when-not (.isString node)
    (invalid! node "pattern must be a string" nil))
  (check-pattern! node (.asString node)))

(defn- keyword-check [kw]
  (case kw
    "pattern" check-string-pattern!
    "patternProperties" check-pattern-properties!
    (case (common/schema-field kw)
      ;; A $ref can also reach a schema outside the standard schema positions.
      :dialect (fn [_ ^JsonNode node] (common/check-dialect! (.asString node)))
      :map check-map!
      :array check-array!
      :single check-schema!
      nil)))

(defn- object-location [^SchemaParsingContext ctx ^JsonNode node]
  (let [ptr (.getJsonPointer node)]
    (.getAbsoluteUri ctx (subs ptr 0 (.lastIndexOf ptr (int \/))))))

;; The parser provides document-relative pointers even inside embedded
;; resources. Index the objects with checks, and their resource/anchor aliases,
;; without treating arbitrary JSON under unknown keywords as schemas.
(defn- record-check! [pending ^SchemaParsingContext ctx node check]
  (when-let [{:keys [^IdentityHashMap checks ^Map locations]} @pending]
    (.put checks node check)
    (.put locations (object-location ctx node) (.getCurrentSchemaObject ctx))))

;; Harrel 1.9.1 limitation: JsonParser visits literal data (examples, default,
;; const, enum), and SchemaRegistry registers its $id, $anchor and $dynamicAnchor
;; values. A duplicate can redirect both our preparation checks and Harrel's
;; runtime validation. Filtering aliases here alone would not fix validation.
(defn- record-alias! [pending ^SchemaParsingContext ctx kw ^JsonNode node]
  (when-let [{:keys [^Map aliases ^Map dynamic-anchors]} @pending]
    (let [base (.getParentUri ctx)
          alias (if (= kw "$id") (str base) (str base "#" (.asString node)))]
      (.put (if (= kw "$dynamicAnchor") dynamic-anchors aliases) alias (object-location ctx node)))))

(defn- invalid-reference [pending ctx node message]
  (record-check! pending ctx node (fn [_ field] (invalid! field message nil)))
  (Optional/empty))

(defn- reference-evaluator [pending ^SchemaParsingContext ctx kw ^JsonNode node]
  (if-not (.isString node)
    (invalid-reference pending ctx node (str kw " must be a string"))
    (let [raw (.asString node)]
      (if-let [[base fragment] (try-resolve-ref (.getParentUri ctx) raw)]
        (let [target (if fragment (str base "#" fragment) base)]
          (record-check! pending ctx node (probe kw target base fragment))
          (strict-evaluator kw target))
        (invalid-reference pending ctx node (str "Invalid " kw " URI: " (pr-str raw)))))))

(defn- evaluator-factory ^EvaluatorFactory [pending]
  (reify EvaluatorFactory
    (create [_ ctx kw node]
      (if (#{"$ref" "$dynamicRef"} kw)
        (reference-evaluator pending ctx kw node)
        (do
          (when (and (.isString node) (#{"$id" "$anchor" "$dynamicAnchor"} kw))
            (record-alias! pending ctx kw node))
          (when-let [check (keyword-check kw)]
            (record-check! pending ctx node check))
          (Optional/empty))))))

(defn prepare [^ValidatorFactory factory ^JsonNode root]
  (let [env {:checks (IdentityHashMap.) :locations (HashMap.) :aliases (HashMap.)
             :dynamic-anchors (HashMap.) :queue (ArrayDeque.)}
        pending (volatile! env)
        validator (-> factory (.withEvaluatorFactory (evaluator-factory pending)) .createValidator)
        uri (.registerSchema validator root)]
    (check-reachable! (assoc env :validator validator) root)
    ;; Probing can parse more schemas. Detach only after all checks finish,
    ;; before sharing the validator between threads.
    (vreset! pending nil)
    [validator uri]))
