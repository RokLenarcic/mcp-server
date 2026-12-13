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

- `server/make-session` is replaced by `(server/create-server opts)` taking a
  single options map with plain `:kebab-case` keys (also exported as documented
  Vars in `org.clojars.roklenarcic.mcp-server`), separating `:state` into its
  own atom exposed via `core/state` / `server/state`. Use `server/configure!`
  for runtime option updates (`server/set-page-size` and
  `server/set-params-validator` are removed). `server/server-info-ext` is
  merged into `server/server-info`.
- `server/cold-handler`, `server/warm-handler`, and global `server/warm-up!`
  are replaced by per-server `(server/lazy-handler target & [{:keys [warm?]}])`
  (default `:warm? true`).
- `core/invalid-request`, `core/invalid-params`, and `core/internal-error`
  now take `([message] [message data])` (matching `core/header-mismatch`,
  `core/->JSONRPCError`, and `ex-info`) instead of `([data] [data message])`.
- `legacy/sampling-request` and `legacy/model-preferences` emit wire camelCase
  keys (`:modelPreferences`, `:intelligencePriority`, `:speedPriority`,
  `:systemPrompt`, `:maxTokens`), and raw wire sampling maps work unchanged.
- `core/request-meta` normalizes top-level keys of inbound `params._meta` to
  strings (leaving nested values untouched), and `core/meta-get` provides a
  public accessor for string/keyword lookup on metadata and wire maps.
- `server/notify-tools-list-changed`, `server/notify-prompts-list-changed`,
  and `server/notify-resources-list-changed` are consolidated into
  `(server/notify-list-changed server kind & [opts])` (`kind` in
  `#{:tools :prompts :resources}`), supporting both protocol eras uniformly.
- `server/add-async-to-dispatch` requires an explicit `Executor` (1-arity removed).
- All transport, server, and `request-state/memory-store` limit/buffer/interval
  options follow one rule: omitted = library default, `nil` =
  disabled/unlimited, positive int = active bound (`0` throws; use
  `:subscriptions? false` to disable modern subscriptions).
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

## ClojureScript `mcp-apps`

- `apps/start-page-app!` and `apps/start-connection!` are removed; **`apps/connect!`**
  is now the single entry point for both default iframe `PostMessageTransport`
  and custom `:transport`, returning a derefable `AppHandle` (`@app`,
  `(:app handle)`, `(:connection-promise handle)`).
- `:on-connection-state` and `pagehide`/`pageshow` bfcache suspend/reconnect
  machinery are removed in favor of a single, strictly forward-only lifecycle
  in `@app` and `:on-state-change` (`:stage` progresses `:connecting` ->
  `:waiting-for-input` -> `:inputs-finalized` -> `:completed` / `:cancelled`,
  or `:failed` with `:error`, plus `:connected?`).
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
- `core/context` is renamed to `core/server`. It returns the server atom for MCP
  operations (the live per-client session atom on legacy HTTP and WebSocket).
  Use `core/state` for the separate application state atom. Request-local data
  is read via `core/request-meta`, `core/transport-meta`, and `core/client-spec`
  (`{:clientInfo ... :capabilities ... :protocolVersion ...}`).
- Under MCP 2026-07-28 handlers get client input by returning
  `core/input-required` (see [MRTR Continuations & Request State](mrtr.md));
  the server cannot send requests to the client.

## Dispatch and middleware

- `:dispatch` (`mcp/dispatch`) holds a `json-rpc/Dispatch` record with separate
  `:legacy` and `:modern` tables instead of a plain map, and retains per-era
  middleware stacks so `server/assoc-method` applies them automatically. Build
  it with `server/make-dispatch`, change it with `server/assoc-method`.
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
  holds `LegacyExchange` (`sampling`, `elicitation`, `elicitation-url`, `list-roots`),
  `legacy-exchange?`, `exchange`, `notify-elicitation-complete`,
  `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers.
  `legacy.server.http` holds the HTTP session store (`Sessions`,
  `memory-sessions-store`, `get-session`, `all-sessions`, ...); `server.http`
  only exports `ring-handler` and `legacy-request?`. `legacy.server.sse` and
  `legacy.handler.*` hold internal legacy transport and handshake handlers.
