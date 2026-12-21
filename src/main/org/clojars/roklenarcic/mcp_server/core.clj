(ns org.clojars.roklenarcic.mcp-server.core
  "Primary public API for building MCP (Model Context Protocol) servers.

   Provides the unified `Request` protocol received by handlers across protocol
   eras, Multi Round-Trip Request (MRTR) constructors (`input-required`,
   `elicitation-input`, `elicitation-url-input`), JSON-RPC error constructors,
   and plain wire-map content/result constructors (re-exported from
   `org.clojars.roklenarcic.mcp-content`).

   Legacy 2025-* server-to-client RPC (`sampling`, `elicitation`, `list-roots`)
   and deprecated SEP-2577 sampling/roots helpers live in
   `org.clojars.roklenarcic.mcp-server.legacy`."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [defalias]])
  (:import (java.util.concurrent CompletableFuture)))

(defonce ^:private warned (atom #{}))

(defn warn-deprecated
  "Logs a deprecation warning for feature (a keyword) the first time it is used."
  [feature message]
  (when-not (contains? @warned feature)
    (let [[old _] (swap-vals! warned conj feature)]
      (when-not (contains? old feature)
        (log/warn message)))))

(def ^:private sep-2577
  "deprecated in MCP 2026-07-28 by SEP-2577, eligible for removal in the first revision on or after 2027-07-28")

(defn ^:no-doc warn-sep-2577 [feature subject guidance]
  (warn-deprecated feature (str subject " " sep-2577 ". " guidance)))

(defn log-deprecation-warning
  "Called by 2026-07-28 Request implementations when log-msg is used."
  []
  (warn-sep-2577 ::logging "Logging is" "Log to stderr (stdio) or use OpenTelemetry instead."))

(defprotocol SessionScoped
  "Implemented by requests belonging to a protocol session, even when no
   application context factory is configured."
  (session-context [this]
    "Returns the value produced by :session-context-fn for this session, or nil."))

(defprotocol Request
  "The interface handlers receive for an incoming MCP request across protocol
   eras (both MCP 2026-07-28 stateless requests and legacy 2025-* sessions).

   For legacy server-to-client RPC (`sampling`, `elicitation`, `list-roots`),
   check `legacy/legacy-exchange?` and use `org.clojars.roklenarcic.mcp-server.legacy`."
  (server [this]
    "Returns the shared server supplied to the transport. Changes made via
     `server/add-tool`, `server/configure!`, etc. apply across sessions.")
  (context [this]
    "Returns the application's :context value exactly as supplied to
     `server/create-server`, shared across requests and sessions.")
  (transport-meta [this]
    "Returns request-specific transport metadata: the HTTP Ring request,
     WebSocket handshake metadata, or the :transport-meta stream option.
     Dispatch includes `mcp/request-id` when present and also supplies
     `mcp/operation`, a map with :method and, for tools/call or prompts/get,
     :name, or for resources/read, :uri. Internal library transport keys are
     stripped.")
  (notification-sender [this]
    "Returns a notification sender (fn [method params] ...), or nil when this
     request has no notification channel. The library builds and serializes the
     JSON-RPC notification envelope. Sending failures propagate as exceptions;
     the return value is not a delivery acknowledgement.

     On modern HTTP the sender writes only to this request's SSE response stream
     while that stream is open. On stdio/WebSocket (and legacy HTTP) it writes
     to the active transport stream.")
  (request-meta [this]
    "Returns the inbound params._meta map with top-level keys normalized to
     strings (nested values are preserved untouched), or nil if the client did
     not include one.")
  (client-spec [this]
    "Returns data about client capabilities and information as a wire-keyed map:
     {:clientInfo ... :capabilities ... :protocolVersion ...}.")
  (input-responses [this]
    "Returns the client's responses to a previous input-required result
     (params.inputResponses), as a map of the input request keys (as parsed by
     the JSON adapter) to the client's result maps, or nil if none (always nil
     on legacy exchanges).

     Results are returned exactly as the client sent them:
     - elicitation: {:action \"accept\" :content {...}}
     - sampling: {:role ... :content ... :model ... :stopReason ...}
     - roots: {:roots [...]}")
  (request-state [this]
    "Returns the request state echoed back by the client from a previous
     input-required result (params.requestState), or nil (always nil on legacy
     exchanges). This value is attacker-controlled; see the request-state
     namespace.")
  (log-msg [this level logger msg data]
    "Logs a message to the client if logging is enabled (and requested in
     2026-07-28). Deprecated in MCP 2026-07-28 (SEP-2577); log to stderr
     (stdio) or use OpenTelemetry instead.

     Parameters:
     - level: one of :debug, :info, :notice, :warning, :error, :critical, :alert, :emergency
     - logger: string identifying the logger
     - msg: log message string
     - data: optional additional data to include")
  (report-progress [this msg]
    "Reports progress to the client, msg is a map with :progress :total :message keys.
     Returns true if the notification was sent (the request carried a
     progressToken and the transport can stream notifications).")
  (^CompletableFuture cancelled-future [this]
    "Returns a CompletableFuture that completes with a cancellation reason if
     the request is cancelled, or nil when cancellation tracking is unavailable
     (e.g. modern HTTP JSON responses without `:register-cancel` on
     `server.http/ring-handler`, notifications, or untracked exchanges).
     Changing this future does not affect the request. Non-async callbacks
     attached to this future may run on a transport thread. Use
     `.thenAcceptAsync` with your executor for blocking or heavy cleanup."))

(defn protocol-version
  "Returns the protocol version in use for the request."
  [request]
  (:protocolVersion (client-spec request)))

(defn meta-get
  "Reads key `k` (string or keyword) from metadata or wire map `m`, trying the
   exact key first and then its string/keyword equivalent (retaining any
   namespace). Returns `nil` when `m` is not a map or `k` is absent."
  [m k]
  (util/get-key m k))

;; --- Multi Round-Trip Requests (MRTR) ------------------------------------

(defrecord InputRequest [method params])

(defrecord InputRequired [input-requests request-state])

(defn elicitation-input
  "Create a form-mode elicitation input request for use with input-required.

   Parameters:
   - message: human-readable prompt presented to the user
   - json-schema: JSON Schema (map) describing the expected response shape"
  [message json-schema]
  (->InputRequest "elicitation/create" {:mode "form" :message message :requestedSchema json-schema}))

(defn elicitation-url-input
  "Create a URL-mode elicitation input request for use with input-required.

   Parameters:
   - message: human-readable message explaining why the interaction is needed
   - url: the URL that the user should navigate to"
  [message url]
  (->InputRequest "elicitation/create" {:mode "url" :message message :url url}))

(defn input-required
  "Create an input-required result (Multi Round-Trip Request).

   Tool, prompt and resource read handlers can return this to request
   additional input from the client. The client gathers the input and retries
   the original request with the responses, upon which the handler is called
   again; use input-responses and request-state to read them. Each retry
   carries the original request again (including tool/prompt arguments), so
   they do not need to be stored in request-state.

   Only supported under MCP 2026-07-28; legacy handlers that return this get
   an internal error.

   Parameters:
   - input-requests: map of server-assigned string keys to input requests
     created with elicitation-input or elicitation-url-input (or legacy
     sampling-input / roots-input). May be nil if request-state is provided.
   - request-state: optional opaque string that the client echoes back on
     retry. Treat it as attacker-controlled input on the way back in; see the
     request-state namespace for integrity protection helpers."
  ([input-requests] (input-required input-requests nil))
  ([input-requests request-state]
   (when-not (or (nil? input-requests) (map? input-requests))
     (throw (ex-info "input-required :input-requests must be a map or nil"
                     {:type (type input-requests)})))
   (when (and (empty? input-requests) (nil? request-state))
     (throw (ex-info "input-required needs at least one of input-requests or request-state" {})))
   (->InputRequired input-requests request-state)))

(defn input-required?
  "True if x is an input-required result."
  [x]
  (instance? InputRequired x))

;; --- JSON-RPC errors -----------------------------------------------------

(defrecord JSONRPCError [code message data])

(defn invalid-request
  "Create an invalid request error response (code -32600).

   Parameters:
   - message: error message string
   - data: optional additional error data"
  ([message] (invalid-request message nil))
  ([message data]
   (->JSONRPCError rpc/INVALID_REQUEST message data)))

(defn method-not-found
  "Create a method not found error response (code -32601).

   Parameters:
   - method: the method name that was not found"
  [method]
  (->JSONRPCError rpc/METHOD_NOT_FOUND (format "Method '%s' not found." method) nil))

(defn invalid-params
  "Create an invalid params error response (code -32602).

   Parameters:
   - message: error message string
   - data: optional additional error data"
  ([message] (invalid-params message nil))
  ([message data]
   (->JSONRPCError rpc/INVALID_PARAMS message data)))

(defn internal-error
  "Create an internal error response (code -32603).

   Parameters:
   - message: error message string
   - data: optional additional error data"
  ([message] (internal-error message nil))
  ([message data]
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
