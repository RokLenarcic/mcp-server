# Version Migration Guide

This guide covers breaking Clojure API changes in version 1.0 compared with
previous versions.

## Key naming

**Functions take idiomatic kebab-case arguments. MCP data maps use the
protocol's own field names, unconverted, in both directions.**

```clojure
;; Function arguments: kebab-case
(server/tool "lookup" schema handler
             :description "Lookup"
             :output-schema out-schema
             :annotations (server/tool-annotations :read-only-hint true))
(core/resource-desc "file:///a.txt" "a" :description "A" :mime-type "text/plain" :title "A")

;; Data maps: MCP field names, exactly as on the wire
{:name "lookup" :inputSchema schema :outputSchema out-schema
 :annotations {:readOnlyHint true}}
(:stopReason sampling-result)
(get-in (core/client-spec request) [:capabilities :roots :listChanged])
```

Constructors (`server/tool`, `server/prompt`, `server/prompt-arg`,
`server/resource-spec`, `server/resource-template`, `server/completion`,
`server/icon`, `server/server-info`, `core/resource-desc`,
`core/text-content`, `core/tool-result`, `core/prompt-result`,
`core/resource-result`, `core/completion-result`, ...) return plain wire-shaped
maps. Data received from
the client (client info and
capabilities, roots, sampling and elicitation results, `core/input-responses`,
progress notifications, request `:_meta`) is returned exactly as sent. Application
payloads (arguments, structured content, JSON Schema, `:_meta`) are never
rewritten.

Changes from the previous release:

- Completion handlers now return a sequence of strings or a full completion
  result. Replace `{:values suggestions :total n}` with
  `(core/completion-result suggestions :total n)`.
- `server/make-session` is replaced by `(server/create-server opts)` taking a
  single options map with plain `:kebab-case` keys (also exported as documented
  Vars in `org.clojars.roklenarcic.mcp-server`). Use `server/configure!`
  for runtime option updates (`server/set-page-size` and
  `server/set-params-validator` are removed). `server/server-info-ext` is
  merged into `server/server-info`.
- Replace `server/cold-handler` with `(server/lazy-handler target {:warm? false})`
  and `server/warm-handler` with `(server/lazy-handler target)`. Replace global
  `server/warm-up!` with [`(server/warmup! srv)`](lazy-handlers.md#optional-warmup).
  Warmup runs on the calling thread. Transports no longer start it automatically.
- `core/invalid-request`, `core/invalid-params`, and `core/internal-error`
  now take `([message] [message data])` (matching `core/header-mismatch`,
  `core/->JSONRPCError`, and `ex-info`) instead of `([data] [data message])`.
- `legacy/sampling-request` and `legacy/model-preferences` emit wire camelCase
  keys (`:modelPreferences`, `:intelligencePriority`, `:speedPriority`,
  `:systemPrompt`, `:maxTokens`), and raw wire sampling maps work unchanged.
- [Legacy client requests](legacy.md#legacy-server-to-client-rpc) take a final
  options map instead of a positional progress callback. Replace the transport
  option `:client-req-timeout-ms` with per-call `:timeout` in **seconds**, e.g.
  `(legacy/sampling exchange req {:timeout 120 :progress-callback report})`.
  Configure legacy HTTP event retention separately with `:sse-retention`.
- Transport, session store, and request state constructors now reject unknown
  option keys. For example, use `:allowed-hosts` and `:allowed-origins` on Ring
  handlers; the singular spellings now throw at handler creation.
- Timeouts and other durations use **whole seconds** unless the option name
  specifies another unit. For `:idle-timeout`, `:init-timeout`, `:sse-retention`,
  `:sse-keep-alive`, `:ping-interval`, `:ping-timeout` and MRTR provider `:ttl`,
  remove the old `-ms` suffix and convert the value to seconds (e.g.
  `:ping-interval-ms 15000` becomes `:ping-interval 15`). The old names are
  rejected. Keep `:cleanup-interval-ms`, cache hints (`:ttl-ms`) and the wire
  field `:ttlMs` in milliseconds.
- The [legacy HTTP session store](legacy.md#legacy-http-session-store) now
  measures `:init-timeout` from session registration rather than last access.
  Even an active POST-SSE stream cannot extend the handshake deadline.
- [Custom `Sessions` stores](legacy.md#custom-session-stores) must now register
  `legacy.server.http/on-session-closed!` in `add-session` after insertion.
  The transport no longer calls `get-session` and `delete-session` on writer
  failure. Remove only the original session instance, even if its ID was reused.
- Configure modern [cache hints per method](dispatch-and-middleware.md#cache-hints-for-built-in-methods)
  with `server/make-dispatch`'s `:cache-by-method` option instead of setting
  `:cache` on `server-info`.
- `core/request-meta` normalizes top-level keys of inbound `params._meta` to
  strings (leaving nested values untouched), and `core/meta-get` provides a
  public accessor for string/keyword lookup on metadata and wire maps.
- `server/notify-tools-list-changed`, `server/notify-prompts-list-changed`,
  and `server/notify-resources-list-changed` are consolidated into
  `(server/notify-list-changed server kind & [opts])` (`kind` in
  `#{:tools :prompts :resources}`), supporting both protocol eras uniformly.
- Replace `server/add-async-to-dispatch` with `:executor` on `server/create-server`.
  Move the other [scheduler options](async.md#fair-scheduling-across-clients)
  into `:scheduling`. Ordinary handlers now run concurrently by default,
  even on stdio, with 256 in flight and 1,024 waiting. Low-level calls to
  `streams/process` and `rpc/handle-parsed` can now return a `CompletableFuture`
  for plain handlers. Set `:executor nil` and omit `:scheduling` for inline
  execution. These settings are creation-only and shared by all transports
  of one server, even when you replace `:dispatch`.
- Remove `:inbound-executor`, `:inbound-buffer-size` and `:max-in-flight` from
  `ws/connect` and `ws-ring/ring-handler`. WebSocket resolves methods on the
  caller, with no default per-connection limit of 8 or queue of 256. Use
  `:scheduling` on the server to tune limits across connections.
  Queue overflow now rejects the individual request
  with JSON-RPC `429` instead of closing the socket.
- All transport, server, and `request-state/memory-store` limit/buffer/interval
  options follow one rule: omitted = library default, `nil` =
  disabled/unlimited, positive int = active bound (`0` disables waiting for
  scheduling queue capacities and otherwise throws; use
  `:subscriptions? false` on `server/create-server` to disable modern subscriptions).
- `ws/connect` and `ws-ring/ring-handler` no longer accept `:subscriptions?`.
  Use `:max-subscriptions` to cap active subscriptions per WebSocket connection.
- `http/ring-handler` is `([server] [server opts])` with `:legacy-sessions`
  inside `opts` (defaulting to an in-memory store when legacy versions are
  enabled, or `nil` when modern-only).
- Static resources are built into `server` (`server/resource-spec`,
  `server/add-resource`, `server/remove-resource`); the `resource.lookup`
  namespace has been removed.
- Custom resource providers use composable protocols in `resources`:
  `Resources` (`read-resource`), optional `ResourceListing` (`list-resources`,
  `supports-list-changed?`), optional `ResourceSubscriptions`
  (`supports-subscriptions?`, `filter-subscriptions`), and optional
  `legacy/LegacyResourceSubscriptions` (`subscribe`, `unsubscribe`),
  installed via `(server/set-resources-provider server provider)`.
  Remove `subscribed?` from existing implementations. The server now tracks
  subscribed URIs per legacy session across provider changes. Perform admission
  checks in `subscribe`; delivery no longer calls the provider.
- All application handlers (tools, prompts, static resources, and both specific
  and default completions) use a uniform 2-arity `(fn [request params] ...)`
  signature.
- [MRTR handlers](mrtr.md) also take the request first. Add a request symbol
  to every `mrtr/defn` arity and pass it in direct calls. Replace
  `(mrtr/current-request)` with that parameter and remove `mrtr/with-request`.
  Recompile MRTR namespaces together; old continuation tokens may no longer
  resolve after this change.
- Resource providers no longer camelCase resource descriptions or resource
  templates. Hand-built maps must use `:mimeType`, `:uriTemplate`, etc.;
  `core/resource-desc`, `server/resource-spec`, and `server/resource-template`
  already do.
- Resource provider pagination envelopes use `:nextCursor`.
- `server/tool-annotations` builds tool annotation maps from kebab-case options.

## ClojureScript `mcp-apps`

- `apps/start-page-app!` and `apps/start-connection!` are removed; **`apps/connect!`**
  is now the single entry point for both default iframe `PostMessageTransport`
  and custom `:transport`, returning a derefable `AppHandle` (`@app`,
  `(:app handle)`, `(:connection-promise handle)`).
- `:on-connection-state` and `pagehide`/`pageshow` bfcache suspend/reconnect
  machinery are removed in favor of a single, strictly forward-only lifecycle
  in `@app` and `:on-state-change` (`:stage` progresses `:connecting` ->
  `:waiting-for-input` -> `:inputs-finalized` -> `:completed` / `:cancelled`).
  Closing enters `:disconnecting` and ends at `:disconnected` after cleanup.
  Both have `:connected? false`. Check `:error` for handshake failure instead of
  testing for `:failed`.
- `apps/initial-tool-result` now rejects with the handshake error if the
  initial handshake fails (instead of remaining pending until `disconnect!`).
- Optional `:on-teardown` registers `app.onteardown` (`ui/resource-teardown`)
  before connecting.

## Protocol eras

- Requests are served under the legacy (2025-11-25, 2025-06-18) or modern
  (2026-07-28) era; see [Legacy 2025 Support & Dual-Era Handlers](legacy.md).
  Handlers in both eras receive a unified `core/Request`. Legacy exchanges
  additionally implement `legacy/LegacyExchange` (`org.clojars.roklenarcic.mcp-server.legacy`);
  use `legacy/legacy-exchange?` when branching for legacy server-to-client RPC.
- `core/server` returns the same server on every transport. Existing legacy
  sessions see registration and configuration changes. Replace per-session
  tool registration with separate servers if independent catalogs are required.
  Pass the server directly to `streams/run` and `legacy.server.http/create-session`.
  For manual stream dispatch, pass a `streams/connection` to `streams/process`.
- Replace `:state`, `core/state` and `server/state` with `:context`, `core/context`
  and `server/context`. Values are shared unchanged: supply an atom yourself if
  needed. For per-session data use `:session-context-fn #(atom initial-value)`
  and `core/session-context` on requests satisfying `core/SessionScoped`.
  See [application and session context](session.md). Request-local data
  is read via `core/request-meta`, `core/transport-meta`, and `core/client-spec`
  (`{:clientInfo ... :capabilities ... :protocolVersion ...}`).
- Under MCP 2026-07-28 handlers get client input by returning
  `core/input-required` (see [MRTR Continuations & Request State](mrtr.md));
  the server cannot send requests to the client.

## Dispatch and middleware

- Move `:sse-executor` from `http/ring-handler` or `legacy.server.http/create-session`
  and `:outbound-executor` from `ws/connect` or `ws-ring/ring-handler` to a
  single `:outbound-executor` on `server/create-server`. It controls
  [SSE and WebSocket writes](async.md#transport-level-async-options) and
  defaults to asynchronous execution. Pass `:outbound-executor nil` for
  inline writes, independently of handler dispatch.
- `:dispatch` (`mcp/dispatch`) holds a `json-rpc/Dispatch` record with separate
  `:legacy` and `:modern` tables instead of a plain map, and retains per-era
  middleware stacks so `server/assoc-method` applies them automatically. Build
  it with `server/make-dispatch`, change it with `server/assoc-method`.
- `json-rpc/with-middleware` takes an optional era argument (`:legacy` or
  `:modern`) to wrap only one table.
- Remove `rpc/wrap-executor` or `rpc/wrap-async` and `rpc/executor-submitter`
  from middleware. The server schedules ordinary handlers **before** dispatch
  middleware. Initialization notifications, cancellations, client replies,
  progress and roots changes run inline, including their middleware.
- Change custom dispatch handlers and middleware from `[context req-meta params]`
  to `[request params]`. Use `(:server request)` for the shared server and
  `(:transport-meta request)` for transport metadata. Call
  `(handler.common/exchange request params)` for the public `core/Request`
  interface. See [dispatch middleware](dispatch-and-middleware.md#dispatch-middleware).
  Application handler signatures and wire-shaped inputs and results are unchanged.

### Low-level JSON-RPC dispatch

The low-level `json-rpc` functions now take three arguments instead of
`[parsed table-or-handler target req-meta]`:

- `(rpc/handle-parsed request dispatch-table params)` resolves the method in
  the selected era's table and dispatches it.
- `(rpc/handle-resolved request resolved params)` takes the result of
  `rpc/resolve-method` directly.

The transport constructs the dispatch request and manages its cancellation
lifecycle. The request constructor is internal. To customize dispatch, use
[custom methods](dispatch-and-middleware.md#adding-custom-json-rpc-methods)
or [middleware](dispatch-and-middleware.md#dispatch-middleware). In middleware,
pass the supplied `request` and `params` to the wrapped handler.

## Request cancellation

`core/cancelled-future` completes with a
cancellation reason when the request is cancelled (the server supplies a
default if omitted), and remains uncompleted otherwise.

- It returns `nil` when cancellation is unavailable: out-of-band
  exchanges, notifications, and modern HTTP JSON responses when
  `:register-cancel` is not configured. Guard callers with `when-let` or
  `some->` (e.g. `(some-> (core/cancelled-future req) .isDone)`).
- Handlers receive a defensive `.copy()` of the server's future, so completing
  or cancelling it inside a handler does not affect the request.

## Serialization

- All JSON and non-JSON adapters implement the single
  `org.clojars.roklenarcic.mcp-server.serialization/Serializer` protocol
  (`serialize` / `deserialize`), throwing on parse failure. Built-in non-JSON
  serializers (`serialization.edn`, `serialization.fast-edn`,
  `serialization.nippy`) are rejected if accidentally passed as `:serde` to
  `server/create-server` or `harrel/validator`.
- Built-in JSON adapters now only keywordize simple ASCII identifier keys
  (`[A-Za-z_][A-Za-z0-9_-]*`) when decoding. Reverse-DNS `_meta` / extension
  keys (e.g. `"io.modelcontextprotocol/..."`, `"com.example/trace-id"`) and
  other non-identifier keys remain strings—read them with `get` or
  `core/meta-get` (and `core/request-meta` normalizes all top-level inbound
  `_meta` keys to strings).

## Namespaces

- Legacy-only code lives under `legacy` and `legacy.*`: `org.clojars.roklenarcic.mcp-server.legacy`
  holds `LegacyExchange` (`session-id`, `sampling`, `elicitation`, `elicitation-url`,
  `notify-elicitation-complete`, `list-roots`), `legacy-exchange?`, `session-ids`, `session-exchange`,
  `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers.
  `legacy.server.http` holds the HTTP session store (`Sessions`,
  `memory-sessions-store`, `get-session`, `all-sessions`, ...). `server.http`
  exports `ring-handler`, `legacy-request?`, `default-sse-keep-alive`, and
  `handle-common`. `legacy.server.sse` and
  `legacy.handler.*` hold internal legacy transport and handshake handlers.
- For background communication, replace `legacy/sessions` and `legacy/exchange`
  with `legacy/session-ids` and `(legacy/session-exchange server id)`. Save
  `(legacy/session-id request)` to reach a specific client later. Pass an
  exchange to `legacy/notify-elicitation-complete` instead of a session atom.
