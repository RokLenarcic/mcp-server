# Uncommitted Changes — Manual Review Checklist

26 modified files (+1,547 / -338 lines) resolving the Tier 3 **Concurrency, Locking & Async Lifecycle** items in `REVIEW.md`.

Ordered bottom-up from small, self-contained primitives to the larger transport state machines so every helper is familiar before you see its callers.

---

## 1. Async Composition & Resource Handlers (smallest, self-contained)

- [x] **`src/main/org/clojars/roklenarcic/mcp_server/util.clj`**
  - Added `pcompose` to compose sync or `CompletableFuture` values while flattening nested futures via `.thenCompose`.
- [x] **`src/main/org/clojars/roklenarcic/mcp_server/handler/resources.clj`** & **`src/main/org/clojars/roklenarcic/mcp_server/legacy/handler/resources.clj`**
  - Threaded `resources-list` (`papply`), `wrap-resource` (`pcompose`), and legacy `subscribe-request` (`papply`) to support `CompletableFuture` returns and pass `JSONRPCError` values straight through without invoking resource handlers.
- [x] **Tests:**
  - `test/org/clojars/roklenarcic/mcp_server/handler_resources_test.clj` (async `CompletableFuture` and `JSONRPCError` handling in `resources-list`, `wrap-resource`, and legacy `subscribe-request`)

---

## 2. Cancellation & In-Flight Primitives (foundational for everything below)

- [x] **`src/main/org/clojars/roklenarcic/mcp_server/json_rpc.clj`**
  - Added atomic `pop-inflight!` (via `swap-vals!`, guarded against absent keys) and `ensure-inflight!` (via `swap!` with read-only fast path), and removed `update-inflight` and `in-flight-key`.
  - Threaded `::mcp/cancelled-future` via `req-meta` so `cancelled-future` resolves it directly even after removal from `::mcp/in-flight`, and let transports supplying `::mcp/cancelled-future` (including explicit `nil` when cancellation is unavailable) bypass `::mcp/in-flight` completely.
  - Factored `handle-parsed` into `prepare-req-meta`, `respond-if-active`, `recover-dispatch` (checking popped status against concurrent cancellation), and `invoke-resolved`, and gave `obj->jrpc-resp` a 4-arity for transport-managed cancellation futures. Cancellation futures only complete on cancellation.
- [x] **`src/main/org/clojars/roklenarcic/mcp_server/handler/common.clj`**
  - Updated `handle-request-cancelled` to pop the future atomically and complete it outside `swap!`, with a default reason if the client omitted one.
- [x] **`src/main/org/clojars/roklenarcic/mcp_server/handler/modern.clj`**
  - Returned a defensive `.copy()` of the cancellation future (or `nil` when unavailable) from `req-cancelled-future`, and stripped `::mcp/cancelled-future` from `transport-meta` (removing `::mcp/in-flight-key`).
- [x] **Tests:**
  - `test/org/clojars/roklenarcic/mcp_server/json_rpc_test.clj` (`handle-request-cancelled` runs outside `swap!` with empty inflight map during callback, `recover` popped-before-complete race, `pop-inflight!` absent-key no-op, transport-supplied `::mcp/cancelled-future` including explicit `nil`, `:error` item cancellation/cleanup)
  - `test/org/clojars/roklenarcic/mcp_server/server_modern_test.clj` (untracked request `req-cancelled-future` returns `nil`; `::mcp/cancelled-future` exposed as defensive `.copy()` and stripped from `transport-meta`)

---

## 3. Conflating Mailbox, Subscription Registry & Eligibility/Revocation

- [x] **`src/main/org/clojars/roklenarcic/mcp_server/mailbox.clj`**
  - Added a `ReentrantLock` + `LinkedHashMap` conflating single-flight mailbox supporting O(1)-stack sync draining, bounded async draining with `max-batch` yielding, `hold!`/`start!`/`clear-pending!`, idle-only `offer-if-idle!`, graceful `close!` (`:drop-pending?`, `:final-item`), and out-of-band `abort!`.
  - Writes the optional final item through `write-fn` and completes `:closed-fut` after writes finish (deferred to the active drainer on abort/overflow while draining), reporting `nil` on clean close or `{:cause :error :item}` on failure (`:overflow`, `:write-error`, `:executor-rejected`).
- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj`**
  - Replaced `SubscriptionRegistry` / `ConcurrentHashMap` and external `(locking registry ...)` with a concrete indexed `Registry` record (`ReentrantLock` + `entries`, `by-list-kind`, `by-uri` `HashMap`s), `listeners`, `listener-view`, `close-listener!`, `close-where`, `unsubscribe-uri`, and 2-arity `close-all` (`before-snapshot-fn`).
  - Unified HTTP SSE listeners onto `::mcp/stream-mailbox` (and stdio/plain senders onto a per-listener mailbox), using `hold!` → pre-enqueued ack → register → `start!` for ack-first ordering without nested locks, lazy JSON serialization thunks, and conflation keys `[:list-changed kind]` / `[:resource uri]`.
  - Added admission filtering (`mcp/on-subscribe`), delivery-time eligibility (`mcp/can-receive-event?` returning `:allow`/`:skip`/`:unsubscribe`/`:close`), and per-call `:executor` / `:fanout-executor` / `:sync?` overrides.
- [ ] **`src/main/org/clojars/roklenarcic/mcp_server.clj`**, **`handler/notify.clj`**, **`handler/modern.clj`**, & **`server.clj`**
  - Added public session keys `mcp/on-subscribe`, `mcp/can-receive-event?`, and `mcp/auto-notify-list-changes?` (conditional `template-watcher`), stripped `::mcp/stream-mailbox` from `modern/transport-meta`, and exposed `notify-tools-list-changed`, `notify-prompts-list-changed`, `opts` arities on `notify-resources-list-changed` / `notify-resource-changed`, `close-subscriptions`, and `unsubscribe-resource`.
- [ ] **Tests:**
  - `test/org/clojars/roklenarcic/mcp_server/mailbox_test.clj` (conflation, single-flight containment, batch fairness, `hold!`/`close!`, deferred close + failure reporting on `:closed-fut`, `offer-if-idle!`, O(1)-stack sync bursts)
  - `test/org/clojars/roklenarcic/mcp_server/handler_subscriptions_test.clj` (out-of-lock completion, capacity + 2-arity `close-all` hook, `on-subscribe`, `can-receive-event?`, `close-subscriptions`, `unsubscribe-resource`, multi-server `auto-notify-list-changes?`, per-call executor overrides, config validation)
  - `test/org/clojars/roklenarcic/mcp_server/public_keys_test.clj` (new public keyword vars)

---

## 4. Legacy Client Requests, Cancellation, Progress & SSE Races

- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/legacy/json_rpc.clj`**
  - Replaced the global `client-req-queue` with `PendingRequest` records (`fut`, `created-ms`, `deadline-ms`) in `client-req-pending`, computing per-request deadlines from `::mcp/timeout-ms` so servers with different timeouts do not cross-timeout each other.
  - Added `session-key` and `fail-session-requests!` to fail and remove all pending client requests when a session closes or is deleted.
  - Fixed `send-request`'s `CompletableFuture` `.cancel` override to transition atomically once, remove the pending entry, and invoke `cancel-handler` at most once (only when `interrupt-if-running` is true).
- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/legacy/handler/client.clj`**
  - Scoped progress callbacks per session under `::mcp/client-progress` (removing the global `client-progress` map), ensured cleanup if `send-request` throws, and returned the root `CompletableFuture` directly so `.cancel()` propagates.
  - Updated `list-roots-req` to proxy `.cancel` back to the underlying `send-request` future.
  - Updated `list-roots` to evict its cached `::mcp/roots` `delay` on sync throw, failure, timeout, or cancellation so the cache cannot stay poisoned.
  - Captured a defensive `.copy()` of the cancellation future once at exchange creation in `create-req-session` (returning `nil` when untracked), preserving the cancellation reason after the in-flight entry is removed.
- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/legacy/server/http.clj`**
  - Updated `route-delete` to remove `::watcher`, acquire `(:send-mutex ss)` around `(sse/set-os! ss nil)`, and call `l.rpc/fail-session-requests!`.
  - Stripped modern/HTTP-only settings (`::mcp/prefer-sse?`, `::mcp/max-request-body-bytes`, `::mcp/sse-keep-alive-ms`, `::mcp/sse-buffer-size`, `::mcp/sse-executor`, `::mcp/on-subscribe`, `::mcp/can-receive-event?`, `::mcp/auto-notify-list-changes?`) in `create-session`.
- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/legacy/server/sse.clj`**
  - Checked `(and bound (contains? post-streams bound))` in `send-to-client-fn` so background `bound-fn`s cannot write to deregistered POST streams.
- [ ] **Tests:**
  - `test/org/clojars/roklenarcic/mcp_server/json_rpc_test.clj` (per-request deadlines, `legacy/json-rpc/send-request` `.cancel` semantics, `fail-session-requests!` isolation)
  - `test/org/clojars/roklenarcic/mcp_server/legacy_handler_client_test.clj` (`req-cancelled-future` fallback/capture, progress scoping/cleanup/cancel propagation, `list-roots` cache eviction)
  - `test/org/clojars/roklenarcic/mcp_server/server/http_legacy_failure_test.clj` (legacy session option filtering and `route-delete` cleanup)
  - `test/org/clojars/roklenarcic/mcp_server/server/sse_test.clj` (ignoring deregistered bound `*post-stream*`)

---

## 5. Stdio / Streams Transport (ties together §§3–4)

- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/server/streams.clj`**
  - Split pre-parse vs. post-parse recovery in `process` so post-parse request failures keep `(:id parsed)` and notification/non-request failures return `nil`.
  - In `run`: logged exceptions in async `write-fut`'s `.whenComplete` before releasing the `Phaser`, switched shutdown to 2-arity `h.subscriptions/close-all` (removing external `(locking registry ...)`), called `l.rpc/fail-session-requests!`, and temporarily bound/restored `::mcp/timeout-ms` on the session atom.
- [ ] **Tests:**
  - `test/org/clojars/roklenarcic/mcp_server/server_test.clj` (roots cancellation notification, `streams/process` error ID correlation / notification suppression, async stream write failure logging, `PendingRequest` timeout test)

---

## 6. Modern HTTP SSE Stream Channel & Async Fan-Out (largest, most intricate)

- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/server/http_util.clj`**
  - Coerced `separator` with `(char separator)` in `split-header`.
- [ ] **`src/main/org/clojars/roklenarcic/mcp_server/server/http.clj`**
  - Replaced `sse-writer` and `finish-sse!` with `make-sse-stream` backed by `mailbox.clj`, unifying sync (`:sse-executor nil`, default) and bounded async (`:sse-executor` + `:sse-buffer-size`, default `64`) draining, conflation, batch fairness, and coalesced keep-alives (`offer-if-idle!`).
  - Chains timer cancellation and `OutputStream.close()` onto `(:closed-fut mb)` (never overlapping active writes), chains off-lock failure cancellation after `closed`, and triggers immediate idempotent cancellation when `send!` overflows.
  - Added and validated `:sse-executor` and `:sse-buffer-size` options on `ring-handler`, and awaited stream completion (`closed`) in synchronous Ring mode.
  - Updated `modern-dispatcher` to pass `::mcp/cancelled-future` (nil on JSON requests without `:register-cancel`) and `::mcp/stream-mailbox` directly in `req-meta` without touching `::mcp/in-flight`, using an `AtomicReference` to arbitrate cancellation vs. dispatch completion, release references on finish, and abort the SSE mailbox before completing the cancellation future.
- [ ] **Tests:**
  - `test/org/clojars/roklenarcic/mcp_server/server/http_sse_test.clj` (sync/async SSE stream lifecycle, late-write blocking, off-lock `on-fail`, buffer overflow cancellation, non-blocking keep-alives, early `modern-dispatcher` cancel, stalled subscriber isolation during `add-tool` fan-out)
  - `test/org/clojars/roklenarcic/mcp_server/server/http_modern_test.clj` (`:sse-executor` / `:sse-buffer-size` validation and end-to-end modern subscriptions with `:sse-executor`)

---

## 7. Documentation & Review Tracking (final sanity check)

- [ ] **`README.md`** — Documented `:sse-executor` and `:sse-buffer-size` options for `ring-handler`.
- [ ] **`REVIEW.md`** — Marked all 9 Tier 3 concurrency/async items as completed with summaries of the implemented fixes.
