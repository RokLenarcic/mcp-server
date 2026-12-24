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
This example uses separate Java 21+ virtual thread executors for handlers and socket writes.
The local demo shares one queue across all connections. For production,
authenticate the upgrade request and use the [per-user dispatch example](async.md#fair-scheduling-across-clients)
to cap each user's backlog at 128 operations across their connections.

```clojure
(require '[weather :refer [srv]]
         '[org.clojars.roklenarcic.mcp-server.server :as server]
         '[org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
         '[org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
         '[ring.adapter.jetty :as jetty])

(def conns (ws/connections))
(def workers (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor))
(def outbound (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor))

(def original-dispatch (:dispatch @srv))
(server/configure! srv
  {:dispatch (server/add-async-to-dispatch original-dispatch
               {:executor workers :max-in-flight 32 :queue-capacity 256})})

(def ws-handler
  (ws-ring/ring-handler srv
                        {:allowed-hosts ["127.0.0.1"]
                         :allowed-origins ["http://127.0.0.1:8080"]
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
(server/configure! srv {:dispatch original-dispatch})
(.shutdown workers)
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

Call `:on-text` serially in wire order. It checks size, parses JSON and
dispatches on the caller's thread. With plain dispatch, a synchronous handler
blocks the next frame, including a cancellation or a legacy client reply.
Returning a `CompletableFuture` frees the caller, but WebSocket puts no limit
on unfinished ordinary requests or notifications.

Use [scheduled dispatch](async.md#fair-scheduling-across-clients) to offload
handlers and bound outstanding work. Limits apply across all connections and
transports sharing the dispatch. A full scheduler queue returns JSON-RPC `429`
for that request and leaves the socket open. Cancellations and legacy client
replies run inline even when workers are busy. Cancelling a queued request
skips the handler and suppresses the response.

Replacing `:dispatch` with `server/configure!` affects the next frame on
existing connections as well as new ones. Already submitted and queued work
stays with the previous dispatch.

Each connection has its own subscription limit and outbound mailbox. The
writer serializes sends and pings. Each subscription queues at most one
ticket at a time; updates for the same list or resource URI coalesce.
On outbound overflow, the connection stops accepting frames. After any active
send, the writer cancels outstanding requests and closes the socket. `:closed`
completes with `nil` after cleanup. Configure a socket write timeout:
`:ping-timeout` cannot interrupt a send. Async send and ping callbacks must
eventually call `succeed` or `fail`, including on disconnect.

## Options Reference

`ws/connect` and `ws-ring/ring-handler` accept:

- `:max-message-bytes` — max UTF-8 bytes per incoming text frame (default: 4 MiB, `nil` disables; violation closes with `1009`). Binary frames close with `1003`.
- `:outbound-buffer-size` — max queued outbound frames/events per connection (default: 256, `nil` disables; overflow closes with `1008`).
- `:max-subscriptions` — max concurrent `subscriptions/listen` streams per connection (default: 16, `nil` removes the cap; excess gets `-32000` and the connection stays open).
- `:outbound-executor` — optional `java.util.concurrent.Executor` for socket writes (`nil` by default, drains inline). Set it for Ring keep-alive as described above. Use a separate pool from handler dispatch.
- `:ping-interval` — seconds between keep-alive ticks (default: `15`; `nil` disables pings and timeout checks). Each tick queues a ping in FIFO order unless one is already queued or being written. Pings count toward `:outbound-buffer-size`; queuing one on a full buffer closes the connection with `1008`.
- `:ping-timeout` — seconds to wait for a pong or inbound text frame (default: `45`; `nil` disables the timeout). The timer starts on the first ping tick after connection or inbound activity, so time spent waiting in the outbound queue counts. Subsequent ticks check the deadline and close unresponsive connections with `1011`. Ring WebSockets wire `on-pong` automatically; custom `ws/connect` callers that do not wire `:on-pong` must set `:ping-timeout nil`.
- `:connections` — optional set from `(ws/connections)` for tracking connections and graceful `ws/close-all!`.

Set `:subscriptions? false` on `server/create-server` to disable modern subscriptions across all transports.
Set `:timeout` in seconds on each [legacy client request](legacy.md#legacy-server-to-client-rpc).

`ws-ring/ring-handler` additionally accepts:

- `:allowed-hosts` / `:allowed-origins` — the same [host and origin checks](http.md#host-and-origin-checks) as HTTP, applied before upgrade (returning `403`, strongly recommended to prevent Cross-Site WebSocket Hijacking).
- `:subprotocols` / `:require-subprotocol?` — optional `Sec-WebSocket-Protocol` negotiation (`400` when required and unmatched).

See [Denial of Service Mitigation](dos-mitigation.md) for deployment hardening.
