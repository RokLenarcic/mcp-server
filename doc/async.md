# Synchronous and Asynchronous Execution

**Stay on synchronous modes until your deployment actually needs async.**

By default, handlers and transports run synchronously. Synchronous code is simpler to debug, avoids callback interleaving, and naturally bounds handler concurrency to your server's worker threads.

Before enabling async execution—or before exposing a synchronous server to untrusted or unreliable clients—read the [Denial of Service Mitigation & Sync vs. Async Guide](dos-mitigation.md) so you know both the limits of sync mode and the new concurrency hazards async introduces.

## Returning CompletableFuture Objects

The simplest and safest way to make specific slow handlers asynchronous is to return a `CompletableFuture` from only those handlers:

- **Java Executors**: Built-in `CompletableFuture/supplyAsync` with a **bounded** executor
- **Promesa**: A Clojure library for promises and futures
- **core.async**: Clojure's asynchronous programming library with CompletableFuture integration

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

`server/add-async-to-dispatch` works with every transport and requires an
explicit `Executor`. The single worker above limits concurrent execution but
has an unbounded queue. Neither 3-arity async Ring nor `streams/run` has a
transport-level in-flight cap. For remote deployments, bound the executor
queue or enforce concurrency limits in your middleware or proxy.

### How It Works

<details>
<summary>Implementation Details</summary>

`add-async-to-dispatch` wraps handlers in both tables with `rpc/wrap-executor`, including custom methods added later with `server/assoc-method` or `server/assoc-notification`. `notifications/initialized` runs inline so a subsequent request cannot overtake the handshake. `:client-resp` and `notifications/cancelled` also run inline to unblock a saturated executor. Keep cancellation callbacks lightweight and use `*Async` with your executor if chaining heavy or blocking work onto `sampling`, `elicitation`, or `list-roots` futures. `notifications/progress` remains wrapped on `executor`.

</details>

## Transport-Level Async Options

Handler execution is only one of the sync/async axes. Depending on your transport and client profile, you may also need transport-level async settings:

- **HTTP Ring adapter (1-arity sync vs. 3-arity async):** `http/ring-handler` supports both. In 1-arity sync mode, open modern SSE streams (including `subscriptions/listen`) and in-flight legacy POSTs pin Ring worker threads. Either disable subscriptions with `{:subscriptions? false}`, run sync Ring on JDK 21+ virtual threads, or switch to a 3-arity async Ring adapter.
- **HTTP modern SSE writes (`:sse-executor`):** Defaults to `nil` (inline writes and a single shared `mcp-sse-keepalive` timer thread). Pass an `:sse-executor` on remote deployments so one stalled client cannot block keep-alives, subscription fan-out, or `server/stop-subscriptions`.
- **WebSocket executors (`:inbound-executor` / `:outbound-executor`):** Default to `nil` (inline on container I/O and shared `mcp-ws-keepalive` threads). Set `:outbound-executor` whenever keep-alive is enabled on Ring WebSockets, and set `:inbound-executor` so slow handlers do not block container I/O threads. Keep inbound and outbound pools separate if using fixed-size executors. `:on-text` parses each message on the caller thread before queueing it for dispatch. With `:inbound-executor` set, cancellations and legacy replies use a separate internal executor and a per-connection queue sized by `:inbound-buffer-size`.
- **Subscription fan-out (`:fanout-executor`):** Pass `:fanout-executor` to `server/notify-*` calls when `:can-receive-event?` performs I/O or when fanning out to many listeners from a latency-sensitive producer thread.

See [Denial of Service Mitigation & Choosing Sync vs. Async](dos-mitigation.md) for the full threat model and configuration checklist.
