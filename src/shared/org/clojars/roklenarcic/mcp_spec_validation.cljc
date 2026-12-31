(ns ^:no-doc org.clojars.roklenarcic.mcp-spec-validation
  "Checks shared by MCP builders and registration entry points."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-schema :as schema]))

(defn unknown-option-keys
  "Returns all unknown option keys in map iteration order, or nil."
  [opts allowed]
  (when (and (pos? (count opts))
             (reduce-kv (fn [_ k _] (when-not (allowed k) (reduced true))) nil opts))
    (into [] (remove allowed) (keys opts))))

(defn check-unknown-keys! [opts allowed label]
  (cond
    (nil? opts) nil
    (not (map? opts)) (throw (ex-info (str label " expects an options map or nil") {:opts opts}))
    :else (when-let [unknown (unknown-option-keys opts allowed)]
            (throw (ex-info (str "Unknown " label " option(s): " (pr-str unknown))
                            {:unknown unknown})))))

(defn- spec-map! [label spec]
  (when-not (map? spec)
    (throw (ex-info (str label " must be a map") {:spec spec}))))

(defn invalid!
  "Throw a validation diagnostic suitable for a protocol response.
   Keep it in metadata so callers still get the same ex-data fields."
  ([message] (invalid! message {}))
  ([message data]
   (throw (ex-info message (with-meta data {::validation-message message})))))

(defn validation-message [e]
  (::validation-message (meta (ex-data e))))

(defn identifier! [label spec k]
  (let [value (get spec k)]
    (when-not (and (string? value) (not (str/blank? value)))
      (invalid! (str label " must have a non-blank string " k) {:field k :value value}))
    value))

(defn params-validator! [v]
  (when (and (some? v) (not (satisfies? schema/SchemaValidator v)))
    (throw (ex-info ":params-validator must satisfy mcp-schema/SchemaValidator or be nil"
                    {:params-validator v})))
  v)

(defn- handler! [label spec]
  (when-not (ifn? (:handler spec))
    (throw (ex-info (str label " must have a callable :handler")
                    {:field :handler :value (:handler spec)})))
  spec)

(defn omit-nil-fields [m fields]
  (reduce (fn [m k] (if (nil? (get m k ::absent)) (dissoc m k) m)) m fields))

(defn- normalize-icon [icon]
  (omit-nil-fields icon [:mimeType :sizes :theme]))

(defn normalize-descriptor
  "Omit nil MCP fields without stripping nulls from schemas, metadata or extensions."
  [spec fields]
  (cond-> (omit-nil-fields spec fields)
    (sequential? (:icons spec)) (update :icons #(mapv normalize-icon %))))

(defn string-fields! [spec fields]
  (doseq [k fields]
    (when-some [v (get spec k)]
      (when-not (string? v)
        (throw (ex-info (str k " must be a string") {k v}))))))

(defn icon! [{:keys [sizes theme] :as icon}]
  (identifier! "Icon" icon :src)
  (string-fields! icon [:mimeType])
  (when (and (some? sizes) (not (and (vector? sizes) (every? string? sizes))))
    (throw (ex-info ":sizes must be a vector of strings" {:sizes sizes})))
  (when (and (some? theme) (not (#{"light" "dark"} theme)))
    (throw (ex-info ":theme must be \"light\" or \"dark\"" {:theme theme})))
  icon)

(defn icons! [icons]
  (when (some? icons)
    (when-not (and (vector? icons) (every? map? icons))
      (throw (ex-info ":icons must be a vector of icon maps" {:icons icons})))
    (run! icon! icons)))

(defn- descriptor-fields! [label spec string-fields map-fields]
  (string-fields! spec string-fields)
  (icons! (:icons spec))
  (doseq [k map-fields]
    (when-some [v (get spec k)]
      (when-not (map? v)
        (throw (ex-info (str label " " k " must be a map or nil") {k v}))))))

(defn- tool-input-schema [input]
  (when-not (map? input)
    (throw (ex-info "Tool must have a JSON Schema map for :inputSchema"
                    {:field :inputSchema :value input})))
  ;; Sorted maps may not allow comparisons between keyword, string and symbol keys.
  (let [input (if (sorted? input) (into {} input) input)
        [k duplicate] (filter #(contains? input %) [:type "type" 'type])]
    (cond
      duplicate (throw (ex-info "Tool :inputSchema has duplicate type keys"
                                {:field :inputSchema :value input}))
      (nil? k) (assoc input :type "object")
      (not= "object" (get input k))
      (throw (ex-info "Tool :inputSchema root type must be \"object\""
                      {:field :inputSchema :value input}))
      (= 'type k) (assoc (dissoc input k) :type "object")
      :else input)))

(defn tool! [spec]
  (spec-map! "Tool" spec)
  (identifier! "Tool" spec :name)
  (handler! "Tool" spec)
  (descriptor-fields! "Tool" spec [:title :description] [:annotations :outputSchema :_meta])
  (cond-> (normalize-descriptor (update spec :inputSchema tool-input-schema)
                                [:title :description :icons :annotations :outputSchema :_meta])
    (map? (:annotations spec))
    (update :annotations omit-nil-fields [:title :readOnlyHint :destructiveHint :idempotentHint :openWorldHint])))

(defn prompt-argument! [argument]
  (spec-map! "Prompt argument" argument)
  (identifier! "Prompt argument" argument :name)
  (doseq [[k valid?] [[:description string?] [:title string?] [:required boolean?]]]
    (when-some [value (get argument k)]
      (when-not (valid? value)
        (throw (ex-info (str "Invalid prompt argument " k)
                        {:field k :value value :name (:name argument)})))))
  (omit-nil-fields argument [:description :title :required]))

(defn prompt! [spec]
  (spec-map! "Prompt" spec)
  (identifier! "Prompt" spec :name)
  (handler! "Prompt" spec)
  (descriptor-fields! "Prompt" spec [:title :description] [:_meta])
  (when-some [arguments (:arguments spec)]
    (when-not (sequential? arguments)
      (throw (ex-info "Prompt :arguments must be a sequential collection or nil"
                      {:field :arguments :value arguments}))))
  (cond-> (normalize-descriptor spec [:title :description :icons :arguments :_meta])
    (some? (:arguments spec)) (update :arguments #(mapv prompt-argument! %))))

(defn resource-desc! [spec]
  (spec-map! "Resource" spec)
  (identifier! "Resource" spec :uri)
  (identifier! "Resource" spec :name)
  (descriptor-fields! "Resource" spec [:title :description :mimeType] [:annotations :_meta])
  (when-some [size (:size spec)]
    (when-not (nat-int? size)
      (throw (ex-info "Resource :size must be a non-negative integer" {:size size}))))
  (normalize-descriptor spec [:title :description :mimeType :icons :annotations :_meta :size]))

(defn resource! [spec]
  (handler! "Resource" (resource-desc! spec)))

(defn resource-template! [spec]
  (spec-map! "Resource template" spec)
  (identifier! "Resource template" spec :name)
  (identifier! "Resource template" spec :uriTemplate)
  (descriptor-fields! "Resource template" spec [:title :description :mimeType] [:annotations :_meta])
  (normalize-descriptor spec [:title :description :mimeType :icons :annotations :_meta]))

(defn completion-key! [spec]
  (spec-map! "Completion spec" spec)
  (let [ref (:ref spec)
        type (:type ref)
        k (case type
            "ref/prompt" :name
            "ref/resource" :uri
            (throw (ex-info "Completion spec :ref must have :type \"ref/prompt\" or \"ref/resource\""
                            {:spec spec})))
        target (identifier! "Completion spec :ref" ref k)]
    (handler! "Completion spec" spec)
    [type target]))
