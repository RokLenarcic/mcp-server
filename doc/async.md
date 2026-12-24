# Synchronous and Asynchronous Execution

**Stay on synchronous modes until your deployment actually needs async.**

By default, handlers and transports run synchronously. Synchronous code is simpler to debug, avoids callback interleaving, and naturally bounds handler concurrency to your server's worker threads.

Before enabling async execution—or before exposing a synchronous server to untrusted or unreliable clients—read the [Denial of Service Mitigation & Sync vs. Async Guide](dos-mitigation.md) so you know both the limits of sync mode and the new concurrency hazards async introduces.

## Returning CompletableFuture Objects

The simplest and safest way to make specific slow handlers asynchronous is to return a `CompletableFuture` from only those handlers:

- **Java Executors**: Built-in `CompletableFuture/supplyAsync` with a **bounded** executor
- **Promesa**: A Clojure library for promises and futures
- **core.async**: Clojure's asynchronous programming library with CompletableFuture integration

The producer owns completion. You can complete futures you create in a handler.
For futures returned by the library, observe or compose the result and use
`.cancel` only where documented. Methods such as `.complete`, `.completeExceptionally`,
`.orTimeout` and `.completeOnTimeout` mutate the original future. For a timeout
on a legacy client request, use the [request's `:timeout` option](legacy.md#legacy-server-to-client-rpc).

## Cancellation over stdio

By default, the same thread reads stdin and runs your handlers. While a tool
is running on that thread, the server can't read `notifications/cancelled`.
Keep short tools synchronous. For work that can stop early, free the read
loop **and** have the work respond to cancellation.

### Recommended: return a future from the cancellable tool

If a client library already returns a `CompletableFuture`, return it directly
and use `core/cancelled-future` to signal the underlying operation to stop.
For synchronous work, move just that tool onto a worker. This example checks
for cancellation between batches:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.json.charred :as json]
         '[org.clojars.roklenarcic.mcp-server.server :as server])
(import '(java.util.concurrent CompletableFuture Executors))

(def worker (Executors/newSingleThreadExecutor))

(defn generate-report [request _args]
  (let [cancelled (core/cancelled-future request)]
    (loop [batch 0]
      (cond
        (some-> cancelled .isDone) nil
        (= batch 100) "Report ready"
        :else (do (Thread/sleep 100) ; simulate one batch
                  (recur (inc batch)))))))

(defn async-report [request args]
  (CompletableFuture/supplyAsync
    (fn [] (generate-report request args))
    worker))

(defn report-tool [handler]
  (server/tool "report" (server/obj-schema nil {} []) handler
               :description "Generate a report"))

(def srv
  (server/create-server
    {:server-info (server/server-info "Reports" "1.0")
     :serde (json/serde {})
     :tools [(report-tool async-report)]}))
```

Return the future immediately. Dereferencing it in `async-report` would block
the read loop again. When cancellation wins, the server suppresses the response.
The worker stops at the next check; a blocking call needs its own cancellation
mechanism if it must stop sooner.

### Alternative: run dispatch on a worker

**Even a single-threaded executor enables cancellation.** It runs synchronous
handlers one at a time while the read loop processes cancellations and legacy
client replies. If you prefer this for the whole server, replace the `srv`
definition above and register `generate-report` directly:

```clojure
(def srv
  (server/create-server
    {:server-info (server/server-info "Reports" "1.0")
     :serde (json/serde {})
     :dispatch (server/add-async-to-dispatch (server/make-dispatch) worker)
     :tools [(report-tool generate-report)]}))
```

In either example, start the server and shut down the worker when it stops:

```clojure
(try
  (server/start-server-on-streams srv System/in System/out)
  (finally (.shutdown worker)))
```

## Making All Handlers Asynchronous

`server/add-async-to-dispatch` works with every transport. Passing an
`Executor` directly submits each invocation to it. A fixed thread pool limits
the number of workers, but its queue is unbounded, and a handler that returns
a future frees the worker before the operation finishes.

### Fair scheduling across clients

Suppose one server instance serves 1,000 concurrent users, but only a
handful typically build up large backlogs at the same time. Give them a
shared queue of **4,096 operations** and cap each user at **128 waiting**
and **four in flight** across all their HTTP requests and WebSocket
connections. Authentication middleware must set `[:identity :user-id]` on
each Ring request, including WebSocket upgrades.

```clojure
(def worker-pool (Executors/newFixedThreadPool 32))

(def dispatch
  (server/add-async-to-dispatch
    (server/make-dispatch)
    {:executor worker-pool
     :bucket-fn #(get-in % [:identity :user-id])
     :max-in-flight 32
     :max-in-flight-per-bucket 4
     :queue-capacity-per-bucket 128
     :queue-capacity 4096}))
```

Use this dispatch as `:dispatch` in `server/create-server`. All transports,
methods and protocol versions using the same dispatch share its limits.
Replacing `:dispatch` via `server/configure!` applies to subsequent messages
on existing connections. Previously queued work stays with the old scheduler;
keep its executor running until that work drains.

| Option | Default | Meaning |
|---|---|---|
| `:executor` | required | Offloads admitted handlers; see [executor requirements](#scheduled-executor-requirements) |
| `:bucket-fn` | one shared bucket | Called with `req-meta` before submission. Return a stable key; all `nil` keys share one bucket. |
| `:max-in-flight` | `32` | Submitted operations, including unfinished handler futures |
| `:queue-capacity` | `1024` | Waiting operations across all buckets |
| `:max-in-flight-per-bucket` | `nil` | Optional ceiling on a single bucket's submitted operations |
| `:queue-capacity-per-bucket` | `nil` | Optional ceiling on waiting operations per bucket |

`nil` removes a limit. Scheduler queue capacities can also be `0` to reject
requests that would have to wait. With no bucket function, the scheduler
selects waiting work in FIFO order.

Use verified identity from transport metadata rather than client-supplied MCP
parameters. Return an immutable bucket key of the same type across requests
and transports. The scheduler uses Java `HashMap` key semantics (`equals` and
`hashCode`), so `(int 1)` and `(long 1)` get **separate per-bucket limits**
even though Clojure `=` considers them equal. If HTTP and WebSocket supply
different integer types for the same user ID, normalize them in `:bucket-fn`.

One user can use all idle slots by default. When several users are waiting,
each freed slot goes to the next eligible bucket in round-robin order,
selecting its oldest request. This is best-effort fairness in selection:
running work isn't preempted and the executor controls start order. A full
global queue can still exclude new users. Set `:queue-capacity-per-bucket`
to keep one user from filling it.

The per-user limit is a ceiling, not a reservation. If ten users each
queue 128 operations, they occupy 1,280 slots, leaving 2,816 for the
other 990 users to share. Requests and notifications count toward the
same limits.

Size the shared queue for the bursts you expect, the heap available and
how long clients can wait. If each queued operation retains 64 KiB on
average, a full 4,096-slot queue retains about 256 MiB. Measure with
representative payloads and handler latencies before increasing the limits.

Cancellation removes waiting requests. A submitted request keeps its slot
until its invocation finishes or its returned future settles, even if the
client disconnects. Full queues and executor rejection return a JSON-RPC
error with application code `429` and `data` containing `retryable: true`
and `reason: "queue_full"` or `"executor_rejected"`. This is a response to
that request, not an HTTP status or a WebSocket close. Rejected notifications
have no response; the server logs the method and rejection reason at `INFO`.
Executor rejection also returns `429` for direct submission and
`subscriptions/listen` registration. Registration bypasses the scheduler;
[listener limits](subscriptions.md) bound active subscriptions.

### Scheduled executor requirements

These requirements apply to the **options-map** form of `add-async-to-dispatch`.
Use a dedicated `Executors/newFixedThreadPool` or, on JDK 21+, an
`Executors/newVirtualThreadPerTaskExecutor`. For synchronous handlers, match
the fixed pool size to `:max-in-flight` so waiting work stays in the scheduler.

- **Offload every accepted task exactly once.** A direct executor or
  `CallerRunsPolicy` can run a queued handler on the thread completing the
  previous request, delaying that response or deadlocking both requests.
- **Throw `RejectedExecutionException` on rejection.** Use `AbortPolicy` or an
  equivalent. `DiscardPolicy` and `DiscardOldestPolicy` can leave a request
  unresolved and its scheduler slot occupied indefinitely.
- **Size the executor's own queue separately from `:queue-capacity`.** A
  `ThreadPoolExecutor` needs at least `:max-in-flight` queue slots, or an
  unbounded queue if that limit is `nil`. All workers can submit successors
  before returning to the pool. A `SynchronousQueue` has no buffer and can
  reject an entire backlog during this handoff. With a finite `:max-in-flight`,
  the scheduler bounds its submissions even if the executor queue is unbounded.
  Allow extra room for `subscriptions/listen` registration and any other
  work sharing the pool.
- **Keep the executor running until requests drain.** The application owns it.
  Stop accepting requests first, let queued and running work finish, then call
  `.shutdown`. Removing accepted tasks with `.shutdownNow` can strand requests.

At setup, scheduled dispatch rejects shut-down `ExecutorService` instances
and checks exposed `ThreadPoolExecutor` queues and known unsafe JDK rejection
policies. Inline execution fails the affected submission before the handler
runs. Wrappers and custom executors can hide queue limits or silent discards;
the application must ensure they meet the same contract.

### How It Works

<details>
<summary>Implementation Details</summary>

`add-async-to-dispatch` wraps handlers in both tables, including custom methods
added later with `server/assoc-method` or `server/assoc-notification`.
`notifications/initialized` runs inline so a subsequent request cannot
overtake the handshake. `:client-resp` and `notifications/cancelled` also run
inline to unblock a saturated executor. Keep cancellation callbacks lightweight
and use `*Async` with your executor for blocking work chained onto `sampling`,
`elicitation`, or `list-roots` futures.

`notifications/roots/list_changed` and `notifications/progress` run inline.
The built-in legacy handlers invalidate the roots cache or look up progress
callbacks before submitting any registered callbacks to the executor. With
bounded scheduling, callbacks use the notification's bucket and admission
limits. A full queue can drop a callback, but the cache is still invalidated.
A queued progress callback can run after the client's final reply. Keep
middleware and custom replacements for these two methods lightweight.

</details>

## Transport-Level Async Options

Handler execution is only one of the sync/async axes. Depending on your transport and client profile, you may also need transport-level async settings:

- **HTTP Ring adapter (1-arity sync vs. 3-arity async):** `http/ring-handler` supports both. In 1-arity sync mode, open modern SSE streams (including `subscriptions/listen`) and in-flight legacy POSTs pin Ring worker threads. Either disable subscriptions with `{:subscriptions? false}`, run sync Ring on JDK 21+ virtual threads, or switch to a 3-arity async Ring adapter.
- **HTTP SSE writes (`:sse-executor`):** Defaults to `nil` (inline writes). Pass an executor on remote deployments to keep stalled writes off the shared modern keep-alive timer and the threads sending notifications to modern subscriptions and legacy sessions. Use a separate pool from handler dispatch.
- **[WebSocket](websocket.md#per-connection-limits--backpressure):** Plain synchronous handlers block the caller of `:on-text`. Use scheduled dispatch for bounded handler execution. Set `:outbound-executor` for Ring keep-alive so a blocking ping cannot stall the shared timer. Use a separate pool for writes.
- **Subscription fan-out (`:fanout-executor`):** Pass `:fanout-executor` to `server/notify-*` calls when `:can-receive-event?` performs I/O or when fanning out to many listeners from a latency-sensitive producer thread.

SSE and WebSocket writers serialize cleanup with writes. Overflow stops new
offers and discards pending writes immediately. Cancellation callbacks and
transport closure run after the active write finishes. Set a transport write
timeout so a stalled write cannot postpone cleanup indefinitely. Use executors
that report rejection by throwing; a rejected drain runs cleanup on a fallback
executor. A caller-runs policy can block the producer, and silently discarded
tasks can leave streams open.

For modern SSE, the writer closes the output stream before it signals
cancellation. A synchronous Ring body waits for inline cancellation callbacks
to return, so those callbacks must not wait for the Ring body to finish.

See [Denial of Service Mitigation & Choosing Sync vs. Async](dos-mitigation.md) for the full threat model and configuration checklist.
