(ns org.clojars.roklenarcic.mcp-server
  "Documented option keys for `server/create-server` and `server/configure!`,
   plus request metadata keys placed in `core/transport-meta`.

   Server option vars hold plain `:kebab-case` keywords (so `{mcp/page-size 50}`
   and `{:page-size 50}` are identical — use vars for compile-time typo checks
   and REPL `(doc mcp/...)`, or plain keywords in EDN config). Request metadata
   vars (`request-id`, `operation`) hold namespaced keywords so they never
   collide with Ring request keys.")

;; Required server options

(def server-info
  "Required option for `server/create-server` (also accepted by `server/configure!`).
   Server information map created by `server/server-info`."
  :server-info)

(def serde
  "Required option for `server/create-server` (also accepted by `server/configure!`).
   A JSON `serialization/Serializer` instance used for wire messages."
  :serde)

;; Application state & dispatch

(def state
  "Option for `server/create-server`. Application state exposed to handlers via
   `core/state` (and outside handlers via `server/state`), completely separated
   from library internals.

   Accepts a map/record (wrapped in an atom and cloned per client session under
   legacy HTTP/WebSocket), an existing atom (shared as-is across all requests and
   sessions), or nil/omitted (defaults to `(atom {})`)."
  :state)

(def dispatch
  "Option for `server/create-server` and `server/configure!`. A `json-rpc/Dispatch`
   record built with `server/make-dispatch` and `server/assoc-method`. Defaults
   to `(server/make-dispatch)`."
  :dispatch)

;; Server configuration options

(def supported-versions
  "Option for `server/create-server` and `server/configure!`. A non-empty set or
   sequence of implemented MCP version strings. Defaults to all implemented
   versions. Applies to HTTP, WebSocket, and stdio, and `server/discover`
   advertises only the enabled versions. For modern-only HTTP,
   `server.http/ring-handler` skips creating a legacy session store automatically."
  :supported-versions)

(def page-size
  "Option for `server/create-server` and `server/configure!`. A positive integer
   enables cursor pagination for built-in tool, prompt, static resource, and
   resource-template lists. Custom `ResourceListing` providers control their own
   pagination. Defaults to nil (no pagination); configure a page size if your
   server exposes large catalogs to avoid unbounded list-response amplification."
  :page-size)

(def params-validator
  "Option for `server/create-server` and `server/configure!`. A `SchemaValidator`
   instance (from one of the `schema/*` adapter namespaces) used to check
   `tools/call` arguments against the tool's `:inputSchema` before the
   application handler runs. Defaults to nil (no schema validation)."
  :params-validator)

(def subscriptions?
  "Option for `server/create-server` and `server/configure!`. Boolean controlling
   whether modern `subscriptions/listen` streams are enabled. Defaults to true.
   Set to false to disable modern `subscriptions/listen` (omitting `listChanged`
   and `subscribe` from modern `server/discover` capabilities — useful on
   synchronous Ring servers that should not pin worker threads on long-lived
   subscription streams). Does not affect legacy resource subscriptions."
  :subscriptions?)

(def max-subscription-listeners
  "Option for `server/create-server` and `server/configure!`. Maximum number of
   active modern `subscriptions/listen` requests sharing one registry, across
   all clients. Defaults to 1024. At capacity, new listeners receive a JSON-RPC
   error (-32000) without an acknowledgement.

   Pass a positive integer (up to Integer/MAX_VALUE), or nil for unlimited.
   To disable modern subscriptions completely, set `:subscriptions? false`.
   Does not affect legacy resource subscriptions."
  :max-subscription-listeners)

(def max-subscription-uris
  "Option for `server/create-server` and `server/configure!`. Maximum number of
   requested resource URI entries in one modern `subscriptions/listen` request,
   counting duplicates. Defaults to 1024. Larger lists are rejected with
   JSON-RPC Invalid Params (-32602) rather than partially accepted.

   Pass a positive integer (up to Integer/MAX_VALUE), or nil for unlimited.
   Does not affect legacy resource subscriptions."
  :max-subscription-uris)

(def on-subscribe
  "Option for `server/create-server` and `server/configure!`. Optional admission
   callback `(fn [request accepted] ...)` invoked before acknowledging a modern
   `subscriptions/listen` request. Receives the `core/Request` (or nil when
   invoked without modern request middleware) and the capability-filtered
   `accepted` notifications map. Must return the filtered `accepted` map to
   acknowledge, or a `JSONRPCError` to reject the subscription."
  :on-subscribe)

(def can-receive-event?
  "Option for `server/create-server` and `server/configure!`. Optional
   delivery-time eligibility callback `(fn [listener event] ...)` invoked before
   enqueuing a modern subscription notification. `listener` is a map with
   `:request`, `:subscription-id`, and `:accepted`; `event` describes the
   notification (`{:type :list-changed :kind ... :meta ...}` or
   `{:type :resource-updated :uri ... :meta ...}`).

   Return `:allow` (or any other truthy value) to deliver, `:skip` (or nil/false)
   to drop this event, `:unsubscribe` to remove the matching URI/list-kind from
   this listener, or `:close` to immediately close the listener (dropping
   pending notifications). If the callback throws an Exception, that event is
   skipped for this listener."
  :can-receive-event?)

(def auto-notify-list-changes?
  "Option for `server/create-server` and `server/configure!`. When true (default),
   mutations to tools, prompts, static resources, and resource templates on the
   server context atom automatically notify modern `subscriptions/listen`
   listeners. Set to false in multi-server setups where local mutations are
   broadcast through an external event bus to avoid duplicate notifications."
  :auto-notify-list-changes?)

(def max-content-stream-bytes
  "Option for `server/create-server` and `server/configure!`. Maximum raw bytes
   read from each binary InputStream returned in built-in tool, prompt, or
   resource results, before base64 encoding. An oversized stream is closed and
   the request fails with JSON-RPC Internal Error (-32603).

   Pass a positive integer (up to Integer/MAX_VALUE), or nil for unlimited
   (default). Does not limit byte arrays, strings, or total response size."
  :max-content-stream-bytes)

(def expose-error-messages?
  "Option for `server/create-server` and `server/configure!`. Set to true to send
   uncaught handler exception messages to JSON-RPC clients. Defaults to false.
   Intended for trusted development environments only. Transport fallback errors
   remain generic, and explicitly returned JSONRPCError values are unaffected."
  :expose-error-messages?)

;; Declarative initial registrations for `server/create-server`

(def tools
  "Option for `server/create-server`. Optional sequence of tool specification
   maps (created with `server/tool`) registered at creation time."
  :tools)

(def prompts
  "Option for `server/create-server`. Optional sequence of prompt specification
   maps (created with `server/prompt`) registered at creation time."
  :prompts)

(def resources
  "Option for `server/create-server`. Optional sequence of static resource
   specification maps (created with `server/resource-spec`) registered at
   creation time. Mutually exclusive with `:resources-provider`."
  :resources)

(def resource-templates
  "Option for `server/create-server`. Optional sequence of resource template
   specification maps (created with `server/resource-template`) registered at
   creation time."
  :resource-templates)

(def completions
  "Option for `server/create-server`. Optional sequence of completion
   specification maps (created with `server/completion`) registered at creation
   time."
  :completions)

(def default-completion-handler
  "Option for `server/create-server`. Optional 2-arity default completion handler
   `(fn [request {:keys [ref argument context]}] ...)` called when no specific
   completion handler matches the incoming ref."
  :default-completion-handler)

(def resources-provider
  "Option for `server/create-server`. Optional custom dynamic resources provider
   satisfying `resources/Resources`. Mutually exclusive with `:resources`."
  :resources-provider)

;; Request / transport metadata (namespaced so they never collide with Ring keys)

(def request-id
  "Read-only dispatch metadata key holding the incoming JSON-RPC request ID (a
   string or number). Absent on notifications. Available to dispatch middleware
   and via `core/transport-meta`."
  ::request-id)

(def operation
  "Read-only dispatch metadata key identifying the parsed operation. The value
   is a map with `:method` and, for `tools/call` and `prompts/get`, `:name`,
   or for `resources/read`, `:uri`. Available to dispatch middleware and via
   `core/transport-meta`; MRTR uses it to bind continuation state to the
   original operation."
  ::operation)
