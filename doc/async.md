# Synchronous and Asynchronous Execution

**Stay on synchronous modes until your deployment actually needs async.**

By default, handlers and transports run synchronously. Synchronous code is simpler to debug, avoids callback interleaving and dynamic-binding pitfalls, and naturally bounds handler concurrency to your server's worker threads.

Before enabling async execution—or before exposing a synchronous server to untrusted or unreliable clients—read the [Denial of Service Mitigation & Sync vs. Async Guide](dos-mitigation.md) so you know both the limits of sync mode and the new concurrency hazards async introduces.

## Returning CompletableFuture Objects

The simplest and safest way to make specific slow handlers asynchronous is to return a `CompletableFuture` from only those handlers:

- **Java Executors**: Built-in `CompletableFuture/supplyAsync` with a **bounded** executor
- **Promesa**: A Clojure library for promises and futures
- **core.async**: Clojure's asynchronous programming library with CompletableFuture integration

### Example

```clojure
(import '(java.util.concurrent CompletableFuture Executors))

;; Size the pool for your workload and downstream dependencies.
(def tool-executor (Executors/newFixedThreadPool 16))

(defn async-tool-handler [exchange arguments]
  (CompletableFuture/supplyAsync
    (fn []
      ;; Observe cancellation on long-running work.
      "Result from async operation")
    tool-executor))
```

### Scope

When you return `CompletableFuture` objects directly, only those specific handlers become asynchronous. Internal JSON-RPC handlers (such as `ping`, `server/discover`, `initialize`, and client responses) remain synchronous and fast.

## Making All Handlers Asynchronous

To wrap every handler in a dispatch table so it runs on an executor, use `server/add-async-to-dispatch` with an explicit **bounded** `ExecutorService`:

```clojure
(def dispatch-executor (Executors/newFixedThreadPool 16))

(server/add-async-to-dispatch (server/make-dispatch) dispatch-executor)
```

> [!WARNING]
> **Avoid the 1-arity `(server/add-async-to-dispatch dispatch)` on untrusted or remote endpoints.**
> The 1-arity default executor is **unbounded**:
> - On **JDK 21+**, it uses `Executors/newVirtualThreadPerTaskExecutor`, which places no cap on concurrent handler executions (risking heap, CPU, or downstream connection-pool exhaustion under bursts).
> - On **JDK < 21**, it falls back to `Executors/newCachedThreadPool`, which spawns unbounded OS threads and can crash the JVM under concurrent load.
>
> Calling 1-arity logs a warning at startup. When combined with a 3-arity async Ring adapter or `streams/run`, there is no transport-level in-flight cap—pass a bounded executor to the 2-arity form or enforce concurrency limits in your middleware/proxy.

### How It Works

<details>
<summary>Implementation Details</summary>

`add-async-to-dispatch` wraps handlers in both the legacy and modern tables with `rpc/wrap-executor`, leaving `:client-resp` and `"notifications/cancelled"` synchronous so incoming client responses and cancellation notifications can always unblock a saturated bounded executor (matching per-handler `CompletableFuture` mode). Keep cancellation callbacks lightweight and use `*Async` with your executor if chaining heavy or blocking work onto `sampling`, `elicitation`, or `list-roots` futures. `"notifications/progress"` remains wrapped on `executor`.

</details>

## Transport-Level Async Options

Handler execution is only one of the sync/async axes. Depending on your transport and client profile, you may also need transport-level async settings:

- **HTTP Ring adapter (1-arity sync vs. 3-arity async):** `http/ring-handler` supports both. In 1-arity sync mode, open modern SSE streams (including `subscriptions/listen`) and in-flight legacy POSTs pin Ring worker threads. Either disable subscriptions with `{mcp/max-subscription-listeners 0}`, run sync Ring on JDK 21+ virtual threads, or switch to a 3-arity async Ring adapter.
- **HTTP modern SSE writes (`:sse-executor`):** Defaults to `nil` (inline writes and a single shared `mcp-sse-keepalive` timer thread). Pass an `:sse-executor` on remote deployments so one stalled client cannot block keep-alives, subscription fan-out, or `server/stop-subscriptions`.
- **WebSocket executors (`:inbound-executor` / `:outbound-executor`):** Default to `nil` (inline on container I/O and shared `mcp-ws-keepalive` threads). Set `:outbound-executor` whenever keep-alive is enabled on Ring WebSockets, and set `:inbound-executor` so slow handlers do not block container I/O threads. Keep inbound and outbound pools separate if using fixed-size executors. With `:inbound-executor` set, fast-path cancellations and legacy replies use a separate internal executor and a per-connection queue sized by `:inbound-buffer-size`. Candidate frames may still be parsed on the caller thread; large legacy reply candidates are only parsed there when the connection's inbound mailbox is already draining or paused.
- **Subscription fan-out (`:fanout-executor`):** Pass `:fanout-executor` to `server/notify-*` calls when `mcp/can-receive-event?` performs I/O or when fanning out to many listeners from a latency-sensitive producer thread.

See [Denial of Service Mitigation & Choosing Sync vs. Async](dos-mitigation.md) for the full threat model and configuration checklist.
