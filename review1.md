# Repository Review (`review1.md`)

**Baseline at review:** 515 JVM tests (2,614 assertions) + 13 CLJS tests (45 assertions) passing; 0 reflection warnings across `src/main` and `src/shared`.

Items already completed in this session are checked `[x]`.

---

## Critical & High-Severity Findings

### 1. Silent wrong-answer miscompilations in the MRTR CPS compiler
- [x] **Preserve sorted maps/sets in `rewrite`** — `src/main/org/clojars/roklenarcic/mcp_server/mrtr/analysis.clj:582-583`:
  - `emit/emit-form` emits `(case* ... (sorted-map ...) ...)`, which Clojure's `CaseExpr` requires to be sorted for `tableswitch`/`lookupswitch`. `(into {} ...)` upgraded >8-clause `case` maps to unsorted `PersistentHashMap`, silently returning `:default` for valid integer, keyword, string, and non-suspending `recur` branches.
  - *Fixed:* Use `(into (or (empty form) {}) ...)` and `(into (or (empty form) #{}) ...)`; added regression tests in `mrtr_test.clj`.
- [x] **Walk reader metadata in `symbols` (`with-scope`)** — `src/main/org/clojars/roklenarcic/mcp_server/mrtr/analysis.clj:265-283`:
  - `symbols` walked `(tree-seq coll? seq form)` without inspecting `(meta x)`, so `with-scope` inlined non-suspending forms whose reader metadata referenced outer locals shadowed by `let`/`letfn`.
  - *Fixed:* Traverse `(meta x)` on `IObj` forms in `symbols`; added `let`/`letfn` metadata-shadowing tests in `mrtr_test.clj`.

### 2. Duplicate wire request IDs orphan cancellation and leak global subscription slots (WebSocket DoS)
- [x] **Track per-request cancellation futures under duplicate wire IDs** — `src/main/org/clojars/roklenarcic/mcp_server/server/cancel.clj:138-167`, `server/websocket.clj:293,418-420`, `handler/subscriptions.clj:449-460`:
  - `track-dispatch` shared one future via `putIfAbsent` (`owned? = true`/`false`). When Request 1 completed, it removed `id` from `tracker`, orphaning Request 2 (e.g. `subscriptions/listen` on WebSocket) so `cancel-id!`/`cancel-all!` missed it and permanently leaked global `max-subscription-listeners` slots on disconnect.
  - *Fixed:* Per-request `CompletableFuture`s stored via `ConcurrentHashMap/compute` (single future or vector on duplicates) with identity-based `remove-tracked!`; added tests in `cancel_test.clj` and `websocket_test.clj`.

### 3. Bounded-executor deadlock in `server/add-async-to-dispatch`
- [x] **Exempt control-plane methods from `wrap-executor` in `add-async-to-dispatch`** — `src/main/org/clojars/roklenarcic/mcp_server/server.clj:311-323`:
  - `add-async-to-dispatch` wrapped every method in both `:legacy` and `:modern` tables, including `:client-resp` and `"notifications/cancelled"`. Saturating a bounded `ExecutorService` with handlers waiting on legacy client responses or cancellation deadlocked because control-plane messages queued behind the threads they needed to unblock.
  - *Fixed:* Exempted `#{:client-resp "notifications/cancelled"}` in `add-async-to-dispatch` (keeping `"notifications/progress"` wrapped on `executor` so user progress callbacks stay off I/O threads and bounded, and keeping `rpc/with-middleware` general), added a daemon `ThreadFactory` on the JDK < 21 `Executors/newCachedThreadPool` fallback, updated docstring & `doc/async.md`, and added 1-thread bounded-executor + daemon-thread regression tests in `server_test.clj`.

### 4. `streams/run` never cancels in-flight requests on shutdown and blocks uninterruptibly
- [x] **Cancel tracked requests on aborted drain and await interruptibly in `streams/run`** — `src/main/org/clojars/roklenarcic/mcp_server/server/streams.clj:114-115, 179-196`:
  - Line 196 called `(.awaitAdvance phaser 0)`, which ignored `Thread.interrupt()` (contradicting the docstring) and hung shutdown indefinitely if an async handler did not finish, never cancelling tracked requests.
  - Note: EOF / 1st interrupt must still drain in-flight responses (preserving stdin half-close and `stream-shutdown-drains-in-flight-response-test`), so `cancel-all!` runs when the drain is interrupted (and as post-drain cleanup).
  - *Fixed:* Switched drain to `(.awaitAdvanceInterruptibly phaser 0)`, called `(cancel/cancel-all! tracker "Stream server stopped")` and restored `(.interrupt (Thread/currentThread))` on drain `InterruptedException` (plus post-drain `finally` cleanup), cleared interrupt flag on `ClosedByInterruptException` for consistency with `InterruptedException`, and added `stream-shutdown-interrupt-during-drain-cancels-in-flight-test` in `server_test.clj`.

### 5. Legacy SSE async Ring leaks `AsyncContext` on write errors; `IllegalStateException` aborts teardown
- [x] **Close detached `OutputStream` on error and catch `Throwable` in `set-os!`** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/sse.clj:189-206, 296-299, 330-333, 491-509`, `legacy/server/http.clj:81-90, 129-134`:
  - In 3-arity async Ring (`sync? = false`), `write-responses` and `replay-events` called `close-os` on `IOException`, clearing `:os` without calling `(.close os)`, so Ring's async wrapper never completed `AsyncContext` (same if `(.flush os)` threw in `get-resp`).
  - `set-os!` only caught `IOException` around `(.close old)`; a timed-out servlet `AsyncContext` throws `IllegalStateException`, aborting `teardown-session!` (skipping `cancel-all!` and `fail-session-requests!`) and aborting `teardown-evicted!` for remaining sessions.
  - *Fixed:* Added `close-stream-quietly!` (catching `Throwable`), `detach-and-close-os!`, and `stream-write-error?` (`IOException` or `IllegalStateException`) in `legacy/server/sse.clj` so `set-os!`, `write-responses`, `replay-events`, `write-to-post-stream`, `write-post-response-and-deregister`, and `get-resp` close failed streams cleanly; added regression tests in `sse_test.clj` and `http_legacy_failure_test.clj`.

### 6. `RequestCancellation/cancel!` wedges `cancelled-future` if an `on-cancel!` hook throws
- [x] **Guard `on-cancel!` hooks and complete `fut` in `finally`** — `src/main/org/clojars/roklenarcic/mcp_server/server/cancel.clj:50-69`:
  - `state` transitioned to `:cancelled` before running `(doseq [f on-cancel] (f))` and `(.complete fut reason)`. Any throwing hook skipped remaining hooks and left `fut` uncompleted forever.
  - *Fixed:* Added `run-cancel-hook!` (`try/catch Throwable` with warning log) for each `on-cancel!` hook (both in `cancel!` and late `on-cancel!`), wrapped the hook loop with `(finally (.complete fut reason))`, and added a regression test in `cancel_test.clj`.

### 7. Keep-alive schedulers retain closed stream/connection graphs in heap for 15s under churn
- [x] **Enable `removeOnCancelPolicy` on keep-alive `ScheduledThreadPoolExecutor`s** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:79-85`, `server/websocket.clj:59-64`:
  - `Executors/newSingleThreadScheduledExecutor` leaves `removeOnCancelPolicy = false`, retaining cancelled tasks and their closed-over `mailbox`/`OutputStream`/`ctx`/`transport-meta` in the delay queue for the full keep-alive/ping interval (default 15s).
  - *Fixed:* Replaced both schedulers with `(doto (ScheduledThreadPoolExecutor. 1 tf) (.setRemoveOnCancelPolicy true))` and added regression tests in `http_sse_test.clj` and `websocket_test.clj`.

### 8. JSON-RPC 2.0 parsing defects (`json_rpc/parse.clj`)
- [x] **Fix invalid-request, `id` validation, `"id": null`, and response-amplification bugs** — `src/main/org/clojars/roklenarcic/mcp_server/json_rpc/parse.clj`:
  - Invalid requests without `id` (`{"jsonrpc":"2.0"}`, invalid `method`, invalid `params`) return `nil` instead of `-32600` (`"id": null`), causing HTTP POSTs (`server/http.clj:416`) to return **HTTP 202 Accepted** instead of `400`.
  - Non-string/non-number `id` values (`false`, `[]`, `{}`) are echoed verbatim in error responses instead of `nil` (lines 125, 140).
  - Client-response check (`line 129`) runs before `id` validation, accepting invalid `id` types and mixed `method`+`result` messages.
  - Explicit `"id": null` is treated as a notification (line 155) instead of rejecting per MCP / JSON-RPC.
  - Error `:data` embeds unbounded `(pr-str id/method/params)` (response amplification on multi-MB invalid payloads).
  - `(number? id)` accepts fractional floats instead of integer IDs.
  - *Fixed:* Reject non-object messages and malformed envelopes even without an ID. Validate string/integer IDs before classifying client responses, reject explicit null IDs and mixed response fields, and use fixed error details instead of printing invalid field values. Added parser and HTTP regression tests.

### 9. Uncaught watch/eligibility exceptions corrupt fan-out and break `swap!`
- [x] **Isolate per-listener `can-receive-event?` errors and watch I/O errors** — `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj`, `legacy/handler/client.clj`:
  - `deliver-to-listeners!` invokes `eval-eligibility` in `doseq` without `try/catch`; one throwing callback skips remaining listeners and propagates out of `template-watcher` / `swap!` (`server/add-tool`, etc.) after mutation, aborting sibling watches.
  - `legacy/handler/client.clj` `change-watcher` similarly lets `rpc/send-notification` I/O errors escape `swap!`.
  - *Fixed:* Catch `Exception` around each eligibility check and legacy watch notification send. Log failures and skip only the affected delivery; later listeners, notifications, and watches can still run. Added regression tests for explicit fan-out and atom watches.

### 10. WebSocket `try-fast-path!` runs user callbacks, continuations, and unbounded JSON parsing on container I/O threads
- [x] **Bound and offload fast-path execution when `:inbound-executor` is configured** — `src/main/org/clojars/roklenarcic/mcp_server/server/websocket.clj`:
  - `cancel/cancel-id!` runs user `.thenAccept` callbacks and `subscriptions/abort-listener!` inline on the container I/O thread.
  - `l.rpc/handle-client-response` runs downstream `.thenApply`/`.thenCompose` handler continuations inline on the container I/O thread.
  - `maybe-client-resp-message?` has no length cap (unlike `fast-path-max-cancel-chars`), parsing up to 4 MiB frames on the container I/O thread whenever any legacy client request is pending.
  - Fast-path return bypasses dispatch-table middleware / custom `"notifications/cancelled"` handlers when the request is tracked.
  - *Fixed:* Fast-path dispatch uses the normal dispatch table and a bounded per-connection queue on an independent daemon executor when inbound execution is configured. Large legacy reply candidates bypass only when their own inbound mailbox is busy; unrelated Unicode escapes no longer trigger a caller-thread parse of large frames. Small control frames still bypass a saturated inbound executor.

### 11. Security & DoS gaps
- [x] **Remove `slurp` SSRF / local-file-read hazard and handle `nil` `:body`** — `src/main/org/clojars/roklenarcic/mcp_server/server/http_util.clj`, `legacy/server/http.clj`:
  - When `:max-request-body-bytes` is `nil`, `(slurp body :encoding "UTF-8")` interprets a `String` `:body` (e.g. from outer Ring middleware) as a file path or URL. Restrict unbounded reads to `InputStream`/`Reader` (or treat `String` as literal content).
  - *Fixed:* Restrict reads to streams and readers; treat strings as literal content subject to the UTF-8 byte limit. Missing POST bodies return a parse error and legacy GET accepts a missing body.
- [x] **Bound key length in `safe-key-fn`** — `src/main/org/clojars/roklenarcic/mcp_server/json/common.clj`:
  - `valid-keyword-key?` has no max key length; 4,000 unique 25 KB identifier keys intern and strongly pin ~100 MB in the 4,096-entry cache. Add a max length cap (e.g. 128–256 chars).
  - *Fixed:* Keys longer than 256 characters stay strings.
- [x] **Enforce server `:logging` config in modern `log-msg`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/modern.clj`:
  - Currently reads only client `io.modelcontextprotocol/logLevel` and ignores `(:logging server-info)` (`nil` disabled state and minimum server threshold).
  - *Fixed:* Forward logs only when both the server and client thresholds allow it. Local logging still runs.
- [x] **Harden malformed legacy client `error` handling** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/json_rpc.clj`:
  - Pending entry is removed before destructuring `error` and calling `(ex-info message ...)`. Non-map `error` or non-string `message` throws after removal, stranding the `CompletableFuture` until timeout.
  - *Fixed:* Preserve whether a reply contained `error` and complete its pending future exceptionally using a fallback message for malformed payloads.
- [x] **Catch `StackOverflowError` in `serialization/read-value`** — `src/main/org/clojars/roklenarcic/mcp_server/serialization.clj`:
  - Currently only catches `Exception` (unlike `json/common.clj:56-58`); deeply nested EDN crashes with `StackOverflowError`.
  - *Fixed:* Return an exception describing the nesting failure, consistent with the serialization contract.

---

## Medium-Severity Findings

### Transports & Concurrency
- [x] **Avoid O(N) global lock storm in `MemorySessionStore/add-session` at capacity + fix stale `now-ns`** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/http.clj:171-198`:
  - At `:max-sessions` (50,000), bypasses `:cleanup-interval-ms` and scans all entries under global `insert-lock` on every `initialize`. Also computes `now-ns` before acquiring `insert-lock`, allowing `last-cleanup-ns` to rewind.
  - *Fixed:* Honor `:cleanup-interval-ms` even at capacity. Read the sweep clock under `insert-lock` for automatic and explicit cleanup, and tear down evicted sessions after releasing the lock.
- [x] **Eliminate global `l.rpc/last-cleanup` atomic contention on modern-only HTTP** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:561,565`, `legacy/json_rpc.clj:129`:
  - Calls `l.rpc/cleanup-requests` (`swap!` on global atom) on every HTTP request even when `sessions` is `nil`. Gate on `(when sessions ...)` and/or fast-check `(.isEmpty client-req-pending)`.
  - *Fixed:* Both Ring arities skip legacy cleanup without a session store. `cleanup-requests` also skips the global throttle when there are no pending requests.
- [x] **Harden `legacy/server/http.clj` `teardown-session!`** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/http.clj`:
  - `dissoc` `::mcp/send-to-client` on teardown (matching `streams.clj:187` and `websocket.clj:278`), add a closed flag to reject racing POSTs, and avoid holding `send-mutex` across blocking writes during DELETE/eviction where possible.
  - *Fixed:* Mark sessions closed before cancelling requests, clear the client sender, and detach and close SSE streams without waiting for `send-mutex`. Deferred Ring bodies cannot attach to a closed session, and a closed POST stream releases synchronous Ring even if its handler future is still pending.
  - Failed POST SSE writes remove the stream from the single open-stream map, close the response, and cancel only the originating request. Notification delivery still falls through to the next stream or the queue.
- [x] **Fix async Ring `respond`/`raise` contract edge cases** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj`, `server/websocket/ring.clj`:
  - `(-> ... (papply respond) (pcatch raise))` calls `raise` after `respond` if `respond` throws; async errors pass wrapped `CompletionException`; `catch Exception` misses `Throwable` (`Error`).
  - *Fixed:* Both adapters select one callback based on the response or future outcome, unwrap request failures, and keep callback failures out of the request error path. HTTP also routes legacy cleanup failures to `raise`. Added regression tests for both adapters.
- [x] **Fix cancellation race in `json_rpc/wrap-executor` & `invoke-resolved`** — `src/main/org/clojars/roklenarcic/mcp_server/json_rpc.clj:169-176, 202-214`:
  - If `cancelled` completes before the executor runs the thunk, the thunk returns `nil` and `invoke-resolved`'s `finish` wraps it into `{:result nil}` instead of returning `nil`.
  - *Fixed:* Short-circuit `wrap-executor` with `(CompletableFuture/completedFuture nil)` when already cancelled, and suppress responses in both `invoke-resolved`'s `finish` and `recover-dispatch` when `(cancelled? cancelled)` is true (while preserving `{:result nil}` for non-cancelled handlers returning `nil`). Added regression tests in `json_rpc_test.clj`.
- [x] **Remove manual `"Transfer-Encoding" "chunked"` in legacy SSE (HTTP/2 violation)** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/sse.clj:132-134`:
  - Violates RFC 9113 §8.2.2 over HTTP/2; also add `"X-Accel-Buffering" "no"` to match modern SSE (`server/http.clj:327`).
  - *Fixed:* Legacy GET and POST SSE leave transfer framing to the Ring adapter and send `X-Accel-Buffering: no`.
- [x] **Handle serialization errors in `streams/run`** — `src/main/org/clojars/roklenarcic/mcp_server/server/streams.clj:94-99, 163-168`:
  - `rpc/json-serialize` ran outside `process`'s recovery handler — it could stop the stdio loop for sync handlers or log an error without replying for async handlers.
  - *Fixed:* Reuse the JSON-RPC internal-error fallback for sync and async responses. If the fallback cannot be serialized, log and skip it while keeping stdio open. Added regression coverage for both paths.
- [x] **Wire `:on-overflow` in modern SSE `make-sse-stream`** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:152-174`:
  - *Fixed:* The mailbox cancels immediately on overflow for both `send!` and direct subscription offers. Stream close still waits for the active write, as verified by the stalled-write regression test.
- [x] **Use `era/meta-get` in `server/http.clj` `streaming?`** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:238-245`:
  - *Fixed:* Both string and keyword `progressToken` metadata select SSE.
- [x] **Validate remaining HTTP/WS options at startup & truncate WS close reasons to 123 UTF-8 bytes** — `server/http.clj`, `server/websocket/ring.clj`:
  - *Fixed:* Ring handler creation validates HTTP timeouts, SSE settings, the cancellation delegate, shared allowlists, and WebSocket subprotocol settings. The Ring WebSocket adapter fits close reasons to 123 UTF-8 bytes without splitting a code point.

### Handlers, Schemas, JSON & Protocol Compliance
- [x] **Fix `nil` optional fields emitted as JSON `null`** — `src/shared/org/clojars/roklenarcic/mcp_tools.cljc` (`bool-schema`, `tool`), `src/main/org/clojars/roklenarcic/mcp_server/server.clj` (`add-resource-template`, `prompt`):
  - `(bool-schema nil)` produces invalid JSON Schema `{"type":"boolean","description":null}`; `tool`, `prompt`, and `add-resource-template` emit `"description": null` / `"mimeType": null`.
  - *Fixed:* Omit those fields when `nil`. Added wire-level coverage for `tools/list`, `prompts/list`, and `resources/templates/list`.
- [x] **Fix `x-mcp-header` validation bugs** — `src/main/org/clojars/roklenarcic/mcp_server/server/mcp_headers.clj`:
  - *Fixed:* Use `Locale/ROOT` for case-insensitive header names. Distinguish property names from annotations, report `false` and `nil` as invalid header names, and guard against non-map `properties`. Read string or keyword request parameter keys and check `Mcp-Method` on notifications when supplied. Added regression tests.
- [x] **Preserve `:_meta`, `:ttlMs`, `:cacheScope` and reject `InputRequired` in `resources-list`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/resources.clj`.
  - *Fixed:* Preserve resource provider result metadata and cache settings, including a zero TTL. Return `-32603` for `InputRequired` from synchronous or asynchronous providers.
- [ ] **Update listener `:entries` on `:unsubscribe` / `unsubscribe-uri`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj:89-97, 120-126`:
  - Removing from `:by-uri` / `:by-list-kind` leaves stale revoked URIs/kinds in `:entries` (`listener-view`). Also deduplicate `"resourceSubscriptions"` in `accepted-filter` (lines 406-409).
- [x] **Fix capability advertisement & MCP spec mismatches**:
  - `handler/discover.clj:8-26`: Don't advertise `listChanged`/`subscribe` when `mcp/max-subscription-listeners` is `0`; advertise `:resources` when resource templates exist; check `supports-list-changed?` in `legacy/handler/client.clj:201-203`.
  - `legacy/handler/init.clj:15-47`: Return a server-supported version on unknown legacy protocol version per MCP 2025-06-18/2025-11-25 Lifecycle spec; validate `capabilities` and `clientInfo`.
  - `handler/prompts.clj:29-34, 73` & `handler/content.clj:107, 141-153`: Ensure prompt messages include required `:role` (e.g. default `"user"`) and document/handle required `:uri` on embedded resources.
  - `handler/pagination.clj:21-36`: Return `-32602` on stale/invalid cursors instead of silently restarting at page 1.
  - `core.clj:130-136`: Check `resource-not-found` `:data` shape (`{:uri uri}` vs raw string).
  - `handler/resources.clj:50,91` & `handler/completions.clj:64`: Align unsupported-capability error code (`-32601` vs `-32602`) and validate non-map `:ref`/`:argument` in `completions.clj:45` and non-sequential `resourceSubscriptions` in `subscriptions.clj:406-409`.
  - *Fixed:* Omitted `listChanged`/`subscribe` from modern capabilities when `mcp/max-subscription-listeners` is `0` (preserving legacy capabilities), advertised `:resources` and handled `resources/list`/`resources/read` for template-only servers, and checked `supports-list-changed?` in `legacy.handler.client/change-watcher`. Updated `initialize-handler` to negotiate the newest enabled legacy version for unknown/disabled legacy versions and validate `protocolVersion`, `capabilities`, and `clientInfo`. Defaulted message `:role` to `"user"`, enforced non-empty string `:uri` on embedded resources (and guarded `close-streams!` against self-returning `ResourceContents` like `String`/`byte[]`), returned `-32602` on stale/invalid pagination cursors, shaped `resource-not-found` `:data` as `{:uri uri}`, returned `-32601` when resources or completions are unsupported, and validated completion `:ref`/`:argument`/`:context` and `subscriptions/listen` `resourceSubscriptions`. Updated README examples and tests.
- [x] **Fix JSON & schema adapter issues**:
  - `schema/networknt.clj:41,48,53,62-63`: Align default draft to Draft 2020-12 (matching MCP, `harrel`, `json-skema`), guard unknown `$schema` URI NPE, bound/avoid internal `SchemaRegistry` cache leak.
  - `schema/common.clj:12-20, 33-40`, `schema/harrel.clj:35`, `handler/tools.clj:95-103`: Reduce coarse locking during schema compilation/validation; return `-32603` (respecting `expose-error-messages?`) for server-side schema/validator errors instead of leaking `(ex-message e)` as `-32602`.
  - `json/{clj_data,charred,babashka}.clj`: Avoid sharing `:key-fn` across read and write; forward `opts` in `json/babashka.clj` for `clj-data`.
  - *Fixed:* Updated NetworkNT to 3.0.9 and json-sKema to 0.33.0; Harrel 1.9.1 was already current. NetworkNT defaults to Draft 2020-12, rejects unknown dialects, and scopes its registry to each cached schema. The bounded cache compiles different schemas concurrently; validator failures use the normal `-32603` error path. Separated key decoding from encoding and forwarded Babashka's data.json options.
- [ ] **Fix `resource/lookup.clj` race, `auto-notify-list-changes?`, and return contract** — `src/main/org/clojars/roklenarcic/mcp_server/resource/lookup.clj:38-41, 101, 124-134`:
  - Use `swap-vals!` in `remove-resource` to avoid duplicate notifications; honor `mcp/auto-notify-list-changes? false`; return `this` from `subscribe`/`unsubscribe`.
- [x] **Protect cached `list-roots` future from single-caller `.cancel` & validate `capabilities`** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/handler/client.clj`:
  - *Fixed:* Return a defensive `.copy()` for cached roots requests. Treat missing or non-map roots capabilities as unsupported, and keep uncached cancellation and cache eviction on request failure.
- [x] **Handle async `res/subscribe` / `res/unsubscribe` results** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/handler/resources.clj`:
  - *Fixed:* Wait for the provider's result before returning `{}`, pass through `JSONRPCError`, and compose async lookup and subscribe as a single future.
- [x] **Guard protocol accessors in `handler/content.clj` `close-streams!`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/content.clj:33-68`:
  - Wrap `(p/-res-body x)` etc. in `try/catch` so invalid wrappers don't mask original errors or leak remaining streams. Also reject plain maps cleanly in `handler/resources.clj:115-117`.
  - *Fixed:* Isolate cleanup failures per item so later streams are closed and the original conversion error survives. Resource reads reject plain maps, including empty or wrapped maps.
- [x] **Drain transitive `warm-handler`s in `server/lazy.clj`** — `src/main/org/clojars/roklenarcic/mcp_server/server/lazy.clj:105-126`:
  - Loop draining `warm-queue` on the warmup thread until empty so `warm-handler`s registered by loaded namespaces are also warmed.
  - *Fixed:* Keep draining newly queued registrations on the same worker. Concurrent calls with queued work can await that drain independently.

### MRTR, `request_state`, & MCP Apps
- [x] **Validate key algorithms/lengths/pairs and reject non-canonical Base64url in `request_state.clj`** — `src/main/org/clojars/roklenarcic/mcp_server/request_state.clj:90, 206, 250, 279, 356-371, 398-399, 491`:
  - Validate `SecretKey` algorithm/length (`>= 32` bytes for HMAC, 16 or 32 bytes for AES) in `hmac-provider` / `aes-gcm-provider`.
  - Validate Ed25519 key algorithm at construction in `ed25519-provider` and verify `:private-key` matches `(:public-keys kid)`.
  - Reject padded / non-canonical Base64url tokens in `unb64` / `decode` to prevent string-level token malleability.
  - Guard missing `:expires-at` from custom `KVStore` (line 491).
  - *Fixed:* Validate all configured keys at construction, including the active Ed25519 pair. Reject non-canonical encodings for signed, encrypted, and KV tokens. Report missing or invalid KV expiry as `:malformed`.
- [x] **Don't clobber existing Var metadata on failed `mrtr/defn` compile** — `src/main/org/clojars/roklenarcic/mcp_server/mrtr.clj:112`:
  - Pass `(with-meta name nil)` to `(intern target-ns ...)` so failed redefinition doesn't overwrite the existing Var's metadata.
- [x] **Validate `inputResponses` is a map or `nil` in `mrtr/analysis.clj` `wrap-handler`** — `src/main/org/clojars/roklenarcic/mcp_server/mrtr/analysis.clj:672-673, 730`:
  - Return/throw a `-32602` error on non-map client `inputResponses` instead of crashing with `-32603`. Document in `doc/mrtr.md` not to capture `request` across `=>`.
- [ ] **Prevent bfcache reconnect poisoning in `mcp_apps.cljs`** — `src/apps/org/clojars/roklenarcic/mcp_apps.cljs:81-95, 218, 227-233`:
  - Recover rejected `previous-close` (`(.catch (js/Promise.resolve previous-close) (constantly nil))`) so a rejected `pagehide` `.close` doesn't permanently poison `pageshow` reconnect.
- [ ] **Fix `:tool-result` without `:tool-input` deadlock in `opening.cljs`** — `src/apps/org/clojars/roklenarcic/mcp_apps/opening.cljs:29-38, 59-66`:
  - Don't let an unmatched `:tool-result` block a subsequent `:tool-cancelled` while still in `:waiting-for-input`.

---

## Low-Severity, Packaging, Test & Repo Hygiene Findings

- [x] **Fix always-passing test assertion** — `test/org/clojars/roklenarcic/mcp_server/handler_tools_test.clj:97-101`:
  - Misplaced closing paren in `(is (= {:content ... :isError false}) (tools/tools-call ...))` makes `=` 1-arg (always `true`).
  - *Fixed:* The assertion compares the expected success map with the actual `tools-call` result.
- [x] **Fix packaging & dependency metadata**:
  - Declare `org.clojure/clojure` (1.12+) in root `deps.edn` (or document/align across `:examples` and `build/pom-template.xml`).
  - Document the Java 15+ requirement (Ed25519 JCA in `request_state.clj`, Java 11 `nullOutputStream`, Java 9 `CompletableFuture.copy`) and reconcile `README.md:71`.
  - Consider splitting `mrtr` runtime helpers from compile-time `tools.analyzer.jvm` so non-MRTR and AOT users don't pull `tools.analyzer.jvm` + ASM at runtime.
  - Add `src/shared` to `build/pom-template.xml`, run `npm run test:apps` in `build.clj`'s `ci`, and consider `src/apps/deps.cljs` for `:npm-deps`.
  - *Fixed:* Declared Clojure 1.12.5 in the root dependencies and documented Java minimums. CI runs both test suites, and the generated artifacts include shared-source POM metadata and CLJS npm metadata. MRTR loads the compiler only during macro expansion, so deployments that only run AOT code can exclude the analyzer dependency.
- [x] **Fix minor utility, era-boundary & API ergonomics issues**:
  - `server.clj:173`: Fix `add-completion` docstring (`"ref/resource"`, `"ref/prompt"`, not `"resource"`, `"prompt"`, `"tool"`).
  - `util.clj:132-140`: Don't memoize `*compile-files*` inside `runtime-vthreads?` (cache only `Class/forName` via `delay`).
  - `util.clj:87-95`: Handle sets and arbitrary keywords cleanly in `to-role-list`.
  - `core.clj:188-192`: Preserve inner `-res-uri` and `-res-meta` when `core/resource` wraps an existing `ResourceContents` with `nil` overrides; consider `satisfies?` in `core/legacy-exchange?`.
  - `core.clj:237-327`: Guard or clarify options-map vs. legacy 3-arg `[x priority audience]` on `text-content`/`image-content`/`audio-content`/`embedded-content`; align error constructor arg order / 1-arity vs. 2-arity usage.
  - `legacy/handler/client.clj:10` & `handler/common.clj:17`: Move `has-capability?` to `era.clj` to remove reverse dependency from `legacy` into `handler/input_required.clj`; optionally install legacy `::mcp/exchange-fn` via middleware to decouple `handler/common.clj` from `legacy.*`.
  - `legacy/json_rpc.clj:145-155`: Short-circuit `fail-session-requests!` with `(when (has-pending-requests? rpc-session) ...)` for O(1) common-case teardown.
  - `legacy/server/http.clj:40-43`: Reuse a single shared `SecureRandom` instance instead of allocating one per session.
  - `server/cancel.clj:141-144`: Align `TrackedCancellation/on-cancel!` ordering with `Cancellation` protocol docstring (before future completion).
  - `mailbox.clj:174-181, 218`: Guard clean `abort!` on shut-down executor from logging/recording `:executor-rejected`.
  - `server/http.clj:420-424, 449-460` & `server/http_util.clj:151-154`: Minor HTTP status code polish (`415` vs `400` Content-Type, `405` + `Allow` header when legacy is disabled, legacy-disabled check before `406`).
  - `protocol.clj:5`: Remove unused `(:refer-clojure :exclude [read-string])`; `schema/networknt.clj:14`: remove unused `JsonNode` import.
  - `server/mcp_headers.clj:156`: Cache `header-annotations` at tool registration (`validate-tool!`) instead of walking `:inputSchema` on every `tools/call`.
  - *Fixed:* Clarified public constructor and completion docs, added a default-message `internal-error` arity, normalized roles, preserved wrapped resource URI and metadata, and moved the shared capability check to `era`. Tracked cancellation runs cleanup before the future completes; clean mailbox aborts preserve their outcome on executor shutdown. Legacy teardown skips sessions without pending requests and reuses a secure random generator. HTTP uses 415 for unsupported POST media types and advertises `Allow: POST` on modern-only endpoints. Header annotations are cached at tool registration. Removed the unused `read-string` exclusion; the NetworkNT import had already been removed.
- [ ] **Clean up repo & linter hygiene**:
  - Clean up or archive completed scratch/review docs in repo root (`REVIEW.md`, `subreview.md`, `subscriptions.md`, `TODO.md`).
  - Add missing explicit `:require`s in tests flagged by `clj-kondo` (`handler_logging_test.clj:51`, `handler_resources_test.clj:203`, `http_modern_test.clj:486`, `server_test.clj:1521`, `src/dev/user.clj:7`) and add a `.clj-kondo/config.edn` `:lint-as` rule for `util/fn-once`.
