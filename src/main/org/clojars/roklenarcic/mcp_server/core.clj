(ns org.clojars.roklenarcic.mcp-server.core
  "This namespace provides the core API for building MCP (Model Context Protocol) servers.
  It includes protocol definitions, helper functions for creating various MCP objects,
  and the main abstractions for request handling."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as rpc]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.util :refer [annotations->wire map-of ?assoc]])
  (:import (java.io InputStream)
           (java.util.concurrent CompletableFuture)))

(defprotocol RequestExchange
  "An Exchange scoped to the request - the interface handlers receive under
   legacy protocol versions (2025-11-25 and earlier, initialize handshake).

   Under the modern era (2026-07-28) handlers receive a modern/Request
    instead. Use legacy-exchange? to tell them apart."
  (req-meta [this] "Returns request metadata")
  (client-spec [this]
    "Returns data about client capabilities and information.
     Returns a map with :info, :capabilities and :protocol-version keys.")
  (get-session [this]
    "Returns the session atom.")
  (log-msg [this level logger msg data]
    "Logs a message to the client if logging is enabled.
     
     Parameters:
     - level: one of :debug, :info, :notice, :warning, :error, :critical, :alert, :emergency
     - logger: string identifying the logger
     - msg: log message string
     - data: optional additional data to include")
  (^CompletableFuture list-roots [this] [this progress-callback]
    "Lists the client's root directories/URIs.

     If progress-callback is supplied, it will be called when client reports progress.

     Returns a CompletableFuture containing a vector of root objects. If the
     client supports roots list-change notifications, the request is shared
     and cancelling this future only cancels the caller's wait.")
  (^CompletableFuture sampling [this sampling-request] [this sampling-request progress-callback]
    "Requests the client to perform LLM sampling/completion.
     Returns CompletableFuture with result, or nil if client doesn't support sampling.

     If progress-callback is supplied, it will be called when client reports progress.
     
     sampling-request should be created with the sampling-request function.")
  (^CompletableFuture elicitation [this message json-schema] [this message json-schema progress-callback]
    "Requests structured input from the user via the client (MCP elicitation/create, form mode).
     Returns CompletableFuture with result, or nil if client doesn't support form-mode elicitation.

     Parameters:
     - message: human-readable prompt presented to the user
     - json-schema: JSON Schema (a map) describing the expected response shape;
       MCP restricts this to a flat object schema with primitive properties

     If progress-callback is supplied, it will be called when client reports progress.")
  (^CompletableFuture elicitation-url [this message url elicitation-id]
    [this message url elicitation-id progress-callback]
    "Requests the client to open a URL for out-of-band interaction (MCP 2025-11-25 URL mode elicitation).
     Returns CompletableFuture with result, or nil if client doesn't support URL-mode elicitation.

     Parameters:
     - message: human-readable message explaining why the interaction is needed
     - url: the URL that the user should navigate to
     - elicitation-id: a unique identifier for the elicitation

     If progress-callback is supplied, it will be called when client reports progress.")
  (report-progress [this msg]
    "Reports progress to the client, msg is a map with :progress :total :message keys")
  (^CompletableFuture req-cancelled-future [this]
    "Returns a CompletableFuture that completes with a cancellation reason if
     the request is cancelled, or nil when cancellation tracking is not
     available (e.g. out-of-band exchanges or notifications). Changing this
     future does not affect the request. Non-async callbacks attached to this
     future may run on a transport thread; use `.thenAcceptAsync` for blocking
     or heavy cleanup."))

(defn legacy-exchange?
  "True if x is a legacy RequestExchange, false otherwise (e.g. a modern/Request)."
  [x]
  (satisfies? RequestExchange x))

(extend-protocol p/ResourceContents
  String
  (-res-body [this] this)
  (-res-mime [this] "text/plain")
  (-res-uri [this] nil)
  (-res-meta [this] nil)
  InputStream
  (-res-body [this] this)
  (-res-mime [this] "application/octet-stream")
  (-res-uri [this] nil)
  (-res-meta [this] nil))

(extend-type (class (make-array Byte/TYPE 0)) p/ResourceContents
             (-res-body [this] this)
             (-res-mime [this] "application/octet-stream")
             (-res-uri [this] nil)
             (-res-meta [this] nil))

(defrecord JSONRPCError [code message data])

(defn invalid-request
  "Create an invalid request error response.
   
   Parameters:
   - data: optional error data
   - message: optional custom error message (defaults to 'Invalid Request')"
  ([data] (invalid-request data "Invalid Request"))
  ([data message]
   (->JSONRPCError rpc/INVALID_REQUEST message data)))

(defn invalid-params
  "Create an invalid params error response.
   
   Parameters:
   - data: optional error data
   - message: optional custom error message (defaults to 'Invalid Params')"
  ([data] (invalid-params data "Invalid Params"))
  ([data message]
   (->JSONRPCError rpc/INVALID_PARAMS message data)))

(defn internal-error
  "Create an internal error response.
   
   Parameters:
   - data: optional error data
   - message: optional custom error message (defaults to 'Internal Error')"
  ([data] (internal-error data "Internal Error"))
  ([data message]
   (->JSONRPCError rpc/INTERNAL_ERROR message data)))

(defn resource-not-found
  "Creates a resource not found error message.
   
   Parameters:
   - uri: the URI of the resource that was not found"
  [uri]
  (->JSONRPCError rpc/RESOURCE_NOT_FOUND "Resource Not Found" {:uri uri}))

(defn header-mismatch
  "Create a HeaderMismatch error (MCP 2026-07-28, code -32020).
   Takes the required message first, followed by optional error data."
  ([message] (header-mismatch message nil))
  ([message data]
   (->JSONRPCError rpc/HEADER_MISMATCH message data)))

(defn missing-client-capability
  "Create a MissingRequiredClientCapability error (MCP 2026-07-28, code -32021).

   Parameters:
   - required-capabilities: map of the client capabilities that are required
     but missing, e.g. {:elicitation {}}"
  [required-capabilities]
  (->JSONRPCError rpc/MISSING_REQUIRED_CLIENT_CAPABILITY
                  "Missing required client capability"
                  {:requiredCapabilities required-capabilities}))

(defn unsupported-protocol-version
  "Create an UnsupportedProtocolVersion error (MCP 2026-07-28, code -32022).

   Parameters:
   - supported: collection of supported protocol versions
   - requested: the protocol version the client requested"
  [supported requested]
  (->JSONRPCError rpc/UNSUPPORTED_PROTOCOL_VERSION
                  "Unsupported protocol version"
                  {:supported (vec supported) :requested requested}))

(defn protocol-version
  "Returns the protocol version in use for the request."
  [exchange]
  (:protocol-version (client-spec exchange)))

(defn resource
  "Create a resource content item for a resources/read response or embedded content.
   
   Parameters:
   - body: a String, byte array, InputStream, or existing ResourceContents
   - mime-type: MIME type of the resource (inherits the body's MIME type if nil)
   - uri: URI of the resource (inherits the body's URI if nil). If neither
     supplies one, resources/read uses the request URI. Embedded resources
     require a non-empty URI.

   Optional keyword arguments:
   - :_meta - metadata map on this content item, not on the read result
     envelope. Nil inherits the body's metadata. Keys under :_meta are
     preserved verbatim on the wire.
   
   If body is a String, a text resource will be generated.
   If body is a byte array or InputStream, a binary resource is created."
  ([body mime-type uri]
   (resource body mime-type uri :_meta nil))
  ([body mime-type uri & {:keys [_meta]}]
   (reify p/ResourceContents
     (-res-body [this] (p/-res-body body))
     (-res-mime [this] (or mime-type (p/-res-mime body)))
     (-res-uri [this] (if (nil? uri) (p/-res-uri body) uri))
     (-res-meta [this] (if (nil? _meta) (p/-res-meta body) _meta)))))

(defn resource-desc
  "Create a resource descriptor for resources/list or core/resource-link.

   Parameters:
   - uri: URI of the resource
   - name: programmatic name of the resource
   - description: description of the resource
   - mime-type: MIME type of the resource
   - annotations: optional MCP annotations map (e.g., :audience, :priority, :lastModified)

   Optional keyword arguments:
   - :size - size of the raw resource content in bytes

   Optional keyword arguments (MCP 2025-06-18):
   - :title - human-readable display name; clients SHOULD prefer it over name
     when present
   - :_meta - map of arbitrary metadata to attach to this resource. Keys
     under :_meta are preserved verbatim on the wire; use this to attach reverse-DNS or otherwise
     custom-formatted identifiers.

   Optional keyword arguments (MCP 2025-11-25):
   - :icons - vector of icon maps for display in user interfaces. Each map
     has :src (required), and optionally :mimeType, :sizes, :theme (see server/icon)."
  [uri name description mime-type annotations & {:keys [title _meta icons size]}]
  (?assoc {:uri uri :name name}
          :description description :mimeType mime-type :annotations (annotations->wire annotations)
          :title title :_meta _meta :icons icons :size size))

(defn content-annotations
  "Creates a wire-format :annotations map for content blocks and resource descriptors.

   Optional keyword arguments:
   - :audience - :user, :assistant, or a sequence or set of roles (a hint, not access control)
   - :priority - importance from 0 to 1
   - :last-modified - ISO 8601 date-time string

   Omitted fields are left out."
  [& {:keys [audience priority last-modified]}]
  (annotations->wire (?assoc {} :audience audience :priority priority :lastModified last-modified)))

(defn- priority-and-audience [priority audience]
  (?assoc nil :priority priority :audience audience))

(defn audio-content
  "Create audio content for Tools and Prompts.
   
   Use (audio-content data mime-type) or (audio-content data mime-type opts),
   where data is a byte array or InputStream and opts may contain :annotations
   and :_meta. The legacy form is (audio-content data mime-type priority audience)."
  ([data mime-type]
   (audio-content data mime-type nil))
  ([data mime-type {:keys [annotations _meta]}]
   (reify
     p/Content
     (-con-annotations [this] annotations)
     (-con-meta [this] _meta)
     p/AudioContent
     (-aud-mime-type [this] mime-type)
     (-aud-data [this] data)))
  ([data mime-type priority audience]
   (audio-content data mime-type {:annotations (priority-and-audience priority audience)})))

(defn image-content
  "Create image content for Tools and Prompts.
   
   Use (image-content data mime-type) or (image-content data mime-type opts),
   where data is a byte array or InputStream and opts may contain :annotations
   and :_meta. The legacy form is (image-content data mime-type priority audience)."
  ([data mime-type]
   (image-content data mime-type nil))
  ([data mime-type {:keys [annotations _meta]}]
   (reify
     p/Content
     (-con-annotations [this] annotations)
     (-con-meta [this] _meta)
     p/ImageContent
     (-con-mime-type [this] mime-type)
     (-con-data [this] data)))
  ([data mime-type priority audience]
   (image-content data mime-type {:annotations (priority-and-audience priority audience)})))

(defn embedded-content
  "Create embedded resource content for Tools and Prompts.
   
   Use (embedded-content resource) or (embedded-content resource opts), where
   resource is a ResourceContents object with a non-empty URI and opts may
   contain :annotations and :_meta for the outer block. The resource keeps
   its own :_meta. The legacy form is (embedded-content resource priority audience)."
  ([resource] (embedded-content resource nil))
  ([resource {:keys [annotations _meta]}]
   (reify
     p/Content
     (-con-annotations [this] annotations)
     (-con-meta [this] _meta)
     p/EmbeddedResourceContent
     (-embedded-resource [this] resource)))
  ([resource priority audience]
   (embedded-content resource {:annotations (priority-and-audience priority audience)})))

(defn resource-link
  "Create a resource link content piece for Tools and Prompts (MCP 2025-06-18).

   Accepts a resource descriptor as returned by resource-desc. Alternatively,
   pass a URI and name with optional :description, :mime-type, :title,
   :annotations, :_meta, :icons, and :size. Legacy :priority and :audience
   options are merged into :annotations, whose values take precedence."
  ([descriptor]
   (reify
     p/Content
     (-con-annotations [this] (:annotations descriptor))
     (-con-meta [this] (:_meta descriptor))
     p/ResourceLinkContent
     (-link-resource [this] descriptor)))
  ([uri name & {:keys [title description mime-type annotations _meta icons size priority audience]}]
   (resource-link (resource-desc uri name description mime-type
                                 (merge (priority-and-audience priority audience) annotations)
                                 :title title :_meta _meta :icons icons :size size))))

(defn text-content
  "Create text content for Tools and Prompts.
   
   Use (text-content text) or (text-content text opts), where opts may contain
   :annotations and :_meta. The legacy form is (text-content text priority audience)."
  ([text] (text-content text nil))
  ([text {:keys [annotations _meta]}]
   (reify
     p/Content
     (-con-annotations [this] annotations)
     (-con-meta [this] _meta)
     p/TextContent
     (-con-text [this] text)))
  ([text priority audience]
   (text-content text {:annotations (priority-and-audience priority audience)})))

(defn message
  "Create a message with role and content.
   
   Parameters:
   - role: message role (:user or :assistant)
   - content: message content (image-content, embedded-content, or text-content)"
  [role content]
  (reify p/Message
    (-msg-role [this] role)
    (-msg-content [this] content)))

(defn prompt-resp
  "Create a prompt response with description and messages.

   Parameters:
   - description: description of the prompt response
   - messages: one or more prompt messages (single messages are automatically wrapped into a vector)

   A message can be a core/Message, a core/Content object (which becomes a Message with role \"user\"),
   or a ResourceContents value such as a string. Any other value makes the prompt request fail
   with an internal error.

   Optional keyword arguments:
   - :_meta - map of arbitrary metadata to attach to the prompt result
     envelope. Keys under :_meta are preserved verbatim on the wire; use this to attach reverse-DNS or
     otherwise custom-formatted identifiers."
  [description messages & {:keys [_meta]}]
  (reify p/PromptResponse
    (-prompt-desc [this] description)
    (-prompt-msgs [this] messages)
    (-prompt-meta [this] _meta)))

(defn completion-resp
  "Create a completion response. Protocol limits responses to 100 items.
   
   Parameters:
   - values: collection of completion strings
   - total: integer of total number of all items (optional)
   - has-more?: boolean indicating if there are more than 100 items
   
   1-arg arity assumes that the values collection contains all available items."
  ([values] (completion-resp values (count values) (< 100 (count values))))
  ([values total] (completion-resp values total (when total (< (min 100 (count values)) total))))
  ([values total has-more?]
   (?assoc {:values (vec (take 100 values))}
           :total total
           :hasMore has-more?)))

(defn request-_meta
  "Returns the inbound :_meta map from the current MCP request, or nil if
   the client did not include one (MCP 2025-06-18).

   Per the MCP spec, every request can carry a top-level :_meta map. The
   server preserves user-defined keys verbatim so reverse-DNS or other custom-formatted identifiers
   are exposed exactly as the client sent them.

   Note: this is the request-level :_meta, not a result envelope. Use
   tool-result, prompt-resp, etc. with their :_meta kwarg to attach
   metadata on the way back out.

   Parameters:
   - exchange: the RequestExchange passed to any handler

   Returns: the :_meta map verbatim, or nil if absent."
  [exchange]
  (-> (req-meta exchange) ::mcp/request-_meta))

(defn tool-error
  "Create a tool error response.
   
   Parameters:
   - content: one content object or a collection of them describing the error"
  [content]
  (reify p/ToolErrorResponse
    (-err-contents [this] content)))

(defn tool-result
  "Create a tool result with both displayable content and structured content
   (MCP 2025-06-18).

   Use this when a tool's :output-schema is defined and the handler wants to
   return data conforming to that schema in addition to displayable content.

   Parameters:
   - content: one content object or a collection of them (displayable side)
   - structured-content: map conforming to the tool's :output-schema

   Optional keyword arguments:
   - :_meta - map of arbitrary metadata to attach to the tool result
     envelope. Keys under :_meta are preserved verbatim on the wire; use this to attach reverse-DNS or
     otherwise custom-formatted identifiers."
  [content structured-content & {:keys [_meta]}]
  (reify p/ToolResult
    (-result-content [this] content)
    (-result-structured [this] structured-content)
    (-result-meta [this] _meta)))

(defn resource-read-result
  "Create a resources/read result envelope that carries :_meta (MCP
   2025-06-18).

   Most resource handlers can return a ResourceContents object (or a collection
   of them) directly. Use this wrapper only when you need to attach
   metadata to the result envelope itself.

   Parameters:
   - contents: one ResourceContents object or a collection of them

   Required keyword arguments:
   - :_meta - map of arbitrary metadata to attach to the read-resource
     envelope. Keys under :_meta are preserved verbatim on the wire."
  [contents & {:keys [_meta]}]
  (reify p/ResourceReadResult
    (-read-contents [this] contents)
    (-read-meta [this] _meta)))

(defn model-preferences
  "Create model preferences for a sampling request.
   
   Parameters:
   - hints: vector of model hints (e.g., [{:name \"claude-3-sonnet\"}])
   - intelligence-priority: priority for intelligence vs speed (double)
   - speed-priority: priority for speed vs intelligence (double)"
  [hints intelligence-priority speed-priority]
  (map-of hints intelligence-priority speed-priority))

(defn sampling-request
  "Create a sampling request for LLM completion.
   
   Parameters:
   - messages: one or more core/Message objects or core/Content objects
   - model-preferences: map created by model-preferences function
   - system-prompt: string containing the system prompt
   - max-tokens: maximum number of tokens to generate"
  [messages model-preferences system-prompt max-tokens]
  (map-of messages model-preferences system-prompt max-tokens))
