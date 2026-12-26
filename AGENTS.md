# MCP Server

## **IMPORTANT**

To speed up development you **MUST** use a REPL, if one is not available, request that it is started!

If you cannot connect to MCP Server clojure-mcp notify the user.

## Formatting

Run `bb cljfmt fix` after editing Clojure or EDN files, then use
`bb cljfmt check` to verify formatting before finishing.

The task formats staged, unstaged, and untracked `.clj`, `.cljs`, `.cljc`, and
`.edn` files. It requires Babashka and the `cljfmt` CLI on PATH.

## Project Overview

This is a Clojure library for building MCP (Model Context Protocol) servers. It provides a flexible, lightweight framework that allows developers to choose their own JSON parsers, web servers, and async patterns rather than forcing specific technology choices.

## Key Architecture

The library follows a layered architecture:

- **Shared schema protocol** (src/shared/org/clojars/roklenarcic/mcp_schema.cljc) - Portable `SchemaValidator` protocol (`-prepare [validator schema]`, `-validate [validator prepared-schema data]`) shared by JVM and CLJS
- **Shared content & result builders** (src/shared/org/clojars/roklenarcic/mcp_content.cljc) - Plain wire-map constructors for MCP content blocks, resources, messages, and results shared by JVM and CLJS
- **Main API** (src/main/org/clojars/roklenarcic/mcp_server/core.clj) - Primary public API with unified `Request` protocol, MRTR (`input-required`), error helpers, and content/result helpers (aliasing `mcp-content`)
- **Legacy API** (src/main/org/clojars/roklenarcic/mcp_server/legacy.clj) - Legacy (2025-11-25 and earlier) `LegacyExchange` (`session-id`, `sampling`, `elicitation`, `elicitation-url`, `notify-elicitation-complete`, `list-roots`), `legacy-exchange?`, `session-ids`, `session-exchange`, `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers
- **Server management** (src/main/org/clojars/roklenarcic/mcp_server/server.clj) - Server creation (`create-server` options map), runtime config updates (`configure!`), user context accessor (`context`), spec builders (`server-info`, `tool`, `prompt`, `prompt-arg`, `resource-spec`, `resource-template`, `completion`), handler registration (`add-*`/`remove-*`, `set-resources-provider`, `set-completion-handler`), and server lifecycle
- **Resource provider protocols** (src/main/org/clojars/roklenarcic/mcp_server/resources.clj) - Composable protocols for custom dynamic resource providers: `Resources` (`read-resource`), optional `ResourceListing` (`list-resources`, `supports-list-changed?`), and optional `ResourceSubscriptions` (`supports-subscriptions?`, `filter-subscriptions`); optional legacy per-session hooks live in `legacy/LegacyResourceSubscriptions`
- **Lazy handlers** (src/main/org/clojars/roklenarcic/mcp_server/server/lazy.clj) - `server/lazy-handler` defers namespace loading/handler construction until first use or explicit `server/warmup!`. Warmup runs synchronously over a snapshot of the server's registrations, skipping `:warm? false`.
- **Tool spec builders** (src/shared/org/clojars/roklenarcic/mcp_tools.cljc) - Tool specs, annotations, and JSON Schema maps shared by JVM and CLJS
- **JSON-RPC layer** (src/main/org/clojars/roklenarcic/mcp_server/json_rpc.clj) - JSON-RPC protocol implementation
- **Transport layer** (src/main/org/clojars/roklenarcic/mcp_server/server/) - HTTP, SSE, stream-based, and WebSocket (`server.websocket` container-agnostic engine + `server.websocket.ring` Ring 1.11+ adapter) transports
- **Handlers** (src/main/org/clojars/roklenarcic/mcp_server/handler/) - Built-in handlers for MCP operations
- **Serialization & JSON implementations** (src/main/org/clojars/roklenarcic/mcp_server/serialization.clj, `json/`, `serialization/`) - Single `serialization/Serializer` protocol (`serialize`, `deserialize`, throwing on parse failure) implemented by all `json/*` adapters and non-JSON state serializers (`edn`, `fast-edn`, `nippy`, tagged with `::ser/format` so non-JSON codecs are rejected as wire `:serde`)
- **Request state** (src/main/org/clojars/roklenarcic/mcp_server/request_state.clj) - MRTR `StateProvider` (`emit-state`, `recall-state`) providers: HMAC, Ed25519 (2-arity `:auto`/`KeyPair`/ring), AES-GCM (all defaulting single-key/auto mode to rotatable `"default"` `kid`), and KV store
- **MRTR continuations** (src/main/org/clojars/roklenarcic/mcp_server/mrtr.clj) - Public `defn`, unified map-in/map-out `=>` (late-binding direct global Var reads across suspensions), and options-map `handler` (`{:provider ... :additional-binding ...}`). The first parameter of each arity is the active request, passed separately to every step and excluded from captures. The CPS transformation (shared join steps for branches, trampolined loops, form-level lifting of callbacks with analyzer-computed captures) lives in `mrtr/compiler.clj`, which loads on macro expansion and uses `org.clojure/tools.analyzer.jvm`. Compiled functions use `mrtr/analysis.clj` at runtime. Unsupported callback/try/thread-bound scopes and recur-to-function after a suspension fail compilation. State providers handle token storage/encoding and operation/application binding checks. Applications choose a provider and serializer that can round-trip their captures. Tests in `mrtr_test.clj` drive flows through `mrtr/handler` with several providers.
- **Legacy era** (src/main/org/clojars/roklenarcic/mcp_server/legacy/) - Code only used by legacy (initialize handshake, 2025-11-25 and earlier) protocol versions: init, session logging, server-to-client requests, resource subscribe, session-based HTTP/SSE transport

## Protocol Eras

Two eras are served side by side:
- **Legacy** (2025-06-18, 2025-11-25): `initialize` handshake, long-lived session atom, server-to-client requests.
- **Modern** (2026-07-28): stateless, every request carries version/client capabilities/client info in `params._meta`.

Legacy sessions negotiate their protocol version once, during `initialize`.
Changing `:supported-versions` via `server/configure!` affects new handshakes.
Do not revalidate the stored version on each request or close existing sessions
when one legacy version is removed. Transports still reject legacy requests
when all legacy versions are disabled, and HTTP checks explicit version headers
against the current configuration.

The only era branching is at dispatch: `:dispatch` is a `json-rpc/Dispatch` record with `:legacy` and `:modern` tables (built by `legacy.handler.dispatch/legacy-table` and `handler.modern/modern-table` from the shared handlers in `server/shared-functions`), retaining per-era middleware stacks so `server/assoc-method` applies them automatically. Transports decide the era per message (`server.streams/modern?`, `server.http/legacy-request?`) and pick the table with `rpc/dispatch-for`.

Dispatch handlers and middleware take `[request params]`. `server.request/Request` is an immutable internal record, with `:server`, `:session` (legacy only), `:id`, `:method`, `:item-type` and `:transport-meta`. Keep wire params separate. Shared handlers read the definition via `@(:server request)` and use `handler.common/exchange` with the two dispatch arguments to construct a reified application view. `handler.common/invoke` calls the application callback with that view and rejects input-required results on legacy requests, including asynchronous results.

Immutable dispatch request versions share one `:lifecycle` atom (nil when untracked). Its atomic state decides cancellation versus completion. Use `cancel/stop-processing?` for work and response checks, `cancel/cancellation-claimed?` for error logging and `cancel/on-cancel!` for cleanup. The request captures the original `:signal` for delayed view construction. Application-facing `core/cancelled-future` returns a lazy defensive copy, signalled after cleanup and transport reply completion. Stdio and WebSocket index lifecycles by wire ID per connection, legacy HTTP per session. These transports supply `::mcp/cancel-request` on `notifications/cancelled`. Modern HTTP uses a standalone lifecycle per cancellable request.

WebSocket and SSE attach a live transport predicate with `cancel/observe-transport!`. A closed mailbox or detached legacy POST can stop processing before writer cleanup claims cancellation. The predicate is advisory and does not change the request outcome. Stdio deliberately omits it: EOF closes the subscription mailbox but drains ordinary requests.

On stdio and WebSocket, `initialize` is deliberately untracked and
`notifications/initialized` has no request ID. Cancellation follows ordinary era
routing so it still runs dispatch middleware and custom handlers. Its legacy
entry skips the initialization check: a WebSocket cancellation can overtake
the queued handshake acknowledgment, and a modern request can already be in
flight while the legacy handshake is pending.

User handlers always receive a `core/Request` for era-neutral operations. Legacy exchanges additionally implement `legacy/LegacyExchange` (server-to-client requests: `sampling`, `elicitation`, `elicitation-url`, `list-roots`), while modern requests use MRTR via `core/input-required`. Handlers calling legacy client RPC branch on `legacy/legacy-exchange?`. There is no legacy MRTR emulation: legacy handlers returning `input-required` get an internal error. Progress reporting is implemented by each era's request object: legacy uses `legacy.handler.client/notify-progress`, modern uses its captured request-local sender.

## Server Context Architecture

`server/create-server` returns a `server.runtime/Server`. Its `:definition` atom holds configuration and handlers. `@server` returns that definition. `:subscriptions` and `:sessions` (initialized legacy sessions keyed by ID) are server-owned runtime components. One definition watch notifies subscribed modern listeners and initialized legacy sessions. Use `server/configure!` and registration functions to update the shared server.

`core/server` returns that same server across all transports. `core/context` / `server/context` return the supplied `:context` as-is. Legacy session atoms reference the server via `::mcp/server`, with separate handshake, logging, roots and subscription state. Legacy exchanges implement `core/SessionScoped`; `core/session-context` returns the value produced once by `:session-context-fn` at initialization. Request/connection metadata belongs in `core/transport-meta`. Each `streams/run` owns its own connection and removes only its listeners on EOF.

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
# Uses matcher-combinators for test assertions

# ClojureScript MCP Apps helpers (src/apps), tested separately
npm run test:apps
```

### Building
This project does not use CI workflows of any kind. Run tests and build checks
locally using tools.build and npm. The `ci` target is a local aggregate command.

```bash
clojure -T:build test       # run the JVM test suite
clojure -T:build native-test # build and smoke-test native stdio (requires GraalVM with native-image)
clojure -T:build jar        # build the JVM server JAR
clojure -T:build apps-jar   # build the CLJS Apps source JAR
npm ci                                            # install the Apps test dependencies
npm --prefix examples/apps/melody ci               # install the Melody example dependencies
clojure -T:build check-examples                    # build Melody and test AOT examples without tools.analyzer.jvm at runtime
clojure -T:build ci                                # run tests, check examples, and build both JARs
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
- `org.clojars.roklenarcic.mcp-server.legacy` - Legacy 2025-* `LegacyExchange` RPC, `legacy-exchange?`, `session-id`, `session-ids`, `session-exchange`, `notify-elicitation-complete`, `set-roots-changed-callback`, and deprecated SEP-2577 sampling/roots helpers
- `org.clojars.roklenarcic.mcp-server.server` - Server lifecycle and session management
- `org.clojars.roklenarcic.mcp-server.json-rpc` - JSON-RPC protocol implementation
- `org.clojars.roklenarcic.mcp-server.apps` - MCP Apps helpers; the browser-side ClojureScript counterpart is in `src/apps` (tested in `test-apps`)
- `org.clojars.roklenarcic.mcp-server.handler.*` - Built-in handlers for different MCP operations

## Development Notes

- The library uses pluggable JSON serialization - supports Charred, Cheshire, Jsonista, Babashka JSON, and clj-data
- JSON parsing strictness is delegated to the selected `:serde`. Some parsers accept the first JSON value and ignore trailing garbage or additional values. This is an accepted limitation: transports already frame each message, so avoid a second scan just to enforce complete input consumption.
- HTTP byte-stream request bodies use Java's UTF-8 replacement behavior: malformed sequences become `U+FFFD` rather than being rejected. This is an accepted trade-off; strict validation adds cost to the request-body path for limited practical benefit.
- For decoded Ring `Reader` bodies, `:max-request-body-bytes` intentionally counts
  UTF-16 code units. `bounded-io/read-utf8-reader` probes one extra unit for
  overflow. Keep this single-pass bound: re-encoding adds work and cannot
  recover the original wire size. The HTTP server must enforce the wire-byte
  limit. The library checks declared `Content-Length`, counts `InputStream`
  bytes, and checks the UTF-8 size of `String` bodies.
  `resource-limits-test/http-body-limit-test` covers these body representations
  with non-ASCII input.
- Legacy server-to-client request futures (`legacy/sampling`, `elicitation`, `elicitation-url`, `list-roots`) claim completion once via an `AtomicBoolean`-guarded callback paired with a consumer-facing `CompletableFuture` proxy (overriding only `cancel`). Protocol replies, `:timeout`, session teardown, and `.cancel` run cleanup and any `notifications/cancelled` send on the claiming thread before completing the consumer future. Manually completing the returned future (`.complete`, `.completeExceptionally`, `.orTimeout`, `.completeAsync`) is outside the consumer contract.
- **Future completion is not a timer cleanup barrier.** `server.background` ties
  deadlines to operation futures and periodic keep-alives to the mailbox's
  internal `:closed-fut`. A waiter can observe completion before the cancellation
  callback runs. Even after `.cancel(false)`, a running tick may finish and the
  scheduler may retain a cancelled task in its queue. This is intentional.
  Late ticks must not write to closed transports, and late deadlines must not
  override a completed operation. Test these effects and eventual cancellation,
  not immediate queue removal or ordering between future callbacks.
- Handlers can return plain values or CompletableFuture instances for async operations
- Middleware pattern is used for customizing the RPC dispatch table
- Error handling uses JSON-RPC error objects with specific error codes
- The library uses clojure.tools.logging for internal logging
- Server modifications (adding/removing tools, prompts, etc.) automatically notify clients
- Cancellation is handled via `core/cancelled-future` which returns a CompletableFuture that completes with the cancellation reason

## Common Patterns

- Function arguments are kebab-case; MCP data maps use protocol field names
  (camelCase) unconverted in both directions. There is no key conversion layer.

- Validate user-supplied inputs at public API and transport boundaries.
  Internal data structures can trust their callers and keep parameter checks
  limited to invariants they need for correctness.

- Use `server/create-server` to create shared servers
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
