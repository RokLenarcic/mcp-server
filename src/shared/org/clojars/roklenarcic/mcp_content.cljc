(ns org.clojars.roklenarcic.mcp-content
  "Portable plain wire-map constructors for MCP content blocks, resources,
   messages, and handler results (Clojure and ClojureScript)."
  (:require #?(:cljs [goog.crypt.base64 :as base64])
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
     (if-let [audience (to-role-list (:audience a))]
       (assoc a :audience audience)
       (dissoc a :audience)))))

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
  "True if x is a plain MCP content block wire map."
  [x]
  (and (map? x) (contains? content-block-types (:type x))))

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
  (when-not (resource-contents-map? res)
    (throw (ex-info "Expected a resource contents map with string :text or string or binary :blob"
                    {:type (type res)})))
  (wire-binary res :blob))

(defn- embedded-resource [res]
  (validate/identifier! "Embedded resource" res :uri)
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
    "resource_link" (do
                      (validate/identifier! "Resource link" block :uri)
                      (validate/identifier! "Resource link" block :name)
                      block)))

(defn message-map?
  "True if x is a plain MCP Message wire map (has :role and :content)."
  [x]
  (and (map? x) (contains? x :role) (contains? x :content)))

(defn ^:no-doc normalize-block [m]
  (let [block (wire-block m)]
    (if (contains? block :annotations)
      (normalize-resource-annotations "Content" block)
      block)))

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
  "Create a text content block map from a string for Tools and Prompts.

   Use (text-content text) or (text-content text opts), where opts may contain
   :annotations and :_meta."
  ([text] (text-content text nil))
  ([text opts]
   (content-block "text-content" {:type "text" :text text} opts)))

(defn image-content
  "Create an image content block map for Tools and Prompts.

   Use (image-content data mime-type) or (image-content data mime-type opts),
   where data is a base64 string, byte array or InputStream (JVM), or Uint8Array
   (CLJS, encoded immediately). Options may contain :annotations and :_meta."
  ([data mime-type] (image-content data mime-type nil))
  ([data mime-type opts]
   (content-block "image-content" {:type "image" :data data :mimeType mime-type} opts)))

(defn audio-content
  "Create an audio content block map for Tools and Prompts.

   Use (audio-content data mime-type) or (audio-content data mime-type opts),
   where data is a base64 string, byte array or InputStream (JVM), or Uint8Array
   (CLJS, encoded immediately). Options may contain :annotations and :_meta."
  ([data mime-type] (audio-content data mime-type nil))
  ([data mime-type opts]
   (content-block "audio-content" {:type "audio" :data data :mimeType mime-type} opts)))

(defn resource
  "Create a resource contents map for a resources/read response or embedded content.

   Parameters:
   - body: a string, binary data (byte[] or InputStream on JVM, Uint8Array
     encoded immediately on CLJS), or existing resource contents map
   - mime-type: MIME type of the resource (inherits body's MIME type if nil;
     defaults to \"text/plain\" for strings and \"application/octet-stream\" for binary)
   - uri: URI of the resource (inherits body's URI if nil). If neither supplies
     one, resources/read uses the request URI. Embedded resources require a
     non-empty URI.

   Optional keyword arguments:
   - :_meta - metadata map on this content item (nil inherits body's metadata).
     Keys under :_meta are preserved verbatim on the wire."
  ([body mime-type uri]
   (resource body mime-type uri :_meta nil))
  ([body mime-type uri & {:keys [_meta] :as opts}]
   (validate/check-unknown-keys! opts #{:_meta} "resource")
   (let [base (cond
                (resource-contents-map? body) (?assoc body :mimeType mime-type)
                (string? body) {:text body :mimeType (or mime-type "text/plain")}
                (binary-body? body) {:blob body :mimeType (or mime-type "application/octet-stream")}
                :else (throw (ex-info "Resource body must be a string, binary data, or resource contents map"
                                      {:type (type body)})))]
     (?assoc (wire-resource base) :uri uri :_meta _meta))))

(defn resource-desc
  "Create a resource descriptor map for resources/list or resource-link.

   Parameters:
   - uri: URI of the resource
   - name: programmatic name of the resource

   Optional keyword arguments:
   - :description - description of the resource
   - :mime-type - MIME type of the resource
   - :annotations - MCP annotations map (e.g., :audience, :priority, :lastModified)
   - :size - size of the raw resource content in bytes
   - :title - human-readable display name
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps for display in user interfaces"
  [uri name & {:keys [description mime-type annotations title _meta icons size] :as opts}]
  (validate/check-unknown-keys! opts #{:description :mime-type :annotations :title :_meta :icons :size} "resource-desc")
  (normalize-resource-annotations
   "Resource"
   (?assoc {:uri uri :name name}
           :description description :mimeType mime-type :annotations annotations
           :title title :_meta _meta :icons icons :size size)))

(defn embedded-content
  "Create an embedded resource content block map for Tools and Prompts.

   Use (embedded-content resource) or (embedded-content resource opts), where
   resource is a resource contents map with a non-empty :uri and opts may
   contain :annotations and :_meta for the outer block."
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

(defn- coerce-message-content [content]
  (cond
    (content-block? content) (normalize-block content)
    (resource-contents-map? content) (embedded-content content)
    (string? content) {:type "text" :text content}
    :else (throw (ex-info "Message content must be a content block map, resource contents map, or string"
                          {:type (type content)}))))

(defn message
  "Create a message map with wire string :role and :content block.

   Parameters:
   - role: message role (:user, :assistant, string, or nil defaulting to \"user\")
   - content: content block map, resource contents map, or string"
  [role content]
  {:role (normalize-role role)
   :content (coerce-message-content content)})

(defn ^:no-doc coerce-content-item [x]
  (cond
    (nil? x) (throw (ex-info "Content items must not be nil" {}))
    (content-block? x) (normalize-block x)
    (resource-contents-map? x) {:type "resource" :resource (embedded-resource x)}
    (string? x) {:type "text" :text x}
    (map-like? x) (throw (ex-info "Content map must be an MCP content block or resource contents map"
                                  {:value x}))
    (binary-body? x) (throw (ex-info "Binary content must be wrapped in image-content, audio-content, or resource with a :uri"
                                     {:type (type x)}))
    :else {:type "text" :text (str x)}))

(defn ^:no-doc coerce-content-vec
  ([content] (coerce-content-vec content coerce-content-item))
  ([content coerce-item]
   (cond
     (nil? content) []
     (and (coll? content) (not (map-like? content))) (mapv coerce-item content)
     :else [(coerce-item content)])))

(defn tool-result
  "Create a plain wire CallToolResult map.

   Parameters:
    - content: a content block map, string/scalar, or collection of non-nil
      items. Nil alone produces an empty :content vector. Binary payloads stay
      unencoded until outbound normalization on the JVM.

   Optional keyword arguments:
   - :structured - map conforming to the tool's :outputSchema (:structuredContent)
   - :error? - boolean setting :isError (default false)
   - :_meta - metadata map preserved verbatim on the wire"
  [content & {:keys [structured error? _meta] :as opts}]
  (validate/check-unknown-keys! opts #{:structured :error? :_meta} "tool-result")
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
  "Create a plain wire GetPromptResult map.

   Parameters:
   - messages: one message/content/resource/string or a collection of them

   Optional keyword arguments:
   - :description - optional description of the prompt result
   - :_meta - metadata map preserved verbatim on the wire"
  [messages & {:keys [description _meta] :as opts}]
  (validate/check-unknown-keys! opts #{:description :_meta} "prompt-result")
  (let [items (if (and (coll? messages) (not (map-like? messages)))
                messages
                [messages])]
    (?assoc {:messages (mapv coerce-prompt-message items)}
            :description description
            :_meta _meta)))

(defn- coerce-resource-item [x]
  (cond
    (resource-contents-map? x) (wire-resource x)
    (or (string? x) (binary-body? x)) (resource x nil nil)
    :else (throw (ex-info "Resource content item must be a resource contents map, string, or binary data"
                          {:type (type x)}))))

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
  "Create a plain wire ReadResourceResult map.

   Parameters:
   - contents: one resource contents map/string/binary payload or a collection of them

   Optional keyword arguments:
   - :_meta - metadata map preserved verbatim on the wire"
  [contents & {:keys [_meta] :as opts}]
  (validate/check-unknown-keys! opts #{:_meta} "resource-result")
  (?assoc {:contents (mapv coerce-resource-item (extract-resource-items contents))}
          :_meta _meta))

(defn completion-result
  "Create a plain wire CompleteResult map. Protocol limits :values to 100 items.

   Parameters:
   - values: collection of completion strings

   Optional keyword arguments:
   - :total - integer total number of items (defaults to (count values); pass
     :total nil to omit)
   - :has-more? - boolean indicating whether more items exist beyond the returned
     values (defaults to (< (count returned) total) when :total is non-nil)
   - :_meta - metadata map on the top-level CompleteResult envelope"
  [values & {:keys [total has-more? _meta] :as opts}]
  (validate/check-unknown-keys! opts #{:total :has-more? :_meta} "completion-result")
  (let [took (vec (take 100 values))
        total (if (contains? opts :total) total (count values))
        has-more? (if (contains? opts :has-more?)
                    has-more?
                    (when (some? total) (< (count took) total)))
        completion (?assoc {:values took}
                           :total total
                           :hasMore has-more?)]
    (?assoc {:completion completion} :_meta _meta)))
