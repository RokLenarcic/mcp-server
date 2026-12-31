# Release notes

## 1.0.107-beta1

- **[Legacy HTTP session ownership](doc/http.md#legacy-session-ownership):**
  `http/ring-handler` now accepts `:legacy-session-owner` to bind sessions to
  verified users. The in-memory store no longer logs session IDs.
- **[Breaking: tool input schemas](doc/tools.md#tool-schemas):** JVM and
  ClojureScript tools now default a missing root `type` to `"object"` and
  reject other explicit types or duplicate spellings of `type`.
- **[Legacy subscriptions](doc/subscriptions.md#legacy-resource-subscriptions):**
  `:max-subscription-uris` now limits distinct subscribed URIs per legacy
  session (default `1024`, `nil` for unlimited). New URIs at capacity get
  JSON-RPC `-32000`.
- **[Breaking: JSON Schema](doc/tools.md#tool-parameter-validation):** The
  built-in validators now support Draft 2020-12 only. Migrate older schemas
  to 2020-12 and call `(networknt/validator)` without an options map.
- **[Sampling](doc/legacy.md#sampling):** `legacy/sampling-message` supports
  multiple content blocks on MCP `2025-11-25` and `2026-07-28`. Tool options
  and tool-use history now require the client's `sampling.tools` capability.
  Tool calls must be followed by exactly one matching result per call in
  the next user message. Resources and resource links are accepted only
  inside tool results. Sampling messages and tool results accept scalars
  and ordered collections of mixed content, including in hand-written MRTR
  requests. Lazy message sequences in raw legacy requests are processed
  incrementally even for clients without `sampling.tools`.
  MCP `2025-06-18` accepts only single-block messages without tools.
- **[URL elicitation](doc/mrtr.md#client-capabilities):** `:mode :url` now
  requires the same `elicitation.url` capability as `:mode "url"`.
- **[Tool validation](doc/tools.md#tool-parameter-validation):** Arguments that
  fail schema validation now return a tool result with `:isError true` and a
  text explanation. The server reports up to 10 errors in a message of at
  most 4,096 UTF-16 code units. Malformed parameters still return JSON-RPC
  `-32602`.
- **Harrel memory use:** The Harrel adapter now builds child nodes and JSON
  Pointers on demand, reducing memory use for large arrays and long property
  names. If rendered paths exceed 4,194,304 UTF-16 code units in one validation,
  the call returns a tool error without running the handler.
- **[MRTR state](doc/mrtr.md):** EDN and fast-EDN serializers now reject
  keywords, symbols and literal tags that would read back differently, before
  issuing state.
- **[MRTR logging](doc/mrtr.md):** `clojure.tools.logging` macros now work
  after `mrtr/=>` and inside loops that suspend.
- **[HTTP routing](doc/http.md):** A stale `Mcp-Session-Id` header no longer
  routes modern requests to a legacy session.
- **[Resource listings](doc/resource-lookup.md):** Removing the last static
  resource or template now leaves an empty listing available to clients.
- **[WebMCP](doc/apps-cljs.md#webmcp):** `window.toolManager` now receives
  the disconnect signal and allowed ancestor origins on the tool descriptor.

## 1.0.99-beta1

- **[WebMCP support](doc/apps-cljs.md#webmcp):** Set `:webmcp? true` in
  `apps/connect!` to let browser agents discover and call your app's tools
  using the same handlers and input validation. For apps embedded across
  hosts, use `:webmcp-ancestor-origins ["*"]` to allow discovery under any
  embedding origin. Disconnecting unregisters the tools.

## 1.0.97-beta1

- **[Wire extensions](doc/handlers.md#wire-extensions):** `mcp-server` and
  `mcp-apps` now pass through content blocks with custom non-blank string
  types. The server also preserves extension fields on `serverInfo`, resource
  listing pages, and `input_required` results and requests.
- **Custom MRTR methods:** `core/input-required` accepts plain request maps
  or `InputRequest` records. Use records with `mrtr/=>`. The server checks
  capabilities for standard methods; handlers check support for custom ones.
- **Message validation:** Prompts and sampling now reject invalid message
  content instead of turning collections into text. Wrap a custom block that
  has both `:role` and `:content` with `(core/message :user block)`.

## 1.0.95-beta1

- **MCP Apps:** `apps/send-message!` sends a user message that can start a
  model turn. `apps/update-model-context!` replaces the app's context for
  future turns without starting one. Both wait for the connection and support
  cancellation on disconnect. [See the examples](doc/apps-cljs.md#sending-messages-and-updating-model-context).
- **Clojure editor support:** Cursive can now show documentation and parameter
  hints for 25 functions re-exported by `server` and `core`, including
  `server/tool` and `core/text-content`.

## 1.0.91-beta1

This first 1.0 beta introduces a **breaking Clojure API change** from
[0.3.61](https://github.com/RokLenarcic/mcp-server/tree/v0.3.61#readme).
Existing MCP `2025-11-25` and `2025-06-18` clients can still connect.

### What's new

- Serve stateless MCP `2026-07-28` requests and session-based `2025` clients
  from the same server over stdio, Streamable HTTP, or the optional
  [WebSocket transport](doc/websocket.md) (beta).
- Pause and resume [multi-step tools](doc/mrtr.md) with `mrtr/=>`. Keep
  request state in a store or carry it in a signed or encrypted token.
- Use [subscriptions](doc/subscriptions.md) to deliver list changes and
  per-resource updates. Configure admission and delivery per client.
- Build interactive tool UIs with the new [ClojureScript `mcp-apps`
  library](doc/apps-cljs.md). Use `1.0.91-beta1` for both artifacts when they
  share a classpath.

### Upgrading from 0.3.61

- Replace `server/make-session` with `server/create-server`. Handlers take
  `[request params]`, and MCP data maps use wire keys such as `:inputSchema`.
- Review shared mutable state: [handlers run concurrently by default](doc/async.md),
  including on stdio. Set `:executor nil` for inline handlers and
  `:outbound-executor nil` for inline SSE and WebSocket writes.
- Check duration options. Most now use whole seconds; `:cleanup-interval-ms`
  and cache TTLs still use milliseconds.

See the [migration guide](doc/version-migration.md) for API replacements
and the [quick start](README.md#quick-start) for a runnable server.
