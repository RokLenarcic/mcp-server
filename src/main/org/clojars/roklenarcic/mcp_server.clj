(ns org.clojars.roklenarcic.mcp-server
  "Documented option keys for `server/create-server` and `server/configure!`,
   plus request metadata keys placed in `core/transport-meta`.

   `create-server` requires `:server-info` and `:serde`. `configure!` accepts
   any subset of options except context, session-context-fn and initial
   registrations.

   Server option vars hold plain `:kebab-case` keywords (so `{mcp/page-size 50}`
   and `{:page-size 50}` are identical — use vars for compile-time typo checks
   and REPL `(doc mcp/...)`, or plain keywords in EDN config). Request metadata
   vars (`request-id`, `operation`) hold namespaced keywords so they never
   collide with Ring request keys.")

;; Required at creation, configurable at runtime

(def server-info
  "Required server info map created by `server/server-info`."
  :server-info)

(def serde
  "Required JSON `serialization/Serializer` instance for wire messages."
  :serde)

;; Application state & dispatch

(def context
  "Application value shared as supplied, available via `core/context` and
   `server/context` (create-server only)."
  :context)

(def session-context-fn
  "Optional zero-argument factory called once during legacy initialization.
   Its value is available via `core/session-context` (create-server only)."
  :session-context-fn)

(def dispatch
  "`json-rpc/Dispatch` from `server/make-dispatch` (default `(server/make-dispatch)`)."
  :dispatch)

;; Server configuration (create-server / configure!)

(def supported-versions
  "Non-empty set/seq of implemented MCP version strings (default: all implemented)."
  :supported-versions)

(def page-size
  "Positive int enabling cursor pagination on built-in list handlers, or nil (default)."
  :page-size)

(def params-validator
  "`SchemaValidator` adapter validating `tools/call` arguments against `:inputSchema`,
   or nil (default)."
  :params-validator)

(def subscriptions?
  "Boolean enabling modern `subscriptions/listen` streams (default true; does not affect legacy)."
  :subscriptions?)

(def max-subscription-listeners
  "Max active modern `subscriptions/listen` listeners (positive int, default 1024; nil = unlimited)."
  :max-subscription-listeners)

(def max-subscription-uris
  "Max requested URIs per modern `subscriptions/listen` request (positive int, default 1024; nil = unlimited)."
  :max-subscription-uris)

(def on-subscribe
  "Admission callback `(fn [request accepted] ...)` for modern `subscriptions/listen`;
   return `accepted` unchanged or narrowed, or a `JSONRPCError` to reject."
  :on-subscribe)

(def can-receive-event?
  "Delivery callback `(fn [listener event] ...)` for modern subscriptions;
   return `:allow` (truthy), `:skip` (nil/false), `:unsubscribe`, or `:close`."
  :can-receive-event?)

(def auto-notify-list-changes?
  "Controls automatic list-change notifications to modern and legacy clients (default true).
   Explicit calls to `server/notify-list-changed` work regardless of this setting."
  :auto-notify-list-changes?)

(def max-content-stream-bytes
  "Max raw bytes read per `InputStream` in built-in results before base64 encoding
   (positive int, or nil = unlimited, default)."
  :max-content-stream-bytes)

(def expose-error-messages?
  "Send parser and uncaught handler exception messages to clients (default false; dev use only)."
  :expose-error-messages?)

;; Initial registrations (create-server only; spec collections may be sequential or sets)

(def tools
  "Initial tool specs from `server/tool`."
  :tools)

(def prompts
  "Initial prompt specs from `server/prompt`."
  :prompts)

(def resources
  "Initial static resource specs from `server/resource-spec`
   (mutually exclusive with `:resources-provider`)."
  :resources)

(def resource-templates
  "Initial resource template specs from `server/resource-template`."
  :resource-templates)

(def completions
  "Initial completion specs from `server/completion`."
  :completions)

(def default-completion-handler
  "Default 2-arity completion handler `(fn [request {:keys [ref argument context]}] ...)`."
  :default-completion-handler)

(def resources-provider
  "Custom `resources/Resources` provider (mutually exclusive with `:resources`)."
  :resources-provider)

;; Request / transport metadata (read-only in core/transport-meta; namespaced to avoid Ring collisions)

(def request-id
  "Incoming JSON-RPC request ID (string or number; absent on notifications)."
  ::request-id)

(def operation
  "Parsed operation map (`:method`, plus `:name` for `tools/call`/`prompts/get`
   or `:uri` for `resources/read`); used by MRTR for state binding.
   In dispatch middleware, `:method` is a string for requests and notifications
   and the keyword `:client-resp` for replies to legacy server-to-client requests."
  ::operation)
