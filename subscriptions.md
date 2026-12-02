# Modern Subscriptions Architecture & Design Plan

Design for `subscriptions/listen` (MCP 2026-07-28) covering multi-server deployments, external event buses, dynamic per-user eligibility/revocation, and bounded async isolation for slow or malicious clients.

---

## 1. Problem & Target Topology

The most demanding deployment has:
- **Multiple remote MCP servers** behind a load balancer, each holding live HTTP SSE `subscriptions/listen` connections.
- **Multiple event sources** (local in-process mutations, background jobs, and remote services via an external pub/sub bus such as Redis, Kafka, NATS, or Postgres `LISTEN`). The bus itself is out of scope for this library, but the library must provide clean node-local ingress points.
- **Dynamic eligibility and revocation:** a client may be authorized when it opens a subscription and later lose access to a specific resource, lose a role/scope, or have its token expire while the SSE stream remains open.
- **Untrusted / stalled clients:** a single slow or malicious listener must not block event producers, bus consumers, automatic session watchers (`server/add-tool`), keep-alive timers, or healthy listeners—and must not exhaust a shared thread pool.

### Physical Constraint in Multi-Server Deployments

Live SSE connections are always **node-local** (the `OutputStream` / TCP socket lives on the node that accepted the POST), while domain events and revocations are **cluster-wide** (fanned out to every node over the app's bus). Every node therefore runs the same four layers:

```
External Event Bus / Local App Code / Automatic Watchers
                          │
                          ▼
1. Event Reporting / Ingress           (manual APIs + automatic local watchers;
                          │             executor defaults + per-call overrides)
                          ▼
2. Registry / Router / Eligibility     (node-local indexed routing, admission filter,
                          │             delivery-time filter, proactive revocation)
                          ▼
3. Listener / Subscription Handle      (captured Request/auth context, ack-first
                          │             ordering, _meta/subscriptionId, close-listener!)
                          ▼
4. Conflating Single-Flight Mailbox    (LinkedHashMap queue, bounded backpressure,
   & Transport Output Channel           batch fairness, deferred close, SSE/stdio I/O)
```

---

## 2. Layer 4: Conflating Single-Flight Mailbox (`LinkedHashMap`)

Implemented in `org.clojars.roklenarcic.mcp-server.mailbox`, owning queueing, deduplication, serialization of writes/closes, backpressure, and draining.

### Why a Non-Opaque Mailbox (Instead of Opaque Transport Queues or Clojure `agent`)

- **vs. opaque transport string queues:** Once a queue only sees opaque serialized JSON strings, it cannot conflate duplicate subscription events, skip JSON serialization for dropped/merged events, distinguish drain-on-close from drop-on-revocation, or share one lock/queue cleanly with subscription lifecycle.
- **vs. Clojure `agent` (`send-via`):** `clojure.lang.Agent` gives single-flight execution and per-action re-submission, but has sharp edges for untrusted network clients:
  1. Its internal `ActionQueue` is **unbounded** (OOM / DoS vector under slow clients) with no queue-size inspection or clear-on-close.
  2. No built-in **conflation / deduplication** of repeated events.
  3. **Direct-executor stack overflow:** passing a same-thread `Executor` (`#(.run ^Runnable %)`) to `send-via` causes non-tail recursion inside `Agent.Action/doRun`'s `finally` (`next.execute()` → `doRun()`), throwing `StackOverflowError` under sustained bursts.
  4. `:error-mode :fail` throws synchronously on subsequent sends; nested `send-via` calls from inside another agent action are deferred via `Agent/nested`.

A small `ReentrantLock` + `LinkedHashMap` mailbox avoids all four issues while staying O(1) in stack space for both sync and async modes.

### Data Structure & Conflation Semantics

Under one `ReentrantLock`, each mailbox holds:
- `queue`: `java.util.LinkedHashMap` (`key -> item`)
- `state`: `:opening` | `:open` | `:closing` | `:closed`
- `draining?`: `boolean` — **single-flight guarantee** (at most 1 thread/task draining per mailbox at any time)
- `failure`: first failure map (`{:cause :error :item}` for `:overflow`, `:write-error`, or `:executor-rejected`), or `nil` on clean close
- `closed-fut`: `CompletableFuture` completed with `nil` (clean close) or the failure map once no write is active

**Conflation rules:**
- **Conflatable subscription events** use a deterministic semantic key:
  - `notifications/tools/list_changed` → `[:list-changed :tools]`
  - `notifications/prompts/list_changed` → `[:list-changed :prompts]`
  - `notifications/resources/list_changed` → `[:list-changed :resources]`
  - `notifications/resources/updated` for `uri` → `[:resource uri]`
  - Updating an existing key via `(.put queue k item)` overwrites in place, keeps FIFO position, and **does not grow the map** (never triggers overflow at capacity).
- **Non-conflatable events** (`notifications/subscriptions/acknowledged`, `notifications/progress`, `notifications/message` logs, custom events) pass `key = nil`, which inserts under `(Object.)` — strictly FIFO, never merged, counted toward the same `buffer-size` limit.
- **Dequeue *before* write:** `drain!` removes the head entry (`iterator().next()` + `remove()`, O(1)) *before* releasing the lock and calling `write-fn`. If `"file:///a"` changes again while the first notification is in flight, it re-inserts cleanly and is delivered on the next turn (at-least-once after last mutation, while bursts before send collapse to 1).
- **Lazy serialization:** subscription items are stored as 0-arg thunks and serialized to JSON inside `write-fn` right before I/O, avoiding serialization work for conflated or dropped events.

### Operations

1. **`hold! [mb]`** & **`start! [mb]`**:
   - `hold!` moves an `:open` mailbox to `:opening` so pre-enqueued items (such as subscription acknowledgements) stay ordered ahead of concurrent offers.
   - `start!` transitions `:opening` → `:open` and starts draining any queued items.
2. **`offer! [mb key item]`** (or `[mb key item exec]`):
   - If `state` is `:closing` or `:closed` → no-op (`:closed`).
   - Evicts any unpopped idle item (`::idle`) and resolves `k = (if (some? key) key (Object.))`.
   - If `(.containsKey queue k)` → update value in place.
   - Else if `(>= (.size queue) buffer-size)` → transition to `:closed`, clear `queue`, record `{:cause :overflow}`, schedule completion of `closed-fut` if idle (or defer to active `drain!`), and return `:overflow`.
   - Else → `(.put queue k item)`.
   - If `state` is `:open` and `(not draining?)` → set `draining? = true`, schedule/run `drain!`.
3. **`offer-if-idle! [mb item]`**:
   - Enqueues `item` under `::idle` and starts `drain!` only when `state` is `:open`, `queue` is empty, and `(not draining?)`. Superseded automatically if a real `offer!` or `close!` arrives before it is popped. Never blocks the shared keep-alive timer thread.
4. **`clear-pending! [mb]`**:
   - Drops queued items while preserving any `:final-item` already accepted by `close!`.
5. **`close! [mb {:keys [drop-pending? final-item executor]}]`**:
   - Under lock, if `:opening` or `:open`:
     - When `drop-pending?` is true (revocation / shutdown), `(.clear queue)` immediately so stale or newly-unauthorized notifications are never written; otherwise evicts any unpopped `::idle` item.
      - Append a non-nil `final-item` without counting it toward `buffer-size` and set `state = :closing`; if idle, start `drain!`.
    - `drain!` sends the final item through `write-fn` and completes `closed-fut` after draining or on write failure. `close!` returns `closed-fut`.
6. **`abort! [mb cause]`** (and 3/4-arity with `error` and `item`):
    - Marks `:closed`, clears `queue`, records the first failure when `cause` or `error` is non-nil, and schedules completion of `closed-fut` if idle (or defers completion to the active `drain!` so `write-fn` and close cleanup never execute concurrently).

### Draining, Fairness & Stuck-Write Handling

- **Single-flight containment:** 10 or 10,000 events hitting a stalled listener never submit a second task or claim a second thread from the pool (`draining?` is already `true`).
- **Sync mode (`executor = nil`):** drains inline with `(loop [] ... (recur))` in O(1) stack space.
- **Async mode (`executor = Executor`):** drains up to `max-batch` items (default `16`) per turn; if more work remains, keeps `draining? = true` and **re-submits `drain!`** to `executor` so one busy listener yields fairly on a fixed thread pool.
- **Stuck-write defense:** cross-thread `OutputStream.close()` is unsafe on Servlet/synchronized streams, so socket/write timeouts are left to the HTTP server layer (e.g. Jetty `idleTimeout` / write timeout). Combined with single-flight containment (at most 1 thread per wedged listener) and optional virtual threads (`Executors/newVirtualThreadPerTaskExecutor` on JDK 21+), stalled clients cannot exhaust carrier threads or wedge healthy listeners.

### Transport Integration (Zero Double-Buffering)

- **Modern HTTP SSE (`server/http.clj`):** `make-sse-stream` is backed directly by `mailbox` (`write-sse-frame!` with timer cancellation and `OutputStream.close()` chained onto `:closed-fut`, plus failure cancellation chained after `closed` and immediate cancellation on `:overflow` in `send!`). `req-meta` passes the stream mailbox via `::mcp/stream-mailbox` (stripped from `modern/transport-meta`) so `subscriptions/listen` pushes conflatable events directly into the **same** mailbox that handles keep-alives and the final JSON-RPC response—eliminating the duplicate queue and nested locks.
- **Stdio (`server/streams.clj`) & custom transports:** when `req-meta` only supplies a plain `::mcp/send-to-client` function, `subscriptions.clj` wraps it in a sync mailbox (default buffer size 64, max batch 16). The mailbox close future signals when to complete a gracefully closed listener with its JSON-RPC result or report a delivery failure as an internal error.

---

## 3. Layer 3: Listener Handle & Ack-First Lifecycle

Each active `subscriptions/listen` stream is represented by a Listener handle:
- `:id` — opaque `(Object.)` registry key (avoids JSON-RPC request-ID collisions across HTTP clients)
- `:subscription-id` — wire request ID attached under `_meta/io.modelcontextprotocol/subscriptionId`
- `:request` — the `modern/Request` captured at open time (exposes `modern/transport-meta` for verified user/tenant/JWT/scopes, `modern/client-info`, `modern/client-capabilities`)
- `:accepted` — the accepted notification filter map
- `:mailbox` — the listener's conflating mailbox
- `:done` — `CompletableFuture` returned by `subscriptions/listen` (delivers final JSON-RPC response on completion)

### Ack-First Ordering Without Nested Locks

1. Compute capability-supported filter and run optional **admission hook** (`on-subscribe`).
2. Short-circuit if the request is already cancelled or its shared HTTP mailbox is already closed. Otherwise wire `done` cleanup, and on HTTP (`shared-mb`) `hold!` the existing stream mailbox and pre-enqueue `"notifications/subscriptions/acknowledged"` as entry `#0` (`key = nil`).
3. Under the registry lock (pure in-memory, **zero I/O, zero nested callbacks**): re-check cancellation / open shared mailbox, sender availability, and capacity limit; on stdio create the held listener mailbox and enqueue entry `#0`; insert into registry indexes.
   - If cancelled or rejected (capacity / missing sender): clear any pending item on `shared-mb` and return a completed `nil` future (cancelled) or the `JSONRPCError` directly.
4. Outside the registry lock, attach the cancellation observer (`.thenAccept` on `cancelled`) and call `(start! mailbox)` if `done` is still pending:
   - Entry `#0` (`acknowledged`) is guaranteed to be sent first, ahead of any notifications or `close!` that arrived right after step 3.
   - Works identically for sync and async modes.

### Per-Listener Close & Cleanup

- **`(close-listener! reg listener opts)`:** ends **this single stream** (supporting `:drop-pending? true` for revocation/shutdown and optional `:error` `JSONRPCError`), triggering `done` completion off-lock and automatic removal from all registry indexes.
- Cancellation from the transport completes `done` with `nil` without acquiring any listener lock: on HTTP, `server.cancel` (`on-cancel!`) aborts the shared stream mailbox before completing `cancelled`; on stdio, `open-listener`'s cancellation callback aborts the listener's own mailbox.

---

## 4. Layer 2: Indexed Registry, Dynamic Eligibility & Revocation

### Indexed In-Memory Registry

Uses indexed maps protected by the registry's internal `ReentrantLock` instead of linear scans across all listeners:
- `:entries` — `{key listener}` (O(1) capacity count, `close-all`, `close-where`)
- `:by-list-kind` — `{:tools #{key ...}, :prompts #{key ...}, :resources #{key ...}}`
- `:by-uri` — `{uri #{key ...}}` (O(subscribers-to-that-URI) delivery)

### Three Eligibility & Revocation Mechanisms

All hooks are optional and default to allow-all so simple servers need zero configuration:

1. **Admission-time filtering (`::mcp/on-subscribe`):**
   - `(fn [request accepted] -> filtered-accepted | JSONRPCError)`
   - Runs before acknowledging. Lets the app (or resource provider) drop unauthorized URIs/list-changes from the acknowledged set, or reject the subscription with a `JSONRPCError`.
2. **Delivery-time filtering (`::mcp/can-receive-event?`):**
   - `(fn [listener event] -> :allow | :skip | :unsubscribe | :close)` (with truthy/falsy convenience mapping to `:allow` / `:skip`)
   - `event` describes the notification (e.g. `{:type :resource-updated :uri uri :meta event-meta}` or `{:type :list-changed :kind kind :meta event-meta}`).
   - Actions:
     - `:allow` → enqueue into listener's mailbox
     - `:skip` → drop this event for this listener (e.g. role-scoped update on a shared resource)
     - `:unsubscribe` → remove this listener from `:by-uri` (or `:by-list-kind`) so future events skip it without scanning
     - `:close` → immediately close this listener with `:drop-pending? true` (terminates the SSE stream, forcing the client to re-subscribe & re-authorize)
   - *Note:* MCP `subscriptions/listen` has no wire message to un-acknowledge a single URI mid-stream, so `:unsubscribe` (silent drop) and `:close` (end stream) are the two wire-compatible revocation choices.
   - *Performance note:* Fast in-memory checks (captured principal/claims/ACL cache) run inline before enqueueing. If an app needs I/O-bound authz (DB/OPA), it can dispatch the fan-out/check on an async executor (see Layer 1 below).
3. **Proactive revocation (bus-driven, without waiting for a resource event):**
   - `(server/close-subscriptions session pred)` — closes all listeners where `(pred listener)` is truthy (e.g. user deactivated, permission revoked, JWT expired), dropping pending queued notifications immediately.
   - `(server/unsubscribe-resource session pred uri)` — removes `uri` from matching listeners' `:by-uri` index without tearing down their stream.

*(This also provides the exact building blocks needed if custom `Resources` providers later own URI registrations directly, as proposed in `doc/resource-lookup.md#proposed-provider-owned-delivery`.)*

---

## 5. Layer 1: Event Reporting & Executor Configuration (Manual vs. Automatic)

### Why Both Session Defaults and Per-Call Options Matter

Event delivery has **two** classes of callers:
1. **Automatic library callers** (no manual call-site options):
   - `template-watcher` on `session-atom` (`server/add-tool`, `remove-tool`, `add-prompt`, `remove-prompt`, `add-resource-template`, `remove-resource-template`)
   - `lookup/add-resource` / `lookup/remove-resource` (calls `server/notify-resources-list-changed`)
   - `server/stop-subscriptions` / `streams/run` EOF (`close-all`)
   - HTTP SSE keep-alives and final response flushing
2. **Manual callers** (application code and external event-bus consumers calling `server/notify-*` / `server/close-subscriptions`).

Because automatic callers cannot pass per-call arguments, **execution policy must be configured as a default on the session / transport**, while manual callers may optionally override it at the call site:

| Level | Configuration | Used by |
|---|---|---|
| **Transport default (HTTP)** | `:sse-executor` (`nil` = sync), `:sse-buffer-size` (default `64`) on `server.http/ring-handler` | Automatic watchers (`template-watcher`, `lookup/*`), keep-alives, shutdown (`close-all`), and manual `notify-*` calls targeting HTTP SSE listeners |
| **Session semantics** | `mcp/on-subscribe`, `mcp/can-receive-event?`, `mcp/auto-notify-list-changes?`, `mcp/max-subscription-listeners`, `mcp/max-subscription-uris` on `server/make-session` | Admission filtering, delivery-time eligibility, auto-watcher opt-out, and capacity limits |
| **Per-call override (manual)** | Optional opts map on `notify-*`: `{:meta ... :executor ... :sync? ... :fanout-executor ... :can-receive-event? ...}` | Bus consumers or app jobs that want specific fan-out or drain execution for a given event |

**Interaction when a manual call passes `:executor` / `:sync?` / `:fanout-executor`:**
- **Fan-out & eligibility evaluation:** runs synchronously on the caller's thread by default, or on `:fanout-executor` when supplied (useful when `can-receive-event?` performs I/O or when fanning out to thousands of listeners from a bus consumer thread).
- **Listener mailbox draining:**
  - If the listener is already draining (`draining? = true`), `offer!` only merges into the `LinkedHashMap` and returns immediately (never spawns a second thread).
  - If the listener is idle (`draining? = false`), it schedules `drain!` using `:sync?` (`nil`), per-call `:executor`, or the mailbox's configured `:executor` (`:sse-executor` on HTTP SSE, `nil` on stdio).

### Multi-Server Auto-Watcher Opt-Out

In a clustered setup where local tool/prompt/resource updates are broadcast via an external bus (which then calls `notify-*` on every node including the origin), apps can set `mcp/auto-notify-list-changes? false` on `make-session` (default `true`) to disable `template-watcher` auto-fanout and avoid duplicate notifications.

### Ingress & Revocation API (`server.clj`)

```clojure
;; List-changed ingress (explicitly covers all three kinds for remote/bus events)
(server/notify-tools-list-changed session)
(server/notify-tools-list-changed session opts)      ;; {:meta ... :executor ... :fanout-executor ... :sync? ...}
(server/notify-prompts-list-changed session)
(server/notify-prompts-list-changed session opts)
(server/notify-resources-list-changed session)
(server/notify-resources-list-changed session opts)

;; Resource-updated ingress
(server/notify-resource-changed session uri)
(server/notify-resource-changed session uri opts)

;; Selective & full revocation / shutdown
(server/close-subscriptions session pred)            ;; closes matching listeners (drop-pending? true)
(server/close-subscriptions session pred opts)       ;; optional {:drop-pending? ... :error ...}
(server/unsubscribe-resource session pred uri)       ;; removes uri from matching listeners
(server/stop-subscriptions session)                  ;; existing: closes all listeners
```

---

## 6. Finalized Design Choices

1. **No stuck-write watchdog in `mailbox.clj`:** cross-thread `OutputStream.close()` is unsafe on Servlet/synchronized streams; socket write timeouts belong to the HTTP server layer.
2. **Clean transport vs. session config boundary:** `server.http/ring-handler` owns `:sse-executor` and `:sse-buffer-size`, `server/make-session` owns semantic subscription options (`on-subscribe`, `can-receive-event?`, `auto-notify-list-changes?`, limits), and `max-batch` (`16`) stays an internal fairness default.
3. **Single `:closed-fut` lifecycle in `mailbox.clj`:** `:closed-fut` completes once no write is active, delivering `nil` on clean close or `{:cause :error :item}` on failure (`:overflow`, `:write-error`, `:executor-rejected`). Final items use the same write and failure path as other items.
4. **Eligibility hooks first:** `on-subscribe`, `can-receive-event?`, `close-subscriptions`, and `unsubscribe-resource` are implemented as the primary API, leaving optional provider-owned `Resources` hooks (`doc/resource-lookup.md`) as future work.
