# Repository Review

## Overall Assessment & Baseline Checks

This is a thoughtfully engineered Clojure library. The layered design—dual-era dispatch, lock-free single-flight mailboxes, fair O(1)-cancellation admission scheduling, offline schema validation, verify-before-deserialize MRTR state providers, and zero-runtime-analyzer AOT/GraalVM support—is clean and disciplined.

Baseline verification run against the current checkout:
- **JVM test suite** (`clj -M:test -m cognitect.test-runner`): **710 tests, 3,982 assertions, 0 failures, 0 errors**.
- **Formatting** (`cljfmt check` across `src`, `test`, `test-apps`, `examples`, `build`, and root `.edn` files): **all files formatted cleanly**.
- **Reflection check** (`*warn-on-reflection* true` across all `src/shared` and `src/main` namespaces): **3 warnings** (details below).

No high-severity / P0 issues were found. The remaining verified findings are Medium correctness/validation edge cases and Low polish, reflection, doc, and hygiene items.

---

## Medium-Severity Findings

- **#2 — Fixed:** Modern metadata validation and stdio/WebSocket routing return `-32602` with `:invalidMeta` for non-string protocol versions. Unsupported version strings still return `-32022`.
- **#4 — Fixed:** Tool, prompt and resource template builders and registration validate optional descriptor fields before normalization, including tool `:outputSchema`.

### 5. Custom `Sessions` store cleanup skips deletion if `get-session` filters closed sessions
- **File:** `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/http.clj:432-438` (compare `MemorySessionStore/get-session` at `:247-254`)
- **Issue:** For non-`MemorySessionStore` implementations, `register-initialized-session` attaches a `:closed-fut` callback that only calls `(delete-session sessions sid)` when `(identical? ss (get-session sessions sid))`. By the time `:closed-fut` completes (e.g., on `:overflow` or `:write-error`), `(sse/closed? ss)` is already `true`.
- **Impact:** `MemorySessionStore/get-session` itself returns `nil` for closed sessions. Any custom `Sessions` implementation following that same convention will return `nil`, making `identical?` fail and leaving dead entries in the custom store.

---

## Low-Severity, Polish, Docs & Hygiene Findings

### Reflection Warnings (Relevant to GraalVM `native-image`)
- `src/main/org/clojars/roklenarcic/mcp_server/server/background.clj:25`: `(ThreadPoolExecutor. size size ...)` — `size` is unhinted (`(int size)` removes both constructor reflection warnings).
- `src/main/org/clojars/roklenarcic/mcp_server/server/websocket.clj:286`: `(.thenApply ^CompletableFuture (:closed-fut out-mb) (constantly nil))` — `(fn [_] nil)` enables Clojure 1.12 SAM coercion without reflection.
- `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/sse.clj:309`: `(.join (.-closed stream))` — missing `^CompletableFuture` type hint.

### Edge Cases & Parity
- **Untracked `initialize` after disconnect:** `server/streams.clj:91-92` leaves `initialize` untracked (`lifecycle` is `nil`), and `server/runtime.clj:56-66` (`initialize!`) does not check whether `disconnect!` has already run, so a WebSocket closing while `initialize` is queued in the scheduler can still invoke `:session-context-fn` for a dead connection.
- **Fixed:** `tools/call`, `prompts/get` and `resources/read` close `InputStream`s returned after cancellation without reading them. Cleanup visits only the realized prefix of lazy sequences.
- **Documented:** Deprecated `legacy/sampling-input` has no server context and does not apply `:max-content-stream-bytes`. Callers must bound streams themselves.
- **Fixed — Resource & subscription validation parity:**
  - Modern `resources/read` validates `:ttlMs` and `:cacheScope` like `resources/list` before reading content streams.
  - Both eras reject blank subscription URIs. `subscriptions/listen` rejects non-boolean `*ListChanged` flags.
  - After provider removal, legacy `resources/unsubscribe` remains available only while the session has subscriptions.
- **Protocol & transport nits:**
  - **Fixed:** Modern requests reject an explicit `null` `io.modelcontextprotocol/logLevel` with `:invalidMeta`.
  - **Fixed:** `notifications/cancelled` uses `"Client cancelled"` for missing or non-string reasons.
  - **Fixed:** A negative Ring `:content-length` falls back to the `Content-Length` header so oversized requests return 413 before the body is read.
  - `server/http_util.clj:158-165`: `:allowed-hosts` accepts `"localhost:8080"` or `"http://localhost"`, silently rejecting every request with 403.
  - **Fixed:** WebSocket teardown removes the legacy session before notifying cancellation callbacks.
  - **Fixed:** WebSocket frame processing logs unrecovered synchronous and asynchronous failures and closes the connection with `1011`.
  - **Fixed:** `connect` rejects unknown transport keys and requires exactly one text sender. Ring rejects required subprotocol negotiation without supported tokens at startup.
  - `legacy/server/http.clj:560-575`: A legacy HTTP request carrying a modern `_meta` `protocolVersion` is accepted when `2026-07-28` is enabled, rejected with 400 when disabled, and ignored if unknown.
  - **Fixed:** Legacy HTTP `:init-timeout` also covers sessions registered before `initialize`.
  - **Fixed:** Legacy HTTP session-not-found responses preserve the parsed POST request ID.
  - **Fixed:** Legacy client-request futures release their completion callback when completion is claimed. Competing cancellations return `false`.
  - `server.clj:235-237`: Overriding one of `handler/modern/cacheable-methods` via `assoc-method` drops `wrap-cacheable`.
  - **Guarded and documented:** `create-server` rejects known caller-runs and discard policies on outbound thread pools. Custom executors must offload tasks; use `:outbound-executor nil` for constant-stack inline writes.
  - **Fixed:** `kv-provider` rejects malformed store entries while preserving explicit `nil` bindings and values. `memory-store` accepts positive integer `:cleanup-interval-ms` values through `Long/MAX_VALUE`, including `BigInt`.

### Documentation Drift
- **Fixed:** `doc/dos-mitigation.md` uses `_meta["io.modelcontextprotocol/logLevel"]` and clarifies when the client selects SSE.
- **Fixed:** `doc/version-migration.md` lists all four `server.http` exports and explains dispatch without relying on the internal request constructor.
- **Fixed:** `doc/apps-cljs.md` documents lazy schema preparation on the first call to each tool.

### Build, Dead Code & Repo Hygiene
- **Fixed:** Removed `bound-bi-consumer`, `post-to-http-client`, their unused imports and requires, and the SSE CodeScene suppression.
- **Fixed:** Kept `clj-http` in `:test` only, let Ring supply `ring-core-protocols`, and removed empty `:exec-args` maps.
- **Fixed:** Builds default to `1.0.0-SNAPSHOT` without Git history. `check-examples` uses `:target` for both JVM classes and Melody assets.
- **Cleaned up locally:** Removed the empty `docs/agentic-dev-flow/pagination/` tree.

---

## Notable Architectural Strengths

- **Lock-free async write completion (`mailbox.clj`):** The `AtomicReference` state machine cleanly handles inline completion, deferred completion, duplicate callbacks, and sync-throw races with exact-once resumption.
- **Fair admission scheduler (`server/scheduler.clj`):** Round-robin bucket scheduling with O(1) cancellation, atomic slot handoff in `release!`, inline-executor rejection, and control-message bypass (`:client-resp`, `notifications/cancelled`, `notifications/initialized`).
- **Cancellation lifecycle (`server/cancel.clj`):** Shared lifecycle atom, conditional 2-arg `ConcurrentHashMap.remove` (preventing wire-ID ABA races), defensive `.copy` futures, and deterministic cleanup → transport → application ordering.
- **Token crypto & deserialization hygiene (`request_state.clj`, `json/common.clj`, `serialization/nippy.clj`):** Strict verify-before-deserialize ordering, domain-separated prefixes + authenticated `kid`/AAD, constant-time HMAC verification, canonical base64url tail validation, GC-friendly 4-way keyword-interning cache, and unified Nippy allowlisting.
- **MRTR compiler (`mrtr/compiler.clj`):** Clean CPS transform with constant-stack trampoline, macro-shadowing awareness, deterministic step-graph hashing, and zero runtime `tools.analyzer.jvm` dependency under AOT/GraalVM.
