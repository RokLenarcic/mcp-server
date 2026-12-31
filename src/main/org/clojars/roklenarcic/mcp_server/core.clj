(ns org.clojars.roklenarcic.mcp-server.core
  "Handler API: `Request`, multi round-trip requests (MRTR), JSON-RPC errors
   and content/result builders from `org.clojars.roklenarcic.mcp-content`.
   See `org.clojars.roklenarcic.mcp-server.legacy` for legacy client RPC."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :as util])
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
     JSON-RPC notification envelope. Serialization and inline write failures
     can throw to the caller. Queued writes can fail after the call returns;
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
    "Logs at an MCP level (keyword or string) and forwards to clients when enabled
     (and requested in 2026-07-28). Unknown levels log locally at :info only.
     Returns nil. Forwarding can throw as described in `notification-sender`.
     Deprecated by SEP-2577; use stderr (stdio) or OpenTelemetry.")
  (report-progress [this msg]
    "Reports progress to the client, msg is a map with :progress :total :message keys.
     Returns false if the request has no progressToken or sender, or tracking
     shows it has stopped. Otherwise returns true. Sending can throw as
     described in `notification-sender`.")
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
  "Requests form input for `input-required`. The JSON Schema describes the response."
  [message json-schema]
  (->InputRequest "elicitation/create" {:mode "form" :message message :requestedSchema json-schema}))

(defn elicitation-url-input
  "Requests that the user visit url. Use message to explain why."
  [message url]
  (->InputRequest "elicitation/create" {:mode "url" :message message :url url}))

(defn input-required
  "Asks a 2026-07-28 client to retry a tool, prompt or resource read with
   additional input. Legacy handlers returning this get an internal error.
   Retries include the original arguments; use `input-responses` and
   `request-state` to read the client's answers and echoed state.

   Map server-assigned string keys to `InputRequest` records or maps with a
   non-blank string :method and an optional :params map. For custom methods,
   check client support in your handler. The map may be nil if request-state
   is supplied. Treat the echoed string as untrusted; see the request-state
   namespace for integrity protection."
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
  "Creates an Invalid Request error (-32600) with optional data."
  ([message] (invalid-request message nil))
  ([message data]
   (->JSONRPCError rpc/INVALID_REQUEST message data)))

(defn method-not-found
  "Creates a Method Not Found error (-32601)."
  [method]
  (->JSONRPCError rpc/METHOD_NOT_FOUND (format "Method '%s' not found." method) nil))

(defn invalid-params
  "Creates an Invalid Params error (-32602) with optional data."
  ([message] (invalid-params message nil))
  ([message data]
   (->JSONRPCError rpc/INVALID_PARAMS message data)))

(defn internal-error
  "Creates an Internal Error (-32603) with optional data."
  ([message] (internal-error message nil))
  ([message data]
   (->JSONRPCError rpc/INTERNAL_ERROR message data)))

(defn resource-not-found
  "Creates a Resource Not Found error (-32002) for uri."
  [uri]
  (->JSONRPCError rpc/RESOURCE_NOT_FOUND "Resource Not Found" {:uri uri}))

(defn header-mismatch
  "Creates a HeaderMismatch error (MCP 2026-07-28, -32020) with optional data."
  ([message] (header-mismatch message nil))
  ([message data]
   (->JSONRPCError rpc/HEADER_MISMATCH message data)))

(defn missing-client-capability
  "Creates a MissingRequiredClientCapability error (MCP 2026-07-28, -32021)
   from a map of missing capabilities, e.g. {:elicitation {}}."
  [required-capabilities]
  (->JSONRPCError rpc/MISSING_REQUIRED_CLIENT_CAPABILITY
                  "Missing required client capability"
                  {:requiredCapabilities required-capabilities}))

(defn unsupported-protocol-version
  "Creates an UnsupportedProtocolVersion error (MCP 2026-07-28, -32022)
   from the supported versions and the client's requested version."
  [supported requested]
  (->JSONRPCError rpc/UNSUPPORTED_PROTOCOL_VERSION
                  "Unsupported protocol version"
                  {:supported (vec supported) :requested requested}))

;; --- plain wire-map content & result constructors (shared .cljc) ----------

;; Keep docs and arglists literal so editors can index them without loading the namespace.
(def ^{:arglists '([& {:keys [audience priority last-modified] :as opts}])} content-annotations
  "Creates a wire-format :annotations map for content blocks and resource descriptors.

   Optional keyword arguments:
   - :audience - :user, :assistant, or a sequence or set of roles (a hint, not access control)
   - :priority - importance from 0 to 1
   - :last-modified - ISO 8601 date-time string

   Omitted fields are left out."
  mc/content-annotations)

(def ^{:arglists '([body mime-type uri]
                   [body mime-type uri & {:keys [_meta] :as opts}])} resource
  "Creates resource contents from a string (default text/plain), binary data
   (default application/octet-stream) or a contents map. Binary data is a
   byte array or InputStream on the JVM, or a Uint8Array encoded immediately
   on CLJS.

   Nil mime-type, uri and :_meta inherit the map's values. Metadata keys are
   preserved verbatim. Missing URIs default to the request URI on resources/read;
   embedded resources require a non-blank URI."
  mc/resource)

(def ^{:arglists '([uri name & {:keys [description mime-type annotations title _meta icons size] :as opts}])}
  resource-desc
  "Describes a resource for resources/list or `resource-link`. URI and name
   must be non-blank strings. Use :title for display. :size is a non-negative byte count,
   :icons is a vector of icon maps, :annotations is an MCP annotations map
   and :_meta is preserved verbatim."
  mc/resource-desc)

(def ^{:arglists '([data mime-type] [data mime-type opts])} audio-content
  "Creates an audio block from base64, a byte array or InputStream (JVM), or
   a Uint8Array (CLJS, encoded immediately). Options: :annotations and :_meta."
  mc/audio-content)

(def ^{:arglists '([data mime-type] [data mime-type opts])} image-content
  "Creates an image block from base64, a byte array or InputStream (JVM), or
   a Uint8Array (CLJS, encoded immediately). Options: :annotations and :_meta."
  mc/image-content)

(def ^{:arglists '([res] [res opts])} embedded-content
  "Embeds a resource contents map with a non-blank :uri. Options :annotations
   and :_meta apply to the outer block."
  mc/embedded-content)

(def ^{:arglists '([descriptor]
                   [uri name & {:keys [title description mime-type annotations _meta icons size]}])}
  resource-link
  "Create a resource link content block map for Tools and Prompts (MCP 2025-06-18).

   Accepts a resource descriptor map as returned by resource-desc, or a URI and
   name with optional :title, :description, :mime-type, :annotations, :_meta,
   :icons, and :size."
  mc/resource-link)

(def ^{:arglists '([text] [text opts])} text-content
  "Creates a text block from a string. Options: :annotations and :_meta."
  mc/text-content)

(def ^{:arglists '([role content])} message
  "Creates a message from a content block, resource contents or string.
   The role is a keyword or string, defaulting to \"user\"."
  mc/message)

(def ^{:arglists '([messages & {:keys [description _meta] :as opts}])} prompt-result
  "Creates a GetPromptResult from one or more messages, content blocks,
   resources or strings. Options: :description and a :_meta map."
  mc/prompt-result)

(def ^{:arglists '([values & {:keys [total has-more? _meta] :as opts}])} completion-result
  "Creates a CompleteResult with up to 100 completion strings. Infers :total
   for counted collections and sequences that fit on one page; pass nil to
   omit it. Truncation always sets :hasMore. Otherwise :has-more? defaults to
   whether a known total exceeds the returned count. :_meta goes on the result."
  mc/completion-result)

(def ^{:arglists '([content & opts])} tool-error
  "Create a plain wire CallToolResult map with :isError true.

   Accepts the same optional keyword arguments as tool-result (:structured, :_meta)."
  mc/tool-error)

(def ^{:arglists '([content & {:keys [structured error? _meta] :as opts}])} tool-result
  "Creates a CallToolResult from a block, scalar or collection of non-nil items.
   Nil alone gives empty content. JVM binary payloads are encoded on output.
   :structured supplies :structuredContent matching the tool's :outputSchema,
   :error? sets :isError (default false), and :_meta is an optional map."
  mc/tool-result)

(def ^{:arglists '([contents & {:keys [_meta] :as opts}])} resource-result
  "Creates a ReadResourceResult from one or more resource contents maps,
   strings or binary payloads. Optional :_meta is a map."
  mc/resource-result)
