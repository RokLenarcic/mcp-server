(ns org.clojars.roklenarcic.mcp-server.protocol
  "This namespace defines the core protocols used throughout the MCP server
   implementation. These protocols define the contracts for different types
   of content and responses in the MCP system.")

(defprotocol ResourceContents
  "Resource payload returned by resources/read or nested in an embedded resource block."
  (-res-body [this] "Returns the resource body content (String, byte array, or InputStream).")
  (-res-mime [this] "Returns the MIME type of the resource content.")
  (-res-uri [this] "Returns the URI of the resource, or nil if not specified.")
  (-res-meta [this] "Returns the :_meta map for the resource content item, or nil."))

(defprotocol Content
  "Base protocol for typed MCP content blocks."
  (-con-annotations [this] "Returns the :annotations map with MCP field names, or nil.")
  (-con-meta [this] "Returns the :_meta map for this content block, or nil."))

(defprotocol TextContent
  "Protocol for text-based content in MCP messages."
  (-con-text [this] "Returns the text content as a string."))

(defprotocol ImageContent
  "Protocol for image-based content in MCP messages."
  (-con-mime-type [this] "Returns the MIME type of the image (e.g., 'image/png', 'image/jpeg').")
  (-con-data [this] "Returns the image data as byte array or InputStream."))

(defprotocol AudioContent
  "Protocol for audio-based content in MCP messages."
  (-aud-mime-type [this] "Returns the MIME type of the audio (e.g., 'audio/wav', 'audio/mp3').")
  (-aud-data [this] "Returns the audio data as byte array or InputStream."))

(defprotocol EmbeddedResourceContent
  "A content block that embeds a resource payload."
  (-embedded-resource [this] "Returns the nested ResourceContents object."))

(defprotocol ResourceLinkContent
  "Protocol for resource link content in MCP messages.

   Unlike embedded resource content (which carries the body), a resource link
   is a lightweight pointer to a resource the client may fetch separately.
   Introduced in MCP protocol 2025-06-18."
  (-link-resource [this] "Returns the resource descriptor map, as in resources/list."))

(defprotocol PromptResponse
  "Protocol for responses to prompt requests."
  (-prompt-desc [this] "Returns the description of the prompt response.")
  (-prompt-msgs [this] "Returns the messages in the prompt response (vector of Message objects).")
  (-prompt-meta [this] "Returns the optional :_meta map to attach to the prompt result envelope, or nil."))

(defprotocol Message
  "Protocol for messages in MCP conversations."
  (-msg-role [this] "Returns the role of the message sender (:user or :assistant).")
  (-msg-content [this] "Returns the content of the message (Content protocol object)."))

(defprotocol ToolErrorResponse
  "Protocol for tool error responses."
  (-err-contents [this] "Returns the error content (one or more Content objects describing the error)."))

(defprotocol ToolResult
  "Protocol for tool results that include structured content (MCP 2025-06-18).

   Used when a tool's :output-schema is defined and the handler wants to
   return both displayable content and structured data conforming to the
   schema. Created via core/tool-result."
  (-result-content [this] "Returns the displayable content (Content protocol object(s) or collection).")
  (-result-structured [this] "Returns the structured content map matching the tool's :output-schema.")
  (-result-meta [this] "Returns the optional :_meta map to attach to the tool result envelope, or nil."))

(defprotocol ResourceReadResult
  "Protocol for resources/read result envelopes that carry :_meta
   (MCP 2025-06-18).

   Use this only when you need to attach :_meta to a resources/read
   response. For the common case, return a ResourceContents object (or a
   collection of them) directly. Created via core/resource-read-result."
  (-read-contents [this] "Returns the contents (one ResourceContents object or a collection of them).")
  (-read-meta [this] "Returns the :_meta map to attach to the read-resource result envelope."))

(defprotocol SchemaValidator
  "Protocol for validating tool arguments against a JSON Schema.

   nil implements this protocol as a no-op validator, returning nil.

   Implementations live in the schema/* adapter namespaces (one per
   external JSON Schema library).  The user brings whichever library
   dependency they prefer and requires the matching adapter.

   See:
     org.clojars.roklenarcic.mcp-server.schema.networknt
     org.clojars.roklenarcic.mcp-server.schema.json-skema
     org.clojars.roklenarcic.mcp-server.schema.harrel"
  (-validate [this json-impl schema data]
    "Validates data against schema.

     Parameters:
     - json-impl: the session's JSONSerialization instance. Adapters that need
                  a JSON string can call (rpc/json-serialize json-impl x).
                  Adapters that can work directly on the Clojure data may
                  ignore this parameter.
     - schema: the JSON Schema as a Clojure map (the tool's :inputSchema)
     - data:   the tool arguments map to validate

     Returns nil if the data is valid, or a non-empty seq of human-readable
     error strings if the data is invalid. Throws for invalid schemas or
     other validator failures."))

(extend-protocol SchemaValidator
  nil
  (-validate [_ _ _ _] nil))
