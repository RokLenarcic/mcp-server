# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

This is a Clojure library for building MCP (Model Context Protocol) servers. It provides a flexible, lightweight framework that allows developers to choose their own JSON parsers, web servers, and async patterns rather than forcing specific technology choices.

## Key Architecture

The library follows a layered architecture:

- **Shared schema protocol** (src/shared/org/clojars/roklenarcic/mcp_schema.cljc) - Portable `SchemaValidator` protocol (`-prepare [validator schema]`, `-validate [validator prepared-schema data]`) shared by JVM and CLJS
- **Shared content & result builders** (src/shared/org/clojars/roklenarcic/mcp_content.cljc) - Plain wire-map constructors for MCP content blocks, resources, messages, and results shared by JVM and CLJS
- **Main API** (src/main/org/clojars/roklenarcic/mcp_server/core.clj) - Primary public API with unified `Request` protocol, MRTR (`input-required`), error helpers, and content/result helpers (aliasing `mcp-content`)
- **Legacy API** (src/main/org/clojars/roklenarcic/mcp_server/legacy.clj) - Legacy (2025-11-25 and earlier) `LegacyExchange` server-to-client RPC (`sampling`, `elicitation`, `elicitation-url`, `list-roots`), `legacy-exchange?`, `exchange`, `notify-elicitation-complete`, `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers
- **Server management** (src/main/org/clojars/roklenarcic/mcp_server/server.clj) - Server context creation (`create-server` options map), runtime config updates (`configure!`), user state accessor (`state`), spec builders (`server-info`, `tool`, `prompt`, `prompt-arg`, `resource-spec`, `resource-template`, `completion`), handler registration (`add-*`/`remove-*`, `set-resources-provider`, `set-completion-handler`), and server lifecycle
- **Resource provider protocols** (src/main/org/clojars/roklenarcic/mcp_server/resources.clj) - Composable protocols for custom dynamic resource providers: `Resources` (`read-resource`), optional `ResourceListing` (`list-resources`, `supports-list-changed?`), and optional `ResourceSubscriptions` (`supports-subscriptions?`, `filter-subscriptions`); optional legacy per-session hooks live in `legacy/LegacyResourceSubscriptions`
- **Lazy handlers** (src/main/org/clojars/roklenarcic/mcp_server/server/lazy.clj) - `lazy-handler` (aliased in `server`) to defer namespace loading/handler construction past startup and warm registered handlers per server on a background daemon thread when its transport starts
- **Tool spec builders** (src/shared/org/clojars/roklenarcic/mcp_tools.cljc) - Tool specs, annotations, and JSON Schema maps shared by JVM and CLJS
- **JSON-RPC layer** (src/main/org/clojars/roklenarcic/mcp_server/json_rpc.clj) - JSON-RPC protocol implementation
- **Transport layer** (src/main/org/clojars/roklenarcic/mcp_server/server/) - HTTP, SSE, stream-based, and WebSocket (`server.websocket` container-agnostic engine + `server.websocket.ring` Ring 1.11+ adapter) transports
- **Handlers** (src/main/org/clojars/roklenarcic/mcp_server/handler/) - Built-in handlers for MCP operations
- **Serialization & JSON implementations** (src/main/org/clojars/roklenarcic/mcp_server/serialization.clj, `json/`, `serialization/`) - Single `serialization/Serializer` protocol (`serialize`, `deserialize`, throwing on parse failure) implemented by all `json/*` adapters and non-JSON state serializers (`edn`, `fast-edn`, `nippy`, tagged with `::ser/format` so non-JSON codecs are rejected as wire `:serde`)
- **Request state** (src/main/org/clojars/roklenarcic/mcp_server/request_state.clj) - MRTR `StateProvider` (`emit-state`, `recall-state`, `serialized?`) providers: HMAC, Ed25519 (2-arity `:auto`/`KeyPair`/ring), AES-GCM (all defaulting single-key/auto mode to rotatable `"default"` `kid`), and KV store
- **MRTR continuations** (src/main/org/clojars/roklenarcic/mcp_server/mrtr.clj) - Public `defn`, unified map-in/map-out `=>` (late-binding direct global Var reads across suspensions), options-map `handler` (`{:provider ... :additional-binding ... :check-portable? ...}`, defaulting `:check-portable?` to `request-state/serialized?`), `current-request`, and `with-request`; the CPS transformation (shared join steps for branches, trampolined loops, form-level lifting of callbacks with analyzer-computed captures) lives in `mrtr/compiler.clj`, which loads on macro expansion and uses `org.clojure/tools.analyzer.jvm`. Compiled functions use `mrtr/analysis.clj` at runtime. Unsupported callback/try/thread-bound scopes and recur-to-function after a suspension fail compilation. State providers handle token storage/encoding and operation/application binding checks. Tests in `mrtr_test.clj` drive flows through `mrtr/handler` with several providers.
- **Legacy era** (src/main/org/clojars/roklenarcic/mcp_server/legacy/) - Code only used by legacy (initialize handshake, 2025-11-25 and earlier) protocol versions: init, session logging, server-to-client requests, resource subscribe, session-based HTTP/SSE transport

## Protocol Eras

Two eras are served side by side:
- **Legacy** (2025-06-18, 2025-11-25): `initialize` handshake, long-lived session atom, server-to-client requests.
- **Modern** (2026-07-28): stateless, every request carries version/client capabilities/client info in `params._meta`.

The only era branching is at dispatch: `:dispatch` is a `json-rpc/Dispatch` record with `:legacy` and `:modern` tables (built by `legacy.handler.dispatch/legacy-table` and `handler.modern/modern-table` from the shared handlers in `server/shared-functions`), retaining per-era middleware stacks so `server/assoc-method` applies them automatically. Transports decide the era per message (`server.streams/modern?`, `server.http/legacy-request?`) and pick the table with `rpc/dispatch-for`.

Shared handlers stay era neutral: they create requests via `handler.common/exchange` and call user handlers via `handler.common/invoke`; era middleware puts the request constructor under `::mcp/exchange-fn` into req-meta (absent = legacy). `common/invoke` constructs the request, calls the application callback, and rejects input-required results when the request is a legacy exchange, including asynchronous results. Dispatch receives a context atom in both eras: the shared server atom for modern, the client session atom for legacy HTTP. Cancellation is transport-owned and passed uniformly via `::mcp/cancelled-future` in `req-meta` (absent/`nil` when unavailable): stdio (`server.streams`) and legacy HTTP (`legacy.server.http` via `StreamableSession`) track in-flight wire IDs in a per-connection/per-session `server.cancel` tracker and supply `::mcp/cancel-request` on `notifications/cancelled`; modern HTTP manages a per-request future directly on its response stream/disconnect callback. Both eras implement `core/Request`, exposing `core/server`, `core/state`, `core/transport-meta`, `core/request-meta`, `core/client-spec`, `core/protocol-version`, `core/notification-sender`, `core/report-progress`, `core/cancelled-future`, `core/log-msg`, `core/input-responses`, and `core/request-state`.

User handlers always receive a `core/Request` for era-neutral operations. Legacy exchanges additionally implement `legacy/LegacyExchange` (server-to-client requests: `sampling`, `elicitation`, `elicitation-url`, `list-roots`), while modern requests use MRTR via `core/input-required`. Handlers calling legacy client RPC branch on `legacy/legacy-exchange?`. There is no legacy MRTR emulation: legacy handlers returning `input-required` get an internal error. Progress reporting is implemented by each era's request object: legacy uses `legacy.handler.client/notify-progress`, modern uses its captured request-local sender.

## Server Context Architecture

Server contexts are mutable library-owned maps stored in atoms created by `server/create-server` (taking an options map whose keys are plain `:kebab-case` keywords, also exported as documented Vars in `org.clojars.roklenarcic.mcp-server`). Modern requests share this atom directly; legacy HTTP and WebSocket sessions copy it into per-client session atoms at initialization. Server contexts contain:
- Plain config keys: `:server-info`, `:serde`, `:dispatch`, `:handlers`, `:state` (a separate user-owned application state atom), `:supported-versions`, `:page-size`, `:params-validator`, `:subscriptions?`, `:max-subscription-listeners`, `:max-subscription-uris`, `:on-subscribe`, `:can-receive-event?`, `:auto-notify-list-changes?`, `:max-content-stream-bytes`, `:expose-error-messages?`
- Internal runtime keys: `::mcp/subscriptions` registry, `::mcp/warmup` per-server lazy warmup state, `::mcp/shared-state?`, and transport/legacy-session plumbing

Use `server/configure!` to update server options at runtime, `core/state` / `server/state` to access user application state, and `core/server` for MCP server operations (`server/add-*`, `server/subscription-listeners`, etc.). Maps passed as `:state` are wrapped in an atom and cloned per legacy client session; user-supplied atoms are shared as-is.

Each modern HTTP subscription has its own SSE response. The registry manages
stream lifetime, list-change filters, and per-URI resource update matching.
Custom providers implementing `resources/ResourceSubscriptions` can filter or
reject requested resource URIs during `subscriptions/listen` via
`filter-subscriptions` (in addition to `mcp/on-subscribe`).

## Development Commands

### Testing
```bash
# Run all tests
clj -M:test -m cognitect.test-runner

# Run tests for a specific namespace
clj -M:test -m cognitect.test-runner -n org.clojars.roklenarcic.mcp-server.core-test

# Run a specific test function
clj -M:test -m cognitect.test-runner -v org.clojars.roklenarcic.mcp-server.core-test/request-exchange-test

# Tests are located in test/ directory
# Uses test-check for property-based testing
# Uses matcher-combinators for test assertions

# ClojureScript MCP Apps helpers (src/apps), tested separately
npm run test:apps
```

### Building
The build system uses tools.build:
```bash
clojure -T:build test       # run the JVM test suite
clojure -T:build jar        # build the JVM server JAR
clojure -T:build apps-jar   # build the CLJS Apps source JAR
npm ci                      # install the Apps test dependencies
clojure -T:build ci         # run JVM and Apps tests, then build both JARs
```

The artifacts share a version. Use `install` / `apps-install` for local Maven
installation or `deploy` / `apps-deploy` to publish the built JARs to Clojars.

### Examples
```bash
clojure -X:examples :tool weather  # stdio
clojure -X:examples :tool legacy   # HTTP on port 5556
clojure -X:examples :tool modern   # HTTP on port 5557
clojure -X:examples :tool mrtr     # HTTP on port 5558
clojure -X:examples :tool apps     # stdio; build the melody UI first (see examples/example/apps.clj)
```

See [examples/README.md](examples/README.md) for client walkthroughs.

## Key Namespaces

- `org.clojars.roklenarcic.mcp-server.core` - Primary API: unified `Request` protocol, MRTR (`input-required`), errors, and plain wire-map content/result constructors
- `org.clojars.roklenarcic.mcp-server.legacy` - Legacy 2025-* `LegacyExchange` RPC, `legacy-exchange?`, `exchange`, `notify-elicitation-complete`, `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers
- `org.clojars.roklenarcic.mcp-server.server` - Server lifecycle and session management
- `org.clojars.roklenarcic.mcp-server.json-rpc` - JSON-RPC protocol implementation
- `org.clojars.roklenarcic.mcp-server.apps` - MCP Apps helpers; the browser-side ClojureScript counterpart is in `src/apps` (tested in `test-apps`)
- `org.clojars.roklenarcic.mcp-server.handler.*` - Built-in handlers for different MCP operations

## Development Notes

- The library uses pluggable JSON serialization - supports Charred, Cheshire, Jsonista, Babashka JSON, and clj-data
- Handlers can return plain values or CompletableFuture instances for async operations
- Middleware pattern is used for customizing the RPC dispatch table
- Error handling uses JSON-RPC error objects with specific error codes
- The library uses clojure.tools.logging for internal logging
- Session modifications (adding/removing tools, prompts, etc.) automatically notify clients
- Cancellation is handled via `core/cancelled-future` which returns a CompletableFuture that completes with the cancellation reason

## Common Patterns

- Function arguments are kebab-case; MCP data maps use protocol field names
  (camelCase) unconverted in both directions. There is no key conversion layer.

- Use `server/create-server` to create server context atoms
- Register tools, prompts, static resources, resource templates, and completions using spec builders (`server/tool`, `server/prompt`, `server/prompt-arg`, `server/resource-spec`, `server/resource-template`, `server/completion`) and `server/add-*`
- All application handlers share the uniform 2-arity signature `(fn [request params] ...)`
- Handlers receive a `core/Request` parameter (which also implements `legacy/LegacyExchange` under legacy sessions)
- Content objects are created using helper functions in the core namespace
- Built-in static resources work out of the box via `server/add-resource`; custom dynamic backends implement composable protocols in `resources` (`Resources`, optional `ResourceListing`, optional `ResourceSubscriptions`) and `legacy/LegacyResourceSubscriptions` via `server/set-resources-provider`

## Authentication

HTTP authentication is supplied by application Ring middleware. Attach verified
identity to the Ring request map for dispatch middleware and handlers to read;
handlers access it through `core/transport-meta`. Modern HTTP shares its
server context across clients, so request-specific identity belongs in transport
metadata.
