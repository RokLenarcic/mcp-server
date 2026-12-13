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
`server/icon`, `server/server-info-ext`, `core/resource-desc`,
`core/text-content`, `core/tool-result`, `core/prompt-result`,
`core/resource-result`, `core/completion-result`, ...) return plain wire-shaped
maps. Data received from
the client (client info and
capabilities, roots, sampling and elicitation results, `core/input-responses`,
progress notifications, request `:_meta`) is returned exactly as sent. Application
payloads (arguments, structured content, JSON Schema, `:_meta`) are never
rewritten.

Changes from the previous release:

- `server/make-session` is renamed to `server/create-server`, and
  `http/ring-handler` is now `([server] [server opts])` with `:legacy-sessions`
  inside `opts` (defaulting to an in-memory store when legacy versions are
  enabled, or `nil` when modern-only).
- Static resources are built into `server` (`server/resource-spec`,
  `server/add-resource`, `server/remove-resource`); the `resource.lookup`
  namespace has been removed.
- Custom resource providers use composable protocols in `resources`:
  `Resources` (`read-resource`), optional `ResourceListing` (`list-resources`,
  `supports-list-changed?`), optional `ResourceSubscriptions`
  (`supports-subscriptions?`, `filter-subscriptions`), and optional
  `legacy/LegacyResourceSubscriptions` (`subscribe`, `unsubscribe`,
  `subscribed?`), installed via `(server/set-resources-provider server provider)`.
- All application handlers (tools, prompts, static resources, and both specific
  and default completions) use a uniform 2-arity `(fn [request params] ...)`
  signature.
- Resource providers no longer camelCase resource descriptions or resource
  templates. Hand-built maps must use `:mimeType`, `:uriTemplate`, etc.;
  `core/resource-desc`, `server/resource-spec`, and `server/resource-template`
  already do.
- Resource provider pagination envelopes use `:nextCursor`.
- `server/tool-annotations` builds tool annotation maps from kebab-case options.

## Protocol eras

- Requests are served under the legacy (2025-11-25, 2025-06-18) or modern
  (2026-07-28) era; see [Eras](../README.md#eras).
  Handlers in both eras receive a unified `core/Request`. Legacy exchanges
  additionally implement `legacy/LegacyExchange` (`org.clojars.roklenarcic.mcp-server.legacy`);
  use `legacy/legacy-exchange?` when branching for legacy server-to-client RPC.
- `core/context` returns the context atom (the shared server context atom under
  2026-07-28, or the per-client session atom under legacy). Request-local data
  is read via `core/request-meta`, `core/transport-meta`, and `core/client-spec`
  (`{:clientInfo ... :capabilities ... :protocolVersion ...}`).
- Under MCP 2026-07-28 handlers get client input by returning
  `core/input-required` (see [Multi Round-Trip Requests](../README.md#multi-round-trip-requests));
  the server cannot send requests to the client.

## Dispatch and middleware

- `mcp/dispatch-table` holds a `json-rpc/Dispatch` record with separate
  `:legacy` and `:modern` tables instead of a plain map. Build it with
  `server/make-dispatch`, change it with `server/assoc-method`.
- `json-rpc/with-middleware` takes an optional era argument (`:legacy` or
  `:modern`) to wrap only one table.
- Dispatch handlers receive `(context req-meta params)`; `params`, results and
  `req-meta` stay wire-shaped.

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

- JSON adapters implement both `json-rpc/JSONSerialization`
  (`json-serialize`/`json-deserialize`) and the generic
  `serialization/Serialization` protocol. Custom JSON serializers need only
  `JSONSerialization`; `serialization/Serialization` is used for request state
  and other non-JSON-RPC payloads.
- Built-in JSON adapters now only keywordize simple ASCII identifier keys
  (`[A-Za-z_][A-Za-z0-9_-]*`) when decoding. Reverse-DNS `_meta` / extension
  keys (e.g. `"io.modelcontextprotocol/..."`, `"com.example/trace-id"`) and
  other non-identifier keys remain strings—read them with `get` (or
  `era/meta-get` for reserved MCP metadata keys).

## Namespaces

- Legacy-only code lives under `legacy` and `legacy.*`: `org.clojars.roklenarcic.mcp-server.legacy`
  holds `LegacyExchange` (`sampling`, `elicitation`, `elicitation-url`, `list-roots`),
  `legacy-exchange?`, `exchange`, `notify-elicitation-complete`,
  `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers.
  `legacy.server.http` holds the HTTP session store (`Sessions`,
  `memory-sessions-store`, `get-session`, `all-sessions`, ...); `server.http`
  only exports `ring-handler` and `legacy-request?`. `legacy.server.sse` and
  `legacy.handler.*` hold internal legacy transport and handshake handlers.
