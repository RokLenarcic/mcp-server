# Denial of Service Mitigation & Choosing Sync vs. Async

**Stay on synchronous modes until your deployment actually needs async.**

Synchronous execution is easier to debug, test, and reason about, and it gives you a natural concurrency cap (your HTTP server's worker pool or stdio's single read loop). Moving to async prematurely adds operational complexity—and, done without bounded concurrency, can *worsen* DoS exposure.

That said, every synchronous default in this library has specific ways a slow or malicious client can exhaust threads, block shared timers, or leak memory. Use this guide to decide when sync is safe, what to tighten while staying sync, and which exact trigger calls for each async setting.

---

## When to Stay Sync vs. When to Go Async

| Deployment profile | Recommended mode | Key protections to configure |
|---|---|---|
| **Local stdio** (single trusted parent process) | **100% sync** | Keep default sync loop. Only return `CompletableFuture` from individual handlers if you need in-flight cancellation or legacy server-to-client requests (`elicitation`/`sampling`/`list-roots`). |
| **Loopback / private HTTP** (single user or small trusted team, fast tools, no subscriptions) | **Sync Ring (1-arity) + sync handlers + `:sse-executor nil`** | Set `:allowed-hosts` and `:allowed-origins` (prevents browser DNS rebinding). Disable legacy (`:supported-versions #{"2026-07-28"}`) if unused. Set `:subscriptions? false` if you don't use subscriptions. |
| **Internal authenticated HTTP** (moderate concurrency, occasional slow tools or subscriptions) | **Sync Ring on JDK 21+ virtual threads**, *or* **3-arity async Ring** + `:sse-executor` | Set `:sse-executor` so stalled clients cannot block keep-alives or fan-out. Lower `:max-request-body-bytes`. Set HTTP server idle/read/write timeouts. Wire `:register-cancel` for slow tools. |
| **Public / multi-tenant HTTP or WebSocket** | **Async Ring (3-arity)** + `:sse-executor` (HTTP) / `:outbound-executor` (WS) + [bounded dispatch](async.md#fair-scheduling-across-clients) | Authenticate every request. Enforce reverse-proxy connection/rate limits and container timeouts. Use verified identities for dispatch buckets, stateless MRTR tokens (`aes-gcm-provider`) and soft per-user limits in `:on-subscribe`. |

---

## Sync-Mode DoS Vectors

This library has five independent sync-vs-async axes. Know how each sync default can be abused before exposing a server to untrusted or unreliable networks.

### 1. Sync Ring (1-arity `http/ring-handler`) — Worker Thread Exhaustion

In 1-arity synchronous Ring mode, every open HTTP response pins a server worker thread until the response finishes:

- **Modern `subscriptions/listen` pins a thread indefinitely.** `server/discover` advertises `listChanged` automatically whenever tools or prompts are registered, and `:max-subscription-listeners` defaults to **`1024`**—far larger than typical sync Jetty thread pools (50–200 threads). Fifty open `subscriptions/listen` POSTs completely lock out a 50-thread synchronous server, starving health checks, `server/discover`, and tool calls.
  - **Staying sync?** Set `:subscriptions? false` in `server/create-server` to reject `subscriptions/listen` with JSON-RPC `-32000` without blocking a thread.
  - **Need subscriptions?** Use an async Ring adapter (3-arity) or run your sync Ring adapter on JDK 21+ virtual threads (and cap downstream DB/CPU concurrency separately).
- **Legacy POSTs waiting on client input.** A synchronous POST waiting for `legacy/elicitation` or `legacy/sampling` can pin a worker thread for **900 s** or **300 s** respectively. Set a shorter `:timeout` in seconds on the [client request](legacy.md#legacy-server-to-client-rpc) when necessary.
- **Slowloris / slow-reader clients.** Slow POST body uploads (`parse-body` reads synchronously up to `:max-request-body-bytes`) and clients that stop reading responses pin worker threads until your HTTP server's read/write/idle timeouts fire.

### 2. Modern HTTP SSE with `:sse-executor nil` (Default) — Shared Keep-Alive & Fan-Out Stalls

Even when `:prefer-sse?` is `false` and you do not use subscriptions, **any modern client can force an SSE response** on any request by sending `Accept: text/event-stream` (without `application/json`) or including `_meta.progressToken` / `_meta.logLevel`.

With `:sse-executor nil`:

- **Single shared keep-alive timer thread (`mcp-sse-keepalive`).** One daemon thread services keep-alives for *every* modern SSE stream in the JVM (`:sse-keep-alive`, default 15 s). When an idle stream (such as a subscription or a tool running longer than 15 s) belongs to a client that stopped reading its TCP socket, the keep-alive write runs inline on that single thread—blocking keep-alives and disconnect detection for **all** other SSE streams until the container write timeout fires.
- **Inline subscription fan-out and revocation.** `server/notify-resource-changed`, `server/notify-list-changed`, automatic list-change notifications (on `server/add-tool`, `remove-tool`, `server/add-resource`), `server/close-subscriptions`, and `server/stop-subscriptions` write inline on the caller's thread. One stalled subscriber stalls delivery to every subsequent listener, your event-bus consumer, or your revocation loop.

**Mitigation:** For remote or unreliable clients, pass an `:sse-executor` (such as `(Executors/newVirtualThreadPerTaskExecutor)` on JDK 21+ or a sized thread pool) to `http/ring-handler` and tune `:sse-buffer-size` (default `256`; overflow cancels and closes the stalled stream). If `:can-receive-event?` performs I/O, also pass `:fanout-executor` to `notify-*`.

### 3. WebSocket handlers and writes

- **`:outbound-executor nil` + keep-alive enabled (`:ping-interval 15` default):** In Ring WebSockets, `ring.websocket/ping` is **always synchronous** even when text sends use `AsyncSocket`. One stalled peer blocks the single shared `mcp-ws-keepalive` timer thread, halting pings and `:ping-timeout` dead-peer checks for every WebSocket connection in the JVM. Pass `:outbound-executor` (or set `:ping-interval nil` if you rely on container/proxy timeouts).
- **Plain dispatch:** Synchronous handlers run on the container's `on-message` thread, delaying cancellations and legacy client replies. Use [scheduled dispatch](async.md#fair-scheduling-across-clients) to offload handlers and limit unfinished work across sockets. When the queue fills, excess requests get JSON-RPC `429` and the connection stays open.

### 4. Stdio (`server.streams`)

- **Head-of-line blocking:** `streams/run` reads one line at a time. While a handler runs on the read loop, `notifications/cancelled` cannot be read. [Return a future from individual tools or use a single dispatch worker](async.md#cancellation-over-stdio) to keep the loop free.
- **Self-deadlock on legacy client requests:** Never deref `@(legacy/elicitation ...)`, `@(legacy/sampling ...)`, or `@(legacy/list-roots ...)` on the stdio read loop—the loop is the only thread reading the client's reply, so it will deadlock until the request times out (indefinitely with `:timeout nil`). Compose on the returned `CompletableFuture` with `.thenApply` instead.
- **Trusted local peer only (intentionally no line-size limit):** `streams/run` is designed for local stdio pipes owned by a trusted parent process and intentionally does not enforce an input line-size limit (lines are read directly via `BufferedReader/readLine`). Do not expose `streams/run` directly to untrusted network sockets or pipes: a line-size cap alone would not mitigate missing authentication, missing read/idle timeouts, missing in-flight caps, or head-of-line blocking. Use HTTP (`:max-request-body-bytes`) or WebSocket (`:max-message-bytes`) for remote or untrusted peers instead.

### 5. Legacy HTTP SSE (`legacy.server.sse`)

- One writer handles all attached streams in a session. With `:sse-executor nil`, the first send to an idle session runs inline. A stalled socket can block `server/add-tool`, `server/notify-list-changed` or `server/notify-resource-changed` and delay delivery to other sessions.
- Pass `:sse-executor` to `http/ring-handler` to move writes off the caller. Each session occupies at most one writer at a time. A stalled write delays all streams in that session; configure a container write timeout. Bound the writer queue with `:sse-buffer-size` and the separate GET backlog with `:sse-queue-capacity`.

---

## The Async Trap: New DoS Vectors When Turning Async On

Switching to async without bounding concurrency trades thread-pool exhaustion for worse failure modes:

1. **Passing an unbounded executor to `server/add-async-to-dispatch`.**
   - `Executors/newCachedThreadPool` spawns unbounded OS threads under bursts and can crash the JVM with `OutOfMemoryError: unable to create native thread`.
   - `Executors/newVirtualThreadPerTaskExecutor` (JDK 21+) keeps threads cheap, but unbounded concurrent handler execution still exhausts heap, CPU, file descriptors, and database connection pools.
   - Use [scheduled dispatch](async.md#fair-scheduling-across-clients) to limit unfinished operations and waiting requests across connections. When passing an executor directly, bound its queue and limit outstanding asynchronous work separately.
2. **Returning a future frees the caller before work finishes.**
   - Without scheduled dispatch, WebSocket, HTTP and stdio have no built-in cap on unfinished ordinary requests. A single client can accumulate many pending operations. Use per-bucket limits keyed by verified identity to bound a user's share across connections.
3. **Never share a small fixed executor across inbound and outbound directions.**
   - Use separate pools for handler dispatch and writes (`:sse-executor` / `:outbound-executor`) so stalled client sockets cannot starve request handling.

---

## Hardening Checklist (Sync and Async)

Apply these regardless of whether you run sync or async:

1. **Disable legacy versions if you only serve modern clients.**
   - `server/create-server` enables both modern and legacy versions by default. Pass `{:supported-versions #{"2026-07-28"}}` to eliminate stateful legacy sessions entirely (`http/ring-handler` skips creating a legacy session store automatically).
   - If you must serve legacy HTTP clients, configure `legacy.server.http/memory-sessions-store` with explicit bounds (`:max-sessions`, default `50000`; `:idle-timeout`, default 1800 seconds; `:init-timeout`, default 30 seconds for half-initialized handshakes) and authenticate requests before `initialize`. Call `legacy.server.http/cleanup-sessions!` periodically if idle stores need reclaiming without new traffic.
2. **Tighten payload and output size limits.**
   - `:max-request-body-bytes` (HTTP) and `:max-message-bytes` (WebSocket) default to **4 MiB**. Parsed JSON expands 3–10× in JVM heap; lower these further if your tools only take small arguments (for example, 64 KiB–1 MiB), and set your WebSocket container's max text frame size to match (containers buffer frames before `on-message` runs).
   - **For untrusted input, prefer [Cheshire or Jsonista](handlers.md#json-serializers)** with Jackson's default 1,000-digit integer limit. Charred 1.044 and `clojure.data.json` 2.5.2 can spend minutes parsing a single integer within the 4 MiB limit, before a handler runs. `json.babashka` inherits its selected provider's limits.
   - Configure the HTTP server to enforce request size in wire bytes. When Ring supplies an already-decoded `Reader`, the library bounds the read by UTF-16 code units without re-encoding the body.
   - Set `:max-content-stream-bytes` if tools, prompts, or resources return `InputStream`s (defaults to `nil`, unbounded, and base64 encoding expands raw bytes by ~33%).
   - Enable cursor pagination with `:page-size` in `server/create-server` (or `server/configure!`) when exposing large tool, prompt, or resource catalogs to prevent response amplification.
3. **Guard global caps against single-tenant exhaustion.**
   - `:max-subscription-listeners` (default `1024`) is a hard limit shared by all clients. To reduce the risk of one user taking every slot, apply a [soft per-user limit in `:on-subscribe`](subscriptions.md#2-admission-control-on-subscribe). Concurrent requests can exceed it because the hook counts a snapshot before registration.
   - `mrtr/handler`'s default 1-arity `memory-store` holds 10,000 entries for 15 minutes shared across all callers of that handler; one client repeatedly triggering step 1 can fill it and cause `::rs/store-full` for other users. For multi-tenant HTTP, prefer stateless encrypted/signed tokens (`rs/aes-gcm-provider` or `rs/hmac-provider`)—zero server state per pending flow—or implement a custom `rs/KVStore` enforcing per-user limits using `(:binding entry)` populated by `:additional-binding`. Remember that MRTR tokens are replayable until `:ttl` expires—make expensive resumed steps idempotent or enforce single-use in your application store.
4. **Prevent browser-mediated DoS on local and private servers.**
   - `:allowed-hosts` and `:allowed-origins` default to `nil`. On loopback or private-network endpoints, always configure both so a malicious webpage cannot use DNS rebinding or Cross-Site WebSocket Hijacking (CSWSH) to exhaust a local synchronous server.
   - On public HTTPS endpoints, authenticate and authorize every request in Ring middleware.
5. **Stop abandoned work and bound socket lifetimes.**
   - **Modern HTTP disconnect detection (`:register-cancel` vs. `:prefer-sse?`):**
     - On adapters that expose a per-request close hook on the Ring request map (such as `http-kit`'s `:async-channel`), wire `:register-cancel` to signal disconnects. JSON requests cancel immediately; SSE cancellation runs on the writer after any active write:
       ```clojure
       {:register-cancel
        (fn [req cancel]
          (when-let [ch (:async-channel req)]
            (httpkit/on-close ch (fn [_status] (cancel "Client disconnected")))))}
       ```
     - Standard `ring-jetty-adapter` does not expose `HttpServletRequest` or a disconnect callback in the Ring request map, so plain JSON responses cannot detect disconnects there. For slow modern tools on `ring-jetty-adapter`, enable `:prefer-sse? true` (alongside `:sse-executor`) so MCP-compliant clients receive SSE responses and periodic keep-alive writes (`:sse-keep-alive`) detect disconnects automatically.
   - **Cooperate with cancellation and time out downstream I/O:** Detecting a disconnect does nothing unless your handler observes `core/cancelled-future` to stop work—for example, propagating cancellation to an interruptible downstream future or checking `(.isDone cancelled)` between steps:
     ```clojure
     (defn search-tool [request {:keys [query]}]
       (let [cancelled (core/cancelled-future request)
             work (start-cancellable-query query {:timeout-ms 10000})]
         (when cancelled
           (.thenAccept cancelled (fn [_] (.cancel work true))))
         work))
     ```
     This library intentionally does not provide a generic handler timeout wrapper: returning a timeout error without actually aborting the underlying database query or upstream call just frees the client to retry immediately while piling work onto your downstream systems. Set timeouts at the downstream resource boundary (JDBC statement timeout, HTTP client timeout) where the work is truly cancelled.
   - Configure HTTP server idle/read/write timeouts, total open connection limits, and rate limits at your web server or reverse proxy. `mailbox.clj` deliberately has no stuck-write watchdog because cross-thread `OutputStream.close()` is unsafe on Servlet streams.
   - On WebSocket, `:ping-timeout` defaults to 45 seconds alongside `:ping-interval` (15 seconds) so half-open peers are evicted. Ring WebSockets wire `on-pong` automatically; if you use low-level `ws/connect` without wiring `:on-pong`, pass `:ping-timeout nil` and rely on your container's idle timeout instead (accepting the risk of lingering half-open peers).

---

## Resource Limits Reference

Limit, buffer-size, and interval options across `server/create-server`,
`http/ring-handler`, `ws/connect`, `ws-ring/ring-handler`,
`legacy.server.http/memory-sessions-store`, and `request-state/memory-store`
use these conventions:

> **Key omitted = library default; `nil` = disabled / unlimited where supported; positive integer = active bound/interval.**

| Option | Where | Default | Behavior |
|---|---|---|---|
| `:max-request-body-bytes` | `http/ring-handler` | `4 MiB` | Checks declared `Content-Length`, bytes from an `InputStream`, and UTF-8 size of a `String`. For a `Reader`, the read limit is in UTF-16 code units. Returns HTTP `413` without dispatch on overflow. |
| `:sse-buffer-size` | `http/ring-handler` | `256` modern, `1024` legacy | Bounds queued operations per modern SSE stream or legacy session. Overflow closes the modern stream or terminates the legacy session. |
| `:max-message-bytes` | `ws/connect` / `ws-ring/ring-handler` | `4 MiB` | Closes connection with WebSocket `1009` (binary frames close with `1003`). |
| `:max-in-flight` | `server/add-async-to-dispatch` (options map) | `32` | Bounds unfinished work across transports sharing the dispatch. |
| `:queue-capacity` | `server/add-async-to-dispatch` (options map) | `1024` | Bounds waiting work; `0` disables waiting. Excess requests get JSON-RPC `429`. |
| `:outbound-buffer-size` | `ws/connect` / `ws-ring/ring-handler` | `256` | Closes connection with WebSocket `1008` on write queue overflow. |
| `:max-subscriptions` | `ws/connect` / `ws-ring/ring-handler` | `16` | Rejects excess `subscriptions/listen` on that connection with JSON-RPC `-32000`. |
| `:subscriptions?` | `server/create-server` | `true` | Boolean; `false` disables modern `subscriptions/listen` across all transports (`-32000`). |
| `:max-subscription-listeners` | `server/create-server` | `1024` | Server-wide cap across HTTP, WebSocket, and stdio; excess gets JSON-RPC `-32000`. |
| `:max-subscription-uris` | `server/create-server` | `1024` | Max URI entries per listen request (including duplicates); excess gets `-32602`. Also bounds coalesced pending updates per listener. |
| `:max-content-stream-bytes` | `server/create-server` | `nil` (opt-in) | Bounds raw bytes read from each binary `InputStream` returned as tool/prompt/resource content before base64 encoding; closes oversized stream and returns `-32603`. |
| `:page-size` | `server/create-server` | `nil` (opt-in) | Enables cursor pagination on built-in `*/list` responses. |
| `:max-sessions` | `legacy.server.http/memory-sessions-store` | `50000` | Hard cap on concurrent sessions. `initialize` returns HTTP `503` if the store remains full after any due cleanup. |
| `:idle-timeout` | `legacy.server.http/memory-sessions-store` | `1800` seconds | Expires idle sessions. In-flight POST-SSE requests suspend idle expiry. |
| `:init-timeout` | `legacy.server.http/memory-sessions-store` | `30` seconds | Deadline for `notifications/initialized` from session registration. Activity and open streams cannot extend it. `nil` disables the deadline. |
| `:max-entries` | `request-state/memory-store` | `10000` | Soft cap. Inserting a new key at capacity throws a store-full exception. Concurrent inserts can exceed the cap, and expired entries count until removed. |
| `:cleanup-interval-ms` | Both in-memory stores | `1000` milliseconds | Minimum time between automatic cleanup scans on insertion. `nil` removes the throttle. |
