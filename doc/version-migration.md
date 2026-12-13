# Version Migration Guide

This guide covers breaking Clojure API changes in version 1.0 compared with
previous versions.

## Key naming

**Functions take idiomatic kebab-case arguments. MCP data maps use the
protocol's own field names, unconverted, in both directions.**

```clojure
;; Function arguments: kebab-case
(server/tool "lookup" "Lookup" schema handler
             :output-schema out-schema
             :annotations (server/tool-annotations :read-only-hint true))
(core/resource-desc "file:///a.txt" "a" "A" "text/plain" nil :title "A")

;; Data maps: MCP field names, exactly as on the wire
{:name "lookup" :inputSchema schema :outputSchema out-schema
 :annotations {:readOnlyHint true}}
(:stopReason sampling-result)
(get-in (modern/client-spec request) [:capabilities :roots :listChanged])
```

Constructors (`server/tool`, `server/icon`, `server/server-info-ext`,
`core/resource-desc`, `server/add-resource-template`, `core/text-content`,
`core/tool-result`, `core/prompt-result`, `core/resource-result`,
`core/completion-result`, ...) return plain wire-shaped maps. Data received from
the client (client info and
capabilities, roots, sampling and elicitation results, `modern/input-responses`,
progress notifications, request `:_meta`) is returned exactly as sent. Application
payloads (arguments, structured content, JSON Schema, `:_meta`) are never
rewritten.

Changes from the previous release:

- Resource providers and `resource.lookup` no longer camelCase resource
  descriptions or resource templates. Hand-built maps must use `:mimeType`,
  `:uriTemplate`, etc.; `core/resource-desc` and `server/add-resource-template`
  already do.
- Resource provider pagination envelopes use `:nextCursor`.
- `server/tool-annotations` builds tool annotation maps from kebab-case options.

## Protocol eras

- Requests are served under the legacy (2025-11-25, 2025-06-18) or modern
  (2026-07-28) era; see [Eras](../README.md#eras).
  Legacy handlers receive a `core/RequestExchange`, modern handlers a
  `modern/Request`. Use `core/legacy-exchange?` to support both.
- `modern/context` returns the server context atom shared by all modern
  requests. Request-local data is read via `modern/request-meta`,
  `modern/transport-meta` and `modern/client-spec`.
- Under the modern era handlers get client input by returning
  `modern/input-required` (see [Multi Round-Trip Requests](../README.md#multi-round-trip-requests));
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

`core/req-cancelled-future` and `modern/req-cancelled-future` complete with a
cancellation reason when the request is cancelled (the server supplies a
default if omitted), and remain uncompleted otherwise.

- They now return `nil` when cancellation is unavailable: out-of-band
  exchanges, notifications, and modern HTTP JSON responses when
  `:register-cancel` is not configured. Guard callers with `when-let` or
  `some->` (e.g. `(some-> (modern/req-cancelled-future req) .isDone)`).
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

- Legacy-only code moved under `legacy.*`: `server.sse` is now
  `legacy.server.sse`; the initialize handshake, client requests (roots,
  sampling, elicitation) and logging now live in `legacy.handler.*`.
  `handler.init` was removed and `handler.common` no longer re-exports content
  conversion or client request functions.
- `server.http` keeps `ring-handler` and re-exports the session store functions
  (`memory-sessions-store`, `get-session`, ...) from `legacy.server.http`.
