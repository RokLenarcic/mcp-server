# MCP server review — outstanding work

Reviewed 2026-12-30. Baseline: `aec6797` (1.0.99-beta1). Numbers 1–8 refer
to the original review; `L` numbers identify the previously unnumbered
follow-ups.

| Priority | Open item | Next decision |
|---|---|---|
| Lower | [L7–L8](#l7-unsupported-asynchronous-return-values-become-text) | Handler return values and request lifecycle |

**Where to resume:** [L7. Unsupported asynchronous return values become text](#l7-unsupported-asynchronous-return-values-become-text).
Items 1–8, L1–L6 and L9–L14 are addressed. The measurements and decisions for
items 2, 4 and 8 are recorded below.

Unless otherwise noted, JVM paths below are relative to
[`src/main/org/clojars/roklenarcic/mcp_server/`](src/main/org/clojars/roklenarcic/mcp_server/).
JVM test names are relative to [`test/org/clojars/roklenarcic/mcp_server/`](test/org/clojars/roklenarcic/mcp_server/).

## 2. Harrel instance paths

**Implemented in `4cc5d7c`.** Previously, converting arguments into Harrel `JsonNode`s
could consume far more heap than the decoded data, even for valid input
and a schema that only checks the root type.

- [`schema/harrel/nodes.clj`](src/main/org/clojars/roklenarcic/mcp_server/schema/harrel/nodes.clj):
  `object-children` and `wrap-node` used to create the full JSON Pointer string
  for every child. Descendants copied their entire ancestor path even when
  nobody read it. Storage grew with the sum of all path lengths, which can be
  quadratic in input size.
- [`schema/harrel.clj`](src/main/org/clojars/roklenarcic/mcp_server/schema/harrel.clj):
  `.wrap` runs before `.validate`. Schema constraints and validation
  fail-fast settings cannot prevent the initial allocation.
- The adapter uses two factories. **Schema** paths use encoded URI fragments
  for reference resolution; **instance** paths use plain JSON Pointer escaping.
  Keep this distinction. Prepared schemas are reused, instance trees are not.

### Measurements

Direct JVM validation with Harrel 1.9.1, a prepared `{:type "object"}` schema
and data with a long shared path prefix gave the following approximate
thread allocations. These are allocated bytes, not retained heap or wire
response sizes. The post-fix fixture used one key of length N and an array
of N/2 zeros. All three post-fix cases also passed on a 512 MiB heap, both
with the root check alone and with every array item checked as an integer.

| Approximate JSON size | Harrel original | Lazy paths only | Lazy paths and nodes | json-sKema | 512 MiB Harrel run before |
|---:|---:|---:|---:|---:|---|
| 20 KB | 101 MB | 1.0 MB | 21 KB | 1 MB | Completed |
| 40 KB | 403 MB | 2.0 MB | 41 KB | 2 MB | Completed |
| 80 KB | 1,606 MB | 3.9 MB | 81 KB | 5 MB | `OutOfMemoryError` |

These were direct adapter measurements, not end-to-end HTTP traffic. The
default HTTP body limit is 4 MiB; it does not bound intermediate allocations.
The comparison only covers this data shape. In particular, json-sKema also
builds paths eagerly via `JsonPointer.plus` and has shown high allocation
with deep nesting.

### Live heap and allocation breakdown

On OpenJDK 25, compared live class histograms (`gcClassHistogram`) before
and after retaining multiple wrapped trees over the same decoded input.
Dividing the delta by the number of copies estimates additional live heap per
tree. It excludes the shared input and does not measure peak validation memory.
For the 80 KB case the lazy-path prototype retained about 2.48 MB per tree:

| Component | Approximate size |
|---|---:|
| 20,000 array index strings and backing arrays | 960 KB |
| 20,002 separate `InstancePath` objects | 800 KB |
| 20,002 `JsonNode` wrappers | 640 KB |
| Array list backing storage | 84 KB |

With lazy nodes, the root-only tree holds about 80 KB, mostly the pre-sized
array of references. Checking every integer expands the array and the tree
holds about 1.04 MB. Total thread allocation for the typed case fell from
5.49 MB to 3.04 MB. These figures are for a warmed JVM; the lazy-path-only
root case measured 3.45 MB after more warmup versus 3.9 MB in the first run.

### How often did Harrel request instance pointers in the original implementation?

Measured in an isolated Clojure 1.12.5 REPL with the project's `:test`
dependencies. After `-prepare`, instrumented the existing `wrap-node` and
`getJsonPointer` in memory. Counted nodes constructed, reads during `.wrap`,
reads during `.validate`, and reads while converting `.getErrors` to strings.
Compared results with the unmodified adapter, and checked that `-validate`
produced the same per-path counts. Schema preparation is excluded.

The fixture was `{:items [...]}` with 1,000 integers or 1,000 objects
containing `name` and `price`. The object schema checked properties, required
fields and `additionalProperties: false`. “Distinct” counts different instance
paths, including the root if requested.

| Case | Nodes built | Pointer calls during validation | Distinct | Reported errors |
|---|---:|---:|---:|---:|
| Root object type only | 1,002 | 0 | 0 | 0 |
| Integer items, all valid | 1,002 | 2 | 2 | 0 |
| One invalid integer item | 1,002 | 5 | 3 | 1 |
| All items wrong type | 1,002 | 1,004 | 1,002 | 1,000 |
| Valid objects | 3,002 | 2,002 | 1,002 | 0 |
| One object missing a required field | 3,001 | 2,005 | 1,002 | 1 |
| Valid objects via local `$ref` | 3,002 | 2,002 | 1,002 | 0 |
| Valid integers via `anyOf` | 1,002 | 1,002 | 1,002 | 0 |
| Valid integers via `oneOf` | 1,002 | 1,002 | 1,002 | 0 |
| Two failing numeric constraints across items | 1,002 | 1,670 | 1,002 | 1,666 |
| `uniqueItems` on the array | 1,002 | 1 | 1 | 0 |
| Missing required root property | 1,002 | 1 | 1 | 1 |

**Zero getter calls during wrapping and zero during formatting in every
case.** Wrapping still constructed every path eagerly. Sampled stacks put
the reads in Harrel's `EvaluationContext.validateAgainstSchema`, including
successful object validation and successful alternatives. Reversing the
order of the two `anyOf` branches in a small check still caused an item read.

### Resolution and verification

The adapter checks and snapshots input eagerly, including unsupported values,
duplicate keys and numeric limits. On the first read of a container it wraps
the immediate children in place in the adapter's own copy. Each instance node
is also a path segment, with a primitive array index or escaped property name.
The first pointer read renders the exact path and caches it on that node.
Schema trees are expanded before sharing and retain URI fragment encoding.

Harrel retains pointers in annotations and errors. The adapter limits the
sum of rendered instance path lengths per validation to 4,194,304 UTF-16
code units. Repeated reads are free. Exceeding the limit returns a short
validation error (`:isError true` for a tool call), even if the schema would
otherwise accept the data. Paths are never truncated.

In the same warmed REPL, thread allocation for 1,000 typed integers fell
from 336 KB with lazy paths alone to 150 KB with lazy nodes. For 1,000
objects it fell from about 1.61 MB to 1.47 MB. Regression tests in
`schema_validators_test.clj` cover exact escaping, Unicode and empty keys,
snapshots of mutable inputs, checks on unvisited subtrees, repeated reads,
exact limits, annotations and per-call reset.

## 4. Validation diagnostics

**Implemented in `25e05a1`.** All three built-in adapters can create large numbers
of messages containing repeated instance paths. In the review, approximately
20 KB of invalid data yielded 5,000 errors and approximately 50 million
characters of joined diagnostics **per adapter** before item 2. Harrel now
stops that particular case at the path limit. This measures text length,
not all allocations inside the validator.

### Measurements

The post-item-2 fixture uses a 2,000-character key mapping to an array of
1,000 zeros, with `{:additionalProperties {:items {:type "string"}}}`.
The approximately 4 KB input stays below Harrel's path budget. Total thread
allocation includes conversion, validation, formatting and joining the tool
diagnostic, excluding schema preparation and wire serialization. Native
live heap is a separate estimate from retaining 16 native validation results
and measuring the heap delta after GC, before any adapter formatting.

| Adapter | Native live heap per result | Total allocation before | Total allocation after |
|---|---:|---:|---:|
| Harrel 1.9.1 | ~2.17 MB | 28.75 MB | ~10 MB |
| json-sKema 0.33.0 | ~545 KB | 34.30 MB | ~2.7 MB |
| NetworkNT 3.0.9 | ~325 KB | 27.70 MB | ~570 KB |

The formatted text dropped from about two million UTF-16 code units to 3,141
on all three adapters. The remaining allocation is largely in native validation.
Only NetworkNT exposed a per-call fail-fast option. It reduced simple type
failures to one error but still produced 2,000 errors for 1,000 failing
two-branch `anyOf` items. Keep multi-error reporting across all adapters.

### Resolution

`schema/diagnostics.clj` limits argument diagnostics to 10 errors, 1,024
UTF-16 code units per error and 4,096 total including the prefix, separators
and omission marker. The adapters stop formatting at the limit. json-sKema
walks failure leaves lazily. Long paths retain the outer field, leaf and
validation reason. Schema preparation still reports full details.

`handler/tools.clj` applies the same limits to custom validators and logs
the bounded message. It returns `:isError true` without invoking the handler.
Tests in `schema_validators_test.clj` and `handler_tools_test.clj` cover
exact boundaries, Unicode, skipped errors, lazy validators, nested failures,
successful alternatives and full schema preparation paths.

## 8. Logging after suspension

**Implemented in `25e05a1` with Equibytes 0.1.23.** `mrtr/compiler.clj:94–157` (`canonical-form`,
`canonical-graph`, `identity-string`). The following used to fail at macro expansion:

```clojure
(require '[clojure.tools.logging :as log]
         '[org.clojars.roklenarcic.mcp-server.mrtr :as mrtr])

(mrtr/defn example [_ _]
  (mrtr/=> {})
  (log/info "resumed")
  :done)
```

`clojure.tools.logging` embeds a `clojure.lang.Namespace` in its macro
expansion. Equibytes 0.1.22 rejected that value with `Unsupported type for canonical
serialization: clojure.lang.Namespace`. Logging before the suspension compiled;
`infof` after suspension and `debug` inside a suspending loop also failed.
This is a compiler issue, independent of the state serializer.

Equibytes 0.1.23 supports registered namespaces by name. No compiler
workaround was needed. `mrtr_test.clj` verifies the actual messages and
logger namespace after reloading and resuming a flow with `info`, `infof`
and `debug` in a loop. Changing only the embedded namespace changes the
step IDs and rejects the old continuation. A separate two-step flow without
logging had identical IDs under 0.1.22 and 0.1.23. L12 remains separate.

## Lower-priority follow-ups

### L1. Sampling with tools: capability checks

**Implemented.** Both paths previously checked only `sampling`. They now use
`era/sampling-capability` for `tools` (including `[]`), `toolChoice`, and
`tool_use` or `tool_result` history. MCP `2025-06-18` cannot send these even
if the client advertises `sampling.tools`. `2025-11-25` and `2026-07-28`
require an object at `sampling.tools`. Ordinary messages need only `sampling`.

`legacy_handler_client_test.clj` verifies that unsupported calls return nil,
send nothing and close nested streams without reading. `server_modern_test.clj`
checks `-32021`, string keys, malformed capabilities and mixed requests:
a later basic request must not overwrite the missing nested capability.

**Follow-up to `d71aa7c`.** Capability detection also recognizes Java lists
and object arrays at both the message and block levels. A standalone extension
block's own `content` field is no longer mistaken for a multi-block message
on `2025-06-18`. Java containers participate in normalization and stream cleanup.

### L2. Multi-block sampling messages

**Implemented.** `legacy/sampling-message` and the sampling-specific path in
`handler/content.clj` accept ordered arrays in a message, including parallel
tool calls and results. The outer `:messages` sequence still holds separate
messages. The `2025-06-18` legacy path rejects arrays, even singletons.
`core/message` and prompt normalization retain the single-block contract.

`handler_content_test.clj` covers order, scalar shorthand, singleton arrays,
extension fields and malformed blocks. `legacy_handler_client_test.clj` checks
wire output and enforces the per-stream size limit inside tool results.

**Follow-up to `d71aa7c`.** Normalized messages and hand-written modern
sampling inputs now check role and tool history before sending. A turn's
assistant calls must have distinct IDs. The next message must contain only
user results, one per call in any order. Tests cover missing, duplicate,
unexpected, interrupted and orphaned results, wrong roles and multiple turns.

### L3. Regex semantics differ across validators

**Documented and tested.** In the pinned versions, `^[a-z]+$` accepts
`"abc\n"` and `"abc\r\n"` in Harrel and json-sKema (Java `$`) but not
NetworkNT (ECMAScript-style `$`). NetworkNT adjusts dollar anchors before
compiling its JDK pattern. The adapters keep their native behavior.
`doc/tools.md` shows `{:pattern "^[a-z]+(?![\\s\\S])"}` for strict end of
input. `schema_validators_test.clj` checks both patterns on all three adapters.

### L4. json-sKema dialect diagnostics

**Implemented.** Older drafts previously produced confusing meta-validation
or external URI errors. The three built-in adapters now check `$schema` at
preparation in `schema/common.clj`. Omission, the Draft 2020-12 URI and its
empty-fragment form are supported. Other declarations produce an unsupported
dialect diagnostic. The check visits standard schema positions, including
`$defs` and the deprecated `definitions` container, and skips literal values.
The `d71aa7c` regression case references a Draft-07 schema under `definitions`
whose `dependencies` constraint json-sKema silently ignored. All three
adapters now reject that declaration. Preparation remains lazy and offline.
`doc/tools.md` recommends `$defs`: json-sKema can ignore the dialect of a
`$ref` target under a nonstandard keyword.

### L5. NetworkNT `format` on older drafts

**Implemented.** NetworkNT asserted email format in draft-07 while Harrel
treated it as an annotation. Removed NetworkNT's `:draft` option and older
dialect registrations, and removed Harrel's draft tables, legacy ID handling,
tuple `items` and `$recursiveRef` code. `schema_validators_test.clj` verifies
that all three enforce `prefixItems` and treat `format` as an annotation for
both default and explicit 2020-12. Custom validators choose their own policy.

### L6. Tool input schema shape

**Implemented.** All three supported MCP versions require `inputSchema.type`
to be `"object"`. Shared `mcp_spec_validation.cljc` adds a missing root type
to schemas such as `{}` or maps with `$ref`. It accepts `:type`, `"type"` or
`'type` and rejects duplicate spellings or incompatible values even without
a validator. The follow-up to `d71aa7c` also converts sorted root schemas to
ordinary maps before type checks and header inspection so mixed key types
do not break comparisons. JVM tests cover builders, plain-map registration, `tools/list`
and the schema passed to validation. CLJS tests cover app registration and
the normalized schema passed to WebMCP and the validator.

### L7. Unsupported asynchronous return values become text

`src/shared/org/clojars/roklenarcic/mcp_content.cljc:245–255`. A JVM handler
returning a Clojure `future` instead of `CompletableFuture` produced a
successful text block containing its printed object name. Reproduced.
Consider an actionable error for unsupported futures or thrown-value objects
before the generic string fallback. Preserve valid scalar shorthand and
supported async results; don't block a dispatch thread by dereferencing.

### L8. Progress after cancellation or completion

`handler/modern/request.clj:18–55`. A cancelled stdio request could still
report progress while its connection remained open. WebSocket shares the
sender path; normal completion and late log delivery were inferred from code.
Check the request lifecycle before sending request-scoped progress and
return `false` when suppressed. Decide separately how logs should behave.
Test cancellation, completion, untracked requests and a still-live connection
serving another request. Don't disable unrelated connection notifications.

### L9. Malformed legacy client replies leave a pending future

**Implemented.** A `roots/list` reply containing both `result` and `error: null`
previously produced `-32600` and left the future pending. `json_rpc/parse.clj`
now routes JSON-RPC 2.0 replies with a valid ID and no `method` through
`:client-resp` even when both fields are present. `legacy/json_rpc.clj` fails
the matching future with `:jsonrpc-client-error` and ignores unmatched IDs.
An envelope mixing a `method` with response fields still gets `-32600` since
requests in opposite directions can share an ID.

`json_rpc_test.clj` covers dispatch with no timeout, same-ID requests, unknown
IDs and a timeout firing during reply cleanup. Cleanup runs once and the
losing timeout sends no cancellation.

### L10. Legacy HTTP session ownership and logging

**Implemented.** `http/ring-handler` accepts an optional `:legacy-session-owner`
function of the authenticated Ring request. A missing owner returns `403`.
`legacy/server/http.clj` scopes the store key by owner and session ID, so a
mismatch returns `404` before idle refresh or deletion. Custom stores must
implement `OwnedSessions` to opt in. Registration and deletion logs omit IDs.
HTTP tests cover POST/GET/DELETE, reconnection, idle time, shared capacity,
cleanup, log redaction and modern routing. See [authentication](doc/http.md#legacy-session-ownership).

### L11. Legacy subscriptions have no per-session URI limit

**Implemented.** `legacy/handler/resources.clj` applies `:max-subscription-uris`
to distinct URIs per session. A successful provider check is followed by an
atomic capacity check and insertion. At capacity, existing URIs still succeed
and new URIs return `-32000`. No pending slots need cleanup on cancellation
or provider failure. `handler_resources_test.clj` covers session isolation,
duplicates, unsubscribe, reconfiguration, cancellation and pending hooks.
In a REPL probe with 32 simultaneous completions and four slots, exactly
four succeeded and the session retained only those four URIs.

### L12. Generated symbols in quoted forms destabilize MRTR step IDs

**Accepted limitation, documented in [MRTR](doc/mrtr.md).** Reproduced
`-32602` on retry across two JVMs compiling identical source with different
`gensym` counters. Both `(assert (every? #(pos? %) xs))` and `'#(pos? %)`
retain reader-generated names in quoted data. An explicit `fn` in the
assertion and an ordinary `(mapv #(inc %) xs)` resumed successfully.
Keep quoted symbols distinct: rewriting by name could hide a real change
to the data returned by a continuation. A shared AOT artifact fixes the
step IDs at build time.

### L13. Stdio asynchronous drain ceiling

**Accepted limitation.** Keep the `Phaser` in `server/streams.clj`. The reader
occupies one of 65,535 slots, leaving 65,534 simultaneous asynchronous writes
per stdio connection. Each completion releases a slot. Exceeding the limit
can end the read loop, but this backlog is unrealistic for a local stdio
client with the default scheduler. Lifetime request counts, HTTP and
WebSocket connections do not count toward this limit.

### L14. ClojureScript Apps diagnostics and build requirements

- **Implemented.** `mcp_apps.cljs` catches synchronous exceptions from raw
  `:handlers` callbacks and logs the event name and original error once.
  `throwing-raw-handler-test` reproduced the silent failure and skipped SDK
  listener in Node. It now verifies that the next listener runs, the later
  result arrives, and disconnect completes.
- **No documentation change.** The JDK 21 requirement comes from the
  repository's Shadow CLJS builds for Apps tests and Melody. It is not a
  runtime requirement of the published Apps source JAR.

## Already resolved

Commit `09086b6` includes code, tests and documentation for these items:

| Original item | Resolution |
|---|---|
| 1 | EDN and fast-EDN reject ambiguous identifiers in captures and bindings before state emission. |
| 3 | `window.toolManager` receives signal and ancestor origins on its tool descriptor. `document.modelContext` keeps its separate options argument. |
| 5 | Stale `Mcp-Session-Id` no longer overrides modern POST routing and header validation. |
| 6 | Tool argument schema violations return `:isError true` with text, without invoking the handler. |
| 7 | Empty static resource/template registries remain listable after the last removal. |

Verification at that commit: 722 JVM tests (4,127 assertions) and 48 Apps
tests (182 assertions) passed. One earlier full run had transient HTML
responses in `modern-header-validation-test`; the isolated test and subsequent
full runs passed. Apps registration was checked using test doubles, not a
live browser.
