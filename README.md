# MCP Server

Version 1.0 contains breaking Clojure API changes compared with previous versions.
See the [version migration guide](doc/version-migration.md) for upgrade details.

A lightweight Clojure library for building MCP (Model Context Protocol) servers. This library prioritizes flexibility and minimal dependencies, allowing you to integrate with your existing technology stack.

The library is currently in beta stage with features being added incrementally.

The JVM library requires Clojure 1.12+ and Java 15+. Clojure 1.12 supplies Java functional-interface conversion, and Java 15 supplies the Ed25519 provider used by `request-state/ed25519-provider`. Optional adapters may have higher minimums; the NetworkNT 3.x adapter and the full JVM test suite require Java 17+.

[![Clojars Project](https://img.shields.io/clojars/v/org.clojars.roklenarcic/mcp-server.svg)](https://clojars.org/org.clojars.roklenarcic/mcp-server)

```clojure
;; deps.edn
org.clojars.roklenarcic/mcp-server {:mvn/version "1.0.68"}
```

## Table of Contents

- [Why Use This Library?](#why-use-this-library)
- [Version Migration Guide](doc/version-migration.md)
- [Quick Start](#quick-start)
- [Eras](#eras)
  - [Supported versions](#supported-versions)
  - [How the library handles both eras](#how-the-library-handles-both-eras)
  - [Unsupported features](#unsupported-features)
  - [Extensions](#extensions)
- [Shutdown](#shutdown)
- [Streamable HTTP Transport](#streamable-http-transport)
- [WebSocket Transport (Beta)](#websocket-transport-beta)
- [Authentication](#authentication)
- [JSON Serializers](#json-serializers)
- [Key Namespaces](#key-namespaces)
- [Session Management](#session-management)
- [Dispatch Table and Application Handlers](#dispatch-table-and-application-handlers)
- [Execution Model](#execution-model)
- [Denial of Service Mitigation](doc/dos-mitigation.md)
- [Handler Functions](#handler-functions)
- [Lazy Handlers (Fast Startup)](#lazy-handlers-fast-startup)
- [Error Handling](#error-handling)
- [Tools](#tools)
- [Prompts](#prompts)
- [Resources](#resources)
- [Resource Templates](#resource-templates)
- [Pagination](#pagination)
- [Tool Parameter Validation](#tool-parameter-validation)
- [Completions](#completions)
- [Titles and Metadata](#titles-and-metadata)
- [Client Communication](#client-communication)
- [Elicitation](#elicitation)
- [Multi Round-Trip Requests](#multi-round-trip-requests)
- [Subscriptions](#subscriptions)
- [Customizing the dispatch](#customizing-the-dispatch)
- [Request Metadata](#request-metadata)
- [Logging](#logging-1)
- [Middleware](#middleware)
- [Errors](#errors)
- [License](#license)

## Why Use This Library?

Existing MCP server implementations often force specific technology choices on you - they bundle JSON parsers, web servers, loggers, and synchronous/asynchronous patterns. This library takes a different approach by letting you choose your own components.

<details>
<summary>Why I Built This Instead of Using Existing Solutions</summary>

I initially tried wrapping the official Java MCP server from https://github.com/modelcontextprotocol/java-sdk, but encountered several issues:

- **Heavy dependencies**: Jackson, Reactor, and other large libraries
- **Integration problems**: Couldn't get Jackson working properly with records
- **Forced logging**: Uses SLF4J with no alternative options
- **Complex async patterns**: Uses Reactive streams, which are difficult to debug
- **Always async**: Even "sync" servers use async internally
- **Framework assumptions**: Designed for Spring integration, not useful in Clojure

The complexity didn't match the value. If you want to build a simple STDIO MCP server with basic tools, why should you need to bundle a web server and deal with reactive flows?

</details>


## Quick Start

First, choose a JSON serializer and add it to your dependencies. This example uses Charred:

```clojure
;; Add to deps.edn
com.cnuernber/charred {:mvn/version "1.037"}
```

Here's a complete weather service example:

```clojure
(ns example.weather
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def server-info
  (server/server-info "Weather Service"
                      "1.0.0"
                      :instructions "This service provides various weather data"))

(defn get-weather [exchange {:keys [location]}]
  (format "Weather at location %s is %s, temperature is %s degrees"
          location
          (rand-nth ["sunny" "cloudy" "snowing" "rainy" "hailstorm"])
          (- 20 (rand-int 60))))

(def tool (server/tool
            "get_current_weather"
            (server/obj-schema nil
                               {:location (server/str-schema "Location of interest" nil)}
                               ["location"])
            get-weather
            :description "Reports current weather based on the location"))

(defn start []
  (let [server (server/create-server
                {:server-info server-info
                 :serde (json/serde {})
                 :tools [tool]})]
    ;; Start STDIO server
    (server/start-server-on-streams server System/in System/out)))
```

This creates a mock weather service that communicates over STDIO. The key components are:

- **JSON serialization**: We chose Charred for JSON handling
- **Server creation**: Created a server context and added our tool
- **Transport**: Started a stream-based server on stdin/stdout

See the [runnable examples](examples/README.md) for legacy and modern
Streamable HTTP and Multi Round-Trip Requests (MRTR).

## Eras

In [legacy MCP](https://modelcontextprotocol.io/specification/2025-11-25), clients
initialize a session and servers can send requests back to them. Modern MCP
(`2026-07-28`) carries client context on each request and uses
[`input_required` results](#multi-round-trip-requests) to ask for client input.
This difference matters when your handlers access client state or ask for input.

### Supported versions

| MCP version | Era |
|-------------|-----|
| [`2026-07-28`](https://modelcontextprotocol.io/specification/2026-07-28) | Modern |
| [`2025-11-25`](https://modelcontextprotocol.io/specification/2025-11-25) | Legacy |
| [`2025-06-18`](https://modelcontextprotocol.io/specification/2025-06-18) | Legacy |

By default, all three versions are enabled. To restrict a server to specific
versions, pass a non-empty subset of the table above in the server context:

```clojure
(require '[org.clojars.roklenarcic.mcp-server :as mcp])

(server/create-server
  {mcp/server-info info
   mcp/serde (json/serde {})
   mcp/supported-versions #{"2026-07-28" "2025-06-18"}})
```

The selection applies to both HTTP and stdio, and `server/discover` advertises
only the enabled versions, newest first. Unknown versions and empty selections
are rejected when creating the context. For modern-only HTTP, enable only
`"2026-07-28"`; `http/ring-handler` skips creating a legacy session store automatically.

### How the library handles both eras

The same HTTP endpoint or stdio process can serve both eras. Register your
tools, prompts, and resource providers once; the library selects the dispatch
table and passes a unified `core/Request` to your handler:

- **Era-neutral (`core/Request`, `org.clojars.roklenarcic.mcp-server.core`):**
  Every handler receives a `core/Request` exposing `core/server`, `core/state`,
  `core/transport-meta`, `core/request-meta`, `core/client-spec`
  (`{:clientInfo ... :capabilities ... :protocolVersion ...}`),
  `core/protocol-version`, `core/report-progress`, `core/cancelled-future`,
  `core/notification-sender`, `core/log-msg`, and MRTR (`core/input-required`,
  `core/input-responses`, `core/request-state`).
- **Legacy client RPC (`legacy/LegacyExchange`, `org.clojars.roklenarcic.mcp-server.legacy`):**
  Under legacy sessions (`2025-11-25` and earlier), the request object also
  implements `legacy/LegacyExchange` for server-to-client requests
  (`legacy/sampling`, `legacy/elicitation`, `legacy/elicitation-url`,
  `legacy/list-roots`). Legacy HTTP session stores live in
  `org.clojars.roklenarcic.mcp-server.legacy.server.http`.

See [Supporting Both Eras](#supporting-both-eras) for handlers that use both APIs
and [Session Management](#session-management) for how state is scoped.

### Unsupported features

- **HTTP authorization (OAuth):** supplied by the application through
  [Ring middleware](#authentication).
- **JSON Schema dialect enforcement (modern):** the library delegates tool
  argument validation to the [configured validator](#tool-parameter-validation)
  and does not enforce dialects at the protocol layer.
- **Tasks in `2025-11-25`:** the legacy Tasks feature is not implemented.
- **Automatic URL elicitation errors in `2025-11-25`:** handlers can return
  `URLElicitationRequiredError` (`-32042`) explicitly via `core/->JSONRPCError`.

### Extensions

In the modern era, advertise [MCP extensions](https://modelcontextprotocol.io/extensions/overview)
your application implements by passing `:extensions` to `server/server-info`.
The value is a map of extension identifiers to settings maps, advertised in
`server/discover` capabilities. Advertising a capability does not implement the
extension's behavior. The library does not implement the Tasks extension.

## Shutdown

Your application manages server shutdown. Keep in mind how clients such as
[Claude Code](https://code.claude.com/docs/en/mcp#how-claude-code-stops-a-stdio-server)
stop a stdio server.

## Streamable HTTP Transport

To serve MCP over HTTP, mount `http/ring-handler` in your Ring-compatible server.
This example is for a local endpoint used by CLI and desktop clients:

```clojure
(ns example.http-server
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]))

(defn start []
  (let [server (server/create-server
                {:server-info (server/server-info "My Service" "1.0.0" :instructions "Description")
                 :serde (json/serde {})
                 :tools [my-tool]})
        handler (http/ring-handler server
                                   {:allowed-hosts ["127.0.0.1" "localhost"]
                                    :allowed-origins []})]
    ;; Mount `handler` in a Ring-compatible server bound to 127.0.0.1.
    handler))
```

> [!IMPORTANT]
> **Choose HTTP protections based on how clients reach your server.** By default,
> `ring-handler` does not filter destination hosts or origins.
>
> - **Loopback, private-network, or IP-restricted endpoints:** Reject unexpected
>   destination hostnames. A browser may reach an endpoint that an attacker
>   cannot reach directly, so binding to loopback alone does not prevent DNS
>   rebinding. Use `:allowed-hosts` if your Ring adapter reports the requested
>   hostname in `:server-name`; otherwise validate it at the HTTP server or
>   reverse proxy, before it is rewritten.
> - **Public HTTPS endpoints:** [Authenticate and authorize](#authentication)
>   every MCP request. If the endpoint requires a bearer token that the browser
>   does not attach automatically, DNS rebinding doesn’t give an attacker
>   access they don’t already have. If you use browser cookies for
>   authentication, protect against CSRF separately.
>
> The [MCP spec](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http#security-endpoint)
> requires validating a present `Origin`, but does not prescribe a fixed list
> of browser clients. Use `:allowed-origins` for known web frontends or enforce
> your Origin policy in middleware or at the proxy. If you don’t support direct
> browser access, `:allowed-origins []` rejects requests that send `Origin`
> without blocking clients that omit it. Configure CORS separately if you
> support direct cross-origin browser clients.

Use `legacy-http/memory-sessions-store` (from `org.clojars.roklenarcic.mcp-server.legacy.server.http`) if you serve legacy clients, or pass `nil` for a
[modern-only server](#supported-versions). `memory-sessions-store` accepts an
optional map with `:max-sessions` (default `50000`; `nil` disables; full store
returns HTTP `503`), `:idle-timeout-ms` (default 30 minutes; `nil` disables;
in-flight POST-SSE requests stay alive while passive GET-SSE streams expire on
inactivity), `:init-timeout-ms` (default 30 seconds for half-initialized
sessions before `notifications/initialized`; `nil` disables), and
`:cleanup-interval-ms` (default `1000`), which limits automatic sweeps even when
the store is full. Call `legacy-http/cleanup-sessions!` to reclaim expired sessions on
demand. Use an async Ring adapter if legacy clients need live server-to-client
messages over a long-lived SSE stream. With a sync adapter, legacy clients need
to reconnect to receive queued messages, and open modern SSE streams (such as
`subscriptions/listen`) pin Ring worker threads—see
[Denial of Service Mitigation](doc/dos-mitigation.md) before exposing a sync
HTTP server to untrusted or unreliable clients.

The library handles protocol headers and response formats. Legacy POSTs require
an `Accept` header that allows both JSON and server-sent events (SSE); legacy
GET streams require SSE. Modern requests can use `Accept: application/json`
when they don't request progress, log notifications, or a subscription stream.
Clients implementing MCP should still advertise both formats as specified. See the
[Streamable HTTP spec](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http)
for wire details.

<details>
<summary>Ring handler options</summary>

Options:
- `:allowed-hosts` — allowed destination hostnames, matched case-insensitively against Ring's `:server-name`, without ports. `nil` disables the check; otherwise a missing or unlisted hostname gets `403`.
- `:allowed-origins` — allowed `Origin` header values (exact match). `nil` disables the check; `[]` rejects every present `Origin`. Requests that omit `Origin` pass this check.
- `:max-request-body-bytes` — maximum HTTP POST body size for either protocol era (default: 4 MiB). Fast-rejects declared `Content-Length` above the limit before reading, and enforces the bound while streaming so missing or falsified headers cannot bypass it. Larger bodies return `413` without dispatch. Set to `nil` to disable.
- `:client-req-timeout-ms` — legacy client request timeout in milliseconds (default: 120000)
- `:prefer-sse?` — prefer request-scoped SSE over JSON for modern requests when the client accepts both (default: false)
- `:sse-queue-capacity` — legacy per-session buffer for server-to-client messages produced while no SSE stream is attached (default: 1024)
- `:sse-replay-capacity` — legacy per-session replay buffer for `Last-Event-ID` resumability on GET reconnect (default: same as `:sse-queue-capacity`)
- `:sse-keep-alive-ms` — interval between keep-alive comments on modern SSE responses (default: 15000; `nil` disables). Writes also detect disconnects and cancel the request.
- `:sse-executor` — optional `java.util.concurrent.Executor` used to drain modern SSE writes (notifications, keep-alives, and final responses) asynchronously through a per-stream buffer. `nil` (default) writes inline and shares a single keep-alive timer thread; pass an executor (such as virtual threads on JDK 21+ or a sized thread pool) for remote deployments so a stalled client cannot block keep-alives, subscription fan-out, or `server/stop-subscriptions`.
- `:sse-buffer-size` — max queued outbound events per modern SSE stream when `:sse-executor` is set (default: 256; `nil` = unlimited). Overflow cancels and closes the stalled stream.
- `:register-cancel` — `(fn [ring-request cancel] ...)`, called before every modern request handler. Connect `cancel` (which accepts zero arguments or a reason) to your HTTP adapter's disconnect callback. This is how disconnects are detected for JSON responses. For SSE, cancellation drops queued events and closes the stream after any active write, even if the handler is still running. Calling `cancel` after dispatch finishes is a no-op.

For custom legacy session storage, implement the `Sessions` protocol.

</details>

## WebSocket Transport (Beta)

> [!NOTE]
> WebSocket transport is currently **beta** and is not part of the standard MCP
> specification (it is provided as a custom transport for environments where you
> control both client and server). Its API and options may still change.

WebSocket support serves both modern (2026-07-28) and legacy (initialize handshake) MCP messages over a single multiplexed connection. Each connection uses two bounded single-flight FIFO mailboxes (`mailbox.clj`)—one outbound (serializing writes, pulling conflated subscription notifications per listener for round-robin fairness, and coalescing keep-alive pings) and one inbound (bounding queued frames and isolating worker pools from flooding clients, with fast-path dispatch for `notifications/cancelled` and legacy client responses).

Two layers are provided:

- `org.clojars.roklenarcic.mcp-server.server.websocket` — container-agnostic connection engine with no Ring/Jetty/Netty dependency (`ws/connect`, `ws/connections`, `ws/close-all!`). Wire `:send-async-fn` (preferred, non-blocking) or `:send-fn`, plus `:ping-fn` and `:close-fn`, for any WebSocket server library.
- `org.clojars.roklenarcic.mcp-server.server.websocket.ring` — Ring 1.11+ `ring.websocket` handler (`ws-ring/ring-handler`) supporting both 1-arity and 3-arity Ring conventions and non-blocking 4-arity `ring.websocket/send`.

> [!WARNING]
> **Set `:outbound-executor` when using Ring WebSockets with keep-alive enabled.**
> Even when Ring sends text frames asynchronously, the Ring adapter sends
> `ring.websocket/ping` synchronously. Keep-alive is enabled by default, and with
> `:outbound-executor` left at its default of `nil`, pings run on one scheduler
> thread shared by all WebSocket connections in the process. A blocked ping can
> delay keep-alive pings and configured ping timeout checks for every connection.
> Pass an outbound executor as shown below, or set `:ping-interval-ms` to `nil` to
> disable keep-alive if you don't need it.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
         '[org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
         '[ring.adapter.jetty :as jetty])

(def conns (ws/connections))

(def ws-handler
  (ws-ring/ring-handler session
                        {:allowed-hosts ["localhost"]
                         :allowed-origins ["http://localhost:8080"]
                         :inbound-executor (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor)
                         :outbound-executor (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor)
                         :connections conns}))

(def server (jetty/run-jetty ws-handler {:port 8080 :join? false}))

;; On shutdown, close all active WebSocket connections with 1001 Going Away:
@(ws/close-all! conns)
```

### Per-connection limits and backpressure

Each WebSocket connection enforces four independent **per-connection** limits (total open connections are left to your HTTP server, proxy, or Ring middleware):

| Option | Default | What it limits | When reached |
|---|---|---|---|
| `:max-in-flight` | `8` (`nil` = unlimited) | Concurrent unfinished non-subscription requests and async notifications on one connection | Pauses inbound draining (no thread blocked); further frames queue in `:inbound-buffer-size` until a running handler finishes |
| `:inbound-buffer-size` | `256` (`nil` = unlimited) | Incoming frames queued waiting to be dispatched | Closes the connection with `1008` |
| `:outbound-buffer-size` | `256` (`nil` = unlimited) | Outbound frames/events queued waiting to be written to the socket | Closes the connection with `1008` |
| `:max-subscriptions` | `16` (`nil` = unlimited; `:subscriptions? false` disables) | Active modern `subscriptions/listen` streams on one connection | Rejects the new request with JSON-RPC `-32000` (connection stays open) |

A few interactions worth knowing:

- **Sync vs. async handlers:** The inbound mailbox starts frames one at a time. A synchronous handler keeps the drain loop busy so at most 1 request runs per connection while extra frames queue in `:inbound-buffer-size`. An async handler (returning a `CompletableFuture`) lets the mailbox start up to `:max-in-flight` requests concurrently, then pauses draining and queues bursts in `:inbound-buffer-size` instead of failing them—keeping a single client from saturating a shared handler pool. `notifications/cancelled` and legacy client responses bypass the inbound queue on a fast path so in-flight requests can still be cancelled while the mailbox is paused or busy.
- **Subscriptions and `:outbound-buffer-size`:** Each active subscription holds at most one pull-ticket in the outbound mailbox at a time. Updates for the same list kind or resource URI coalesce in the listener's own pending map (bounded by `mcp/max-subscription-uris`), so a burst of subscription notifications does not overflow `:outbound-buffer-size` on its own.

<details>
<summary>WebSocket options</summary>

`ws/connect` and `ws-ring/ring-handler` accept:

- `:max-message-bytes` — max UTF-8 bytes per incoming text frame (default: 4 MiB, `nil` disables; violation closes with `1009`). Binary frames close with `1003`.
- `:outbound-buffer-size` — max queued outbound frames/events per connection (default: 256, `nil` disables; overflow closes with `1008`).
- `:inbound-buffer-size` — max queued incoming frames waiting to dispatch (default: 256, `nil` disables; overflow closes with `1008`).
- `:max-in-flight` — max concurrent non-subscription requests and async notifications per connection (default: 8, `nil` disables); when reached, inbound draining pauses and further frames wait in the inbound mailbox up to `:inbound-buffer-size`.
- `:subscriptions?` — boolean enabling modern `subscriptions/listen` streams on this connection (default: `true`; `false` rejects with `-32000`).
- `:max-subscriptions` — max concurrent `subscriptions/listen` streams per connection, separate from `:max-in-flight` (default: 16, `nil` removes the cap; excess gets `-32000`).
- `:inbound-executor` / `:outbound-executor` — optional `java.util.concurrent.Executor`s for draining inbound and outbound mailboxes (`nil` by default, drains inline). Set `:outbound-executor` for Ring keep-alive as described above. Use separate pools if using fixed-size executors so outbound stalls cannot starve inbound dispatch.
- `:ping-interval-ms` — idle keep-alive ping interval in ms (default: 15000; `nil` disables).
- `:ping-timeout-ms` — dead-peer timeout in ms after an unanswered ping (default: 45000, closes with `1011`; `nil` disables). Ring WebSockets wire `on-pong` automatically; custom `ws/connect` callers that do not wire `:on-pong` must set `:ping-timeout-ms nil` (at their own risk for half-open peers).
- `:client-req-timeout-ms` — legacy server-to-client request timeout in ms (default: 120000; `nil` disables).
- `:connections` — optional set from `(ws/connections)` for tracking connections and graceful `ws/close-all!`.

`ws-ring/ring-handler` additionally accepts:

- `:allowed-hosts` / `:allowed-origins` — Host and Origin checks (returning `403`, strongly recommended to prevent Cross-Site WebSocket Hijacking).
- `:subprotocols` / `:require-subprotocol?` — optional `Sec-WebSocket-Protocol` negotiation (`400` when required and unmatched).

</details>

### Resource limits

Set `mcp/max-subscription-listeners` and `mcp/max-subscription-uris` in the
context map passed to `server/create-server` (`mcp` is an alias for
`org.clojars.roklenarcic.mcp-server`). The defaults are **1024 active modern
listeners server-wide** (shared across HTTP and WebSocket connections) and
**1024 requested URI entries per listener**, including duplicates. At capacity,
the listen request gets JSON-RPC error `-32000`; too many URI entries gets
`-32602`. A rejected request is never acknowledged. Because subscription updates
coalesce per list kind and per subscribed URI, `mcp/max-subscription-uris` also
naturally bounds how many distinct pending notifications a listener can hold
while a slow stream catches up. These limits do not apply to legacy
provider-owned subscriptions.

For HTTP, each JSON-RPC message is its own request, so inbound queueing and
request concurrency are controlled by your HTTP server rather than
`:inbound-buffer-size` or `:max-in-flight`. Outbound streaming uses
`:sse-buffer-size` (default `256` per modern SSE stream; overflow cancels and
closes that stream).

Two additional limits are opt-in:

- `:max-line-bytes` in `server/start-server-on-streams` bounds each incoming
  stdio line in UTF-8 bytes, excluding its terminator. An oversized line stops
  the read loop without dispatching it or closing the caller-owned streams.
- `mcp/max-content-stream-bytes` in the session context bounds the raw bytes
  in each binary `InputStream` returned as tool, prompt, or resource content.
  An oversized stream is closed and the request fails rather than returning
  truncated content. This is not a limit on already-materialized byte arrays
  or strings, sampling inputs, or the total serialized response size.

All limits, buffer sizes, and intervals follow one universal rule: **omitted =
library default; `nil` = disabled / unlimited; positive integer = active
bound/interval** (`0` or negative throws). To disable modern
`subscriptions/listen` streams (useful on synchronous Ring servers), pass
`:subscriptions? false` to `server/create-server` (or `ws/connect`). These
limits are not a substitute for HTTP server limits on total connections,
timeouts, or request rates; see
[Denial of Service Mitigation](doc/dos-mitigation.md) for deployment guidance.

## Authentication

Protect your MCP HTTP endpoint with your application's OAuth middleware. The
library passes the Ring request through as transport metadata, so the middleware
can attach the authenticated user's identity and roles for tool handlers to use.

In this example, `authenticate` is supplied by your OAuth integration. It
validates the bearer access token for this server and returns a principal such
as `{:id "alice" :roles #{:admin}}`, or `nil` for missing or invalid credentials.
The wrapper supports both Ring handler arities:

```clojure
(defn wrap-oauth [handler authenticate]
  (let [unauthorized {:status 401
                      :headers {"WWW-Authenticate" "Bearer"}
                      :body "Unauthorized"}]
    (fn
      ([request]
       (if-let [principal (authenticate request)]
         (handler (assoc request ::principal principal))
         unauthorized))
      ([request respond raise]
       (if-let [principal (authenticate request)]
         (handler (assoc request ::principal principal) respond raise)
         (respond unauthorized))))))

;; Mount this wrapped handler in your Ring server.
(wrap-oauth (http/ring-handler server) authenticate)
```

To restrict a particular tool, wrap its handler before registering it. Use
`core/transport-meta` in either era to read the identity attached by the
middleware. The identity is request-local; don't read it from client-supplied
`params._meta` or store it in the shared server context.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core])

(defn wrap-admin [handler]
  (fn [request arguments]
    (let [transport (core/transport-meta request)]
      (if (contains? (get-in transport [::principal :roles]) :admin)
        (handler request arguments)
        (core/tool-error (core/text-content "Administrator access required"))))))

(server/add-tool server
  (server/tool "admin-status"
               (server/obj-schema nil {} [])
               (wrap-admin (fn [_ _] "Service is healthy"))
               :description "Show administrative status"))
```

Here `::principal` is an application-owned key; use the same namespaced key in
both wrappers. Authentication failures return HTTP `401`; an authenticated
non-admin receives a tool error without invoking the underlying handler.

## JSON Serializers

You can write your own integration by implementing
`org.clojars.roklenarcic.mcp-server.serialization/Serializer`, with
`serialize` and `deserialize` methods (`deserialize` throws an `Exception` on
parse failure). The provided JSON adapters are:

- org.clojars.roklenarcic.mcp-server.json.babashka/serde
- org.clojars.roklenarcic.mcp-server.json.charred/serde
- org.clojars.roklenarcic.mcp-server.json.cheshire/serde
- org.clojars.roklenarcic.mcp-server.json.clj-data/serde
- org.clojars.roklenarcic.mcp-server.json.jsonista/serde

All JSON adapters work for both JSON-RPC wire messages and request state.
By default, qualified Clojure keywords and symbols are encoded as `"namespace/name"`.
On deserialization, JSON object keys that are simple ASCII identifiers
(`[A-Za-z_][A-Za-z0-9_-]*`, covering all JSON-RPC/MCP fields and standard tool
argument names) are converted to keywords, while all other keys—including
reverse-DNS `_meta` keys (`"io.modelcontextprotocol/..."`, `"com.example/trace-id"`),
paths, URLs, keys with spaces, or `""`—stay strings so parsed maps remain valid EDN.
Override decoding with `:key-fn` in `babashka`, `charred`, and `clj-data`, or
`:decode-key-fn` in `jsonista`. Use `:encode-key-fn` to customize
writing keys in `clj-data`, the Babashka data.json fallback, or `jsonista`.
The JSON adapters throw on empty or whitespace-only input.
An encoded JSON `null` is valid and deserializes to Clojure `nil`.

Non-JSON adapters implement the same `serialization/Serializer` protocol for
[request state](#multi-round-trip-requests) (they are rejected if passed as
`:serde` to `server/create-server`):

- org.clojars.roklenarcic.mcp-server.serialization.edn/serde (no extra dependency)
- org.clojars.roklenarcic.mcp-server.serialization.fast-edn/serde (io.github.tonsky/fast-edn)
- org.clojars.roklenarcic.mcp-server.serialization.nippy/serde (com.taoensso/nippy, base64url encoded)

Passing Clojure `nil` as the input to any built-in deserializer throws an
`EOFException`; serialize `nil` first if you want to round-trip it. The EDN
adapters round-trip EDN data, not arbitrary JVM objects, and do not preserve
metadata. Only thaw trusted or authenticated Nippy data: base64url is not
authentication, and a permissive `:serializable-allowlist` in `thaw-opts` is unsafe.

Each requires its own dependency on the classpath. Guidance:

- **Charred** — fastest option, good default for JVM Clojure
- **Cheshire** — most widely used in the Clojure ecosystem
- **Jsonista** — fast, Metosin ecosystem
- **Babashka JSON** — compatible with Babashka
- **clj-data** (`clojure.data.json`) — no extra dependencies beyond Clojure contrib

## Key Namespaces

```clojure
[org.clojars.roklenarcic.mcp-server.server :as server]
[org.clojars.roklenarcic.mcp-server.core :as core]     ; unified Request protocol, MRTR, errors, content/result constructors
[org.clojars.roklenarcic.mcp-server.legacy :as legacy] ; legacy (2025-*) server-to-client RPC & deprecated sampling/roots helpers
[org.clojars.roklenarcic.mcp-server :as-alias mcp]
```

Optional JSON Schema validator adapters live under
`org.clojars.roklenarcic.mcp-server.schema`: `networknt`, `json-skema`, and
`harrel`. See [Tool Parameter Validation](#tool-parameter-validation) for setup.

## Session Management

`server/create-server` creates the mutable server context atom from an options
map, keeping your application data separated in its own `:state` atom (accessed
via `core/state` inside handlers and `server/state` outside).

Inside a handler, pass `(core/server request)` to operations such as
`server/add-tool` or `server/configure!`. On legacy HTTP and WebSocket this
targets the live client session.

- **Modern:** all requests served by an instance share the server atom and its
  `:state` atom. On HTTP this includes different clients. Mutations persist
  across requests; client capabilities, client info, and transport metadata stay
  request-local.
- **Legacy HTTP & WebSocket:** each initialized MCP session gets its own atom,
  copied from the current server template. Maps passed to `:state` are cloned
  into a fresh atom per client session; a user-supplied atom passed to `:state`
  is shared across sessions.
- **Stdio:** the running stream uses the supplied atom, so its state naturally
  persists across requests in either era.

Modern MCP does not provide client session IDs. Applications can partition shared
state by authenticated identity or explicit workflow handles as needed.

```clojure
(defn count-call [request _arguments]
  (str (:calls (swap! (core/state request) update :calls (fnil inc 0)))))
```

Use `server/configure!` to update server configuration options on a live server
atom at runtime. See the [Session Guide](doc/session.md) for more on state and
lifecycle. The root
[`org.clojars.roklenarcic.mcp-server` namespace](src/main/org/clojars/roklenarcic/mcp_server.clj)
documents all server option keys (as plain-keyword Vars) and request metadata
keys.

## Dispatch Table and Application Handlers

The context atom holds two registries with different responsibilities:

| Context key | Purpose | Configuration API |
|---|---|---|
| `:dispatch` (`mcp/dispatch`) | Routes JSON-RPC method names to protocol handlers, with separate `:legacy` and `:modern` tables in a `json-rpc/Dispatch` record that retains middleware stacks for `assoc-method` | `server/make-dispatch`, `server/assoc-method`, `json-rpc/with-middleware`; pass as `:dispatch` to `server/create-server` |
| `:handlers` | Holds application tools, prompts, static resources / custom resource provider, templates, and completion callbacks | `server/add-tool`, `server/add-prompt`, `server/add-resource`, `server/set-resources-provider`, `server/add-resource-template`, `server/add-completion`, `server/set-completion-handler` (or declaratively in `server/create-server`) |

For example, a tool call follows this path:

```text
JSON-RPC "tools/call" with params.name = "weather"
  → transport selects the legacy or modern dispatch table
  → built-in tools-call handler validates and routes the operation
  → looks up "weather" under [:handlers :tools]
  → calls its application :handler with the era-specific request and arguments
```

The application registry has roughly this shape (entries are absent until configured):

```clojure
{:tools {"weather" {:name "weather"
                    :description "Get weather"
                    :inputSchema weather-schema
                    :handler weather-handler}}
 :prompts {"summarize" {:name "summarize"
                        :arguments []
                        :handler summarize-handler}}
 :resources resources-provider       ; implements the Resources protocol
 :resource-templates [{:name "document" :uriTemplate "file:///{name}"}]
 :completions {["ref/prompt" "summarize"] completion-handler}
 :def-completion fallback-completion-handler}
```

Use the registration APIs to manage this registry. Adding a tool registers an
application callback under a name; adding a dispatch method defines a JSON-RPC
endpoint. Dispatch middleware receives `(context req-meta params)` and surrounds
the protocol handler; application callbacks receive a `core/Request` (which also
implements `legacy/LegacyExchange` under legacy sessions) followed by their
operation-specific arguments.

Discovery derives advertised capabilities from the registered application
features. Watches on the context/session atom automatically deliver list-change
notifications when tools, prompts, or resource templates change. Modern delivery
uses active `subscriptions/listen` requests with matching filters; legacy delivery
uses the initialized session's sender. For changes originating outside the atom,
see [background resource notifications](#background-resource-notifications).

Both registries follow the [state scope described above](#session-management):
modern requests share the server atom, while legacy HTTP sessions copy the
template's current map into their own atoms at initialization.

## Execution Model

This library supports both synchronous and asynchronous execution patterns. **Your handlers can return plain values or CompletableFuture instances.**

By default, handlers and transports run synchronously. **Stay on synchronous modes until your deployment actually needs async**—sync mode is simpler to debug and naturally bounds concurrency, though you should understand its DoS limits before exposing a server on a network. Functions that send legacy requests to clients return `CompletableFuture` objects (or `nil` if the operation isn't supported).

See the [Sync/Async Guide](doc/async.md) and the [Denial of Service Mitigation Guide](doc/dos-mitigation.md) for when to stay sync, when to opt into async, and how to bound executors safely.

## Handler Functions

Most handlers receive a `request` parameter first implementing `core/Request`:

- **Era-neutral operations (`core`):** `core/server`, `core/state`, `core/transport-meta`,
  `core/request-meta`, `core/client-spec`, `core/protocol-version`,
  `core/report-progress`, `core/cancelled-future`, `core/notification-sender`,
  and `core/log-msg` work uniformly in both eras.
- **Modern (`2026-07-28`):** request additional client input via MRTR
  (`core/input-required`, `core/input-responses`, `core/request-state`).
- **Legacy (`2025-11-25` and earlier):** the request also implements
  `legacy/LegacyExchange` (`org.clojars.roklenarcic.mcp-server.legacy`) with
  server-to-client RPC (`legacy/list-roots`, `legacy/sampling`,
  `legacy/elicitation`, `legacy/elicitation-url`) returning `CompletableFuture`
  objects.

For background legacy client communication outside a handler, use
`legacy/exchange` with the running stdio session atom or an actual live legacy
HTTP client session. It supports session-level services such as logging,
roots, sampling, and elicitation through that session's transport sender.
The HTTP server template does not identify a client. This constructed exchange
has no inbound request params or progress token; cancellation tracking requires
request metadata identifying an in-flight request. Inside handlers, use the
request supplied to you.

`legacy/exchange` always constructs a legacy exchange.

#### Background resource notifications

Background jobs and watchers do not need a request object to report resource
changes. Pass the shared server context atom (or live legacy session atom) to
`server/notify-resource-changed` for a content update or to
`(server/notify-list-changed server :resources)` (or `:tools` / `:prompts`) for a list change.

### Supporting Both Eras

Era-neutral operations (`core/server`, `core/state`, `core/transport-meta`, `core/request-meta`,
`core/client-spec`, `core/report-progress`, `core/cancelled-future`, `core/log-msg`)
work directly on any request without branching. When a handler needs client input
in both eras, check `legacy/legacy-exchange?`:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.legacy :as legacy])

(defn confirm-schema []
  (server/obj-schema nil {:ok (server/bool-schema "Confirm")} ["ok"]))

(defn delete-files [request {:keys [paths]}]
  (if (legacy/legacy-exchange? request)
    ;; legacy: ask the client directly
    (some-> (legacy/elicitation request "Delete these files?" (confirm-schema))
            (.thenApply (fn [{:keys [action]}]
                          (if (= "accept" action) (do (delete! paths) "Deleted") "Cancelled"))))
    ;; modern: multi round-trip request
    (if-let [{:keys [confirm]} (core/input-responses request)]
      (if (= "accept" (:action confirm)) (do (delete! paths) "Deleted") "Cancelled")
      (core/input-required {"confirm" (core/elicitation-input "Delete these files?" (confirm-schema))}))))
```

## Lazy Handlers (Fast Startup)

MCP clients (especially stdio clients) often enforce short startup timeouts
while waiting for `initialize` and `tools/list`. Wrap heavy handlers with
`server/lazy-handler` so your entrypoint can register tool schemas and start
the transport without requiring heavy namespaces upfront:

```clojure
;; Do not :require my.app.tools in the entrypoint namespace.
(server/tool "search" search-schema
             (server/lazy-handler 'my.app.tools/search)
             :description "Search documents")

(server/tool "export_pdf" export-schema
             (server/lazy-handler
               (fn [] ((requiring-resolve 'my.app.export/make-handler) {:dpi 300}))
               {:warm? false})
             :description "Export PDF")
```

- `(server/lazy-handler target)` (default `{:warm? true}`) resolves on first
  invocation and automatically warms up in registration order on a per-server
  background daemon thread as soon as that server's transport starts
  (`start-server-on-streams`, `http/ring-handler`, `ws-ring/ring-handler`,
  `ws/connect`), or immediately when registered after startup.
- `(server/lazy-handler target {:warm? false})` resolves strictly on first
  invocation and caches the result.

Targets can be a namespace-qualified symbol (resolved via `requiring-resolve`)
or a 0-arg factory function returning a callable handler. `lazy-handler` works
anywhere a handler is accepted (tools, prompts, static resources, completions,
roots callbacks, and custom dispatch methods).

See the [Lazy Handlers Guide](doc/lazy-handlers.md) for warmup lifecycle,
concurrency, error handling, and composing with adapters like `mrtr/handler`.

## Error Handling

Your handlers can return RPC error objects that will be sent to clients. Use the functions in the `core` namespace:

```clojure
;; For invalid input parameters (optional second argument is error :data)
(core/invalid-params "Size should be one of S, M, L, XL")

;; For server-side problems
(core/internal-error "Service temporarily unavailable")

;; For missing resources
(core/resource-not-found "file:///missing.txt")

;; For malformed requests (rarely used)
(core/invalid-request "Request format not understood")

;; For custom application errors
(core/->JSONRPCError -32123 "Application specific error" "Additional details")
```

## Tools

Tools can be added or removed from both template sessions and live sessions. When you modify a live session's tool list, the client automatically receives a notification.

```clojure
(defn get-weather [request arguments] ...)

(def tool (server/tool
            "get_current_weather"
            (server/obj-schema nil
                               {:location (server/str-schema "Location of interest" nil)}
                               ["location"])
            get-weather
            :description "Reports current weather based on the location"))

;; Add or remove tools (returns the server context atom)
(server/add-tool server tool)
(server/remove-tool server "get_current_weather")
;; Subscribed clients are automatically notified of changes
```

`server/tool` accepts the following optional keyword arguments:

- `:description` — human-readable description of what the tool does.
- `:title` — human-readable display name; clients SHOULD prefer it over `name`.
- `:annotations` — tool behavior hints map (`:readOnlyHint`, `:destructiveHint`,
  `:idempotentHint`, `:openWorldHint`); build it with `server/tool-annotations`.
- `:output-schema` — JSON Schema describing the structure of `:structuredContent`
  the tool returns. See [Structured Tool Output](#structured-tool-output) below.
- `:_meta` — map of arbitrary metadata to attach to the tool. Keys under
  `:_meta` are preserved verbatim on the wire. See [Titles and Metadata](#titles-and-metadata).

```clojure
(server/tool
  "get_current_weather"
  schema
  get-weather
  :description "Reports current weather based on the location"
  :title "Current Weather"
  :annotations (server/tool-annotations :read-only-hint true)
  :_meta {"com.example/cost-tier" "premium"})
```

`readOnlyHint` indicates that a tool does not modify its environment. It is an
advisory hint for clients and does not enforce read-only behavior on the server.

### Tool Schemas

Parameter schemas use standard JSON Schema format. The `server` namespace provides helper functions for common patterns:

```clojure
(server/obj-schema nil 
                   {:location (server/obj-schema 
                                "Location as coordinates"
                                {:longitude (server/num-schema "Longitude" -180.0 180.0 nil nil nil)
                                 :latitude (server/num-schema "Latitude" -180.0 180.0 nil nil nil)}
                                ["longitude" "latitude"])}
                   ["location"])
```

<details>
<summary>Using Raw Schema Maps</summary>

You can provide schemas as plain maps instead of using helper functions:

```clojure
{:description "Location as coordinates",
 :properties {:longitude {:description "Longitude", :minimum -180.0, :maximum 180.0, :type "number"},
              :latitude {:description "Latitude", :minimum -180.0, :maximum 180.0, :type "number"}},
 :required ["longitude" "latitude"],
 :type "object"}
```

Schema maps are sent as written, so use JSON Schema keyword spelling (`:exclusiveMinimum`, `:additionalProperties`).
</details>

#### Mirroring a tool argument to an HTTP header

For modern HTTP, use `server/mcp-header` if a tool argument also needs to appear
in a `Mcp-Param-*` header, for example to route requests by region:

```clojure
(server/obj-schema nil
  {:region (server/mcp-header (server/str-schema "Region" nil) "Region")}
  ["region"])
```

This maps `region` to `Mcp-Param-Region`. The annotation supports string,
integer, and boolean fields, including nullable variants. Header names must be
unique regardless of case, and annotated fields must be reachable from the
schema root through `properties` only. `server/add-tool` checks these rules.

### Tool Return Values

Tools return plain MCP wire-shaped maps (or ergonomic shorthands like strings,
numbers, or vectors of content blocks). All constructors (`text-content`,
`image-content`, `audio-content`, `embedded-content`, `resource`,
`resource-link`, `tool-result`, `tool-error`) return plain maps that can be
inspected, compared with `=`, or modified with `assoc`.

`text-content`, `image-content`, `audio-content`, and `embedded-content`
accept an options map with `:annotations` and `:_meta`. Use
`core/content-annotations` (re-exported from the shared
`org.clojars.roklenarcic.mcp-content` namespace) to build the annotations map
with `:audience`, `:priority`, or `:last-modified`.

```clojure
;; Simple text response (string shorthand or plain wire map)
"ABC"
["ABC"]
{:type "text" :text "ABC"}

;; Text with annotations and block metadata
(core/text-content "ABC"
  {:annotations (core/content-annotations :priority 0.8 :audience :user)
   :_meta {"com.example/source" "generated"}})

;; Other content types
(core/image-content (byte-array [1]) "image/jpeg"
                    {:annotations {:priority 1.5 :audience [:user :assistant]}})
(core/audio-content (byte-array [1]) "audio/mpeg")

;; Embedded resources (must carry a non-empty URI via core/resource)
(core/embedded-content (core/resource (byte-array [1]) "application/octet-stream" "resource://example/bytes"))
(core/resource (ByteArrayInputStream. (byte-array [1])) "application/octet-stream" "resource://example/stream")
(core/embedded-content (core/resource "Text as resource" "text/plain" "resource://example/note.txt"))
(core/embedded-content (core/resource "{\"a\": 1}" "text/json" "https://localhost/x.json"))

;; Mixed content
["ABC" (core/resource (byte-array [1]) "application/octet-stream" "resource://example/bytes")]
```

Tool handlers can also return resource links — lightweight pointers to
resources the client may fetch separately, instead of embedding the body
inline:

```clojure
;; Minimal resource link
(core/resource-link "file:///report.pdf" "report")

;; Reuse the same descriptor in resources/list and in a tool result
(def report (core/resource-desc "file:///report.pdf" "report"
                                :description "Quarterly report for review"
                                :mime-type "application/pdf"
                                :annotations {:priority 0.8 :audience [:user]}
                                :title "Q4 Report"
                                :size 12000
                                :_meta {"com.example/owner" "finance"}))
(core/resource-link report)
```

Tools can also return specific error objects:

```clojure
(core/tool-error "Something went wrong")
```

### Structured Tool Output

When a tool declares an `:output-schema`, MCP 2025-06-18 lets the handler
return both displayable content and a structured payload. Use
`core/tool-result` for that:

```clojure
(def weather-tool
  (server/tool
    "get_current_weather"
    location-schema
    (fn [request {:keys [location]}]
      (let [result {:location location
                    :temperature 18
                    :condition "sunny"}]
        (core/tool-result
          ;; Displayable content the user/LLM sees
          (format "Weather at %s: %s, %d°C"
                  location (:condition result) (:temperature result))
          ;; Structured payload conforming to :output-schema
          :structured result
          ;; Optional :_meta on the result envelope
          :_meta {"com.example/source" "weather.com"})))
    :description "Reports current weather based on the location"
    :output-schema (server/obj-schema
                     "Weather observation"
                     {:location (server/str-schema "Location" nil)
                      :temperature (server/num-schema "Temperature in °C" -100 100 nil nil nil)
                      :condition (server/str-schema "Condition" nil)}
                     ["location" "temperature" "condition"])))
```

Plain (non-structured) handlers can return the same content shapes shown
above; you only need `core/tool-result` when you also want to send
`:structuredContent` or attach `:_meta` to the result envelope.

## Prompts

Prompts work similarly to tools — build a wire-shaped spec with `server/prompt`
and `server/prompt-arg`, and register it with `server/add-prompt`:

```clojure
(defn code-review [request arguments]
  ...)

(def prompt
  (server/prompt "code_review" code-review
                 :description "Request Code Review"
                 :arguments [(server/prompt-arg "code"
                                                :description "Code to review"
                                                :required true
                                                :title "Source Code")]))

(server/add-prompt server prompt)
(server/remove-prompt server "code_review")
```

`server/prompt` accepts the following optional keyword arguments:

- `:description` — description of the prompt.
- `:arguments` — vector of wire-shaped `PromptArgument` maps (see `server/prompt-arg`).
- `:title` — human-readable display name; clients SHOULD prefer it over `name`.
- `:_meta` — map of arbitrary metadata to attach to the prompt. Keys under
  `:_meta` are preserved verbatim on the wire.
- `:icons` — vector of icon maps (see `server/icon`).

```clojure
(server/prompt "code_review" code-review
               :description "Request Code Review"
               :arguments [(server/prompt-arg "code" :description "Code to review" :required true)]
               :title "Code Review"
               :_meta {"com.example/category" "engineering"})
```

### Prompt Return Values

Prompt handlers return a plain wire map (`core/prompt-result`) or one or more
messages / content blocks / strings:

```clojure
;; Full response map
(core/prompt-result [(core/message :user (core/text-content "Here's the prompt"))]
                    :description "Our special review prompt")

;; Simplified forms (all equivalent)
(core/prompt-result [(core/text-content "Here's the prompt")]
                    :description "Our special review prompt")
;; For simple text content you can skip wrapping in content maps, and you can skip the vector for a single message
(core/prompt-result "Here's the prompt" :description "Our special review prompt")
(core/prompt-result ["Here's the prompt"] :description "Our special review prompt")

;; Attach :_meta to the prompt result envelope (MCP 2025-06-18)
(core/prompt-result "Here's the prompt"
                    :description "Our special review prompt"
                    :_meta {"com.example/version" "v2"})
```

## Resources

Static resources work out of the box using `server/resource-spec` and `server/add-resource` (advertising `{:subscribe true :listChanged true}` automatically):

```clojure
(server/add-resource server
                     (server/resource-spec "file:///report.pdf" "report"
                                           (fn [request {:keys [uri]}]
                                             (core/resource (slurp-report uri) "application/pdf" uri))
                                           :description "Quarterly report"
                                           :mime-type "application/pdf"
                                           :title "Q4 Report"
                                           :_meta {"com.example/owner" "finance"}))

(server/remove-resource server "file:///report.pdf")
```

For custom dynamic backends (databases, filesystems, external APIs), implement
`resources/Resources` (and optionally `resources/ResourceListing`,
`resources/ResourceSubscriptions`, and `legacy/LegacyResourceSubscriptions`) and
install the provider with:

```clojure
(server/set-resources-provider server my-provider)
```

Static resources and custom providers are mutually exclusive. See
[Static Resources & Custom Resource Providers](doc/resource-lookup.md) for details.

### Resource Descriptions

Use `core/resource-desc` to build a resource descriptor map (for custom
`ResourceListing` providers or `core/resource-link`):

```clojure
(core/resource-desc "file:///report.pdf" "report"
                    :description "Quarterly report"
                    :mime-type "application/pdf"
                    :title "Q4 Report"
                    :_meta {"com.example/owner" "finance"})
```

### Resource Read Results

A `resources/read` handler can return a plain resource contents map (from
`core/resource` or written directly as `{:uri ... :text ...}`),
a `String`/`byte[]`/`InputStream`, or a collection of them directly. For
per-resource metadata, pass `:_meta` to `core/resource` or `assoc` it on the map.

When you embed a resource with `core/embedded-content`, the nested resource
keeps its `:_meta`. The options map to `core/embedded-content` can attach a
different `:_meta` to the outer block.

To attach `:_meta` to the read-result envelope itself (MCP 2025-06-18),
use `core/resource-result`:

```clojure
(core/resource-result
  (core/resource "Hello" "text/plain" "file:///hello.txt")
  :_meta {"com.example/cache" "hit"})

;; Or wrap a collection of resource contents maps
(core/resource-result
  [(core/resource part-1 "text/plain" uri-1)
   (core/resource part-2 "text/plain" uri-2)]
  :_meta {"com.example/source" "db"})
```

### MCP Apps

Register a `ui://` resource with `apps/html-mime-type` in its descriptor
and return `apps/html-resource` from the read handler. Link a server tool
to that resource with `apps/meta`:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.apps :as apps])

(def player-uri "ui://soundfonts/player.html")

;; The read handler returns the HTML with per-resource CSP settings.
(apps/html-resource player-uri html
  :connect-domains ["https://paulrosen.github.io"])

(server/tool "show_player"
  (server/obj-schema nil {} [])
  (fn [_ _] "Soundfont player") ; text fallback for clients without Apps
  :description "Open the soundfont player"
  :_meta (apps/meta player-uri))
```

`html-resource` also accepts `:resource-domains`, `:frame-domains`, and
`:base-uri-domains`. For a follow-up tool that does not open a UI, use
`:_meta apps/app-only-meta` to expose it to the app but not the model.
Visibility is a host-side rule, not server authorization. For other
visibility settings, pass a custom `:_meta` map to `server/tool`.

`(apps/client-supports-apps? request)` checks whether a modern request or
legacy exchange advertises support for the MCP App HTML MIME type. Use it
in a handler if the fallback needs different behavior, not for access control.

For the iframe side, use the separate `org.clojars.roklenarcic/mcp-apps`
artifact. See the [ClojureScript MCP Apps guide](doc/apps-cljs.md) for setup.

## Resource Templates

Resource templates define URI patterns for dynamically resolved resources. Build
a wire-shaped spec with `server/resource-template` and register it with
`server/add-resource-template`:

```clojure
(server/add-resource-template server
                              (server/resource-template "file:///{temp}.txt" "general_file"
                                                        :description "General file template"
                                                        :mime-type "text/plain"
                                                        :annotations {:audience [:user :assistant]
                                                                      :priority 3.4}))

(server/remove-resource-template server "general_file")
```

The annotations map (MCP `Annotations`) attaches metadata to the template:
- `:audience` — who the resource is intended for (`:user`, `:assistant`, or both)
- `:priority` — numeric priority hint for ordering (higher = more important)

Adding a template whose `:name` matches an existing template replaces it.

`server/resource-template` also accepts `:title`, `:_meta`, and `:icons`:

```clojure
(server/add-resource-template server
                              (server/resource-template "file:///{temp}.txt" "general_file"
                                                        :description "General file template"
                                                        :mime-type "text/plain"
                                                        :title "General File"
                                                        :_meta {"com.example/category" "filesystem"}))
```

## Pagination

The `tools/list`, `prompts/list`, `resources/list`, and `resources/templates/list` operations support cursor-based pagination. Pagination is **opt-in** and disabled by default (`nil`). If your server exposes a large catalog of tools, prompts, or resources over a network, configure a page size so small list requests cannot trigger oversized responses (and use a custom indexed `Resources` provider for very large resource sets).

To enable it, pass `:page-size` (`mcp/page-size`) to `server/create-server` (or update it at runtime with `server/configure!`):

```clojure
(server/create-server
  {:server-info info
   :serde serde
   :page-size 50
   :tools [my-tool]})
```

When `:page-size` is set, list responses include a `:nextCursor` field whenever more items follow. Pass that value as the `cursor` parameter in the next request. Items are returned sorted alphabetically by name (or URI for resources). A stale or unknown cursor silently returns the first page.

## Tool Parameter Validation

The library can validate tool arguments against `:inputSchema` before invoking the handler. Validation is **opt-in** and disabled by default.

The schema is the second argument to `server/tool` (see [Tool Schemas](#tool-schemas)). No special configuration is needed on the tool itself — the same schema that is advertised to clients via `tools/list` is also used for server-side validation.

You bring your own JSON Schema validator. Three adapters are provided out of the box (one per supported Java library). Each adapter converts Clojure schema and argument data directly to the validator's native node representation without a JSON string round-trip, and caches up to 128 compiled schemas. Invalid argument errors include the instance's JSON Pointer (`#` denotes the root).

### Using networknt/json-schema-validator (recommended)

NetworkNT 3.x uses Jackson 3 and requires Java 17 or later.

```clojure
;; deps.edn
{com.networknt/json-schema-validator {:mvn/version "3.0.9"}}
```

```clojure
(require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt])

(server/create-server
  {:server-info info
   :serde serde
   :params-validator (nnt/validator) ; Draft 2020-12 by default (or {:draft :draft-07})
   :tools [my-tool]})
```

`nnt/validator` options:

| Option | Default | Description |
|---|---|---|
| `:draft` | `:draft-2020-12` | Schema draft when `$schema` is absent. Supported: `:draft-04` `:draft-06` `:draft-07` `:draft-2019-09` `:draft-2020-12`. An unsupported `$schema` dialect is rejected. |

### Using json-sKema

json-sKema uses Draft 2020-12. It resolves in-document references and bundled
metaschemas only; it never fetches external schemas.

```clojure
;; deps.edn
{com.github.erosb/json-sKema {:mvn/version "0.33.0"}}
```

```clojure
(require '[org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema])

(server/create-server
  {:server-info info
   :serde serde
   :params-validator (skema/validator)
   :tools [my-tool]})
```

### Using harrel/json-schema

Harrel defaults to Draft 2020-12 when `$schema` is absent. No Jackson dependency is required — pass your JSON `Serializer` so Harrel can parse its bundled metaschemas while wrapping Clojure schema and argument maps directly.

```clojure
;; deps.edn
{dev.harrel/json-schema {:mvn/version "1.9.1"}}
```

```clojure
(require '[org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel])

(server/create-server
  {:server-info info
   :serde serde
   :params-validator (harrel/validator serde)
   :tools [my-tool]})
```

### How validation works

When a `tools/call` request arrives:

1. If no validator is set, the tool handler is called immediately (no change in behaviour).
2. If a validator is set and the tool has an `:inputSchema`, the arguments are validated against the schema.
3. If validation **passes** (validator returns `nil`), the tool handler is invoked as normal.
4. If the **arguments are invalid**, the server returns `-32602` (Invalid Params) with the validation details and does not call the handler.
5. If the **schema is invalid or the validator throws**, the server returns `-32603` (Internal Error) and does not call the handler. Details are only exposed to the client when `mcp/expose-error-messages?` is enabled.

Tools that have no `:inputSchema` are never validated even when a validator is configured.

To remove the validator at runtime, pass `nil` to `server/configure!`:

```clojure
(server/configure! server {:params-validator nil})
```

### Custom validators

Any object satisfying the portable `org.clojars.roklenarcic.mcp-schema/SchemaValidator` protocol works (shared between `mcp-server` and `mcp-apps`):

```clojure
(require '[org.clojars.roklenarcic.mcp-schema :as schema])

(def my-validator
  (reify schema/SchemaValidator
    (-validate [_ schema-map data]
      ;; return nil if valid, or a seq of error strings if invalid
      (when-not (contains? data :required-field)
        ["required-field is missing"]))))

(server/configure! server {:params-validator my-validator})
```

## Completions

Completions provide autocomplete functionality. Both targeted and default
completion handlers use the uniform 2-arity signature
`(fn [request {:keys [ref argument context]}] ...)`:

```clojure
(defn my-completion [request {:keys [ref argument context]}]
  (core/completion-result ["completion 1" "completion 2"]))

;; Add completion for a specific prompt (:prompt) or resource (:resource)
(server/add-completion server (server/completion :prompt "test-prompt" my-completion))
(server/remove-completion server :prompt "test-prompt")
```

You can also set a default completion handler for unmatched requests:

```clojure
(server/set-completion-handler
  server
  (fn [request {:keys [ref argument context]}]
    (core/completion-result ["completion 1" "completion 2"])))
```

### Completion Context

Clients can include previously resolved arguments in a completion request so
the server can suggest values based on earlier choices.
The `:context` entry in the params map carries that map (or `nil` when absent),
shaped like `{:arguments {:arg-name "value" ...}}`:

```clojure
(defn city-completion [request {:keys [argument context]}]
  (let [country (get-in context [:arguments :country])]
    (core/completion-result (cities-in country (:value argument)))))
```

## Titles and Metadata

Tools, prompts, resources, and resource templates can carry a display title
and additional metadata. Some results also support metadata:

- `:title` — human-readable display name. Clients SHOULD prefer it over the
  programmatic `name` when rendering UI. The programmatic `name` remains
  the identifier servers use for dispatch.
- `:_meta` — map of arbitrary metadata. Use it to attach
  application-specific information (categories, cost tiers, source,
  cache hints, etc.) without colliding with reserved spec fields.

### Where you can attach them

| Spec item / envelope             | Helper                              | `:title` | `:_meta` |
| -------------------------------- | ----------------------------------- | -------- | -------- |
| Tool definition                  | `server/tool`                       | yes      | yes      |
| Prompt definition                | `server/prompt`                     | yes      | yes      |
| Resource description             | `core/resource-desc` / `server/resource-spec` | yes      | yes      |
| Resource template                | `server/resource-template`          | yes      | yes      |
| Resource link content            | `core/resource-link`                | yes      | yes      |
| Text, image, audio content blocks  | `core/*-content`                    | n/a      | yes      |
| Embedded resource block          | `core/embedded-content`             | n/a      | yes      |
| Resource content item            | `core/resource`                     | n/a      | yes      |
| Tool result envelope             | `core/tool-result` / `core/tool-error` | n/a      | yes      |
| Prompt result envelope           | `core/prompt-result`                   | n/a      | yes      |
| Resource read result envelope    | `core/resource-result`                 | n/a      | yes      |
| Completion result envelope       | `core/completion-result`               | n/a      | yes      |

### Verbatim wire encoding for `:_meta`

No keys are rewritten on the way to the wire, and `:_meta` is copied
through untouched. This lets you put reverse-DNS
identifiers, snake_case keys, or any other custom-formatted keys into
`:_meta` and have them appear exactly as written:

```clojure
{:_meta {"com.example/cost-tier" "premium"
         "com.example/cache_hint" "skip"
         :keep-as-is "verbatim"}}
```

On the way in, `core/request-meta` (see
[Request Metadata](#request-metadata)) normalizes top-level keys of the inbound
`:_meta` map to strings (preserving nested values untouched), and `core/meta-get`
reads a string or keyword key from any metadata/wire map.

## Client Communication

Logging, progress, request metadata, and cancellation live in `core` and work
uniformly across both eras. Server-to-client roots, sampling, and elicitation
requests are legacy only and live in `org.clojars.roklenarcic.mcp-server.legacy`;
the modern era uses [Multi Round-Trip Requests](#multi-round-trip-requests).

### Logging

Send log messages to the client:

```clojure
(core/log-msg request :info "tool.weather" "Fetching weather data from weather.com" 
              {:credits-left 20000})
```

Under MCP 2026-07-28, `core/log-msg` only sends messages if the request asked
for them (log level in `_meta`). Logging is deprecated in MCP 2026-07-28
(SEP-2577): `core/log-msg` still works on modern requests but logs a warning on
first use. Log to stderr (stdio) or use OpenTelemetry instead.

### Progress Reporting

Report progress updates during long-running operations:

```clojure
;; Simple progress message
(core/report-progress request {:message "Processing data..."})

;; Progress with completion percentage
(core/report-progress request {:progress 50 :total 100 :message "Halfway done..."})

;; Full progress information
(core/report-progress request {:progress 75 
                               :total 100 
                               :message "Almost finished processing..."})
```

Progress reporting returns `true` if the progress was sent to the client, or `false` if there's no progress token available (which means the client didn't request progress updates) or no channel to send it on.

### Listing Roots

*Legacy only (`org.clojars.roklenarcic.mcp-server.legacy`).* Roots can be listed via `exchange`, returning a CompletableFuture. If client declares the ability to notify on root list
changes, then the roots are cached, with cached being cleared based on client's notification.

```clojure
;; Basic root listing
(.thenApply (legacy/list-roots exchange) 
            (fn [roots]
              (mapv (fn [{:keys [name uri]}]
                      (println "Client root" name "at" uri))
                    roots)))

;; With progress callback
(.thenApply (legacy/list-roots exchange 
                               (fn [progress]
                                 (println "Root listing progress:" (:message progress))))
            (fn [roots]
              (println "Got" (count roots) "roots")))
```

### Roots Change Notifications

Register callbacks for when client roots change (legacy only):

```clojure
(legacy/set-roots-changed-callback session (fn [exchange] ...))
```

### Sampling

*Legacy only (`org.clojars.roklenarcic.mcp-server.legacy`).* Request text generation from the client:

```clojure
;; Simple sampling request
(legacy/sampling-request "Simple sampling"
                         (legacy/model-preferences [{:name "claude-3"}] nil nil) 
                         nil 
                         nil)

;; Complex sampling with embedded resources
(legacy/sampling-request [(core/message :user 
                                        (core/embedded-content
                                          (core/resource "Complex sampling param"
                                                         "text/plain"
                                                         "file://some-file.txt")
                                          {:annotations (core/content-annotations :priority 0.5 :audience :assistant)}))]
                         (legacy/model-preferences [{:name "claude-3"}] nil nil)
                         "System prompt"
                         15555) ; max tokens

;; Basic execution (returns nil if client doesn't support it)
(some-> (legacy/sampling exchange sampling-req)
        (.thenApply (fn [sampling-result]
                      ;; Result format:
                      ;; {:role "assistant",
                      ;;  :content {:type "text", :text "Response text"},
                      ;;  :model "claude-3-sonnet-20240307",
                      ;;  :stopReason "endTurn"}
                      ...)))

;; With progress callback to monitor generation progress
(some-> (legacy/sampling exchange 
                         sampling-req
                         (fn [progress]
                           (println "Sampling progress:" (:message progress)
                                    (:progress progress) "/" (:total progress))))
        (.thenApply (fn [sampling-result]
                      (println "Generation complete:" (:content sampling-result)))))
```

### Elicitation

> Server-to-client elicitation, sampling and roots requests are only available
> to legacy (2025-11-25 and earlier) clients via `org.clojars.roklenarcic.mcp-server.legacy`.
> Under the modern era use `core/input-required` (see [Multi Round-Trip Requests](#multi-round-trip-requests)).

Elicitation lets a server ask the user (via the client) for structured
input mid-flight. Unlike sampling, the client doesn't generate the
response with an LLM — it presents the request to the user and returns
their answer. The schema is constrained: a flat object schema with
primitive properties.

```clojure
;; Returns CompletableFuture, or nil if client doesn't support elicitation
(some-> (legacy/elicitation
          exchange
          "Please confirm before deleting these files:"
          (server/obj-schema
            "Confirmation"
            {:confirm  (server/bool-schema "Confirm deletion")
             :reason   (server/str-schema "Optional comment" nil)}
            ["confirm"]))
        (.thenApply (fn [{:keys [action content]}]
                      ;; action is one of "accept", "decline", "cancel"
                      ;; content is the user's response (a map) when action = "accept"
                      (case action
                        "accept"  (do-the-deletion content)
                        "decline" (log-decline content)
                        "cancel"  (log-cancel)))))

;; With progress callback
(some-> (legacy/elicitation exchange message json-schema
                            (fn [progress]
                              (println "Elicitation progress:" (:message progress))))
        (.thenApply ...))
```

The result envelope contains `:action` (one of `"accept"`, `"decline"`,
`"cancel"`) and, when accepted, `:content` carrying the user's response
matching the requested schema.

Use `legacy/elicitation-url` for URL-mode elicitation, when the user must finish an interaction outside the client (for example, signing in at a URL). The client shows the URL to the user and answers the request once the user responds. When the out-of-band interaction completes, call `legacy/notify-elicitation-complete` with the same `elicitation-id` so the client can retry the original request:

```clojure
(legacy/elicitation-url exchange
                        "Connect your account to continue."
                        "https://auth.example.com/connect"
                        elicitation-id)

;; Later, once the user has finished in the browser
(legacy/notify-elicitation-complete session elicitation-id)
```

Both are legacy only (2025-11-25 and earlier).

## Multi Round-Trip Requests

MCP 2026-07-28 replaces server-to-client requests with Multi Round-Trip Requests:
a tool, prompt or resource handler returns `core/input-required` with the input
it needs; the client gathers it and retries the request, and the handler is
called again with the responses. This is **modern only**: a legacy handler
returning `input-required` gets an internal error. Legacy handlers use
`legacy/elicitation`, `legacy/sampling` and `legacy/list-roots` instead.

```clojure
(server/tool "delete-files" schema
  (fn [request {:keys [paths]}]
    (if-let [{:keys [confirm]} (core/input-responses request)]
      (if (= "accept" (:action confirm))
        (do (delete! paths) "Deleted")
        "Cancelled")
      (core/input-required
        {"confirm" (core/elicitation-input
                     "Delete these files?"
                     (server/obj-schema nil {:ok (server/bool-schema "Confirm")} ["ok"]))})))
  :description "Deletes files")
```

Input request constructors: `core/elicitation-input`, `core/elicitation-url-input`,
and (deprecated in MCP 2026-07-28 by [SEP-2577](https://modelcontextprotocol.io/seps/2577-deprecate-roots-sampling-and-logging.md))
`legacy/sampling-input`, `legacy/roots-input`—they still work but log a warning
on first use. `core/input-responses` returns a map of
the request keys (as parsed by the configured JSON adapter) to the client's results,
exactly as the client sent them. The continuation-style `mrtr/=>` API preserves
the string or keyword keys declared in its input map.

An optional opaque `request-state` string (second argument to `input-required`)
is echoed back by the client and available via `core/request-state`. It is
attacker-controlled. The `org.clojars.roklenarcic.mcp-server.request-state`
namespace provides state providers that turn a value into such a string and
verify it on the way back in:

| Provider | requestState | Client can read the value |
|---|---|---|
| `hmac-provider` | serialized value + HMAC-SHA256 | yes |
| `ed25519-provider` | serialized value + Ed25519 signature | yes |
| `aes-gcm-provider` | AES-GCM encrypted value (128- or 256-bit key) | no |
| `kv-provider` | random 256-bit handle, value kept in a `KVStore` (`memory-store` provided) | no |

Every state has a positive integer expiry (`:ttl-ms`, default 15 minutes) and a
binding that must be equal on emit and recall (e.g., the authenticated principal
and the operation). Signed and encrypted providers take a `:serializer` (see
[Serializers](#json-serializers)); EDN or Nippy preserve Clojure types.

- **Single process, resets allowed:** pass `:auto` (e.g., `(rs/aes-gcm-provider
  :auto {:serializer (edn/serde)})`) and construct the provider once and reuse
  it. Restarting the process, recreating the provider, or routing a retry to
  another independently keyed process invalidates in-flight tokens.
- **Multiple servers or restart survival:** pass a shared persistent key via
  `rs/aes-key`, `rs/hmac-key`, or an Ed25519 key pair.
- **Zero-downtime key rotation:** pass a key-ring map (`{:kid "k2" :keys {"k1"
  old-key "k2" new-key}}`); start with a one-key ring if rotation is planned,
  since switching from a single-key empty `kid` invalidates in-flight tokens.
  See [Key Rotation & Nonce Limits](doc/mrtr.md#key-rotation--nonce-limits).

Signed and encrypted providers bound encoded token size with `:max-token-bytes`
(default 512 KiB; pass `nil` to opt out), rejecting oversized incoming tokens as
`:malformed` before decoding/crypto and throwing `::rs/token-too-large` on
oversized emissions. KV tokens are fixed-size (`k1.` plus 43 Base64url
characters).

```clojure
(require '[org.clojars.roklenarcic.mcp-server.request-state :as rs]
         '[org.clojars.roklenarcic.mcp-server.serialization.edn :as edn])

;; Construct once and reuse. Pass a shared persistent key or key ring when
;; tokens must survive restarts or cross servers.
(def states (rs/aes-gcm-provider :auto {:serializer (edn/serde) :ttl-ms 600000}))

(fn [request {:keys [paths]}]
  (let [principal (::principal (core/transport-meta request))
        _ (when-not (:id principal)
            (throw (ex-info "Authenticated caller required" {})))
        binding {:principal (:id principal) :operation ["tools/call" "delete-files"]}]
    (if-let [token (core/request-state request)]
      (let [{:keys [step]} (rs/recall-state states binding token)]
        ...)
      (core/input-required {"confirm" (core/elicitation-input "Delete?" schema)}
                           (rs/emit-state states binding {:step 1})))))
```

On recall, the binding is checked before expiry so wrong bindings report
`:binding-mismatch` instead of leaking expiry. Unusable tokens throw `ex-info`
with the uniform message `"Invalid request state"`, `:type ::rs/invalid-state`,
and a `:reason` (`:missing`, `:malformed`, `:verification-failed`, `:expired`,
`:binding-mismatch`, `:not-found`) in `ex-data` for server-side diagnostics (not
client responses). Tokens remain replayable until they expire; neither signing,
encryption, nor `kv-provider` prevents replay within the expiry window.
`memory-store` evicts expired entries lazily on lookup and during throttled
sweeps on writes (`:cleanup-interval-ms`, default 1000 ms), with no background
thread—call `rs/cleanup!` explicitly if an idle store needs reclaiming.

If the client did not declare the needed capability (e.g. `elicitation`), the
request fails with `-32021` MissingRequiredClientCapability.

### Continuation-style MRTR

`mrtr/defn` loads `org.clojure/tools.analyzer.jvm` on demand at compile time. The
dependency is included by default so MRTR functions can be loaded from source.
Applications that do not compile MRTR functions at runtime (including AOT-only
deployments) can exclude `org.clojure/tools.analyzer.jvm` and its transitive
dependencies from their runtime classpath. Keep it on the AOT build classpath.

Define suspending functions with `mrtr/defn` (taking only the domain arguments;
call `(mrtr/current-request)` to access the active round's `core/Request`) and
use `mrtr/=>` with automatic lexical capture (direct global Var reads in an
enclosing expression are late-bound on resume; use `let` to snapshot a Var
before suspending). `(mrtr/handler f)` adapts the function into a standard MCP
handler with a process-local memory store and secure random handles, supporting
arbitrary captured objects. With serialization-backed providers
(`request-state/aes-gcm-provider`, `hmac-provider`, `ed25519-provider`),
`mrtr/handler` automatically validates portable plain-data captures at
suspension time (override via `:check-portable?`).
See [Storage and portability](doc/mrtr.md#storage-and-portability).

```clojure
(mrtr/defn confirm [{:keys [amount]}]
  (let [{:keys [answer]} (mrtr/=> {:answer (core/elicitation-input "Proceed?" schema)})]
    (process-answer amount answer)))

(def handler (mrtr/handler confirm))
```

When serving authenticated callers, pass a shared `:additional-binding` callback
`(fn [request & _args] ...)` in the options map to `mrtr/handler`, reading
verified identity from `core/transport-meta` (never `core/request-meta`) and
failing when required identity is missing. See
[Binding Tokens to Callers](doc/mrtr.md#binding-tokens-to-callers) and the
[MRTR Continuations Guide](doc/mrtr.md) for retry behavior, capture rules,
and shared storage.

## Subscriptions

`core/notification-sender` returns a sender `(fn [method params] ...)`. The
library builds and serializes the JSON-RPC notification envelope. It returns `nil` when no channel is
available (for example, an HTTP request answered with plain JSON). On HTTP it
writes only to the originating request's SSE response stream while that stream
is open; on stdio it writes to the output stream. Use it for notifications
associated with that request; client input is requested through MRTR. Sending
failures propagate as exceptions; the sender's return value is not a delivery
acknowledgement.

Modern clients open `subscriptions/listen` streams to receive list-changed and
resource-updated notifications. Each HTTP listen request has its own SSE
response stream; on stdio, subscriptions share the output and are identified by
their subscription IDs. Changes to the session template (adding or removing
tools, prompts, or resource templates) are delivered automatically. See
[background resource notifications](#background-resource-notifications) for
changes originating in application code. Use `server/stop-subscriptions` to end
the streams gracefully on shutdown.

Currently, the server matches modern resource updates by URI across active
subscriptions. A custom `Resources` provider can apply requester-specific rules
to listing and reading resources, but its subscription methods are only called
for legacy requests. See [Resource Subscriptions](doc/resource-lookup.md#resource-subscriptions)
for the current behavior and the proposed provider-owned design.

## Customizing the dispatch

See [Dispatch Table and Application Handlers](#dispatch-table-and-application-handlers)
for the distinction between protocol endpoints and registered application callbacks.

`server/make-dispatch` returns a dispatch with a legacy and a modern table;
middleware passed to it is applied to both. Add custom methods with
`server/assoc-method`, which applies the era specific middleware (initialization
check for legacy, `_meta` validation and result decoration for modern):

```clojure
(-> (server/make-dispatch)
    (server/assoc-method "x/hello" (fn [rpc-session req-meta params] {:hi true}))
    (server/add-async-to-dispatch bounded-executor))
```

A plain map dispatch (the pre 2026-07-28 API) is still accepted and used as the
legacy table.

## Request Metadata

Every MCP request can carry a top-level `:_meta` map (MCP 2025-06-18).
Handlers can read it with `core/request-meta`:

```clojure
(defn my-tool [request args]
  (let [meta (core/request-meta request)
        trace-id (get meta "com.example/trace-id")]
    (when trace-id
      (log/info "Tool called with trace" trace-id))
    ...))
```

Top-level keys of the returned map are consistently normalized to strings
(preserving nested values untouched), so `(get meta "progressToken")` and
`(get meta "com.example/trace-id")` work uniformly regardless of JSON adapter.
Use `core/meta-get` to look up keys (string or keyword) in any metadata or wire
map that may contain reverse-DNS keys. Use `core/request-meta` to read
correlation IDs, feature flags, or any other request-scoped metadata the client
decides to attach.

`core/request-meta` returns `nil` when the client did not include `:_meta`.

### Cancelling Server Requests to Client

*Legacy only.* When your server makes requests to the client (`list-roots`, `sampling`), you can cancel them using the `CompletableFuture` cancel method. When cancelled with `mayInterruptIfRunning=true`, the client is automatically notified:

```clojure
;; Start a request to the client
(let [future (legacy/sampling exchange sampling-req)]
  ;; Cancel it if needed (notifies client)
  (.cancel future true)  ; true = mayInterruptIfRunning, sends cancellation notification to client
  
  .....
  )
```

If future is derefed it will throw an Exception (as per usual Future contract).

### Handling Client Cancellation Requests

When the client cancels a request to your server (like a tool call), your handlers can detect this and respond appropriately:

Use `core/cancelled-future` in either era. Legacy clients and modern
stdio clients cancel with `notifications/cancelled`. Modern HTTP clients cancel
by closing the response stream; keep-alive writes or the `:register-cancel`
integration detect the disconnect. Modern HTTP rejects `notifications/cancelled`.

The future completes with a cancellation reason if the request is cancelled,
or returns `nil` when cancellation tracking is unavailable (such as out-of-band
exchanges, notifications, or modern HTTP JSON responses without
`:register-cancel`).

```clojure
(defn long-running-tool [request arguments]
  (when-let [cancelled (core/cancelled-future request)]
    (.thenAccept cancelled
                 (fn [reason]
                   (println "Client cancelled:" reason))))
  ;; Do the tool's work and return its result independently of the callback.
  "Tool result")
```
The result of a cancelled request is discarded.

## Logging

This project uses `clojure.tools.logging` for internal logging.

## Middleware

Dispatch table of JSON-RPC handlers can be modified using a middleware pattern, similar to Ring middleware.
Dispatch handlers and middleware-wrapped handlers are called with three arguments:

- `rpc-session`: the session atom
- `req-meta`: request-specific metadata
- `params`: parsed JSON-RPC method params

```clojure
(rpc/with-middleware dispatch-table [[middleware1]
                                     [middleware2 :param1 :param2]])
```

The handlers in the dispatch table will be changed to:

```clojure
(-> handler
    (middleware2 :param1 :param2)
    (middleware1))
```

Note that this is how Reitit works, `middleware1` is outer-most.

Here's an HTTP credential middleware example using identity attached by your
authentication middleware to the Ring request map:

```clojure
(defn wrap-check-credentials
  "Checks credentials"
  [handler]
  (fn check-credentials [rpc-session req-meta params]
    (if (:user-id req-meta)
      (handler rpc-session req-meta params)
      (core/invalid-params "Wrong access."))))
```

Middleware can be supplied to the dispatch table creation function:

```clojure
(server/make-dispatch middleware)
```

## Errors

Uncaught handler exceptions are logged on the server. Clients get JSON-RPC error
`-32603` with the message `Internal server error` and no exception data. If a handler
needs to explain an expected failure, return a `core/invalid-params`,
`core/internal-error`, or another `JSONRPCError` with a client-safe message and data.

In a trusted development environment, opt into sending handler exception messages
to clients by setting `:expose-error-messages?` (`mcp/expose-error-messages?`):

```clojure
(server/create-server {:server-info server-info
                       :serde serde
                       :expose-error-messages? true})
```

This applies to both protocol eras. Transport fallback errors, such as HTTP
response serialization failures, remain generic. Leave this option off in
production: exception messages can contain sensitive information.

Dispatch middleware can also customize error handling. `json-rpc/wrap-error`
respects the session setting unless its options map explicitly sets
`:expose-message?` for the wrapped handler.

## License

This project is licensed under the [MIT License](LICENSE).

Copyright (c) 2025-2026 Rok Lenarčič
