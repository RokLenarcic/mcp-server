(ns org.clojars.roklenarcic.mcp-content
  "Portable plain wire-map constructors for MCP content blocks, resources,
   messages, and handler results (Clojure and ClojureScript)."
  (:require #?(:cljs [goog.crypt.base64 :as base64])
            [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate])
  #?(:clj (:import (java.io InputStream)
                   (java.util Map))))

(defn ^:no-doc ?assoc
  ([m k v] (if (nil? v) m (assoc m k v)))
  ([m k v & kvs]
   (let [ret (?assoc m k v)]
     (if kvs
       (if (next kvs)
         (recur ret (first kvs) (second kvs) (nnext kvs))
         (throw (ex-info "?assoc expects even number of arguments" {})))
       ret))))

(defn to-role-list
  "Converts a role, sequential collection, or set of roles to a vector of
   wire strings, or nil. Keywords are converted to their unqualified names."
  [roles]
  (when roles
    (mapv #(if (keyword? %) (name %) (str %))
          (if (or (sequential? roles) (set? roles)) roles [roles]))))

(defn ^:no-doc normalize-role [role]
  (or (first (to-role-list role)) "user"))

(defn annotations->wire
  "Normalizes :audience to wire role strings, omitting nil and preserving other annotations."
  ([annotations] (annotations->wire "Content" annotations))
  ([label annotations]
   (when-some [a annotations]
     (when-not (map? a)
       (throw (ex-info (str label " :annotations must be a map or nil")
                       {:annotations a})))
     (let [a (validate/omit-nil-fields a [:priority :lastModified])]
       (if-let [audience (to-role-list (:audience a))]
         (assoc a :audience audience)
         (dissoc a :audience))))))

(defn ^:no-doc normalize-resource-annotations [label spec]
  (if-some [annotations (annotations->wire label (:annotations spec))]
    (assoc spec :annotations annotations)
    (dissoc spec :annotations)))

(def content-block-types
  "Known MCP content block :type values."
  #{"text" "image" "audio" "resource" "resource_link"})

(defn map-like?
  "True if x is a Clojure map (or java.util.Map on the JVM)."
  [x]
  #?(:clj (or (map? x) (instance? Map x))
     :cljs (map? x)))

(defn binary-body?
  "True if x is raw binary payload data (byte[] or InputStream on JVM,
   Uint8Array on CLJS)."
  [x]
  #?(:clj (or (bytes? x) (instance? InputStream x))
     :cljs (instance? js/Uint8Array x)))

;; The JVM handler encodes binary data later, with server-specific stream limits.
(defn- wire-binary [m k]
  #?(:clj m
     :cljs (let [data (get m k)]
             (if (binary-body? data)
               (assoc m k (base64/encodeByteArray data))
               m))))

(defn content-block?
  "True for a wire block with a non-blank type, including extension types."
  [x]
  (and (map? x) (string? (:type x)) (not (str/blank? (:type x)))))

(defn resource-contents-map?
  "True if x is a resource contents map with a string :text or a base64 string
   or raw binary :blob, with only one payload key and no :type key."
  [x]
  (and (map? x)
       (not (contains? x :type))
       (if (contains? x :text)
         (and (not (contains? x :blob)) (string? (:text x)))
         (let [blob (:blob x)]
           (or (string? blob) (binary-body? blob))))))

(defn- wire-resource [res]
  (wire-binary (validate/omit-nil-fields res [:uri :mimeType :_meta]) :blob))

(defn- embedded-resource [res]
  (validate/identifier! "Embedded resource" res :uri)
  (when-not (resource-contents-map? res)
    (throw (ex-info "Expected a resource contents map with string :text or string or binary :blob"
                    {:type (type res)})))
  (wire-resource res))

(defn- wire-media [block]
  (validate/identifier! "Media content" block :mimeType)
  (let [data (:data block)]
    (when-not (or (string? data) (binary-body? data))
      (throw (ex-info "Media content :data must be a base64 string or binary data"
                      {:type (type data)}))))
  (wire-binary block :data))

(defn- wire-block [block]
  (case (:type block)
    "text" (do
             (when-not (string? (:text block))
               (throw (ex-info "Text content :text must be a string" {:type (type (:text block))})))
             block)
    ("image" "audio") (wire-media block)
    "resource" (update block :resource embedded-resource)
    "resource_link" (validate/resource-desc! block)))

(defn message-map?
  "True if x is a plain MCP Message wire map (has :role and :content)."
  [x]
  (and (map? x) (contains? x :role) (contains? x :content)))

(defn ^:no-doc normalize-block [m]
  (if (contains? content-block-types (:type m))
    (let [block (wire-block (validate/omit-nil-fields m [:_meta]))]
      (if (contains? block :annotations)
        (normalize-resource-annotations "Content" block)
        block))
    m))

(defn- content-block [label block opts]
  (validate/check-unknown-keys! opts #{:annotations :_meta} label)
  (normalize-block (?assoc block :annotations (:annotations opts) :_meta (:_meta opts))))

(defn content-annotations
  "Creates a wire-format :annotations map for content blocks and resource descriptors.

   Optional keyword arguments:
   - :audience - :user, :assistant, or a sequence or set of roles (a hint, not access control)
   - :priority - importance from 0 to 1
   - :last-modified - ISO 8601 date-time string

   Omitted fields are left out."
  [& {:keys [audience priority last-modified] :as opts}]
  (validate/check-unknown-keys! opts #{:audience :priority :last-modified} "content-annotations")
  (annotations->wire (?assoc {} :audience audience :priority priority :lastModified last-modified)))

(defn text-content
  "Creates a text block from a string. Options: :annotations and :_meta."
  ([text] (text-content text nil))
  ([text opts]
   (content-block "text-content" {:type "text" :text text} opts)))

(defn image-content
  "Creates an image block from base64, a byte array or InputStream (JVM), or
   a Uint8Array (CLJS, encoded immediately). Options: :annotations and :_meta."
  ([data mime-type] (image-content data mime-type nil))
  ([data mime-type opts]
   (content-block "image-content" {:type "image" :data data :mimeType mime-type} opts)))

(defn audio-content
  "Creates an audio block from base64, a byte array or InputStream (JVM), or
   a Uint8Array (CLJS, encoded immediately). Options: :annotations and :_meta."
  ([data mime-type] (audio-content data mime-type nil))
  ([data mime-type opts]
   (content-block "audio-content" {:type "audio" :data data :mimeType mime-type} opts)))

(defn ^:no-doc coerce-resource-item
  ([body] (coerce-resource-item body nil))
  ([body mime-type]
   (cond
     (resource-contents-map? body) (wire-resource (?assoc body :mimeType mime-type))
     (string? body) {:text body :mimeType (or mime-type "text/plain")}
     (binary-body? body) (wire-binary {:blob body :mimeType (or mime-type "application/octet-stream")} :blob)
     :else (throw (ex-info "Resource body must be a string, binary data, or resource contents map"
                           {:type (type body)})))))

(defn resource
  "Creates resource contents from a string (default text/plain), binary data
   (default application/octet-stream) or a contents map. Binary data is a
   byte array or InputStream on the JVM, or a Uint8Array encoded immediately
   on CLJS.

   Nil mime-type, uri and :_meta inherit the map's values. Metadata keys are
   preserved verbatim. Missing URIs default to the request URI on resources/read;
   embedded resources require a non-blank URI."
  ([body mime-type uri]
   (?assoc (coerce-resource-item body mime-type) :uri uri))
  ([body mime-type uri & {:keys [_meta] :as opts}]
   (validate/check-unknown-keys! opts #{:_meta} "resource")
   (?assoc (coerce-resource-item body mime-type) :uri uri :_meta _meta)))

(defn resource-desc
  "Describes a resource for resources/list or `resource-link`. URI and name
   must be non-blank strings. Use :title for display. :size is a non-negative byte count,
   :icons is a vector of icon maps, :annotations is an MCP annotations map
   and :_meta is preserved verbatim."
  [uri name & {:keys [description mime-type annotations title _meta icons size] :as opts}]
  (validate/check-unknown-keys! opts #{:description :mime-type :annotations :title :_meta :icons :size} "resource-desc")
  (validate/resource-desc!
   (normalize-resource-annotations
    "Resource"
    (?assoc {:uri uri :name name}
            :description description :mimeType mime-type :annotations annotations
            :title title :_meta _meta :icons icons :size size))))

(defn embedded-content
  "Embeds a resource contents map with a non-blank :uri. Options :annotations
   and :_meta apply to the outer block."
  ([res] (embedded-content res nil))
  ([res opts]
   (content-block "embedded-content" {:type "resource" :resource res} opts)))

(defn resource-link
  "Create a resource link content block map for Tools and Prompts (MCP 2025-06-18).

   Accepts a resource descriptor map as returned by resource-desc, or a URI and
   name with optional :title, :description, :mime-type, :annotations, :_meta,
   :icons, and :size."
  {:arglists '([descriptor]
               [uri name & {:keys [title description mime-type annotations _meta icons size]}])}
  ([descriptor]
   (when-not (map? descriptor)
     (throw (ex-info "Resource link expects a descriptor map" {:type (type descriptor)})))
   (-> (assoc descriptor :type "resource_link")
       normalize-block))
  ([uri name & opts]
   (resource-link (apply resource-desc uri name opts))))

(defn ^:no-doc coerce-message-content [content]
  (cond
    (content-block? content) (normalize-block content)
    (resource-contents-map? content) (embedded-content content)
    (string? content) {:type "text" :text content}
    :else (throw (ex-info "Message content must be a content block map, resource contents map, or string"
                          {:type (type content)}))))

(defn message
  "Creates a message from a content block, resource contents or string.
   The role is a keyword or string, defaulting to \"user\"."
  [role content]
  {:role (normalize-role role)
   :content (coerce-message-content content)})

(defn ^:no-doc coerce-content-item [x]
  (cond
    (nil? x) (validate/invalid! "Content items must not be nil")
    (content-block? x) (normalize-block x)
    (resource-contents-map? x) {:type "resource" :resource (embedded-resource x)}
    (string? x) {:type "text" :text x}
    (map-like? x) (validate/invalid! "Content map must be an MCP content block or resource contents map"
                                     {:value x})
    (binary-body? x) (validate/invalid! "Binary content must be wrapped in image-content, audio-content, or resource with a :uri"
                                        {:type (type x)})
    #?@(:clj [(future? x)
              (validate/invalid! "A Future is not content. Return a CompletableFuture directly from the handler."
                                 {:type (type x)})])
    :else {:type "text" :text (str x)}))

(defn ^:no-doc coerce-content-vec
  ([content] (coerce-content-vec content coerce-content-item))
  ([content coerce-item]
   (cond
     (nil? content) []
     (and (coll? content) (not (map-like? content))) (mapv coerce-item content)
     :else [(coerce-item content)])))

(defn- check-result-meta! [label result-meta]
  (when-not (or (nil? result-meta) (map? result-meta))
    (throw (ex-info (str label " result :_meta must be a map") {}))))

(defn ^:no-doc normalize-result-meta [label result]
  (let [result-meta (:_meta result)]
    (check-result-meta! label result-meta)
    (if (nil? result-meta) (dissoc result :_meta) result)))

(defn tool-result
  "Creates a CallToolResult from a block, scalar or collection of non-nil items.
   Nil alone gives empty content. JVM binary payloads are encoded on output.
   :structured supplies :structuredContent matching the tool's :outputSchema,
   :error? sets :isError (default false), and :_meta is an optional map."
  [content & {:keys [structured error? _meta] :as opts}]
  (validate/check-unknown-keys! opts #{:structured :error? :_meta} "tool-result")
  (check-result-meta! "Tool" _meta)
  (?assoc {:content (coerce-content-vec content)
           :isError (boolean error?)}
          :structuredContent structured
          :_meta _meta))

(defn tool-error
  "Create a plain wire CallToolResult map with :isError true.

   Accepts the same optional keyword arguments as tool-result (:structured, :_meta)."
  [content & opts]
  (assoc (apply tool-result content opts) :isError true))

(defn- coerce-prompt-message [x]
  (cond
    (message-map? x)
    (assoc x
           :role (normalize-role (:role x))
           :content (coerce-message-content (:content x)))

    (or (content-block? x) (resource-contents-map? x) (string? x))
    (message :user x)

    :else
    (throw (ex-info "Prompt message must be a message map, content block map, resource contents map, or string"
                    {:type (type x)}))))

(defn prompt-result
  "Creates a GetPromptResult from one or more messages, content blocks,
   resources or strings. Options: :description and a :_meta map."
  [messages & {:keys [description _meta] :as opts}]
  (validate/check-unknown-keys! opts #{:description :_meta} "prompt-result")
  (check-result-meta! "Prompt" _meta)
  (let [items (if (and (coll? messages) (not (map-like? messages)))
                messages
                [messages])]
    (?assoc {:messages (mapv coerce-prompt-message items)}
            :description description
            :_meta _meta)))

(defn ^:no-doc extract-resource-items [contents]
  (cond
    (or (resource-contents-map? contents) (string? contents) (binary-body? contents))
    [contents]

    (and (coll? contents) (not (map-like? contents)))
    contents

    :else
    (throw (ex-info "Resource contents must be a resource contents map, string, binary data, or collection of them"
                    {:type (type contents)}))))

(defn resource-result
  "Creates a ReadResourceResult from one or more resource contents maps,
   strings or binary payloads. Optional :_meta is a map."
  [contents & {:keys [_meta] :as opts}]
  (validate/check-unknown-keys! opts #{:_meta} "resource-result")
  (check-result-meta! "Resource" _meta)
  (?assoc {:contents (mapv coerce-resource-item (extract-resource-items contents))}
          :_meta _meta))

(defn- completion-page [values]
  (when-not (sequential? values)
    (throw (ex-info "Completion :values must be a sequence of strings" {})))
  ;; One extra suggestion detects truncation without counting a lazy source.
  (let [page (if (vector? values) values (vec (take 101 values)))
        truncated? (> (count page) 100)
        items (if truncated? (subvec page 0 100) page)]
    (when-not (every? string? items)
      (throw (ex-info "Completion :values must contain only strings" {})))
    [items truncated?]))

(defn- check-completion-fields! [{:keys [total hasMore] :as completion}]
  (when (and (contains? completion :total) (not (nat-int? total)))
    (throw (ex-info "Completion :total must be a non-negative integer" {})))
  (when (and (contains? completion :hasMore) (not (boolean? hasMore)))
    (throw (ex-info "Completion :hasMore must be a boolean" {}))))

(defn ^:no-doc normalize-completion-result [{:keys [completion] :as result}]
  (when-not (map? completion)
    (throw (ex-info "Completion result :completion must be a map" {})))
  (check-completion-fields! completion)
  (let [result (normalize-result-meta "Completion" result)
        [items truncated?] (completion-page (:values completion))]
    (cond-> (assoc-in result [:completion :values] items)
      truncated? (assoc-in [:completion :hasMore] true)
      (nil? (:_meta completion)) (update :completion dissoc :_meta))))

(defn completion-result
  "Creates a CompleteResult with up to 100 completion strings. Infers :total
   for counted collections and sequences that fit on one page; pass nil to
   omit it. Truncation always sets :hasMore. Otherwise :has-more? defaults to
   whether a known total exceeds the returned count. :_meta goes on the result."
  [values & {:keys [total has-more? _meta] :as opts}]
  (validate/check-unknown-keys! opts #{:total :has-more? :_meta} "completion-result")
  (check-completion-fields! (?assoc {} :total total :hasMore has-more?))
  (check-result-meta! "Completion" _meta)
  (let [[items truncated?] (completion-page values)
        total (cond
                (contains? opts :total) total
                (counted? values) (count values)
                (not truncated?) (count items))
        more? (cond
                truncated? true
                (contains? opts :has-more?) has-more?
                (some? total) (< (count items) total))]
    (?assoc {:completion (?assoc {:values items} :total total :hasMore more?)} :_meta _meta)))
