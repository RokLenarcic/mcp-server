(ns org.clojars.roklenarcic.mcp-content
  "Portable plain wire-map constructors for MCP content blocks, resources,
   messages, and handler results (Clojure and ClojureScript)."
  #?(:clj (:import (java.io InputStream)
                   (java.util Map))))

(defn- ?assoc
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

(defn annotations->wire
  "Normalizes :audience to wire role strings, preserving the rest of the annotations."
  [annotations]
  (if-some [audience (:audience annotations)]
    (assoc annotations :audience (to-role-list audience))
    annotations))

(def ^:const content-block-types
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

(defn content-block?
  "True if x is a plain MCP content block wire map."
  [x]
  (and (map? x) (contains? content-block-types (:type x))))

(defn resource-contents-map?
  "True if x is a plain MCP ResourceContents wire map (has :text or :blob,
   not both, and no :type key)."
  [x]
  (and (map? x)
       (not (contains? x :type))
       (let [has-text? (contains? x :text)
             has-blob? (contains? x :blob)]
         (and (or has-text? has-blob?)
              (not (and has-text? has-blob?))))))

(defn message-map?
  "True if x is a plain MCP Message wire map (has :role and :content)."
  [x]
  (and (map? x) (contains? x :role) (contains? x :content)))

(defn- normalize-block-annotations [m]
  (if (contains? m :annotations)
    (if-some [a (:annotations m)]
      (assoc m :annotations (annotations->wire a))
      (dissoc m :annotations))
    m))

(defn content-annotations
  "Creates a wire-format :annotations map for content blocks and resource descriptors.

   Optional keyword arguments:
   - :audience - :user, :assistant, or a sequence or set of roles (a hint, not access control)
   - :priority - importance from 0 to 1
   - :last-modified - ISO 8601 date-time string

   Omitted fields are left out."
  [& {:keys [audience priority last-modified]}]
  (annotations->wire (?assoc {} :audience audience :priority priority :lastModified last-modified)))

(defn text-content
  "Create a text content block map for Tools and Prompts.

   Use (text-content text) or (text-content text opts), where opts may contain
   :annotations and :_meta."
  ([text] (text-content text nil))
  ([text {:keys [annotations _meta]}]
   (?assoc {:type "text"}
           :text text
           :annotations (annotations->wire annotations)
           :_meta _meta)))

(defn image-content
  "Create an image content block map for Tools and Prompts.

   Use (image-content data mime-type) or (image-content data mime-type opts),
   where data is a base64 String, byte array, or InputStream (JVM), and opts
   may contain :annotations and :_meta."
  ([data mime-type] (image-content data mime-type nil))
  ([data mime-type {:keys [annotations _meta]}]
   (?assoc {:type "image" :data data}
           :mimeType mime-type
           :annotations (annotations->wire annotations)
           :_meta _meta)))

(defn audio-content
  "Create an audio content block map for Tools and Prompts.

   Use (audio-content data mime-type) or (audio-content data mime-type opts),
   where data is a base64 String, byte array, or InputStream (JVM), and opts
   may contain :annotations and :_meta."
  ([data mime-type] (audio-content data mime-type nil))
  ([data mime-type {:keys [annotations _meta]}]
   (?assoc {:type "audio" :data data}
           :mimeType mime-type
           :annotations (annotations->wire annotations)
           :_meta _meta)))

(defn resource
  "Create a resource contents map for a resources/read response or embedded content.

   Parameters:
   - body: a String, binary data (byte[] or InputStream on JVM), or existing
     resource contents map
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
  ([body mime-type uri & {:keys [_meta]}]
   (cond
     (resource-contents-map? body)
     (?assoc body :mimeType mime-type :uri uri :_meta _meta)

     (string? body)
     (?assoc {:text body :mimeType (or mime-type "text/plain")}
             :uri uri
             :_meta _meta)

     (binary-body? body)
     (?assoc {:blob body :mimeType (or mime-type "application/octet-stream")}
             :uri uri
             :_meta _meta)

     :else
     (throw (ex-info "Resource body must be a string, binary data, or resource contents map"
                     {:type (type body)})))))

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
  [uri name & {:keys [description mime-type annotations title _meta icons size]}]
  (?assoc {:uri uri :name name}
          :description description :mimeType mime-type :annotations (annotations->wire annotations)
          :title title :_meta _meta :icons icons :size size))

(defn embedded-content
  "Create an embedded resource content block map for Tools and Prompts.

   Use (embedded-content resource) or (embedded-content resource opts), where
   resource is a resource contents map with a non-empty :uri and opts may
   contain :annotations and :_meta for the outer block."
  ([res] (embedded-content res nil))
  ([res {:keys [annotations _meta]}]
   (?assoc {:type "resource" :resource res}
           :annotations (annotations->wire annotations)
           :_meta _meta)))

(defn resource-link
  "Create a resource link content block map for Tools and Prompts (MCP 2025-06-18).

   Accepts a resource descriptor map as returned by resource-desc, or a URI and
   name with optional :title, :description, :mime-type, :annotations, :_meta,
   :icons, and :size."
  ([descriptor]
   (-> (assoc descriptor :type "resource_link")
       normalize-block-annotations))
  ([uri name & {:keys [title description mime-type annotations _meta icons size]}]
   (resource-link (resource-desc uri name
                                 :description description :mime-type mime-type
                                 :annotations annotations :title title :_meta _meta
                                 :icons icons :size size))))

(defn- coerce-message-content [content]
  (cond
    (content-block? content) (normalize-block-annotations content)
    (resource-contents-map? content) {:type "resource" :resource content}
    (string? content) {:type "text" :text content}
    :else (throw (ex-info "Message content must be a content block map, resource contents map, or string"
                          {:type (type content)}))))

(defn message
  "Create a message map with wire string :role and :content block.

   Parameters:
   - role: message role (:user, :assistant, string, or nil defaulting to \"user\")
   - content: content block map, resource contents map, or string"
  [role content]
  {:role (or (first (to-role-list role)) "user")
   :content (coerce-message-content content)})

(defn- coerce-tool-content-item [x]
  (cond
    (content-block? x) (normalize-block-annotations x)
    (resource-contents-map? x) {:type "resource" :resource x}
    (string? x) {:type "text" :text x}
    (map-like? x) (throw (ex-info "Tool content map must be an MCP content block or resource contents map"
                                  {:value x}))
    (binary-body? x) (throw (ex-info "Binary tool content must be wrapped in image-content, audio-content, or resource"
                                     {:type (type x)}))
    :else {:type "text" :text (str x)}))

(defn- coerce-tool-content-vec [content]
  (cond
    (nil? content) []
    (sequential? content) (mapv coerce-tool-content-item content)
    :else [(coerce-tool-content-item content)]))

(defn tool-result
  "Create a plain wire CallToolResult map.

   Parameters:
   - content: a content block map, string/scalar, collection of them, or nil
     (coerced into a :content vector; binary payloads stay unencoded until
     outbound normalization on the JVM)

   Optional keyword arguments:
   - :structured - map conforming to the tool's :outputSchema (:structuredContent)
   - :error? - boolean setting :isError (default false)
   - :_meta - metadata map preserved verbatim on the wire"
  [content & {:keys [structured error? _meta]}]
  (?assoc {:content (coerce-tool-content-vec content)
           :isError (boolean error?)}
          :structuredContent structured
          :_meta _meta))

(defn tool-error
  "Create a plain wire CallToolResult map with :isError true.

   Accepts the same optional keyword arguments as tool-result (:structured, :_meta)."
  [content & opts]
  (apply tool-result content (concat opts [:error? true])))

(defn- coerce-prompt-message [x]
  (cond
    (message-map? x)
    (assoc x
           :role (or (first (to-role-list (:role x))) "user")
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
  [messages & {:keys [description _meta]}]
  (let [items (if (and (coll? messages) (not (map-like? messages)))
                messages
                [messages])]
    (?assoc {:messages (mapv coerce-prompt-message items)}
            :description description
            :_meta _meta)))

(defn- coerce-resource-item [x]
  (cond
    (resource-contents-map? x) x
    (or (string? x) (binary-body? x)) (resource x nil nil)
    :else (throw (ex-info "Resource content item must be a resource contents map, string, or binary data"
                          {:type (type x)}))))

(defn resource-result
  "Create a plain wire ReadResourceResult map.

   Parameters:
   - contents: one resource contents map/string/binary payload or a collection of them

   Optional keyword arguments:
   - :_meta - metadata map preserved verbatim on the wire"
  [contents & {:keys [_meta]}]
  (let [items (cond
                (or (resource-contents-map? contents) (string? contents) (binary-body? contents))
                [contents]

                (and (coll? contents) (not (map-like? contents)))
                contents

                :else
                (throw (ex-info "Resource result contents must be a resource contents map, string, binary data, or collection of them"
                                {:type (type contents)})))]
    (?assoc {:contents (mapv coerce-resource-item items)}
            :_meta _meta)))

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
  (let [took (vec (take 100 values))
        total (if (contains? opts :total) total (count values))
        has-more? (if (contains? opts :has-more?)
                    has-more?
                    (when (some? total) (< (count took) total)))
        completion (?assoc {:values took}
                           :total total
                           :hasMore has-more?)]
    (?assoc {:completion completion} :_meta _meta)))
