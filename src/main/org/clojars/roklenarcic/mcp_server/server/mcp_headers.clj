(ns org.clojars.roklenarcic.mcp-server.server.mcp-headers
  "Validation of the standard MCP request headers of the 2026-07-28 Streamable
  HTTP transport (MCP-Protocol-Version, Mcp-Method, Mcp-Name, Mcp-Param-*),
  and of x-mcp-header annotations in tool input schemas."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.server.http-util :refer [header]])
  (:import (java.nio.charset StandardCharsets)
           (java.util Base64)))

;; --- value encoding ------------------------------------------------------------

(defn decode-value
  "Decodes a header value that may use the =?base64?...?= sentinel encoding.
   Returns the decoded string, or ::invalid if the value is malformed."
  [^String v]
  (if (and (str/starts-with? v "=?base64?") (str/ends-with? v "?=") (>= (count v) 11))
    (try
      (String. (.decode (Base64/getDecoder) (subs v 9 (- (count v) 2))) StandardCharsets/UTF_8)
      (catch IllegalArgumentException _ ::invalid))
    (if (every? #(let [i (int %)] (or (<= 0x20 i 0x7E) (= i 9))) v)
      v
      ::invalid)))

;; --- x-mcp-header annotations -------------------------------------------------

(defn- get-key [m k]
  (when (map? m)
    (let [v (get m k ::none)]
      (if (= ::none v) (get m (keyword k)) v))))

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

(defn property-errors
  "Problems with a single x-mcp-header annotated property schema (name token
   and type), empty when valid."
  [header-name type]
  (cond-> []
    (not (and (string? header-name) (re-matches token-re header-name)))
    (conj "x-mcp-header values must be non-empty HTTP field-name tokens")

    (nil? (primitive-type type))
    (conj "x-mcp-header may only be applied to string, integer or boolean properties (optionally nullable)")))

(defn header-annotations
  "Returns the x-mcp-header annotations reachable from the schema root via
   `properties` chains, as a vector of {:path [...] :name .. :type .. :raw-type ..}
   where :type is the primitive type (see primitive-type)."
  ([schema] (header-annotations schema []))
  ([schema path]
   (reduce-kv (fn [acc k prop]
                (let [p (conj path k)
                      acc (if-let [n (get-key prop "x-mcp-header")]
                            (let [t (get-key prop "type")]
                              (conj acc {:path p :name n :type (primitive-type t) :raw-type t}))
                            acc)]
                  (into acc (header-annotations prop p))))
              []
              (or (get-key schema "properties") {}))))

(defn- count-all-annotations
  "Counts x-mcp-header keys anywhere in the schema."
  [schema]
  (cond
    (map? schema) (+ (if (some? (get-key schema "x-mcp-header")) 1 0)
                     (reduce + 0 (map count-all-annotations (vals schema))))
    (sequential? schema) (reduce + 0 (map count-all-annotations schema))
    :else 0))

(defn annotation-errors
  "Returns a vector of problems with the x-mcp-header annotations of an input
   schema, empty when valid."
  [schema]
  (let [anns (header-annotations schema)
        names (map :name anns)]
    (-> (cond-> []
          (not= (count anns) (count-all-annotations schema))
          (conj "x-mcp-header may only be used on properties statically reachable via `properties` from the schema root")

          (not= (count names) (count (distinct (map #(str/lower-case (str %)) names))))
          (conj "x-mcp-header values must be case-insensitively unique"))
        (into (mapcat #(property-errors (:name %) (:raw-type %))) anns)
        distinct
        vec)))

(defn validate-tool!
  "Throws if the tool's input schema has invalid x-mcp-header annotations."
  [{:keys [name inputSchema]}]
  (let [errors (annotation-errors inputSchema)]
    (when (seq errors)
      (throw (ex-info (str "Invalid x-mcp-header annotations on tool " name ": " (str/join "; " errors))
                      {:tool name :errors errors})))))

;; --- request validation ---------------------------------------------------------

(defn- value-matches? [type value header-value]
  (case type
    "integer" (try (== (bigdec header-value) (bigdec value)) (catch Exception _ false))
    "boolean" (= (str (boolean value)) header-value)
    (= (str value) header-value)))

(defn- param-errors [req tool arguments]
  (some (fn [{:keys [path name type]}]
          (let [value (get-in arguments (mapv keyword path))
                hdr (header req (str "mcp-param-" (str/lower-case name)))]
            (cond
              (nil? value)
              nil

              (nil? hdr)
              (c/header-mismatch (format "Missing Mcp-Param-%s header" name))

              :else
              (let [decoded (decode-value hdr)]
                (cond
                  (= ::invalid decoded)
                  (c/header-mismatch (format "Invalid Mcp-Param-%s header value" name))

                  (not (value-matches? type value decoded))
                  (c/header-mismatch (format "Header mismatch: Mcp-Param-%s header value does not match body value" name)))))))
        (header-annotations (:inputSchema tool))))

(def ^:private name-source
  {"tools/call" :name
   "prompts/get" :name
   "resources/read" :uri})

(defn validate
  "Validates the standard request headers of a modern POST against the parsed
   body. Returns a JSONRPCError, or nil when valid."
  [req {:keys [method params item-type]} session-map]
  (let [hdr-version (header req "mcp-protocol-version")
        meta-version (era/meta-get (:_meta params) era/meta-protocol-version)
        hdr-method (header req "mcp-method")]
    (cond
      (nil? hdr-version)
      (c/header-mismatch "Missing MCP-Protocol-Version header")

      (and meta-version (not= hdr-version meta-version))
      (c/header-mismatch (format "Header mismatch: MCP-Protocol-Version header value '%s' does not match body value '%s'"
                                 hdr-version meta-version))

      (not (and (era/modern-versions hdr-version) (era/version-enabled? session-map hdr-version)))
      (c/unsupported-protocol-version (era/enabled-versions session-map) hdr-version)

      ;; header requirements for notifications are not defined by 2026-07-28
      (= :notification item-type)
      nil

      (nil? hdr-method)
      (c/header-mismatch "Missing Mcp-Method header")

      (not= hdr-method method)
      (c/header-mismatch (format "Header mismatch: Mcp-Method header value '%s' does not match body value '%s'"
                                 hdr-method method))

      (name-source method)
      (let [body-name (get params (name-source method))
            hdr-name (header req "mcp-name")
            decoded (some-> hdr-name decode-value)]
        (cond
          (nil? hdr-name) (c/header-mismatch "Missing Mcp-Name header")
          (= ::invalid decoded) (c/header-mismatch "Invalid Mcp-Name header value")
          (not= decoded body-name) (c/header-mismatch
                                    (format "Header mismatch: Mcp-Name header value '%s' does not match body value '%s'"
                                            decoded body-name))
          (= "tools/call" method)
          (when-let [tool (get-in session-map [::mcp/handlers :tools body-name])]
            (param-errors req tool (:arguments params))))))))
