(ns org.clojars.roklenarcic.mcp-server.server.mcp-headers
  "Validation of the standard MCP request headers of the 2026-07-28 Streamable
  HTTP transport (MCP-Protocol-Version, Mcp-Method, Mcp-Name, Mcp-Param-*),
  and of x-mcp-header annotations in tool input schemas."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.schema.common :as schema]
            [org.clojars.roklenarcic.mcp-server.server.http-util :refer [header]]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key]])
  (:import (java.math BigDecimal)
           (java.nio.charset StandardCharsets)
           (java.util Base64 Locale)))

;; --- value encoding ------------------------------------------------------------

(defn- valid-raw-header-value? [^String v]
  (let [n (.length v)]
    (loop [i 0]
      (if (< i n)
        (let [c (int (.charAt v i))]
          (if (or (and (<= 0x20 c) (<= c 0x7E)) (== c 9))
            (recur (unchecked-inc i))
            false))
        true))))

(defn decode-value
  "Decodes a header value that may use the =?base64?...?= sentinel encoding.
   Malformed UTF-8 bytes become U+FFFD. Invalid Base64 or raw header syntax
   returns ::invalid."
  [^String v]
  (if (and (str/starts-with? v "=?base64?") (str/ends-with? v "?=") (>= (.length v) 11))
    (try
      (String. (.decode (Base64/getDecoder) (subs v 9 (- (.length v) 2))) StandardCharsets/UTF_8)
      (catch IllegalArgumentException _ ::invalid))
    (if (valid-raw-header-value? v)
      v
      ::invalid)))

;; --- x-mcp-header annotations -------------------------------------------------

(def ^:private header-types #{"string" "integer" "boolean"})

(defn primitive-type
  "The header-mirrorable type of a property schema's `type`: \"string\",
   \"integer\" or \"boolean\", also when made nullable with a union type such
   as [\"string\" \"null\"]. Returns nil for any other type."
  [type]
  (cond
    (header-types type) type
    (sequential? type) (let [ts (set type)
                             prims (filter header-types ts)]
                         (when (and (= 1 (count prims))
                                    (every? #{"null"} (disj ts (first prims))))
                           (first prims)))))

(def ^:private token-re #"^[!#$%&'*+\-.^_`|~0-9A-Za-z]+$")

(defn- lower-header-name [^String name]
  (.toLowerCase name Locale/ROOT))

(defn property-errors
  "Problems with a single x-mcp-header annotated property schema (name token
   and type), empty when valid."
  [header-name type]
  (cond-> []
    (not (and (string? header-name) (re-matches token-re header-name)))
    (conj "x-mcp-header values must be non-empty HTTP field-name tokens")

    (nil? (primitive-type type))
    (conj "x-mcp-header may only be applied to string, integer or boolean properties (optionally nullable)")))

(defn- annotation-present? [schema]
  (and (map? schema)
       (or (contains? schema "x-mcp-header") (contains? schema :x-mcp-header))))

(defn header-annotations
  "Returns the x-mcp-header annotations reachable from the schema root via
   `properties` chains, as a vector of {:path [...] :name .. :type .. :raw-type ..}
   where :type is the primitive type (see primitive-type)."
  ([schema] (header-annotations schema []))
  ([schema path]
   (let [properties (get-key schema "properties")]
     (if (map? properties)
       (reduce-kv (fn [acc k prop]
                    (let [p (conj path k)
                          acc (if (annotation-present? prop)
                                (let [t (get-key prop "type")]
                                  (conj acc {:path p :name (get-key prop "x-mcp-header")
                                             :type (primitive-type t) :raw-type t}))
                                acc)]
                      (into acc (header-annotations prop p))))
                  []
                  properties)
       []))))

(defn- subschemas [k v]
  ;; Only schema positions can carry annotations. Names, literal data and
  ;; extension metadata may contain arbitrary keys, including x-mcp-header.
  (case (schema/key->string k)
    ("properties" "patternProperties" "$defs" "definitions" "dependentSchemas" "dependencies")
    (when (map? v) (vals v))

    ("allOf" "anyOf" "oneOf" "prefixItems")
    (when (schema/array-like? v) v)

    ;; Before Draft 2020-12, items also accepted a tuple of schemas.
    "items" (if (schema/array-like? v) v [v])

    ("additionalProperties" "additionalItems" "unevaluatedProperties" "unevaluatedItems"
                            "propertyNames" "contains" "contentSchema" "not" "if" "then" "else")
    [v]

    nil))

(defn- count-all-annotations [schema]
  (letfn [(visit [n node]
            (if (map? node)
              (reduce-kv (fn [n k v] (reduce visit n (subschemas k v)))
                         (if (annotation-present? node) (inc n) n)
                         node)
              n))]
    (visit 0 schema)))

(defn- header-annotation-errors [schema anns]
  (let [names (->> anns (map :name) (filter string?) (map lower-header-name))]
    (-> (cond-> []
          (not= (count anns) (count-all-annotations schema))
          (conj "x-mcp-header may only be used on properties statically reachable via `properties` from the schema root")

          (not= (count names) (count (distinct names)))
          (conj "x-mcp-header values must be case-insensitively unique"))
        (into (mapcat #(property-errors (:name %) (:raw-type %))) anns)
        distinct
        vec)))

(defn annotation-errors
  "Returns a vector of problems with the x-mcp-header annotations of an input
   schema, empty when valid."
  [schema]
  (header-annotation-errors schema (header-annotations schema)))

(defn validate-tool!
  "Returns the tool with its validated x-mcp-header annotations cached in
   metadata. Throws if the schema contains invalid annotations."
  [{:keys [name inputSchema] :as tool}]
  (let [annotations (header-annotations inputSchema)
        errors (header-annotation-errors inputSchema annotations)]
    (when (seq errors)
      (throw (ex-info (str "Invalid x-mcp-header annotations on tool " name ": " (str/join "; " errors))
                      {:tool name :errors errors})))
    (let [cached (mapv (fn [{:keys [name] :as ann}]
                         (assoc ann :header-key (str "mcp-param-" (lower-header-name name))))
                       annotations)]
      (vary-meta tool assoc ::cached-annotations [inputSchema cached]))))

;; --- request validation ---------------------------------------------------------

(defn- integer-matches? [value header-value]
  (let [body-value (cond
                     (or (integer? value) (decimal? value)) (bigdec value)
                     (and (float? value) (Double/isFinite (double value))) (BigDecimal. (double value)))
        [_ integer-text] (re-matches #"(-?(?:0|[1-9][0-9]{0,15}))(?:\.0+)?" header-value)]
    ;; Compare exactly within the range of JavaScript safe integers. An
    ;; optional zero fractional part does not change the header's value.
    (and (some? integer-text)
         (some? body-value)
         (<= -9007199254740991M body-value 9007199254740991M)
         (== body-value (bigdec integer-text)))))

(defn- value-matches?
  "Whether the header matches the body value according to the schema type.
   Compare integers numerically, so a string body still never matches an
   integer header."
  [type value header-value]
  (case type
    "integer" (integer-matches? value header-value)
    "boolean" (and (boolean? value) (= (str value) header-value))
    "string" (and (string? value) (= value header-value))
    false))

(defn- param-errors
  "The first Mcp-Param-* problem with the tool's annotated arguments, or nil.
   Arguments may be keyed by strings or keywords; non-map arguments are absent."
  [req tool arguments]
  (some (fn [{:keys [path name type header-key]}]
          (let [value (reduce get-key arguments path)
                hdr (header req (or header-key (str "mcp-param-" (lower-header-name name))))]
            (cond
              (nil? value)
              (when (some? hdr)
                (c/header-mismatch (format "Header mismatch: Mcp-Param-%s header sent but the body has no value" name)))

              (nil? hdr)
              (c/header-mismatch (format "Missing Mcp-Param-%s header" name))

              :else
              (let [decoded (decode-value hdr)]
                (cond
                  (= ::invalid decoded)
                  (c/header-mismatch (format "Invalid Mcp-Param-%s header value" name))

                  (not (value-matches? type value decoded))
                  (c/header-mismatch (format "Header mismatch: Mcp-Param-%s header value does not match body value" name)))))))
        (let [schema (:inputSchema tool)
              [cached-schema annotations] (::cached-annotations (meta tool))]
          (if (and annotations (identical? schema cached-schema))
            annotations
            (header-annotations schema)))))

(def ^:private name-source
  {"tools/call" :name
   "prompts/get" :name
   "resources/read" :uri})

(defn- value-mismatch [hdr-name hdr-val body-val]
  (c/header-mismatch (format "Header mismatch: %s header value '%s' does not match body value '%s'"
                             hdr-name hdr-val body-val)))

(defn validate-envelope
  "Validates the protocol-version and method headers of a modern POST before
   parameter-shape checks. Returns a JSONRPCError, or nil when valid."
  [req {:keys [method params item-type]} session-map]
  (let [hdr-version (header req "mcp-protocol-version")
        meta-version (era/meta-get (get-key params :_meta) era/meta-protocol-version)
        hdr-method (header req "mcp-method")
        notification? (= :notification item-type)]
    (cond
      (nil? hdr-version)
      (c/header-mismatch "Missing MCP-Protocol-Version header")

      (and (some? meta-version) (not= hdr-version meta-version))
      (value-mismatch "MCP-Protocol-Version" hdr-version meta-version)

      (not (and (era/modern-versions hdr-version) (era/version-enabled? session-map hdr-version)))
      (c/unsupported-protocol-version (era/enabled-versions session-map) hdr-version)

      (and (not notification?) (nil? hdr-method))
      (c/header-mismatch "Missing Mcp-Method header")

      (and (some? hdr-method) (not= hdr-method method))
      (value-mismatch "Mcp-Method" hdr-method method))))

(defn validate-params
  "Validates parameter-dependent headers (`Mcp-Name`, `Mcp-Param-*`) of a modern
   POST after parameter shape has been checked. Returns a JSONRPCError, or nil."
  [req {:keys [method params item-type]} session-map]
  (when (and (not= :notification item-type) (name-source method))
    (let [body-name (get-key params (name-source method))
          hdr-name (header req "mcp-name")
          decoded (some-> hdr-name decode-value)]
      (cond
        (nil? hdr-name) (c/header-mismatch "Missing Mcp-Name header")
        (= ::invalid decoded) (c/header-mismatch "Invalid Mcp-Name header value")
        (not= decoded body-name) (value-mismatch "Mcp-Name" decoded body-name)
        (= "tools/call" method)
        (when-let [tool (get-in session-map [:handlers :tools body-name])]
          (param-errors req tool (get-key params :arguments)))))))

(defn validate
  "Validates the standard request headers of a modern POST against the parsed
   body. Returns a JSONRPCError, or nil when valid."
  [req parsed session-map]
  (or (validate-envelope req parsed session-map)
      (validate-params req parsed session-map)))
