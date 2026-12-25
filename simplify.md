# Subscription and transport simplifications

Outstanding work in suggested order. Source paths are relative to
`src/main/org/clojars/roklenarcic/mcp_server/`.

## Listener startup

- [x] **Reserve the acknowledgement ticket before indexing the listener**
  (`handler/subscriptions.clj`).

  Reproduced in the REPL: after indexing but before the cancellation callback
  is attached, complete the cancellation future and publish a matching event.
  The publisher sees `:idle` and can send both the acknowledgement and the
  update before registration observes cancellation.

  Start with the acknowledgement pending and `:state` set to `:scheduled`.
  Registration owns the first ticket; concurrent publishers only add pending
  events. After releasing the registry lock, attach the cancellation callback
  and offer the ticket if the listener is still open. Remove
  `schedule-initial-ack!` and simplify the registration helpers.

  Add a deterministic regression test for that interleaving. Verify that
  cancellation or closure before the first offer sends nothing and releases
  capacity. Without cancellation, the acknowledgement must precede updates.

## Small transport cleanups

- [x] **Move response serialization into `json_rpc.clj`.** Move
  `server/http_util.clj`'s `serialize-response` and its error fallback alongside
  `rpc/internal-error-response`. Update HTTP, SSE, stdio and WebSocket callers.
  Preserve the response ID and make both serialization attempts before writing.
- [x] **Remove redundant nil checks in `server/websocket.clj`.**
  `mailbox/write-step!` already skips nil payloads. Simplify `send-async-text!`
  and `sync-outbound-writer`, keeping ping handling and sync/async fallback.
- [x] **Normalize legacy SSE options once.** Share validation and defaults
  between `server/http.clj`'s `normalize-ring-opts` and `legacy/server/http.clj`'s
  `create-session`. Preserve explicit `nil`, replay capacity defaulting to queue
  capacity, and the different default buffer sizes (256 per modern stream,
  1,024 per legacy session). Validate Ring options at handler construction.
- [x] **Share daemon thread and bounded pool construction** between
  `mailbox.clj` and `server/background.clj`. Keep emergency cleanup on its own
  lazy, single-worker pool with a bounded queue and throwing rejection policy.
  Preserve the different idle worker lifetimes.

## Larger refactors

- [x] **Share stdio and WebSocket dispatch** (`server/streams.clj`,
  `server/websocket.clj`). Both use `streams/process` for parsing, era/version
  checks, target selection, cancellation metadata, dispatch and error recovery.
  Framing, output, stdio EOF draining and WebSocket limits and keep-alives
  stay transport-specific. WebSocket checks that the connection is still open
  after request tracking. `initialize` remains untracked.
  - [x] Allocate the lightweight protocol session when a WebSocket connects,
    as stdio does. The extra allocation on modern-only connections removes
    the nested atom and `:closed` sentinel. Only `initialize` creates application
    session context, and late acknowledgements cannot revive a closed session.
- [x] **Simplify cancellation tracking** (`server/cancel.clj`). Keep
  `RequestCancellation` for per-request state and `TrackedCancellation` for
  tracker membership. Reserve one handle per wire ID with `putIfAbsent`.
  Reject duplicate in-flight IDs before dispatch with JSON-RPC `-32600`
  (HTTP 400 for legacy POST). Conditional removal by handle prevents delayed
  cancellation or completion from affecting a reused ID.
- [ ] **Prototype a transport-owned stdio subscription mailbox**
  (`server/streams.clj`, `handler/subscriptions.clj`). Try one inline mailbox
  per connection shared by its subscriptions. If viable, remove
  `:own-mailbox?`, `make-own-mailbox`, `watch-own-mailbox-failure!` and the
  ownership branches in registration, failure and graceful completion.
  Verify failure isolation between listeners, ordering of active writes and
  final responses, EOF during queued registration, and isolation between
  concurrent `streams/run` calls. Keep stdio writes inline.
