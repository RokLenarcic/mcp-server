# Release notes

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
