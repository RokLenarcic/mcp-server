# WebSocket Transport (Beta)

> [!NOTE]
> WebSocket transport is currently **beta** and is not part of the standard MCP
> specification (it is provided as a custom transport for environments where you
> control both client and server). Its API and options may still change.

WebSocket lets you run requests and subscriptions over a single connection.
It supports both modern (`2026-07-28`) and legacy (`initialize` handshake)
MCP messages.

## Ring Example (Jetty)

To try this with the [Quick Start](../README.md#quick-start) server, add
`ring/ring-jetty-adapter {:mvn/version "1.15.6"}` to `:deps` and start a REPL.
This example uses Java 21+ virtual threads for inbound and outbound work.

```clojure
(require '[weather :refer [srv]]
         '[org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
         '[org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
         '[ring.adapter.jetty :as jetty])

(def conns (ws/connections))
(def inbound (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor))
(def outbound (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor))

(def ws-handler
  (ws-ring/ring-handler srv
                        {:allowed-hosts ["127.0.0.1"]
                         :allowed-origins ["http://127.0.0.1:8080"]
                         :inbound-executor inbound
                         :outbound-executor outbound
                         :connections conns}))

(def jetty-server
  (jetty/run-jetty ws-handler {:host "127.0.0.1" :port 8080 :join? false}))
```

Connect to `ws://127.0.0.1:8080/` and send the [stdio example's JSON request](../examples/README.md#weather-over-stdio)
as a single text message. When you're done, close the connections (status
`1001` Going Away), stop Jetty, and shut down the executors:

```clojure
@(ws/close-all! conns)
(.stop jetty-server)
(.shutdown inbound)
(.shutdown outbound)
```

> [!WARNING]
> **Set `:outbound-executor` when using Ring WebSockets with keep-alive enabled.**
> The Ring adapter sends `ring.websocket/ping` synchronously. With the default
> `nil` executor, a blocked ping can delay pings and timeout checks for every
> connection sharing the scheduler. Pass an executor as above or disable
> keep-alive with `:ping-interval nil` if you don't need it.

## Choosing an adapter

- **Ring 1.11+:** `org.clojars.roklenarcic.mcp-server.server.websocket.ring`
  provides `ws-ring/ring-handler` with both 1-arity and 3-arity Ring conventions
  and non-blocking 4-arity `ring.websocket/send` on async sockets.
- **Other servers:** `org.clojars.roklenarcic.mcp-server.server.websocket`
  provides `ws/connect`, `ws/connections`, and `ws/close-all!` without a Ring,
  Jetty, or Netty dependency. Wire `:send-async-fn` (preferred, non-blocking)
  or `:send-fn`, plus `:ping-fn` and `:close-fn`.

## Per-Connection Limits & Backpressure

`:on-text` checks the message size and parses JSON on the calling thread.
If your adapter offloads `:on-text`, preserve wire order with a serial queue
per connection. `:inbound-executor` controls dispatch after parsing.

The inbound FIFO mailbox queues parsed messages for dispatch. The outbound
mailbox serializes writes, takes turns serving subscriptions, and coalesces
keep-alive pings. With `:inbound-executor` configured, a separate mailbox
handles cancellations and legacy client replies on an internal executor.
Both incoming queues are independently bounded by `:inbound-buffer-size`.
When virtual threads are unavailable, the internal executor uses a shared
daemon pool with up to 16 workers and 256 queued mailbox drains. If it rejects
a drain because the pool is saturated, the affected connection closes with
`1011`.

Each WebSocket connection enforces four independent **per-connection** limits
(total open connections are left to your HTTP server, proxy, or Ring
middleware). All limits follow the universal rule: **omitted = default; `nil` =
disabled / unlimited; positive integer = active bound** (`0` or negative
throws).

| Option | Default | What it limits | When reached |
|---|---|---|---|
| `:max-in-flight` | `8` (`nil` = unlimited) | Concurrent unfinished non-subscription requests and async notifications on one connection | Pauses inbound draining (no thread blocked); further frames queue in `:inbound-buffer-size` until a running handler finishes |
| `:inbound-buffer-size` | `256` (`nil` = unlimited) | Incoming frames queued waiting to be dispatched | Closes the connection with `1008` |
| `:outbound-buffer-size` | `256` (`nil` = unlimited) | Outbound frames/events queued waiting to be written to the socket | Closes the connection with `1008` |
| `:max-subscriptions` | `16` (`nil` = unlimited) | Active modern `subscriptions/listen` streams on one connection | Rejects the new request with JSON-RPC `-32000` (connection stays open) |

A few interactions worth knowing:

- **Sync vs. async handlers:** The inbound mailbox starts frames one at a time.
  A synchronous handler keeps the drain loop busy so at most 1 request runs per
  connection while extra frames queue in `:inbound-buffer-size`. An async
  handler (returning a `CompletableFuture`) lets the mailbox start up to
  `:max-in-flight` requests concurrently, then pauses draining and queues bursts
  in `:inbound-buffer-size` instead of failing them—keeping a single client from
  saturating a shared handler pool.
- **Cancellation and client replies:** `notifications/cancelled` and legacy
  client responses bypass the inbound queue even when it is paused or busy.
  Requests are tracked before queueing. If cancellation takes effect while a
  request is queued, its handler is skipped and no response is sent.
- **Subscriptions and `:outbound-buffer-size`:** Each active subscription holds
  at most one pull-ticket in the outbound mailbox at a time. Updates for the
  same list kind or resource URI coalesce in the listener's own pending map
  (bounded by `:max-subscription-uris`), so a burst of subscription
  notifications does not overflow `:outbound-buffer-size` on its own.

## Options Reference

`ws/connect` and `ws-ring/ring-handler` accept:

- `:max-message-bytes` — max UTF-8 bytes per incoming text frame (default: 4 MiB, `nil` disables; violation closes with `1009`). Binary frames close with `1003`.
- `:outbound-buffer-size` — max queued outbound frames/events per connection (default: 256, `nil` disables; overflow closes with `1008`).
- `:inbound-buffer-size` — max queued incoming frames waiting to dispatch (default: 256, `nil` disables; overflow closes with `1008`).
- `:max-in-flight` — max concurrent non-subscription requests and async notifications per connection (default: 8, `nil` disables); when reached, inbound draining pauses and further frames wait in the inbound mailbox up to `:inbound-buffer-size`.
- `:max-subscriptions` — max concurrent `subscriptions/listen` streams per connection, separate from `:max-in-flight` (default: 16, `nil` removes the cap; excess gets `-32000`).
- `:inbound-executor` / `:outbound-executor` — optional `java.util.concurrent.Executor`s for draining inbound and outbound mailboxes (`nil` by default, drains inline). Set `:outbound-executor` for Ring keep-alive as described above. Use separate pools if using fixed-size executors so outbound stalls cannot starve inbound dispatch.
- `:ping-interval` — seconds between keep-alive ticks (default: `15`; `nil` disables pings and timeout checks). Each tick queues a ping in FIFO order unless one is already queued or being written. Pings count toward `:outbound-buffer-size`; queuing one on a full buffer closes the connection with `1008`.
- `:ping-timeout` — seconds to wait for a pong or inbound text frame (default: `45`; `nil` disables the timeout). The timer starts on the first ping tick after connection or inbound activity, so time spent waiting in the outbound queue counts. Subsequent ticks check the deadline and close unresponsive connections with `1011`. Ring WebSockets wire `on-pong` automatically; custom `ws/connect` callers that do not wire `:on-pong` must set `:ping-timeout nil`.
- `:connections` — optional set from `(ws/connections)` for tracking connections and graceful `ws/close-all!`.

Set `:subscriptions? false` on `server/create-server` to disable modern subscriptions across all transports.
Set `:timeout` in seconds on each [legacy client request](legacy.md#legacy-server-to-client-rpc).

`ws-ring/ring-handler` additionally accepts:

- `:allowed-hosts` / `:allowed-origins` — the same [host and origin checks](http.md#host-and-origin-checks) as HTTP, applied before upgrade (returning `403`, strongly recommended to prevent Cross-Site WebSocket Hijacking).
- `:subprotocols` / `:require-subprotocol?` — optional `Sec-WebSocket-Protocol` negotiation (`400` when required and unmatched).

See [Denial of Service Mitigation](dos-mitigation.md) for deployment hardening.
