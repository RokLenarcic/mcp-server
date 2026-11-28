# Full Repository Review: `org.clojars.roklenarcic/mcp-server`

Grouped by **implementation complexity** to help route work across models, with original severity tagged on each item (`[High]`, `[Medium]`, `[Low]`).

**Baseline:** 332 Clojure tests (1,631 assertions) + 1 CLJS test (5 assertions) passing; `bb cljfmt check` clean.

---

## Tier 1: Mechanical / Trivial (Fast / Cheap Models)

Localized, unambiguous fixes with minimal risk and clear verification.

### Type Hints & Dead Code
- [x] `[Low]` **Fix 10 reflection warnings in `src/main`**:
  - `src/main/org/clojars/roklenarcic/mcp_server/request_state.clj:115, 130, 234-236` — add `^bytes` return hint on `decode`.
  - `src/main/org/clojars/roklenarcic/mcp_server/mrtr/analysis.clj:193` — hint `^String` on `(binding [...] (pr-str source))`.
  - `src/main/org/clojars/roklenarcic/mcp_server/schema/json_skema.clj:34, 36` — hint `^String` on `schema-json` and `data-json`.
  - `src/main/org/clojars/roklenarcic/mcp_server/schema/networknt.clj:44, 50` — hint `^SpecificationVersion` and `^SchemaRegistry`.
  - `src/main/org/clojars/roklenarcic/mcp_server/server/streams.clj:141` — hint `^CompletableFuture` on `write-fut`.
- [x] `[Low]` **Remove or explicitly document dead code** — `src/main/org/clojars/roklenarcic/mcp_server/util.clj:95-154`: `camelCaseKey` and `camelcase-keys` are unused anywhere in `src/`.

### Small One-Line / Few-Line Code Fixes
- [x] `[High]` **Close `InputStream` in `base64-encode`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/content.clj:19-25`: wrap `(io/copy c out)` in `with-open` when `c` is an `InputStream` (and guard against `nil`).
- [x] `[High]` **Include `"id": null` in `make-error-response`** — `src/main/org/clojars/roklenarcic/mcp_server/json_rpc.clj:90-92`: use `:id id` directly instead of `(?assoc ... :id id)` so JSON-RPC 2.0 errors always include `"id": null` when `id` is `nil` (matching line 210).
- [x] `[High]` **Invalidate `::mcp/roots` before calling `:roots-changed-callback`** — `src/main/org/clojars/roklenarcic/mcp_server/legacy/handler/client.clj:78-80`: move `(swap! rpc-session dissoc ::mcp/roots)` above `(when-let [cb ...] (cb ...))`.
- [x] `[Medium]` **Fix `:completions {}` capability leak after removing all completions** — `src/main/org/clojars/roklenarcic/mcp_server/handler/discover.clj:19-25`: use `(not-empty (:completions handlers))` (matching `:tools`/`:prompts`) and coerce `supports-subscriptions?` / `supports-list-changed?` with `boolean`.
- [x] `[Medium]` **Omit `nil` optional fields on wire instead of emitting `null`** — use `?assoc` in:
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/modern.clj:42` (`:params`)
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/prompts.clj:20, 24, 62` (`:description`)
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/logging.clj:55` (`:logger`)
  - `src/main/org/clojars/roklenarcic/mcp_server/handler/tools.clj:45` (`:structuredContent`)
- [x] `[Medium]` **Guard `::mcp/send-to-client` against `nil` before sending legacy notifications** — `legacy/handler/logging.clj:35-44`, `legacy/handler/resources.clj:49-53`, `legacy/handler/client.clj:16-22, 149-163`, `server.clj:428-430`, `json_rpc.clj:270-272` (check `(when send-to-client ...)`).
- [x] `[Medium]` **Use UTF-8 explicitly in `streams.clj` and `http_util.clj`** — pass `:encoding "UTF-8"` to `io/reader` and `io/writer` (`server/streams.clj:105, 114`) and `slurp` (`server/http_util.clj:76`).
- [x] `[Medium]` **Validate `sessions` is non-nil when legacy versions are enabled** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:395-409`: fail fast in `ring-handler` if `(and (nil? sessions) (era/legacy-enabled? @session-template))`.
- [x] `[Medium]` **Validate `nil` keys & options in `request_state.clj` constructors** — `request_state.clj:83, 134-140, 154, 177-192, 196-201, 217, 278`: throw informative `ex-info` instead of raw NPE when `hmac-key`/`aes-key` gets `nil`, `:serializer` is `nil`, `ttl-ms <= 0`, or `max-entries` is invalid.
- [x] `[Medium]` **Forward `options` in `json/cheshire.clj` `json-deserialize`** — `src/main/org/clojars/roklenarcic/mcp_server/json/cheshire.clj:16`. *(Resolved by documenting in `serde`: cheshire 6.0.0 `parse-string` takes no options map, only `key-fn`/`array-coerce-fn`, so options apply to generation only.)*
- [x] `[Medium]` **Handle `(edn/serde nil)` safely** — `src/main/org/clojars/roklenarcic/mcp_server/serialization/edn.clj:18`: default `opts` with `(or opts {})` to match `fast_edn.clj`.
- [x] `[Medium]` **Fix `mcp_apps.cljs` minor option & nil guards** — `src/apps/org/clojars/roklenarcic/mcp_apps.cljs:50, 59-60`: handle `{:autoResize nil}` safely and guard `(disconnect! nil)` / missing `:close`.

### Broken Tests, Docs & Repo Hygiene
- [x] `[High]` **Fix missing `recur` in `test_inputs.clj`** — `test/org/clojars/roklenarcic/mcp_server/test_inputs.clj:88-91`: add `(recur (inc i))` in `initialize`'s wait loop.
- [x] `[High]` **Fix misplaced parenthesis in `util_test.clj`** — `test/org/clojars/roklenarcic/mcp_server/util_test.clj:150`: `(is (= "value" (util/pcatch "value" nil)))`.
- [x] `[Low]` **Stop passing boolean `true` as logging level in tests** — `test_inputs.clj:64`, `http_integration_test.clj:28`, `server_test.clj:1373` (use e.g. `:debug`).
- [x] `[Medium]` **Fix `README.md` links, headings, versions, and broken snippet**:
  - Line 14: update version from `0.3.61` to `1.0.x`; lines 939, 961, 976: align schema validator versions with `deps.edn`; line 1520: update copyright year.
  - Line 34: fix `#execution-models` -> `#execution-model`; line 51: disambiguate `#logging` TOC link; lines 1255, 1351, 1377, 1396: promote `###` to `##`.
  - Lines 1489-1497: add `clojure` code fence, fix `c/` -> `core/`, fix 1-arity `invalid-params`.
  - Document Clojure 1.12+ requirement, `core/elicitation-url`, and `server/notify-elicitation-complete`.
- [x] `[Medium]` **Fix other doc inaccuracies**:
  - `doc/session.md:169-179, 227-228`: remove non-existent "`initialize` handler with exchange" claim; note `set-roots-changed-callback` is legacy-only.
  - `doc/resource-lookup.md:138, 141`: require `clojure.string` in snippet; pass raw `uri` to `core/resource-not-found`.
  - `CLAUDE.md:21, 74-75, 79-95`: remove stale build comment; add `:tool apps`, `mrtr/=*>`, `apps.clj`, `src/apps`, `test-apps`, `npm run test:apps`.
  - Remove `doc/technical.md` (accidentally committed LLM writing prompt).
- [x] `[Medium]` **Clean up repo hygiene & `.gitignore`**:
  - Untrack `opencode.json`; add `*.iml`, `.idea/`, `.cpcache/`, `.DS_Store`, `opencode.json` to `.gitignore`.
  - Align Clojure version between `:test` (`1.12.1`) and `:build` (`1.12.5`) in `deps.edn`; remove non-existent `"resources"` from `build.clj:16`; move `"src/dev"` out of `:test` (or guard `src/dev/user.clj:11` against empty JUL handlers / noisy `FINEST` logging during test runs).

---

## Tier 2: Localized Logic / Small Refactor (Mid-Tier Models)

Self-contained logic fixes within 1–2 files plus targeted unit tests.

### Protocol & Handler Logic
- [x] `[High]` **Support `:uri` on `ref/resource` in `completion/complete`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/completions.clj:44-62`: extract `(or name uri)` (or branch on `type`: `"ref/prompt"` -> `:name`, `"ref/resource"` -> `:uri`) and add tests for `ref/resource`.
- [x] `[High]` **Fix `->resource-template` annotations & duplicate names** — `src/main/org/clojars/roklenarcic/mcp_server/handler/resources.clj:136-141` & `server.clj:130-139`:
  - Support MCP single `Annotations` object via `util/annotations->wire` (omitting `:annotations` when `nil` instead of emitting `"annotations": null`; check whether backward compat for vector is needed in tests/docs).
  - Deduplicate/replace by `:name` in `server/add-resource-template` (or store by map keyed on `:name`).
- [x] `[High]` **Fix pagination last-item wraparound** — `src/main/org/clojars/roklenarcic/mcp_server/handler/pagination.clj:22-35`: distinguish "cursor not found" from "cursor matched last item" so a cursor pointing at the last item returns `{:items [] :nextCursor nil}` instead of wrapping back to page 1. Also guard `page-size <= 0`.
- [x] `[High]` **Fix `Mcp-Param-*` header validation & smuggling** — `src/main/org/clojars/roklenarcic/mcp_server/server/mcp_headers.clj:15-25, 113-138`:
  - Reject when `value` is `nil`/absent in body **and** client still sent a `Mcp-Param-*` header.
  - Strict type checks in `value-matches?`: `"integer"` checks `(integer? value)` + integer regex/parse (no `"1.0"`/`"1e2"` or string body); `"boolean"` checks `(boolean? value)`.
  - Strict UTF-8 decoding in `decode-value` (`CharsetDecoder` with `CodingErrorAction/REPORT`).
  - Handle string/keyword keys and non-map `arguments` safely in `param-errors`.
- [x] `[Medium]` **Fix `core/completion-resp` `hasMore` & `nil` fields** — `src/main/org/clojars/roklenarcic/mcp_server/core.clj:361-366`: compute `hasMore` against `(min 100 (count values))`, realize `(vec (take 100 values))`, and use `?assoc` for `:total` and `:hasMore`.
- [x] `[Medium]` **Fix `tools-call` argument validation edge cases** — `src/main/org/clojars/roklenarcic/mcp_server/handler/tools.clj:94-105`: use `(if (nil? arguments) {} arguments)`, reject non-map `arguments` with `-32602`, and check `(if (seq errors) ...)` instead of `(if errors ...)`.
- [x] `[Medium]` **Validate required arguments & return values in `prompts-get`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/prompts.clj:37-44, 85-104`: validate required prompt arguments are present and `arguments` is a map; reject invalid non-sequential/map handler return values cleanly.
- [x] `[Medium]` **Fix legacy vs. modern capability/guard discrepancies**:
  - `legacy/handler/client.clj:193-198`: match `handler/input_required.clj` check for 2025-11-25 URL-only elicitation clients (`{:elicitation {:url {}}}`).
  - `handler/input_required.clj:24-26, 64`: check `(map? (get-in capabilities path))`; map `::unsupported-input-request-method` to `c/internal-error` (`-32603`).
  - `legacy/handler/dispatch.clj:18` & `legacy/handler/logging.clj:13-33`: wrap `"logging/setLevel"` in `wrap-check-init` and verify server has `:logging` enabled.
  - `legacy/handler/resources.clj:14-32, 55-58`: check `supports-subscriptions?` in `subscribe`/`unsubscribe`; allow `unsubscribe` even after a resource is removed; check `supports-list-changed?` in `notify-changed-list`.
  - `legacy/handler/init.clj:20-27`: use `swap-vals!` atomically for `::mcp/initialized?`.
- [x] `[Medium]` **Harden `handler/logging.clj` level parsing & validation** — `src/main/org/clojars/roklenarcic/mcp_server/handler/logging.clj:36-50`: reject unknown/namespaced levels instead of defaulting severity to `0` (`:debug`), and guard `log-locally` against `nil` level. Validate `:logging` in `server/server-info`.
- [x] `[Low]` **Reject JSON array `params` cleanly (`-32602`) across legacy handlers** — avoid `IllegalArgumentException` -> `-32603` when `params` is a vector instead of a map.
- [x] `[Low]` **Minor handler cleanups**: `resources-read` fallback to requested `uri` if `get-resource` omits `:uri` (`handler/resources.clj:74-77, 121-124`); `handler/modern.clj` unused `log` require, `era/meta-get` for `:progressToken`, consistent `invalid-params` shape for `logLevel`.

### JSON, Schema & Serialization Adapters
- [x] `[High]` **Preserve keyword/symbol namespaces in `json/clj_data.clj`** — `src/main/org/clojars/roklenarcic/mcp_server/json/clj_data.clj:13`: pass `:key-fn` and value writer matching the other 4 adapters (e.g. preserve `ns/name`) and add cross-adapter parity tests in `serialization_test.clj`.
- [x] `[High]` **Disable outbound HTTP/HTTPS fetches in `schema/json_skema.clj`** — `src/main/org/clojars/roklenarcic/mcp_server/schema/json_skema.clj:35`: configure an offline `SchemaClient` (bundled meta-schemas only, failing on remote URIs) so validation cannot make live network requests.
- [x] `[Medium]` **Normalize JSON adapter error handling & edge cases** — `json/charred.clj:17-22` (catch `Exception` instead of only `EOFException`/`CharredException` and log on `EOFException`), and align behavior for `""`, `"   "`, and `nil` across all 5 adapters in `json/*.clj`.
- [x] `[Medium]` **Improve all 3 schema validators (`schema/*.clj`)**:
  - Include JSON pointer / instance path in error messages (`json_skema.clj:20`, `harrel.clj:33`, `networknt.clj:53`).
  - Add bounded compiled-schema caching (e.g., per-validator cache keyed by schema map) so schemas aren't re-serialized and re-compiled on every `tools/call`.
  - Document or align default drafts (`networknt` `:draft-07` vs `harrel`/`json-skema` Draft 2020-12) and handle malformed schemas consistently.
- [x] `[Medium]` **Check EDN serialization round-trip / document Nippy safety** — `serialization/{edn,fast_edn,nippy}.clj`: document untrusted-input / `thaw-opts` caveats on `nippy/serde`, align `nil` deserialization across adapters, and guard/document non-EDN values in `edn`/`fast-edn`.

### HTTP Header Parsing & Build Metadata
- [x] `[Medium]` **Fix `Content-Type` and `Accept` parsing in `server/http_util.clj`** — `server/http_util.clj:18-33, 80-90`:
  - Parse `Content-Type` case-insensitively and match exact media type `"application/json"` (before `;`), not `starts-with?`.
  - Parse `Accept` case-insensitively with `q=0` and `type/*` handling.
  - Check modern vs. legacy `Accept` requirements (don't reject modern JSON-only `Accept: application/json` requests with 406 if streaming isn't needed).
- [x] `[Low]` **Make the POM template explicit** — moved the root `pom.xml` to `build/pom-template.xml` so IDEs don't treat it as a Maven build, and set `:src-pom` in `build.clj`. Release version and dependencies still come from the build.

### Melody UI & Test Quality Improvements
- [x] `[Medium]` **Fix Melody UI connect status & unload/bfcache bugs** — the demo uses one `start-page-app!` handle for tool calls. The library disconnects on `pagehide` and reconnects on a back/forward-cache restore; the demo owns audio cleanup and keeps connection status separate from tool results.
- [x] `[Medium]` **Fix hardcoded ports & flaky timing tests** — both Jetty suites use ephemeral ports. Initialization, SSE, and concurrent-resource tests wait for observable events rather than sleeping. Utility tests check behavior instead of wall-clock speed, and the stream timeout test verifies that `:client-req-timeout-ms` expires a pending request.
- [x] `[Medium]` **Expand test coverage for uncovered paths**:
  - CLJS: unknown events, connect-failure cleanup, stopping delivery on disconnect, resize defaults and opt-out, raw handlers, and 1-arity `connect!`.
  - JVM: registered roots-change callbacks, elicitation completion notifications, default async dispatch, stream drain on EOF and interrupt, async legacy GET SSE, and nested nullable `Mcp-Param-*` values. `apps/app-only-meta` already has an on-the-wire assertion in `server_test.clj`.

---

## Tier 3: Stateful / Concurrency / Security Design (Strong Models)

Requires careful reasoning about lock ordering, async lifecycle, memory/DoS bounds, crypto design, or cross-cutting API semantics.

### Concurrency, Locking & Async Lifecycle
- [x] `[High]` **Enforce request vs. notification dispatch forms & validate `subscriptions/listen` params** — dispatch table entries are `[handler type]` pairs (`:request`, `:notification`, or `nil`) resolved by `json-rpc/resolve-method`, rejecting notification methods called with an `id` (`-32600`) and ignoring request methods sent as notifications (including `subscriptions/listen` on stdio). Non-map `notifications` params are rejected with `-32602`, and the `subscriptions/listen` acknowledgement write is already off the global registry lock.
- [ ] `[High]` **Remove blocking I/O from `subscriptions/close-all` listener lock & let registry own capacity/concurrency** — `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj:85-91, 107-151`, `src/main/org/clojars/roklenarcic/mcp_server/server/streams.clj:165-169`:
  - Mark each listener closing under its per-listener lock (checked by `send-to-listener`) and call `(.complete done ...)` outside the lock so SSE finish I/O does not run while holding the listener lock.
  - Move atomic capacity check + insert into `SubscriptionRegistry` so callers (including `streams/run`) don't lock on the registry externally.
- [ ] `[Medium]` **Add async/bounded fan-out for subscription notifications (`template-watcher` / `notify-*`)** — `src/main/org/clojars/roklenarcic/mcp_server/handler/subscriptions.clj:57-83`:
  - Decouple `template-watcher`, `notify-list-changed`, and `notify-resource-updated` from slow or stalled subscribers with a bounded queue/executor and an explicit backpressure policy so one slow subscriber cannot block `server/add-tool` or delay other listeners.
- [ ] `[High]` **Fix modern SSE keep-alive thread bottleneck & shutdown/cancel races** — `src/main/org/clojars/roklenarcic/mcp_server/server/http.clj:73-150, 200-223`:
  - Avoid blocking all SSE streams on a single `ScheduledExecutorService` thread when one socket stalls (e.g., bounded pool / async dispatch of writes or non-blocking timeout).
  - Serialize `finish-sse!` with `sse-writer` using a closed flag under `(locking os ...)` so notifications/keep-alives cannot write after the final response event.
  - Eliminate the `start-keep-alive!` vs. `update-inflight` race by completing the closed-over `cancelled` future directly (with a finished guard) rather than looking it up in `inflight-map`.
- [ ] `[High]` **Fix legacy SSE races (`route-delete` & `*post-stream*`)** — `legacy/server/http.clj:308-314`, `legacy/server/sse.clj:432-433`:
  - Call `(sse/set-os! ss nil)` under `(locking (:send-mutex ss) ...)` on DELETE, remove `::watcher`, and cancel/fail pending client requests for the deleted session.
  - In `send-to-client-fn`, verify `(contains? post-streams bound)` before writing to `*post-stream*` so background `bound-fn`s cannot write to closed/recycled streams.
- [ ] `[High]` **Fix `legacy/json_rpc.clj` & `legacy/handler/client.clj` global state, `.cancel` propagation, and `roots` cache poisoning**:
  - Scope pending client requests & `client-progress` per server/session (or store per-request deadline timestamps instead of a single global `expire-ms` so two servers don't cross-timeout each other), and remove completed entries promptly from the timeout structure.
  - Fix `proxy` `cancel` in `legacy/json_rpc.clj:114-117` to atomically transition, remove `pending-key`, and only send `notifications/cancelled` once on an incomplete future.
  - Fix derived-future cancellation break in `legacy/handler/client.clj:41-49, 67-71` (keep `.whenComplete` side-effecting without returning the derived future, or propagate `.cancel` back to the root future) and clean up `client-progress` if `send-request` throws.
  - Fix `::mcp/roots` cache poisoning in `legacy/handler/client.clj:104-106`: evict cached `delay` on future failure/timeout/cancellation.
- [ ] `[High]` **Support `CompletableFuture` and `JSONRPCError` in `resources-list` and `wrap-resource`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/resources.clj:44-47, 74-77`: thread both through `papply` and pass `JSONRPCError` straight through without invoking resource `:handler`.
- [ ] `[Medium]` **Move `(.complete fut reason)` out of `swap!` in `handle-request-cancelled`** — `src/main/org/clojars/roklenarcic/mcp_server/handler/common.clj:52-57`: atomically remove via `swap-vals!`, then complete the future outside the CAS loop.
- [ ] `[Medium]` **Fix `req-cancelled-future` fallback semantics & legacy lazy lookup** — `handler/modern.clj:38-39`, `legacy/handler/client.clj:207-209`: return an uncompleted future (not `completedFuture nil`) when no in-flight entry exists, and capture the cancellation future at exchange creation in legacy so post-cancellation calls still observe the cancellation `reason`.
- [ ] `[Medium]` **Fix `streams.clj` error correlation & async write failure logging** — `src/main/org/clojars/roklenarcic/mcp_server/server/streams.clj:71-77, 131-143`: preserve request `id` on error (and suppress error responses for notifications), and log exceptions in `write-fut`'s `.whenComplete`.

### Security, Crypto & DoS Hardening
- [x] `[High]` **Harden `request_state.clj` `memory-store` & crypto providers** — `src/main/org/clojars/roklenarcic/mcp_server/request_state.clj` (tracked in `subreview.md`):
  - `memory-store` allows overwriting existing keys at capacity, uses `StoreEntry` identity with conditional `(.remove m k v)` for concurrent-safe sweeps and lazy eviction on lookup (reporting `:expired` when observed and `:not-found` after eviction), and throttles automatic cleanup scans with `:cleanup-interval-ms` (default 1000 ms).
  - Checked binding before expiry with a uniform `"Invalid request state"` message (`:type ::invalid-state` + `:reason` in `ex-data`), validated KV handle format (`k1.` + 43 Base64url chars) before storage lookup, and bounded crypto tokens with `:max-token-bytes` (default 512 KiB; `nil` opts out; `::token-too-large` on emit, `:malformed` on recall).
  - Added `:auto` ephemeral keys, optional AES-256 support, and authenticated `kid` key-ring rotation for HMAC, Ed25519 (including verify-only rings), and AES-GCM.
  - Updated `open-envelope` to read keyword or string `:v`/`:e`/`:b`/`:d` fields (preserving `nil`/`false` and enforcing integer `:ttl-ms`/expiry), replaced `params-digest` with a single-`MessageDigest` canonical streaming digest independent of map/set/record iteration order, and updated `README.md` and `doc/mrtr.md`.
- [x] `[High]` **Sanitize unhandled exception messages returned to JSON-RPC clients** — Log the underlying cause of asynchronous failures and return a generic `-32603` without exception data. Handler message exposure is opt-in via `mcp/expose-error-messages?`; transport fallback errors stay generic.
- [x] `[High]` **Add configurable size/resource bounds across transports & subscriptions**:
  - Max HTTP request body bytes in `server/http_util.clj:76` (instead of unbounded `slurp`).
  - Max concurrent listeners & max URIs per listener in `handler/subscriptions.clj`.
  - Optional max line / stream size bounds for `streams.clj` and `handler/content.clj`.
- [x] `[Medium]` **Clarify/fix `:allowed-origins` handling for absent `Origin` header** — requests without `Origin` pass. Present origins are checked when configured. Added opt-in `:allowed-hosts` and documented how to protect local and hosted endpoints.

### Packaging Architecture Decision
- [x] `[High]` **Package `src/apps` for downstream ClojureScript projects** — `build.clj` builds a separate `org.clojars.roklenarcic/mcp-apps` source JAR containing `src/apps` and `src/shared`, with no Maven dependencies. Verified a standalone Shadow CLJS build against the locally installed JAR. `doc/apps-cljs.md` documents the Maven coordinate and separate npm SDK install; publishing uses `apps-deploy`.

---

## Tier 4: Compiler / Metaprogramming (Frontier Models)

Deep `tools.analyzer.jvm` / CPS compiler work in `mrtr.clj` and `mrtr/analysis.clj`.

- [x] `[High]` **Fix branch-local type hints poisoning captured locals (`ClassCastException`)** — Record `:binding` AST nodes by unique `:name` in `capture-info` and derive each captured local's type hint from its `:binding` node (falling back to `{:tag (:o-tag local)}` for surrounding `&env` locals) instead of the first call-site `:local` reference, preventing both narrowing `ClassCastException`s (branch-local hints and `validate-call` parameter tags) and widening reflection regressions (`(.getClass s)`, `(alength xs)`, `^Object`).
- [x] `[High]` **Make `identity-string` deterministic across `doseq`, `:or` destructuring, and `case` with nested `=*>`** — Move diagnostic capture names for `suspend-portable` out of call sites into `registry` (`:captures`, cleaned up on redefinition with an index fallback for stale function refs) so macro-generated gensyms (`seq_`, `chunk_`, `count_`, `i_`, `map__`, `vec__`, `G__`, `pred__`, `expr__`, custom `(gensym)`) only appear as real `:local` nodes canonicalized by `canonical-form`; remove the narrow suffix regex walk from `identity-string`.
- [x] `[High]` **Fix `:with-meta` (`^{...} expr`) with suspensions** — Reject `=>`/`=*>` inside `^{...}` reader metadata with `::mrtr/unsupported-suspension`, strip reader metadata from `:expr`'s `:form` before re-emitting `(clojure.core/with-meta ~expr ~meta)` so suspending expressions evaluate metadata once, and preserve source-location metadata (`:line`/`:column`/`:end-line`/`:end-column`/`:file`) and non-collection `:tag` hints on the emitted `with-meta` call.
- [x] `[Medium]` **Preserve surrounding `&env` local type hints in `mrtr/defn`** — Pass `&env` into `compile-definition`, extract resolved classes from `Compiler$LocalBinding` (and analyzer map bindings) ignoring `Void`/`Void/TYPE` and unresolvable unused tags, and seed fresh per-pass `:atom`s on injected `:locals` so both analyzer passes and lifted continuations preserve hints without reflection while honoring call-site overrides.
- [x] `[Medium]` **Avoid interning unbound var on failed `mrtr/defn` compilation** — Keep the temporary Var for self-reference; remove it on MRTR compilation failure and restore any prior namespace mapping.
- [x] `[Medium]` **Reject `PersistentQueue` in `portable-value!` & assert `::mcp/operation` in `wrap-handler`** — `mrtr/analysis.clj:115, 627-628` (and tidy duplicate `loop` binding capture slots at `:362-365`).
