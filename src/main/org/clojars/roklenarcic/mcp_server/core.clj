(ns org.clojars.roklenarcic.mcp-server.core
  "This namespace provides the core API for building MCP (Model Context Protocol) servers.
  It includes protocol definitions, helper functions for creating various MCP objects,
  and the main abstractions for request handling."
  (:require [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :refer [defalias map-of]])
  (:import (java.util.concurrent CompletableFuture)))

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

(defn request-_meta
  "Returns the inbound :_meta map from the current MCP request, or nil if
   the client did not include one (MCP 2025-06-18).

   Per the MCP spec, every request can carry a top-level :_meta map. The
   server preserves user-defined keys verbatim so reverse-DNS or other custom-formatted identifiers
   are exposed exactly as the client sent them.

   Note: this is the request-level :_meta, not a result envelope. Use
   tool-result, prompt-result, resource-result, or completion-result with
   their :_meta kwarg to attach metadata on the way back out.

   Parameters:
   - exchange: the RequestExchange passed to any handler

   Returns: the :_meta map verbatim, or nil if absent."
  [exchange]
  (-> (req-meta exchange) ::mcp/request-_meta))

;; --- plain wire-map content & result constructors (shared .cljc) ----------

(defalias content-annotations mc/content-annotations)
(defalias resource mc/resource)
(defalias resource-desc mc/resource-desc)
(defalias audio-content mc/audio-content)
(defalias image-content mc/image-content)
(defalias embedded-content mc/embedded-content)
(defalias resource-link mc/resource-link)
(defalias text-content mc/text-content)
(defalias message mc/message)
(defalias prompt-result mc/prompt-result)
(defalias completion-result mc/completion-result)
(defalias tool-error mc/tool-error)
(defalias tool-result mc/tool-result)
(defalias resource-result mc/resource-result)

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
   - messages: one or more message maps, content block maps, or strings
   - model-preferences: map created by model-preferences function
   - system-prompt: string containing the system prompt
   - max-tokens: maximum number of tokens to generate"
  [messages model-preferences system-prompt max-tokens]
  (map-of messages model-preferences system-prompt max-tokens))
