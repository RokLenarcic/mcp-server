# Synchronous and Asynchronous Execution

**No transport requires an application-supplied executor.** By default, the
server runs ordinary handlers concurrently, even on stdio. Handlers can return
plain values. Protect shared mutable state and don't rely on request order for
side effects. [Dispatch limits](#fair-scheduling-across-clients) default to 256
in flight and 1,024 waiting per server.

See [minimums by transport](#execution-by-transport) before opting into inline
execution, and [deployment limits](dos-mitigation.md) for multi-user servers.

## Choosing executors

Omit `:executor` and `:outbound-executor` to get these lazy defaults:

- **JDK 21+:** one virtual thread per task, using a shared executor across
  servers and both roles.
- **JDK 15–20:** separate pools per server, up to 32 handler threads and 50
  outbound threads. Each pool creates daemon threads on demand, retires them
  after 60 seconds idle and rejects submissions when its 4,096-task queue
  fills. These queues are separate from the dispatch queue and mailboxes.
  Raising `:max-in-flight` doesn't resize the pool.

Set either option explicitly to `nil` to run that work inline. With
`:executor nil`, omit `:scheduling`: inline dispatch has no admission limits.
For sequential ordinary handlers that still leave the reader free, use
`:scheduling {:max-in-flight 1}` with the default executor.

> [!WARNING]
> **With fixed-size pools, keep blocking handlers on a separate pool from
> `:outbound-executor` and `:scheduled-executor`.** If all four workers in a
> shared pool are waiting on `@(legacy/list-roots request)`, no worker can run
> the timeout task. If the client never replies, the handlers can wait forever
> even with a 30-second timeout. Sharing the write pool can also prevent the
> request from reaching the client in the first place.

| Where to supply it | Responsibility | Default |
|---|---|---|
| `server/create-server` → `:executor` (`Executor`) | Handlers, their dispatch middleware and registered progress and roots-changed callbacks | Virtual threads or handler pool |
| `server/create-server` → `:outbound-executor` (`Executor`) | [Transport writes](#transport-level-async-options): modern and legacy SSE events, WebSocket messages, keep-alives and pings | Virtual threads or outbound pool |
| `server/create-server` → `:scheduled-executor` (`ScheduledExecutorService`) | Modern SSE keep-alives, WebSocket pings and timeout checks, legacy client request deadlines and the 30-second legacy POST-SSE attachment deadline | One lazy scheduler shared across servers, with two daemon threads |
| `server/notify-*` → `:fanout-executor` (`Executor`) | Distributing a notification to listeners, including per-listener checks | Inline on the notifying thread |

If you already manage a virtual-thread-per-task executor on JDK 21+, you can
share it across handlers, writes and subscription fan-out:

```clojure
(import '(java.util.concurrent Executors))

(def workers (Executors/newVirtualThreadPerTaskExecutor))

(server/create-server
  {:server-info info
   :serde serde
   :outbound-executor workers
   :executor workers
   :scheduling {:max-in-flight 32 :queue-capacity 4096}})
```

Set the server executors and `:scheduling` at server creation. Omitting
`:scheduled-executor` or passing `nil` selects the shared scheduler.
You own every executor you supply. Keep them running
until transports close and pending work finishes, then shut them down.
Timer cancellation follows request or mailbox completion. Waiting for the
future does not guarantee that the scheduler has removed the timer. If you
supply a `ScheduledThreadPoolExecutor`, enable `(.setRemoveOnCancelPolicy timers true)`
to remove cancelled timers promptly.

With `:outbound-executor nil`, two blocking keep-alive writes can occupy
both scheduler threads and delay deadlines across servers. A `ScheduledThreadPoolExecutor`
has an unbounded queue; use [bounded dispatch](#fair-scheduling-across-clients)
to limit application work.

Executors must run accepted tasks and throw `RejectedExecutionException` on
rejection. If scheduling a deadline fails, the affected operation fails
rather than running without a deadline.

### Execution by transport

To minimize background threads, use `{:executor nil :outbound-executor nil}`
with short handlers, nonblocking continuations and a trusted, responsive peer.
Modern stdio then needs no library background threads. Stdio ignores the
outbound setting, so `:executor nil` alone suffices there.

The table shows which defaults to **keep** for blocking handlers, responsive
cancellation and isolation from slow writers. Timers start only when used.

| Transport | Handler offload | Outbound offload | Timers |
|---|---|---|---|
| Modern stdio | Keep reader free | — | — |
| Legacy stdio | Keep reader free for cancellations and client replies | — | Client RPC deadlines |
| Modern HTTP JSON | Optional with Ring capacity | — | — |
| Modern HTTP SSE | Optional with Ring capacity | Events and stream closure | Keep-alive ticks |
| Legacy HTTP | Optional with Ring capacity for replies | Session SSE events, replay and stream closure | POST-SSE attachment and client RPC deadlines |
| Modern WebSocket | Keep frame reader free | Sends, pings and closure | Ping ticks and timeout checks |
| Legacy WebSocket | Keep frame reader free for cancellations and client replies | Sends, pings and closure | Ping checks and client RPC deadlines |

- With inline stdio or WebSocket handlers, return a `CompletableFuture`
  promptly for slow work. Never wait on the reader for a legacy client reply.
- A synchronous Ring adapter still needs a worker per open response, even with
  handler offload. Reserve enough capacity for incoming replies or use async
  Ring. Clients can request SSE even if you normally serve JSON.
- A fully nonblocking WebSocket adapter can use inline writes if sends, pings
  and closure all return promptly. Ring pings block. Disable optional ticks
  with `:ping-interval nil` (WebSocket) or `:sse-keep-alive nil` (modern HTTP).

Legacy client RPC expiry runs on the timer thread, including the attempt to
send `notifications/cancelled` before completing the future. Stdio writes
inline; SSE and WebSocket use their usual writer.

## Returning CompletableFuture Objects

If a handler already has asynchronous work, return a `CompletableFuture`
instead of blocking a worker while waiting for it:

- **Java Executors**: `CompletableFuture/supplyAsync` with an explicit executor and [limits on concurrent work](#fair-scheduling-across-clients)
- **Promesa**: A Clojure library for promises and futures
- **core.async**: Clojure's asynchronous programming library with CompletableFuture integration

Return the `CompletableFuture` directly from the handler. A Clojure `future`
is not a `CompletableFuture`, and tool content cannot contain futures.

The producer owns completion. You can complete futures you create in a handler.
For futures returned by the library, observe or compose the result and use
`.cancel` only where documented. Methods such as `.complete`, `.completeExceptionally`,
`.orTimeout` and `.completeOnTimeout` mutate the original future. To limit only
your own wait, use `(.orTimeout (.copy fut) 5 TimeUnit/SECONDS)`. To time out
a legacy client request itself, use the [request's `:timeout` option](legacy.md#legacy-server-to-client-rpc).

Cancellation completes inline. Non-async continuations can run on a transport,
timer or cleanup thread, or on the registering thread if the future is
already complete. Keep them short. For expensive work, use
`(.thenApplyAsync fut process-result worker-pool)` with an explicit executor.

## Cancellation over stdio

By default, the reader can process `notifications/cancelled` while a tool runs.
Use `core/cancelled-future` to signal the underlying operation to stop. This
plain handler checks for cancellation between batches:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.json.charred :as json]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(defn generate-report [request _args]
  (let [cancelled (core/cancelled-future request)]
    (loop [batch 0]
      (cond
        (some-> cancelled .isDone) nil
        (= batch 100) "Report ready"
        :else (do (Thread/sleep 100) ; simulate one batch
                  (recur (inc batch)))))))

(def srv
  (server/create-server
    {:server-info (server/server-info "Reports" "1.0")
     :serde (json/serde {})
     :tools [(server/tool "report" (server/obj-schema nil {} []) generate-report
                          :description "Generate a report")]}))

(server/start-server-on-streams srv System/in System/out)
```

When cancellation wins, stdio stops waiting for that response.
EOF still drains other outstanding responses. The worker stops at
the next check; a blocking call needs its own cancellation mechanism if it
must stop sooner.

With `:executor nil`, a blocking handler prevents the reader from receiving
cancellation. You can still offload just that tool by returning
`(CompletableFuture/supplyAsync #(generate-report request args) worker)`
using your own executor. Return the future immediately.

## Bounded handler dispatch

By default, one server admits **256 in-flight operations** and
**1,024 waiting operations** across stdio, HTTP and WebSocket. A handler
that returns a future frees the worker but keeps its slot until the future
settles. Use `:scheduling` to change the limits.

### Fair scheduling across clients

Suppose one server instance serves 1,000 concurrent users, but only a
handful typically build up large backlogs at the same time. Give them a
shared queue of **4,096 operations** and cap each user at **128 waiting**
and **four in flight** across all their HTTP requests and WebSocket
connections. Authentication middleware must set `[:identity :user-id]` on
each Ring request, including WebSocket upgrades.

```clojure
(def srv
  (server/create-server
    {:server-info info
     :serde serde
     :scheduling {:bucket-fn #(get-in % [:identity :user-id])
                  :max-in-flight 32
                  :max-in-flight-per-bucket 4
                  :queue-capacity-per-bucket 128
                  :queue-capacity 4096}}))
```

Replacing `:dispatch` via `server/configure!` affects subsequent messages
on existing connections. Queued work keeps its original handler and middleware.
The same limits and queue apply before and after the change. Two servers
using the same `:dispatch` or `:executor` have independent budgets.

| `:scheduling` option | Default | Meaning |
|---|---|---|
| `:bucket-fn` | one shared bucket | Called with the request's `:transport-meta` map before submission. Return a stable key; all `nil` keys share one bucket. |
| `:max-in-flight` | `256` | Submitted operations, including unfinished handler futures |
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

Cancellation removes waiting requests. Before invoking a tracked WebSocket or
SSE handler, the scheduler also checks whether its connection or response
stream is still open. This lets it skip work while writer cleanup is pending.
Stdio drains ordinary requests at EOF. A submitted request keeps its slot
until its invocation finishes or its returned future settles, even if the
client disconnects. Full queues and executor rejection return a JSON-RPC
error with application code `429` and `data` containing `retryable: true`
and `reason: "queue_full"` or `"executor_rejected"`. This is a response to
that request, not an HTTP status or a WebSocket close. Rejected notifications
have no response; the server logs the method and rejection reason at `INFO`.

`subscriptions/listen` shares the same queue and in-flight limits during
registration, including provider filtering and `:on-subscribe`. Its slot is
released when the middleware stack returns, while the response stays open
until the listener closes. [Listener limits](subscriptions.md) bound active
subscriptions. If custom middleware defers registration to an asynchronous
task, that task runs outside the scheduler's limits.

### Bounded dispatch executor requirements

These requirements apply when supplying your own `:executor`.
For blocking handlers, prefer `Executors/newVirtualThreadPerTaskExecutor`
on JDK 21+. If using a fixed pool, dedicate it to dispatch and match its size
to `:max-in-flight` so waiting work stays in the scheduler.

- **Offload every accepted task exactly once.** A direct executor or
  `CallerRunsPolicy` can run a queued handler on the thread completing the
  previous request, delaying that response or deadlocking both requests.
- **Throw `RejectedExecutionException` on rejection.** Use `AbortPolicy` or an
  equivalent. `DiscardPolicy` and `DiscardOldestPolicy` can leave a request
  unresolved and its scheduler slot occupied indefinitely.
- **Size the executor's own queue separately from `:queue-capacity`.** For a
  `ThreadPoolExecutor`, we recommend at least `:max-in-flight` queue slots, or
  an unbounded queue if that limit is `nil`. All workers can submit successors
  before returning to the pool. A `SynchronousQueue` has no buffer and can
  reject an entire backlog during this handoff. With a finite `:max-in-flight`,
  the scheduler bounds its submissions even if the executor queue is unbounded.
  Allow extra room for other work sharing the pool.
- **Keep the executor running until requests drain.** The application owns it.
  Stop accepting requests first, let queued and running work finish, then call
  `.shutdown`. Removing accepted tasks with `.shutdownNow` can strand requests.

At setup, scheduled dispatch rejects shut-down `ExecutorService` instances
and known unsafe JDK rejection policies on exposed `ThreadPoolExecutor`
instances. It does not check queue capacity. Inline execution fails the
affected submission before the handler runs. Wrappers and custom executors
can hide queue limits or silent discards; the application must ensure they
meet the same contract.

### How It Works

<details>
<summary>Implementation Details</summary>

The server resolves the method and makes its scheduling decision **before**
running dispatch middleware. For ordinary methods the entire middleware
stack runs on the executor, including for custom methods and notifications.
Queue rejection skips the stack. `:bucket-fn` runs on the calling thread,
so keep it fast and supply any identity it needs through transport metadata.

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

**Who writes when `:outbound-executor` is `nil`?** The thread that submits
work to an idle writer starts writing inline. If a write is in progress,
the new message waits in the same FIFO queue. Each modern SSE stream, legacy
SSE session and WebSocket connection has one writer.

- A handler running on `:executor` often writes its own
  progress and response on the dispatch worker. Dispatch doesn't assign an
  executor to writes.
- For a pending `CompletableFuture`, the thread completing it can write the
  response. If the result is already available when the transport registers
  its callback, the Ring or WebSocket caller can write it instead.
- A notification can run on the publishing or fan-out thread. A keep-alive
  can run on the scheduler. An asynchronous WebSocket send can resume the
  queue on the socket callback thread.

By default `:outbound-executor` offloads these writes, including WebSocket
pings, which block in Ring. The
initial SSE header flush still runs on the Ring body thread. Plain HTTP JSON
responses and stdio writes do not use this executor.

**Modern SSE notification failures.** `core/report-progress`, `core/log-msg`
and the function returned by `core/notification-sender` serialize notifications
on the calling thread. Serialization errors propagate to the caller. With
`:outbound-executor nil`, an inline write can also throw `IOException` after
stream cleanup. Even in this mode, a busy writer queues the notification, so
a successful return does not confirm delivery. Use `core/cancelled-future`
to stop ongoing work when the client disconnects.

Stdio subscriptions share one inline mailbox per connection. The thread that
starts a drain writes one notification per listener per turn, including work
queued by other threads. A serialization or write failure ends only the
affected subscription. Graceful closure drops pending updates and lets an
active write finish before sending that subscription's final response.

- **HTTP Ring adapter (1-arity sync vs. 3-arity async):** `http/ring-handler` supports both. In 1-arity sync mode, open modern SSE streams (including `subscriptions/listen`) and in-flight legacy POSTs pin Ring worker threads. Either disable subscriptions with `{:subscriptions? false}`, run sync Ring on JDK 21+ virtual threads, or switch to a 3-arity async Ring adapter.
- **[WebSocket](websocket.md#per-connection-limits--backpressure):** With `:executor nil`, synchronous handlers block the caller of `:on-text`.
- **Subscription fan-out (`:fanout-executor`):** Pass `:fanout-executor` to `server/notify-*` calls when `:can-receive-event?` performs I/O or when fanning out to many listeners from a latency-sensitive producer thread.

SSE and WebSocket writers serialize cleanup with writes. Overflow stops new
offers and discards pending writes immediately. Cancellation callbacks and
transport closure run after the active write finishes. Configure transport
timeouts so writes and closes eventually return or throw.

Use `:outbound-executor nil` for inline writes. A supplied executor must
offload each accepted task exactly once and throw `RejectedExecutionException`
on rejection. Running a drain inline can grow the call stack on each batch
resubmission. Silently discarding a drain can leave the stream open.
`server/create-server` rejects `CallerRunsPolicy`, `DiscardPolicy`, and
`DiscardOldestPolicy` on exposed `ThreadPoolExecutor` instances. Custom and
wrapped outbound executors must enforce this contract themselves.

If `:outbound-executor` rejects a drain, the mailbox drops pending writes
and queues only terminal cleanup. The first rejection creates a single
daemon worker shared across servers. Its queue is unbounded, with at most
one cleanup per terminating mailbox. A blocked close delays other queued
cleanups, so configure transport close timeouts.

For modern SSE, the writer closes the output stream before it signals
cancellation. A synchronous Ring body waits for inline cancellation callbacks
to return, so those callbacks must not wait for the Ring body to finish.

See [Denial of Service Mitigation & Choosing Sync vs. Async](dos-mitigation.md) for the full threat model and configuration checklist.
