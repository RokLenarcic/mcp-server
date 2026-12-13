# WebSocket Transport (Beta)

> [!NOTE]
> WebSocket transport is currently **beta** and is not part of the standard MCP
> specification (it is provided as a custom transport for environments where you
> control both client and server). Its API and options may still change.

WebSocket support serves both modern (`2026-07-28`) and legacy (`initialize`
handshake) MCP messages over a single multiplexed connection. Each connection
uses two bounded single-flight FIFO mailboxes (`mailbox.clj`)—one outbound
(serializing writes, pulling conflated subscription notifications per listener
for round-robin fairness, and coalescing keep-alive pings) and one inbound
(bounding queued frames and isolating worker pools from flooding clients, with
fast-path dispatch for `notifications/cancelled` and legacy client responses).

Two layers are provided:

- `org.clojars.roklenarcic.mcp-server.server.websocket` — container-agnostic
  connection engine with no Ring/Jetty/Netty dependency (`ws/connect`,
  `ws/connections`, `ws/close-all!`). Wire `:send-async-fn` (preferred,
  non-blocking) or `:send-fn`, plus `:ping-fn` and `:close-fn`, for any
  WebSocket server library.
- `org.clojars.roklenarcic.mcp-server.server.websocket.ring` — Ring 1.11+
  `ring.websocket` handler (`ws-ring/ring-handler`) supporting both 1-arity and
  3-arity Ring conventions and non-blocking 4-arity `ring.websocket/send`.

> [!WARNING]
> **Set `:outbound-executor` when using Ring WebSockets with keep-alive enabled.**
> Even when Ring sends text frames asynchronously, the Ring adapter sends
> `ring.websocket/ping` synchronously. Keep-alive is enabled by default, and
> with `:outbound-executor` left at its default of `nil`, pings run on one
> scheduler thread shared by all WebSocket connections in the process. A blocked
> ping can delay keep-alive pings and configured ping timeout checks for every
> connection. Pass an outbound executor as shown below, or set
> `:ping-interval-ms` to `nil` to disable keep-alive if you don't need it.

## Ring Example (Jetty)

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
         '[org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
         '[ring.adapter.jetty :as jetty])

(def conns (ws/connections))

(def ws-handler
  (ws-ring/ring-handler server
                        {:allowed-hosts ["localhost"]
                         :allowed-origins ["http://localhost:8080"]
                         :inbound-executor (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor)
                         :outbound-executor (java.util.concurrent.Executors/newVirtualThreadPerTaskExecutor)
                         :connections conns}))

(def jetty-server (jetty/run-jetty ws-handler {:port 8080 :join? false}))

;; On shutdown, close all active WebSocket connections with 1001 Going Away:
@(ws/close-all! conns)
```

## Per-Connection Limits & Backpressure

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
| `:max-subscriptions` | `16` (`nil` = unlimited; `:subscriptions? false` disables) | Active modern `subscriptions/listen` streams on one connection | Rejects the new request with JSON-RPC `-32000` (connection stays open) |

A few interactions worth knowing:

- **Sync vs. async handlers:** The inbound mailbox starts frames one at a time.
  A synchronous handler keeps the drain loop busy so at most 1 request runs per
  connection while extra frames queue in `:inbound-buffer-size`. An async
  handler (returning a `CompletableFuture`) lets the mailbox start up to
  `:max-in-flight` requests concurrently, then pauses draining and queues bursts
  in `:inbound-buffer-size` instead of failing them—keeping a single client from
  saturating a shared handler pool. `notifications/cancelled` and legacy client
  responses bypass the inbound queue on a fast path so in-flight requests can
  still be cancelled while the mailbox is paused or busy.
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
- `:subscriptions?` — boolean enabling modern `subscriptions/listen` streams on this connection (default: `true`; `false` rejects with `-32000`).
- `:max-subscriptions` — max concurrent `subscriptions/listen` streams per connection, separate from `:max-in-flight` (default: 16, `nil` removes the cap; excess gets `-32000`).
- `:inbound-executor` / `:outbound-executor` — optional `java.util.concurrent.Executor`s for draining inbound and outbound mailboxes (`nil` by default, drains inline). Set `:outbound-executor` for Ring keep-alive as described above. Use separate pools if using fixed-size executors so outbound stalls cannot starve inbound dispatch.
- `:ping-interval-ms` — idle keep-alive ping interval in ms (default: `15000`; `nil` disables).
- `:ping-timeout-ms` — dead-peer timeout in ms after an unanswered ping (default: `45000`, closes with `1011`; `nil` disables). Ring WebSockets wire `on-pong` automatically; custom `ws/connect` callers that do not wire `:on-pong` must set `:ping-timeout-ms nil` (at their own risk for half-open peers).
- `:client-req-timeout-ms` — legacy server-to-client request timeout in ms (default: `120000`; `nil` disables).
- `:connections` — optional set from `(ws/connections)` for tracking connections and graceful `ws/close-all!`.

`ws-ring/ring-handler` additionally accepts:

- `:allowed-hosts` / `:allowed-origins` — Host and Origin checks (returning `403`, strongly recommended to prevent Cross-Site WebSocket Hijacking).
- `:subprotocols` / `:require-subprotocol?` — optional `Sec-WebSocket-Protocol` negotiation (`400` when required and unmatched).

See [Denial of Service Mitigation](dos-mitigation.md) for deployment hardening.
