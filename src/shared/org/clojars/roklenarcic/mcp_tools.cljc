(ns org.clojars.roklenarcic.mcp-tools
  "Portable MCP tool specifications and JSON Schema builders for Clojure and ClojureScript."
  (:require [org.clojars.roklenarcic.mcp-spec-validation :as validate]))

(defn- omit-nils [m]
  (into {} (remove (comp nil? val)) m))

(defn str-schema
  "Creates a string JSON Schema with optional format, enum, pattern and length bounds."
  ([description format]
   (str-schema description format nil nil nil nil))
  ([description format enum pattern min-length max-length]
   (omit-nils {:type "string" :description description :format format :enum enum
               :pattern pattern :minLength min-length :maxLength max-length})))

(defn- numeric-schema
  [type description minimum maximum exclusive-minimum exclusive-maximum multiple-of]
  (omit-nils {:description description :minimum minimum :maximum maximum
              :exclusiveMinimum exclusive-minimum :exclusiveMaximum exclusive-maximum
              :multipleOf multiple-of :type type}))

(defn num-schema
  "Creates a number JSON Schema with optional inclusive or exclusive bounds and multipleOf."
  ([description] (numeric-schema "number" description nil nil nil nil nil))
  ([description minimum maximum exclusive-minimum exclusive-maximum multiple-of]
   (numeric-schema "number" description minimum maximum exclusive-minimum exclusive-maximum multiple-of)))

(defn int-schema
  "Creates an integer JSON Schema with optional inclusive or exclusive bounds and multipleOf."
  ([description] (numeric-schema "integer" description nil nil nil nil nil))
  ([description minimum maximum exclusive-minimum exclusive-maximum multiple-of]
   (numeric-schema "integer" description minimum maximum exclusive-minimum exclusive-maximum multiple-of)))

(defn bool-schema
  "Creates a boolean JSON Schema with an optional description."
  [description]
  (omit-nils {:type "boolean" :description description}))

(defn arr-schema
  "Creates an array JSON Schema with an item schema and optional uniqueness and size constraints."
  ([description item-schema] (arr-schema description item-schema nil nil nil))
  ([description item-schema unique? min-items max-items]
   (omit-nils {:items item-schema :uniqueItems unique? :minItems min-items :maxItems max-items
               :type "array" :description description})))

(defn obj-schema
  "Creates an object JSON Schema with a property schema map and a vector of required names.
   Optionally sets additionalProperties and patternProperties."
  ([description properties required]
   (obj-schema description properties required nil nil))
  ([description properties required additional-properties pattern-properties]
   (omit-nils {:description description :properties properties :required required :type "object"
               :additionalProperties additional-properties :patternProperties pattern-properties})))

(defn tool-annotations
  "Creates a ToolAnnotations map (MCP wire keys) for the :annotations option of tool.
   All hints are optional; omitted hints are left out.

   - :title - human-readable title for the tool
   - :read-only-hint - the tool does not modify its environment
   - :destructive-hint - the tool may perform destructive updates
   - :idempotent-hint - repeated calls with the same arguments have no additional effect
   - :open-world-hint - the tool interacts with an open world of external entities"
  [& {:keys [title read-only-hint destructive-hint idempotent-hint open-world-hint] :as opts}]
  (validate/check-unknown-keys! opts #{:title :read-only-hint :destructive-hint :idempotent-hint :open-world-hint}
                                "tool-annotations")
  (omit-nils {:title title :readOnlyHint read-only-hint :destructiveHint destructive-hint
              :idempotentHint idempotent-hint :openWorldHint open-world-hint}))

(defn tool
  "Creates a tool specification from a non-blank string name, object JSON Schema, and a
   local (fn [request arguments] ...) handler. The request and result contracts
   depend on where the tool is registered (server or app). A missing root
   type defaults to \"object\"; any other explicit type is rejected.

   Optional keyword arguments:
   - :description - human-readable description of what the tool does
   - :title - human-readable display name
   - :annotations - behavior hints, see tool-annotations
   - :output-schema - JSON Schema for the result's :structuredContent
   - :_meta - arbitrary tool metadata (wire keys are preserved)
   - :icons - vector of icon maps (supported by the JVM server)"
  [name input-schema handler & {:keys [description title annotations output-schema _meta icons] :as opts}]
  (validate/check-unknown-keys! opts #{:description :title :annotations :output-schema :_meta :icons} "tool")
  (validate/tool!
   {:name name :inputSchema input-schema :handler handler
    :description description :title title :annotations annotations
    :outputSchema output-schema :_meta _meta :icons icons}))
