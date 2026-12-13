(ns org.clojars.roklenarcic.mcp-server
  "Public keys for server configuration, context, and request metadata.

   Each var holds a namespaced keyword, not a setting's value. With this
   namespace aliased as `mcp`, `mcp/supported-versions` and
   `::mcp/supported-versions` are the same map key.")

;; Server configuration

(def supported-versions
  "Server context option for `server/make-session`. A non-empty set or sequence
   of implemented MCP version strings. Defaults to all implemented versions.
   Applies to both HTTP and stdio, and `server/discover` advertises only the
   enabled versions. For modern-only HTTP, pass nil as the legacy session store."
  ::supported-versions)

(def max-subscription-listeners
  "Server context option for `server/make-session`. The maximum number of active
   modern `subscriptions/listen` requests sharing one registry, across all
   clients using it. Defaults to 1024. At capacity, new listeners receive a
   JSON-RPC error (-32000) without an acknowledgement.

   Set to a non-negative integer (at most Integer/MAX_VALUE), or nil for no cap.
   Setting 0 disables modern `subscriptions/listen` streams (useful on
   synchronous Ring servers that should not pin worker threads on long-lived
   subscription streams). Does not affect legacy resource subscriptions."
  ::max-subscription-listeners)

(def max-subscription-uris
  "Server context option for `server/make-session`. The maximum number of
   requested resource URI entries in one modern `subscriptions/listen` request,
   counting duplicates. Defaults to 1024. Larger lists are rejected with
   JSON-RPC Invalid Params (-32602) rather than partially accepted.

   Set to a positive integer (at most Integer/MAX_VALUE), or nil for no cap.
   Does not affect legacy resource subscriptions."
  ::max-subscription-uris)

(def on-subscribe
  "Server context option for `server/make-session`. Optional admission callback
   `(fn [request accepted] ...)` invoked before acknowledging a modern
   `subscriptions/listen` request. Receives the `modern/Request` (or nil when
   invoked without modern request middleware) and the capability-filtered
   `accepted` notifications map. Must return the filtered `accepted` map to
   acknowledge, or a `JSONRPCError` to reject the subscription."
  ::on-subscribe)

(def can-receive-event?
  "Server context option for `server/make-session`. Optional delivery-time
   eligibility callback `(fn [listener event] ...)` invoked before enqueuing a
   modern subscription notification. `listener` is a map with `:request`,
   `:subscription-id`, and `:accepted`; `event` describes the notification
   (`{:type :list-changed :kind ... :meta ...}` or
   `{:type :resource-updated :uri ... :meta ...}`).

   Return `:allow` (or any other truthy value) to deliver, `:skip` (or nil/false)
   to drop this event, `:unsubscribe` to remove the matching URI/list-kind from
   this listener, or `:close` to immediately close the listener (dropping
   pending notifications). If the callback throws an Exception, that event is
   skipped for this listener."
  ::can-receive-event?)

(def auto-notify-list-changes?
  "Server context option for `server/make-session`. When true (default),
   mutations to tools, prompts, and resource templates on the session atom
   automatically notify modern `subscriptions/listen` listeners. This option
   also controls automatic list-change notifications from the lookup-map
   resource provider. Set to false in multi-server setups where local
   mutations are broadcast through an external event bus to avoid duplicate
   notifications."
  ::auto-notify-list-changes?)

(def max-content-stream-bytes
  "Server context option for `server/make-session`. The maximum raw bytes read
   from each binary InputStream returned in built-in tool, prompt, or resource
   results, before base64 encoding. An oversized stream is closed and the
   request fails with JSON-RPC Internal Error (-32603).

   Set to a positive integer (at most Integer/MAX_VALUE). Defaults to nil
   (unlimited). Does not limit byte arrays, strings, or total response size."
  ::max-content-stream-bytes)

(def expose-error-messages?
  "Server context option for `server/make-session`. Set to true to send uncaught
   handler exception messages to JSON-RPC clients. Defaults to false. Intended
   for trusted development environments only. Transport fallback errors remain
   generic, and explicitly returned JSONRPCError values are unaffected."
  ::expose-error-messages?)

(def page-size
  "Context key set by `server/set-page-size`. A positive integer enables cursor
   pagination for built-in tool, prompt, and resource-template lists. The
   built-in lookup resource provider also uses it for `resources/list`; custom
   providers control their own pagination. Defaults to nil (no pagination);
   configure a page size if your server exposes large catalogs to avoid
   unbounded list-response amplification."
  ::page-size)

(def params-validator
  "Context key set by `server/set-params-validator`. A SchemaValidator instance
   used to check `tools/call` arguments against the tool's input schema before
   the application handler runs. Defaults to nil (no schema validation)."
  ::params-validator)

(def register-cancel
  "Optional server context callback `(fn [ring-request cancel] ...)`, called
   before dispatching a modern HTTP request. The HTTP adapter can call `cancel`
   with zero arguments or a reason when the client disconnects. Calling it after
   the request finishes is a no-op.

   Defaults to nil. A non-nil `:register-cancel` option on `server.http/ring-handler`
   overrides this key. Not used for legacy HTTP or stdio."
  ::register-cancel)

;; Manual context setup

(def server-info
  "Context key holding the server information map created by `server/server-info`.
   `server/make-session` populates it from its server-info argument; supply it
   explicitly when constructing a context atom by hand."
  ::server-info)

(def serde
  "Context key holding the JSONSerialization instance used for wire messages.
   `server/make-session` populates it from its json-serialization argument;
   supply it explicitly when constructing a context atom by hand."
  ::serde)

(def dispatch-table
  "Context key holding the JSON-RPC Dispatch record with `:legacy` and `:modern`
   method tables. Use `server/make-dispatch` and `server/assoc-method` to build
   it. Pass it to `server/make-session` as the optional dispatch argument, or
   supply it explicitly when constructing a context atom by hand."
  ::dispatch-table)

(def handlers
  "Context key holding registered application tools, prompts, resource providers
   and templates, and completion handlers. Starts empty in a normal session.
   Prefer the registration functions in `server` to modifying it directly;
   supply a registry explicitly when constructing a context atom by hand."
  ::handlers)

;; Request metadata

(def request-id
  "Read-only dispatch metadata key holding the incoming JSON-RPC request ID (a
   string or number). Absent on notifications. Available to dispatch middleware,
   via `modern/transport-meta`, and via `core/req-meta` on legacy exchanges."
  ::request-id)

(def operation
  "Read-only dispatch metadata key identifying the parsed operation. The value
   is a map with `:method` and, for `tools/call` and `prompts/get`, `:name`,
   or for `resources/read`, `:uri`. Available to dispatch middleware and via
   `modern/transport-meta`; MRTR uses it to bind continuation state to the
   original operation."
  ::operation)
