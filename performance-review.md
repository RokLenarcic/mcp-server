# Performance Review

## What Is Already Done Well

- **Zero reflection warnings** across all 63 JVM namespaces (verified with `*warn-on-reflection* true`).
- **Lock-free subscription fan-out** (`src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj`, `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions/registry.clj`): immutable `Object[]` snapshots, per-listener `LinkedHashMap` conflation, and pull-time lazy serialization so conflated events are never serialized.
- **Single-flight bounded `mailbox.clj`** (`src/main/org/clojars/roklenarcic/mcp_server/mailbox.clj`): `deftype` backed by `ReentrantLock` + `ArrayDeque`, batch fairness (`max-batch`), and idle keep-alive coalescing.
- **Direct `JsonNode` conversion** in all three schema adapters (`src/main/org/clojars/roklenarcic/mcp_server/schema/networknt.clj`, `src/main/org/clojars/roklenarcic/mcp_server/schema/json_skema.clj`, `src/main/org/clojars/roklenarcic/mcp_server/schema/harrel.clj`), avoiding JSON re-serialization of Clojure maps.
- **Per-connection `ConcurrentHashMap` cancellation tracking** (`src/main/org/clojars/roklenarcic/mcp_server/server/cancel.clj`), avoiding session-atom mutations and watcher triggers per request.

---

## High-Impact Findings

### 1. Global Lock + Deep Structural Map Hashing on Every `tools/call` Schema Validation

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/schema/common.clj:6,19-46`
  - `src/main/org/clojars/roklenarcic/mcp_server/schema/harrel.clj:76-94,135`
  - `src/main/org/clojars/roklenarcic/mcp_server/schema/json_skema.clj:70-94`
- **Issues**:
  - `schema.common/cached-schema` uses an access-ordered `LinkedHashMap` (`(LinkedHashMap. 16 0.75 true)`), so **every read mutates LRU order and acquires `locking cache`**.
  - Inside that global lock, `(.get cache schema)` hashes and compares full structural equality on the entire nested `:inputSchema` map on every `tools/call`.
  - `cache-limit` is hardcoded to `128`. Servers with >128 tools will evict and repeatedly recompile schemas and re-validate them against the Draft 2020-12 metaschema.
  - `schema/harrel.clj:135` additionally wraps `(.validate v schema-uri data-node)` in `(locking v ...)`, serializing all concurrent validations of the same tool schema. `clj->harrel-node` (`harrel.clj:78`) also allocates a `delay` (with synchronization overhead) for every scalar node (`NULL`, `BOOLEAN`, `STRING`, `INTEGER`, `NUMBER`) that has no children.
  - `schema/json_skema.clj:70-94` allocates a `SourceLocation` and copies a `JsonPointer` (`List<String>`) for every key, value, and array element in `data` even when validation succeeds.
- **Suggested fix**:
  - Replace the synchronized `LinkedHashMap` with a `ConcurrentHashMap` (ideally with an identity-keyed fast path, since registered tool `:inputSchema` maps are reused by reference across calls, plus a larger or configurable cap).
  - In `schema/harrel.clj`, only allocate the `children` `delay` for `OBJECT`/`ARRAY` nodes, and avoid a per-schema global validation lock if a thread-local or pooled `Validator` can be used safely.

### 2. `safe-key-fn` Atom Contention and Full-Cache Eviction Cliff

- **File**: `src/main/org/clojars/roklenarcic/mcp_server/json/common.clj:5,27-47`
- **Issues**:
  - Called for **every key of every JSON object** across all JSON adapters.
  - Backed by `(atom {})` (`PersistentHashMap`), causing `swap!` CAS contention on misses under concurrent HTTP/WebSocket traffic.
  - On overflow (`(>= (count entries) max-entries)` at line 43), it replaces the entire 4,096-entry map with `{s k}`. Workloads with >4,096 distinct valid identifier keys repeatedly evict all hot MCP keys (`:jsonrpc`, `:method`, `:params`, `:id`, `:arguments`), causing sustained cache thrashing.
- **Suggested fix**:
  - Back the cache with a `ConcurrentHashMap` (`(.get cache s)` + `(.putIfAbsent cache s k)`).
  - When `(.size cache) >= max-entries`, stop inserting new entries (or use two-generation / pre-seeded protocol keys) rather than wiping the hot working set.

### 3. Redundant Work & Eager Allocations on the Modern HTTP Hot Path

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:248-257,308-316,363-375,529-541`
  - `src/main/org/clojars/roklenarcic/mcp_server/server/http_util.clj:83-122`
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/modern.clj:29-69,76-86,107-141`
  - `src/main/org/clojars/roklenarcic/mcp_server/legacy.clj:121-125`
  - `src/main/org/clojars/roklenarcic/mcp_server/util.clj:74-85`
- **Issues**:
  - **Double `Accept` header parsing with regexes**: `modern-response-type` (`server/http.clj:252-253`) calls `http-util/accepts?` twice per POST (same in `post-headers-error` for legacy POSTs). Each call re-splits the header (`split-header` also boxes `(char separator)` per char at `http_util.clj:94`), splits `mime-type` with regex `#"/"`, runs `re-matches` on parameters, builds a weights map, and discards it. `json-content-type?` (`http_util.clj:122`) also uses regex `(str/split ct #";" 2)` instead of `.indexOf`.
  - **Duplicate `_meta` validation & method resolution**: `modern-request-error` (`server/http.clj:308-316`) runs `modern/validate-meta` and `rpc/resolve-method`, then `rpc/handle-parsed` calls `rpc/resolve-method` again and `wrap-modern-request` (`handler/modern.clj:137`) runs `modern/validate-meta` a second time (and `validate-meta` lines 125–126 look up `era/meta-log-level` twice).
  - **`util/get-key` calls `(keyword k)` on every miss**: `era/meta-get` delegates to `util/get-key` (`util.clj:74-85`). For absent keys (e.g., `era/meta-log-level` in `streaming?`, `validate-meta`, `create-exchange`; `era/meta-server-info` in `add-result-meta`), it misses the string lookup and calls `(keyword k)` every time. Worse, `"progressToken"` is keywordized by `safe-key-fn`, so `(era/meta-get _meta "progressToken")` (`server/http.clj:245`, `modern.clj:66`) **always** misses the string key and calls `(keyword "progressToken")`.
  - **Eager unused work in `create-exchange` / `create-req-session`**: Every request eagerly computes `(rpc/sanitize-transport-meta req-meta)` (6 `dissoc`s on the Ring request map), `(stringify-meta-keys _meta)` (transient map + string conversion per key), `(.copy fut)` for `cancelled`, `client-level`, and a `send` closure — even when the handler never reads `transport-meta`, `request-meta`, `cancelled-future`, or logs.
  - **Per-request static map rebuilds**: `make-context-map-fn` (`server/http.clj:532-541`) `assoc`s 7–9 static Ring options onto `@server` on every HTTP request; `add-result-meta` (`handler/modern.clj:85`) rebuilds `(discover/->server-info server-info)` on every modern response.
- **Suggested fix**:
  - Parse `Accept` once per request with an exact-match fast path for common headers (`"application/json"`, `"application/json, text/event-stream"`, `"*/*"`), and use `.indexOf` in `json-content-type?`.
  - Precompute `[str-key kw-key]` pairs for reserved `_meta` keys (and check `:progressToken` first) to eliminate dynamic `(keyword ...)` lookups.
  - Avoid repeating `validate-meta` when HTTP already validated it; compute `transport-meta`, `request-meta`, `cancelled-future`, and `client-level` lazily on first access.
  - Cache `->server-info` (e.g., in `server/create-server` / `configure!` or by `identical?` on `server-info`) and cache/separate the static Ring options in `ring-handler`.

### 4. ~~Byte-at-a-Time Synchronized I/O in `bounded-io/utf8-line-reader`~~ (Resolved — Removed)

- **Decision**: Removed `:max-line-bytes` and `bounded-io/utf8-line-reader` entirely. `streams/run` (`server/start-server-on-streams`) is for trusted local stdio pipes owned by a parent process, so it always reads via `BufferedReader/readLine`. Untrusted or remote peers should use HTTP (`:max-request-body-bytes`) or WebSocket (`:max-message-bytes`) rather than raw sockets over `streams/run` (see `doc/dos-mitigation.md`).

### 5. JSON-RPC Parsing Allocations & Suboptimal Charred Usage

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/util.clj:37-43`
  - `src/main/org/clojars/roklenarcic/mcp_server/json_rpc/parse.clj:55-88`
  - `src/main/org/clojars/roklenarcic/mcp_server/json/charred.clj:6-13`
  - `src/main/org/clojars/roklenarcic/mcp_server/json/clj_data.clj:12-18`
- **Issues**:
  - `util/map-of` expands to `(zipmap [:k1 :k2 ...] [v1 v2 ...])` instead of a literal map `{:k1 v1 :k2 v2 ...}`. `json_rpc/parse.clj` calls `(map->Parsed (map-of ...))` on **every incoming message**, allocating two vectors, a `zipmap` map, and copying it into `Parsed`.
  - `json/charred.clj` calls variadic `charred.api/read-json` and `charred.api/write-json-str` with options maps on every message instead of precompiling options with `charred.api/parse-json-fn` and `charred.api/write-json-fn`.
  - All `json/*` adapters allocate a fresh closure `#(...)` inside `deserialize` on every message to pass to `common/read-json`.
  - `json/clj_data.clj:17` wraps every `Collection`/array in a lazy `(map write-value v)` even when no elements are qualified idents.
- **Suggested fix**:
  - Emit a literal map in `util/map-of`, and use positional `(->Parsed ...)` constructors in `json_rpc/parse.clj`.
  - Use `charred.api/parse-json-fn` / `charred.api/write-json-fn` in `json/charred.clj` and hoist parse closures out of `deserialize` in all adapters.

### 6. MRTR State Token & Capture-Portability Hot-Path Overhead

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/request_state.clj:97,143-180,228-263,468-529,605-620`
  - `src/main/org/clojars/roklenarcic/mcp_server/mrtr/analysis.clj:84-119,219-225`
  - `src/main/org/clojars/roklenarcic/mcp_server/serialization/nippy.clj:20`
- **Issues**:
  - **Full Base64 re-encode on every `recall-state`** (`request_state.clj:241-247`): `decode` checks `(= s (b64 decoded))`, re-encoding up to 512 KiB back to a String and comparing every character just to reject `=` padding and nonzero unused trailing bits. An O(1) check on `(.indexOf s (int \=))` + bitmask on the last char avoids the entire allocation and pass.
  - **Decode before signature verification & full payload copy** (`request_state.clj:236,258-262`): `split-token` runs regex `(.split token "\\." -1)` across the full token; `signed-provider/recall-state` decodes `payload` *before* verifying the signature (wasting CPU/memory on forged tokens) and copies the full payload via `(str prefix "." kid "." payload)` instead of `(subs token 0 last-dot)`.
  - **Unnecessary serializer round-trip for `binding`** (`request_state.clj:176`): `open-envelope` unconditionally serializes and deserializes `binding` on every recall, even when `(= b binding)` is already true (always true for EDN/Fast-EDN/Nippy and matching JSON bindings).
  - **Minor crypto/base64 allocations**: `b64` (`request_state.clj:97`, `nippy.clj:20`) calls `(.withoutPadding (Base64/getUrlEncoder))` per call; `aes-gcm-provider` recomputes `(aes-aad token-kid)` and `(Arrays/copyOfRange b 0 12)` on every recall instead of precomputing `{kid aad-bytes}` and using `(GCMParameterSpec. 128 b 0 12)`.
  - **Per-node allocations in `mrtr.analysis/portable-value!`** (`mrtr/analysis.clj:84-119`): On every suspension with `:check-portable? true` (default for signed/encrypted providers), it allocates a `visit` closure per recursive call, `conj`s `path` and `[:key k]` vectors per map entry/element, and builds `(map-indexed vector value)` lazy seqs — solely for error diagnostics that are never used on valid captures.
  - **`memory-store` sweep stalls all writers** (`request_state.clj:605-620`): Every 1s, concurrent `store!` calls block on `(.await latch)` during a full scan of up to 10,000 entries even when well below `:max-entries`.
- **Suggested fix**:
  - Use O(1) canonical base64url validation; hoist `Base64$Encoder`/`Decoder` constants; split tokens with `.indexOf`; verify signatures on `(subs token 0 last-dot)` before decoding payload; short-circuit `(= b binding)` before `normalize`.
  - Split `portable-value!` into a zero-allocation `portable?` fast-path predicate and only run the path-tracking walk when a non-portable value is detected.

---

## Medium-Impact Findings

### 7. Repeated `O(N log N)` Sorting & Double Traversal on Paginated Lists

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/common.clj:26-35`
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/tools.clj:58-64`
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/prompts.clj:88-94`
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/resources.clj:20-26,152-155`
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/pagination.clj:39-53`
- **Issues**: Every `tools/list`, `prompts/list`, static `resources/list`, and `resources/templates/list` strips `:handler` from every entry, re-sorts all N items (`sort-by`), linearly scans to the cursor (`drop-while`), and traverses the page twice (`take page-size` + `drop page-size`).
- **Suggested fix**:
  - Use `(take (inc page-size) ...)` in `pagination/paginate` to eliminate double traversal.
  - Store built-in handler maps (`:tools`, `:prompts`, `:resources`, `:resource-templates`) in a `sorted-map` (or cache pre-stripped sorted vectors keyed by `identical?`), giving already-sorted iteration and `O(log N)` cursor seeks via `subseq`.

### 8. Subscription Registry Write Churn Scaling (`O(N)` Array Copy Under One Lock)

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions/registry.clj:27-72,78-120`
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj:182,364-373`
- **Issues**:
  - Every listener join/leave copies the full `Object[]` bucket under a single `ReentrantLock`. Fine at the default cap (1,024), but if `:max-subscription-listeners` is raised to 10k+, reconnect waves or `close-all` become `O(N^2)` pointer copies under one lock.
  - `offer-ticket!` (`subscriptions.clj:182`) allocates a fresh `#(pull-from-listener! r listener)` closure per ticket instead of reusing one stored on the listener.
- **Suggested fix**:
  - Pre-allocate `pull-fn` once in `make-listener`.
  - In `close-all`, clear the registry maps in bulk under the lock rather than removing listeners one by one. If scaling past a few thousand listeners per bucket, benchmark per-bucket `ConcurrentHashMap$KeySetView` vs `Object[]` snapshots.

### 9. SSE Frame Construction Copies Large Payload Strings

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:74-93`
  - `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/sse.clj:269-279`
- **Issues**:
  - `(.getBytes (str "data: " msg "\n\n") StandardCharsets/UTF_8)` (and `(.getBytes ":\n\n" ...)` on every keep-alive) duplicates the full payload `String` before UTF-8 encoding.
- **Suggested fix**: Pre-allocate `^bytes` constants for `":\n\n"`, `"data: "`, `"\n\n"`. In modern SSE (`server/http.clj`), write prefix bytes, `(.getBytes msg UTF_8)`, and suffix bytes directly to avoid duplicating large JSON strings.

### 10. Eager `(pr-str data)` in Disabled Logs & Unbounded Keyword Interning in `parse-level`

- **File**: `src/main/org/clojars/roklenarcic/mcp_server/handler/logging.clj:37-57`
- **Issues**:
  - `log/logp` is a function (not a macro), so `(pr-str data)` at line 57 runs unconditionally even when the log level is disabled.
  - `parse-level` (line 42) calls `(keyword level)` on arbitrary client-provided `_meta` strings, interning untrusted strings into Clojure's permanent keyword table.
- **Suggested fix**: Guard `log-locally` with `(when (log/enabled? lvl) ...)` before calling `pr-str`; replace `(keyword level)` in `parse-level` with a static map lookup (`{"debug" :debug ... :debug :debug ...}`).

### 11. Variadic `& args` + `apply` on Hot Async & Handler Wrappers

- **Files**:
  - `src/main/org/clojars/roklenarcic/mcp_server/util.clj:116-142` (`papply`, `pcompose`, `pcatch`)
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/content.clj:52-64` (`convert-result`)
  - `src/main/org/clojars/roklenarcic/mcp_server/mrtr/analysis.clj:219-225` (`make-handler`)
- **Issue**: Only variadic arities exist, allocating rest-seqs and invoking `apply` on every request.
- **Suggested fix**: Add fixed arities (`[p f]`, `[p f a]`, `[p f a b]` for `papply`/`pcompose`/`pcatch`; `[result convert a]` / `[result convert a b]` for `convert-result`; `[request arg]` for `mrtr/make-handler`).

### 12. Legacy `MemorySessionStore` Holds `insert-lock` Across Full 50k-Session Sweep

- **File**: `src/main/org/clojars/roklenarcic/mcp_server/legacy/server/http.clj:180-207`
- **Issue**: `add-session` runs `evict-expired-entries!` (scanning up to 50,000 sessions and dereferencing atoms) while holding `insert-lock`, stalling all concurrent `initialize` calls once per second.
- **Suggested fix**: CAS `last-cleanup-ns` and run `evict-expired-entries!` outside `insert-lock` (it already uses lock-free `(.remove storage k entry)`), holding `insert-lock` only for the capacity check and `.put`.

---

## Smaller / Targeted Findings

- **`src/main/org/clojars/roklenarcic/mcp_server/server/mcp_headers.clj:36,160`**: `decode-value` uses `(every? ... v)` over a `String` (creating a `StringSeq` of boxed `Character`s per `Mcp-Name` / `Mcp-Param-*` header) instead of a primitive `loop` over `.charAt`; `param-errors` recomputes `(str "mcp-param-" (lower-header-name name))` on every `tools/call` instead of caching `:header-key` in `validate-tool!`.
- **`src/main/org/clojars/roklenarcic/mcp_server/mailbox.clj:137-165,251-271`**: `next-step!` allocates a 2-element vector per dequeued item; `invoke-async-write!` (used by WebSocket inbound gate and async outbound writes) allocates an `atom`, two closures, and two `swap-vals!` vectors per message. Because draining is single-flight, an `AtomicReference` field on `Mailbox` (or a dedicated lightweight completion object) can cut per-message allocations on WebSocket connections.
- **`src/main/org/clojars/roklenarcic/mcp_server/core.clj:21-26`**: `warn-deprecated` calls `swap-vals!` on every invocation instead of fast-checking `(contains? @warned feature)` first.
- **`src/main/org/clojars/roklenarcic/mcp_server/mrtr/compiler.clj:49-79,112,123-125,360-374`** (compile time): `parking?` and `loop-recur?` re-walk `(ast/nodes node)` top-down at every AST node (`O(N^2)` in function size); precomputing them in a single bottom-up `ast/postwalk` makes them `O(1)`. Also `canonical-form` re-runs `tools.analyzer.jvm/analyze` from scratch for every lifted step (visible in `src/dev/mrtr_bench.clj`).
- **`src/apps/org/clojars/roklenarcic/mcp_apps.cljs:51,67`** (CLJS): When `:params-validator` is configured on an MCP App tool, incoming `args` are converted with `(->clj ...)` twice (once in `standard-schema`'s `:validate`, and again in `register-app-tool!` before invoking `handler`).

---

## Suggested Prioritization

1. **Concurrency & cache cliffs first**: `schema/common.clj` (`ConcurrentHashMap` + identity fast path), `json/common.clj` (`ConcurrentHashMap` + non-wiping bound), and `handler/logging.clj` (`log/enabled?` + map lookup).
2. **Per-request hot-path overhead**: `json/charred.clj` (`parse-json-fn`/`write-json-fn`), `json_rpc/parse.clj` (positional `->Parsed` + literal `map-of`), `server/http_util.clj` + `server/http.clj` + `handler/modern.clj` (single `Accept` parse, precomputed `meta-get` keys, lazy `create-exchange`, cached `->server-info`), and fixed arities in `util/papply`.
3. **Large-payload & MRTR paths**: `request_state.clj` (O(1) base64 check, verify-before-decode, `binding` equality fast path), and `mrtr.analysis/portable-value!` zero-alloc fast path.
