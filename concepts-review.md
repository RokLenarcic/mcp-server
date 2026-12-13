# Repository Review: Conceptual Surface & Major-Version Simplification Blueprint

This review evaluates `mcp-server` and `mcp-apps` through the lens of **how many distinct concepts a user must learn and hold in working memory**—and proposes **bold breaking changes** suitable for a major release to cut that conceptual surface down to its essential core.

---

## Executive Summary: The "Concept Budget"

A user adopting this repository today encounters roughly **20 public namespaces, 24 public protocols, ~150+ public vars/options, and 6 distinct callback/middleware shapes**.

Some of that surface is **essential complexity** that earns its keep:
- MCP itself defines Tools, Prompts, Resources, Resource Templates, Completions, Subscriptions, Multi-Round-Trip Requests (`input_required`), and two genuinely different protocol eras (`2025-*` stateful sessions vs. `2026-07-28` stateless requests).
- "Bring your own JSON library, Ring server, and JSON Schema validator" is the library's core value proposition.

However, the library currently multiplies those ~10 essential concepts **3–4×** through four recurring patterns:
1. **"Two of everything"**: parallel namespaces (`core` vs. `modern`), protocols, constructors, and suspension macros (`=>` vs. `=*>`) without a unified common base.
2. **A split data model**: plain wire-shaped Clojure maps on the input/descriptor/CLJS side vs. 12 `reify`-based wrapper protocols on the JVM return side (which cannot even be compared with `=` in tests or inspected as data at the REPL).
3. **Exceptions to its own rules**: every exception to a convention ("maps are wire-shaped", "`nil` disables limits", "1-arg error sets message") becomes an extra concept to memorize.
4. **Flat progressive disclosure**: Day-100 multi-tenant/DoS/transport internals are presented ahead of Day-1 tool authoring.

### What a Clean Major Release Can Achieve

| Dimension | Today | Proposed Major Release |
|---|---|---|
| Public protocols | **24** (12 in `protocol.clj` alone) | **~6** (plain wire maps replace all 12 content/result protocols) |
| Primary namespaces for 95% of servers | **5–6** (`mcp-server`, `server`, `core`, `modern`, `resource.lookup`, `json.*`) | **2** (`server` / `mcp` + chosen `json.*`; legacy client RPC isolated in `legacy`) |
| Application handler signatures | **5** (2-arg tool/prompt, 2-arg resource URI, 4-arg & 6-arg completions, 1-arg roots) | **1** uniform `(fn [request params] ...)` across tools, prompts, resources, and completions |
| MRTR suspension macros | **2** (`mrtr/=>` and `mrtr/=*>`) | **1** (`mrtr/=>` with late-bound global Vars by default) |
| Server configuration styles | **4** (`server-info` + `server-info-ext`, `mcp/*` Var-keywords mixed with app state, `dispatch` arg, `set-*` mutators) | **1** options map with plain `:kebab-case` keys separated from application state |

---

## 1. The Era Split Duplicates Era-Neutral Concepts (and Collides Names)

**Files:** `src/main/org/clojars/roklenarcic/mcp_server/core.clj`, `src/main/org/clojars/roklenarcic/mcp_server/modern.clj`, `src/main/org/clojars/roklenarcic/mcp_server/handler/common.clj`

Refusing to unify legacy server-to-client RPC (`sampling`, `elicitation`, `list-roots`) with modern `input-required` makes sense—their execution models are incompatible.

**What adds unnecessary concepts is leaving the *8 identical, era-neutral request operations* split across two disjoint protocols (`core/RequestExchange` and `modern/Request`) with colliding names, while inverting which era owns `core`:**

| Underlying Concept | Legacy (`core`) | Modern (`modern`) | Friction / Naming Trap |
|---|---|---|---|
| Server / session atom | `core/get-session` | `modern/context` | Even internal code (`resource/lookup.clj:18`, `handler/common.clj:28`) had to write private helpers (`session-of`, `exchange-session`) to unify them. Worse, `server.http/get-session` has the *same name* as `core/get-session` but returns a `StreamableSession` record rather than an atom. |
| Transport / Ring request map | `core/req-meta` | `modern/transport-meta` | **`core/req-meta` means transport metadata, NOT request `_meta`!** Every dual-era auth wrapper (`README.md:476`) must branch on `core/legacy-exchange?` just to read `(::principal ring-req)`. |
| Inbound wire `params._meta` | `core/request-_meta` | `modern/request-meta` | One has an underscore (`-_meta`), one doesn't (`-meta`), and both collide visually with `core/req-meta`. |
| Client info & capabilities | `core/client-spec` | `modern/client-spec` | Identical return shape (`{:info :capabilities :protocol-version}`), two separate functions (`apps.clj:35` has to branch just to call it). |
| Negotiated version | `core/protocol-version` | `modern/protocol-version` | Identical behavior, two functions. |
| Progress notifications | `core/report-progress` | `modern/report-progress` | Identical signature & boolean return, two protocol methods. |
| Request cancellation | `core/req-cancelled-future` | `modern/req-cancelled-future` | Identical `CompletableFuture`-or-`nil` contract, two protocol methods. |
| Client logging | `core/log-msg` | `modern/log-msg` | Identical 5-arg signature, two protocol methods (deprecated in modern). |

On top of that, `modern.clj:206-238` re-exports **28 constructors** from `core.clj` (`text-content`, `tool-result`, `invalid-params`, …), creating two canonical names for every constructor while users still have to require `server` anyway (and `core` whenever they need `core/legacy-exchange?`).

### Breaking Redesign
1. **Delete the `modern` namespace and flip the era hierarchy.** MCP `2026-07-28` is the current protocol; "modern" will age poorly as a namespace name. Put the unified `Request` protocol and MRTR constructors (`input-required`, `input-responses`, `request-state`, `elicitation-input`, `elicitation-url-input`) directly in the primary API (`core` or root `mcp`).
2. **Implement `Request` on both modern requests and legacy exchanges:**
   - `(context req)` — returns the state atom (shared server context in 2026-07-28, per-client session atom in legacy)
   - `(transport-meta req)` — Ring request map + `:request-id` + `:operation` (delete `req-meta`)
   - `(request-meta req)` — inbound wire `params._meta` (delete `request-_meta`)
   - `(client-spec req)` — wire-cased `{:info ... :capabilities ... :protocolVersion ...}`
   - `(protocol-version req)`
   - `(report-progress req msg)`
   - `(cancelled-future req)` (rename from `req-cancelled-future`)
   - `(log-msg req level logger msg data)`
3. **Quarantine all legacy-only client RPC into `org.clojars.roklenarcic.mcp-server.legacy`:**
   Move `LegacyExchange` (`sampling`, `elicitation`, `elicitation-url`, `list-roots`), `legacy-exchange?`, `server/exchange`, `server/notify-elicitation-complete`, `server/set-roots-changed-callback`, and the `Sessions` HTTP store re-exports (`http/memory-sessions-store`, `http/get-session`, …) out of `core`, `server`, and `server.http` into `legacy` namespaces. A 2026 MCP user never sees them; dual-era handlers only require `legacy` when calling legacy client RPC.

---

## 2. Delete the 12 Return-Value Wrapper Protocols — Use Plain Wire Maps Everywhere

**Files:** `src/main/org/clojars/roklenarcic/mcp_server/protocol.clj`, `src/main/org/clojars/roklenarcic/mcp_server/core.clj:175-450`, `src/main/org/clojars/roklenarcic/mcp_server/handler/content.clj`, `src/main/org/clojars/roklenarcic/mcp_server/handler/tools.clj`, `src/main/org/clojars/roklenarcic/mcp_server/handler/resources.clj`, `src/apps/org/clojars/roklenarcic/mcp_apps.cljs`

Today the user has to hold **two contradictory mental models of MCP data** depending on direction:

1. **Definitions & CLJS Apps = plain wire-shaped Clojure maps.**
   `server/tool`, `server/obj-schema`, `server/icon`, `server/tool-annotations`, `core/resource-desc`, and `core/completion-resp` all return plain maps with camelCase wire keys. In `mcp-apps` (CLJS, `doc/apps-cljs.md:115`), app-tool handlers also return plain wire maps (`{:content [{:type "text" :text "Hello"}]}`).
2. **JVM Handler Returns = 12 `reify` protocols in `protocol.clj`.**
   `Content`, `TextContent`, `ImageContent`, `AudioContent`, `EmbeddedResourceContent`, `ResourceLinkContent`, `ResourceContents`, `Message`, `PromptResponse`, `ToolErrorResponse`, `ToolResult`, `ResourceReadResult`.

This split creates major friction:
- **Plain wire maps break on the JVM return path:** Returning `{:type "text" :text "Hello"}` or `{:content [...]}` from a JVM tool handler hits `handler/content.clj:131` (`:else (c/text-content (str o))`) and sends the printed Clojure map literal as text! Returning a plain map from `resources/read` (`handler/resources.clj:138`) throws an exception.
- **`reify` outputs are opaque:** Users cannot print handler return values cleanly at the REPL, `assoc`/`update` them as maps, or assert equality with `(is (= expected (my-tool req args)))` in `clojure.test`.
- **Three separate "result envelope" wrappers with inconsistent names and artificial limits:**
  - `tool-result` vs. `tool-error` (disjoint protocols—you cannot attach `:_meta` or `:structuredContent` to a tool error, or attach `:_meta` via `tool-result` without also passing `structured-content`).
  - `prompt-resp` (`-resp` suffix, protocol) vs. `completion-resp` (`-resp` suffix, plain map) vs. `resource-read-result` (`-read-result` suffix, protocol existing *solely* to attach `:_meta`).
- **Five overlapping resource constructors (`resource`, `resource-desc`, `embedded-content`, `resource-link`, `resource-read-result`)** plus legacy 3/4-arg positional `[x priority audience]` constructor arities alongside options-map arities.

### Breaking Redesign
1. **Delete all 12 content/message/result protocols in `protocol.clj`.** Make every constructor return a **plain wire-shaped Clojure map** (in shared `.cljc` so JVM and CLJS share the exact same constructors and return shapes):
   - `(text-content "hi")` -> `{:type "text" :text "hi"}`
   - `(image-content data "image/png")` -> `{:type "image" :data data :mimeType "image/png"}` (`:data` may be a base64 `String`, `byte[]`, or `InputStream`; the outbound normalizer base64-encodes `byte[]`/`InputStream`, enforces `:max-content-stream-bytes`, and closes unconsumed streams on failure)
   - `(resource body "text/plain" "file:///a.txt")` -> `{:uri "file:///a.txt" :mimeType "text/plain" :text body}` (or `:blob body` for `byte[]`/`InputStream`)
   - `(embedded-content res)` -> `{:type "resource" :resource res}`
   - `(resource-link desc)` -> `(assoc desc :type "resource_link")`
   - `(message :user block)` -> `{:role "user" :content block}`
   - `(tool-result content & {:keys [structured error? _meta]})` -> `{:content [...] :isError (boolean error?) ...}` (with `(tool-error content & opts)` as a thin alias setting `:error? true`)
   - `(prompt-result messages & {:keys [description _meta]})` -> `{:messages [...] ...}`
   - `(resource-result contents & {:keys [_meta]})` -> `{:contents [...] ...}`
   - `(completion-result values & {:keys [total has-more? _meta]})` -> `{:values [...] ...}`
2. **Keep ergonomic shorthands strictly for non-map scalars/vectors:**
   - Returning a `String` from a tool/prompt/resource still coerces to text; returning a vector of blocks wraps into `{:content [...]}` / `{:messages [...]}` / `{:contents [...]}`; returning a map is treated as a wire result/content block directly (never `(str map)`).
3. **Delete all legacy positional `[x priority audience]` arities** on `text-content`, `image-content`, `audio-content`, `embedded-content`, and `:priority`/`:audience` kwargs on `resource-link`. Accept `{:annotations ... :_meta ...}` uniformly everywhere.

---

## 3. Unify Registration, Spec Builders, Handler Arities, and "Session" Naming

**Files:** `src/main/org/clojars/roklenarcic/mcp_server/server.clj`, `src/main/org/clojars/roklenarcic/mcp_server/resources.clj`, `src/main/org/clojars/roklenarcic/mcp_server/resource/lookup.clj`, `src/shared/org/clojars/roklenarcic/mcp_tools.cljc`

Today every MCP primitive has a different builder location, registration ceremony, and callback signature:

| Feature | Today | Conceptual Quirks |
|---|---|---|
| **Tool** | `(server/add-tool session (server/tool ...))` | Handler inside spec; `tool-annotations` in `server`, `content-annotations` in `core`. |
| **Prompt** | `(server/add-prompt session (server/prompt name desc req-map opt-map handler ...))` | Two separate arg maps (`required-args` & `optional-args`) produce non-wire keys transformed only inside `add-prompt`, losing per-argument `:title` and breaking manual handler maps. |
| **Resource Template** | `(server/add-resource-template session uri name desc mime annotations & kwargs)` | No spec builder; positional args directly on `add-*`; stored as a vector instead of a map by `:name`. |
| **Static Resource** | `(server/set-resources-handler session (lookup/lookup-map bool))` + `(lookup/add-resource session (core/resource-desc ...) handler)` | **6 concepts across 3 namespaces** just to serve one HTML/text resource (`examples/example/apps.clj:52-55`). Calling `lookup/add-resource` without `set-resources-handler` silently writes dead state into `::mcp/resource-list`. |
| **Dynamic `Resources`** | 7-method `Resources` protocol (`resources.clj`) | `get-resource` must return a descriptor map *with a `:handler` fn attached* solely so legacy `resources/subscribe` (`legacy/handler/resources.clj:43`) can check existence without reading; 3 of 7 methods (`subscribe`, `unsubscribe`, `subscribed?`) are dead in modern MCP. |
| **Completion** | `server/add-completion` (4-arg fn) *or* `server/set-completion-handler` (6-arg fn) | Two different callback arities and raw wire strings `"ref/prompt"` / `"ref/resource"`. |

Meanwhile, **"session" means three different things**: (1) the shared modern server context atom (`make-session`), (2) a per-client legacy session atom (`core/get-session`), and (3) a legacy HTTP `StreamableSession` wrapper (`http/get-session`, where `(:session ss)` is the atom). And every modern HTTP server must pass a positional `nil` for the unused legacy session store: `(http/ring-handler context nil opts)` (`examples/example/modern.clj:34`).

### Breaking Redesign
1. **Standardize on one builder + registration pattern (`spec-map` with `:handler`, registered via `server/add-*` or passed declaratively at server creation):**
   - `(server/tool name input-schema handler & {:keys [description title annotations output-schema _meta icons]})`
   - `(server/prompt name handler & {:keys [description arguments title _meta icons]})` — where `:arguments` is wire-shaped `[(server/prompt-arg "code" :description "..." :required true :title "...")]` immediately at construction.
   - `(server/resource-spec uri name handler & {:keys [description mime-type annotations title _meta icons size]})` + `(server/add-resource server spec)` / `(server/remove-resource server uri)` — backed by the built-in lookup table out of the box (delete the `resource.lookup` namespace and `lookup-map` ceremony).
   - `(server/resource-template uri-template name & {:keys [description mime-type annotations title _meta icons]})` + `(server/add-resource-template server spec)` — stored in a map keyed by `:name`.
2. **Make *every* application handler 2-arity `(fn [request params] ...)`:**
   - Tools: `(fn [req arguments] ...)`
   - Prompts: `(fn [req arguments] ...)`
   - Resources: `(fn [req {:keys [uri]}] ...)` (or `[req uri]`)
   - Completions (both targeted and default!): `(fn [req {:keys [ref argument context]}] ...)` — exact MCP wire `completion/complete` params!
   Now a single application middleware `(fn [handler] (fn [req input] ...))` works uniformly across tools, prompts, resources, *and* completions.
3. **Slim `Resources` down to 2 methods for custom dynamic backends:**
   - `(list-resources [provider req cursor])` and `(read-resource [provider req uri])` (returning resource contents directly instead of an intermediate `{:handler ...}` map!), with capability flags as data options on `(server/set-resources-provider server provider {:list-changed? true :subscriptions? true})`. Move legacy `subscribe`/`unsubscribe`/`subscribed?` to an optional `legacy/LegacyResourceSubscriptions` protocol.
4. **Rename `make-session` -> `server/create-server` (or `server/create-context`) and drop the positional `sessions` arg from `http/ring-handler`:**
   - Make `(http/ring-handler server)` / `(http/ring-handler server opts)` take `:legacy-sessions` inside `opts` (defaulting automatically to `(legacy-http/memory-sessions-store)` when legacy versions are enabled, and `nil` when modern-only).

---

## 4. Collapse Configuration Styles & Middleware Gotchas

**Files:** `src/main/org/clojars/roklenarcic/mcp_server.clj`, `src/main/org/clojars/roklenarcic/mcp_server/server.clj:243-439`, `src/main/org/clojars/roklenarcic/mcp_server/server/lazy.clj`

Today server setup mixes **four configuration mechanisms**:
1. Positional `server/server-info` (`[name version instructions logging]`) + separate kwargs `server/server-info-ext` (`:title`, `:description`, `:icons`, `:website-url`, `:cache`, `:extensions`).
2. `mcp/*` **Vars holding namespaced keywords** (`{mcp/supported-versions ...}`) mixed into the same map as user application state (`{:db-pool db}`) — forcing `mcp_server.clj` to exist solely to avoid key collisions with user data, breaking in un-evaluated EDN literals, and leaving `mcp/page-size` unvalidated if passed in `make-session` instead of `set-page-size`.
3. Post-hoc mutators (`set-page-size`, `set-params-validator`, `set-roots-changed-callback`) duplicating context keys, plus duplicate option homes (`:register-cancel` in `http/ring-handler` *or* `mcp/register-cancel` in context; `:can-receive-event?` in `notify-*` *or* context).
4. Dispatch customization where `(server/assoc-method dispatch "x/hi" h)` silently bypasses middleware already passed to `(server/make-dispatch middleware)` (`server.clj:271`), and `warm-handler` mutates a **process-global** queue (`server/lazy.clj:12`) requiring `server/warm-up!`.

### Breaking Redesign
1. **Merge `server-info-ext` into `server-info`:**
   `(server/server-info name version & {:keys [instructions title description icons website-url logging cache extensions]})`.
2. **Separate library `:options` from user `:state` (app context) at creation:**
   ```clojure
   (server/create-server
     {:server-info (server/server-info "Weather" "1.0.0" :instructions "...")
      :serde (json/serde {})
      :supported-versions #{"2026-07-28"}
      :page-size 50
      :params-validator (nnt/validator)
      :tools [weather-tool]
      :state {:db-pool db}}) ; user state atom or map, cleanly separated from server options!
   ```
   Because options are no longer mixed into the user's map, **all 16 `mcp/*` keyword-holding Vars in `mcp_server.clj` disappear** in favor of standard `:kebab-case` option keys validated in one place. Keep one canonical home per option (`:register-cancel` only in `http/ring-handler` opts).
3. **Retain middleware stack on `Dispatch` so `assoc-method` automatically applies it** (eliminating the `make-dispatch` vs. `assoc-method` ordering trap).
4. **Replace `cold-handler` + `warm-handler` + global `warm-up!` with per-server lazy warming:**
   Provide `(server/lazy-handler target)` (with optional `{:warm? true}`, or default warm on registration) that warms registered handlers **scoped to that server** when its transport starts—deleting the process-global `warm-queue` and manual `warm-up!`.

---

## 5. Simplify MRTR, `request-state`, and Serialization

**Files:** `src/main/org/clojars/roklenarcic/mcp_server/mrtr.clj`, `src/main/org/clojars/roklenarcic/mcp_server/request_state.clj`, `src/main/org/clojars/roklenarcic/mcp_server/serialization.clj`, `doc/mrtr.md`

On top of MCP's `input_required`, the user currently faces:
- **Two suspension macros (`mrtr/=>` vs. `mrtr/=*>`)**: `=>` eagerly evaluates and captures enclosing global Var values (even `clojure.core/str`), while `=*>` late-binds direct global Vars on resume and checks a plain-data capture allowlist (`::mrtr/non-portable-capture`), and mixing them throws `::mrtr/mixed-suspension`. Switching storage from `memory-store` to `aes-gcm-provider` requires rewriting `=>` calls to `=*>`.
- **Unrotatable single-key trap in `request-state`:** Crypto providers accept `:auto`, a bare key (which emits empty `kid ""`), or a key-ring map (`{:kid "k1" :keys {"k1" ...}}` vs. 2/3-arity `ed25519-provider`). Starting with a single persistent key traps deployments because switching from `kid ""` to a key ring invalidates all in-flight tokens (`doc/mrtr.md:190`).
- **Hidden store metadata:** 1-arity `(mrtr/handler f)` hides its store under `(::mrtr/store (meta h))` for manual `rs/cleanup!`.
- **Dual serialization protocols with return-an-Exception semantics:** `json-rpc/JSONSerialization` and `serialization/Serialization` both specify that `deserialize` **returns an `Exception` instance as a normal value instead of throwing** (`json_rpc.clj:14`, `serialization.clj:13`).

### Breaking Redesign
1. **Delete `mrtr/=*>` — keep a single `mrtr/=>` that late-binds direct global Var reads by default.** Make portable-data capture validation a property of serialization-backed `StateProvider`s (or `{:check-portable? true}` on `mrtr/handler`), so function bodies stay identical regardless of state storage.
2. **Unify key configuration on key-rings with a default `"default"` `kid` for single keys:**
   Give single keys a real default key ID (e.g. `"default"`) so upgrading a single key `{:kid "k2" :keys {"default" old-key "k2" new-key}}` rotates seamlessly with zero invalidated tokens. Give `ed25519-provider` a single 2-arity `(ed25519-provider key-config opts)` matching `hmac-provider` and `aes-gcm-provider`. Stop exposing `::mrtr/store` on handler metadata (users who manage store lifecycle already pass `(rs/kv-provider store)`).
3. **Merge `JSONSerialization` and `Serialization` into one `Codec` / `Serializer` protocol that throws on parse failure** (standard Clojure/JVM contract instead of returning `Exception` values).
4. **Unify JVM and CLJS `SchemaValidator` into one shared 3-arg protocol in `src/shared` (`cljc`):**
   `(-validate [validator schema data])`. JVM validators that need JSON string serialization (`networknt`, `harrel`) can accept an optional `:serde` in their constructor (or default cleanly) instead of leaking `json-impl` into the protocol method signature.

---

## 6. Fix Every Rule-Exception & Footgun

With a major release, every special case that contradicts user expectations can be fixed directly:

1. **Fix inverted error constructor arities (`core.clj:103-169`):**
   - Today `invalid-request`, `invalid-params`, and `internal-error` are `([data] [data message])`, so `(core/invalid-params "Size should be S, M, L")` puts the string in **`:data`** with `:message "Invalid Params"`—tripping up both `README.md:743` and `legacy/handler/client.clj:65` (`(c/invalid-params "Session not initialized.")`)—while `header-mismatch` and `->JSONRPCError` put `message` before `data`.
   - **Fix:** Make *every* error constructor `([message] [message data])` matching `ex-info` and `->JSONRPCError`.

2. **Eliminate non-wire intermediate maps & mixed `_meta` keys:**
   - Make `sampling-request` and `model-preferences` (in `legacy`) emit wire camelCase keys (`:modelPreferences`, `:intelligencePriority`, `:speedPriority`, `:systemPrompt`, `:maxTokens`) so raw wire maps work unchanged.
   - Keep inbound/outbound `_meta` keys consistently strings (or provide a single public `meta-get` accessor) so users don't have to memorize the `[A-Za-z_][A-Za-z0-9_-]{0,255}` regex to know why `:progressToken` is a keyword while `"com.example/trace-id"` is a string in the same `(request-meta req)` map.

3. **Standardize `nil` and `0` across all limits, buffers, and intervals (`server/http.clj`, `server/websocket.clj`, `server/streams.clj`):**
   - Today `:ping-interval-ms nil` disables WS pings while `:sse-keep-alive-ms nil` enables the 15s HTTP default; `nil` means unlimited on `:max-in-flight` / `:max-request-body-bytes` but means `256` on `:inbound-buffer-size` / `:sse-buffer-size`; `0` disables subscriptions on 2 options and throws on all other limits.
   - **Fix:** Establish one universal rule everywhere: **key omitted = library default; `nil` = disabled / unlimited; positive integer = active bound/interval** (and use an explicit boolean `:subscriptions? false` rather than overload `0` on listener counts).

4. **Delete 1-arity `(server/add-async-to-dispatch dispatch)`:**
   - Today 1-arity logs a startup warning and requires 25 lines of `[!WARNING]` documentation explaining why its unbounded executor is dangerous (`server.clj:310-335`, `doc/async.md:47-54`).
   - **Fix:** Delete the 1-arity and require `(add-async-to-dispatch dispatch executor)` so concurrency bounds are always explicit.

5. **Consolidate `notify-*-list-changed` functions (`server.clj:474-506`):**
   - Replace `notify-tools-list-changed`, `notify-prompts-list-changed`, and `notify-resources-list-changed` with a single `(server/notify-list-changed server kind & [opts])` (`kind` in `#{:tools :prompts :resources}`), supporting both eras uniformly.

---

## 7. Trim CLJS `mcp-apps` & Gatekeep Advanced Documentation

- **CLJS `mcp-apps` (`src/apps/org/clojars/roklenarcic/mcp_apps.cljs`):**
  - Today a 290-line helper exposes **3 connection entry points** (`start-page-app!`, `start-connection!`, `connect!`) returning 3 different handle shapes, plus **two parallel state machines** (`@app` `:stage` vs. `:on-connection-state` `:status`, both using `:connecting` with different meanings across bfcache reconnects).
  - **Breaking Redesign:** Cut to **2 entry points**—`start-page-app!` (iframe lifecycle) and `connect!` (cancellable low-level handle, deleting the redundant promise-only wrapper)—and fold connection status into `@app` under `:connection-status` (using `:reconnecting` / `:handshaking` vs. `:awaiting-tool` so stage and transport keywords never collide), giving `@app` and `:on-state-change` a single unified state snapshot.

- **Subscriptions & unimplemented proposals in docs:**
  - Move the *"Proposed provider-owned design"* out of `README.md`, `CLAUDE.md`, and `doc/resource-lookup.md` into an internal design note or issue so users only learn one subscription model.

- **`README.md` progressive disclosure:**
  - Today `Tools` appears at **line 758 of 1,813**, after protocol eras, DNS rebinding, beta WebSocket single-flight FIFO mailboxes and conflated pull-tickets, 14 resource limits, 1/3-arity OAuth, 8 serializers, session cloning, and internal `mcp/dispatch-table` vs. `mcp/handlers` registries.
  - **Restructure the main path:** *Quick Start -> Tools -> Prompts -> Resources -> HTTP & Stdio Setup -> Validation & Errors*. Move Legacy 2025 Support & Migration, WebSockets, DoS & Executor Tuning, Custom JSON-RPC Dispatch, Subscription ACL Hooks, and MRTR Key Rotation into focused `doc/*.md` guides.

---

## Summary Execution Order for the Major Release

1. **Unify data & return shapes:** Replace the 12 `protocol.clj` content/result protocols with plain wire-shaped Clojure maps (`.cljc`), delete legacy constructor arities, and fix error constructor argument order (`[message]` / `[message data]`).
2. **Collapse namespaces & era split:** Unify `Request` + MRTR in the primary namespace, delete `modern` (and its 28 aliases), and isolate 2025 server-to-client RPC and HTTP session stores under `legacy.*`.
3. **Unify registration & handler signatures:** Make tools, prompts, static resources, templates, and completions all use spec-map builders + `server/add-*` and a uniform 2-arity `(fn [request params] ...)` handler signature; slim `Resources` down to `list-resources` + `read-resource`; drop positional `sessions` from `http/ring-handler`.
4. **Consolidate server config & options:** Replace `make-session` + `server-info-ext` + `mcp/*` Var-keywords + `set-*` mutators with `(server/create-server opts)` separating `:state` from plain `:kebab-case` options; standardize `nil` = disabled/unlimited across all transports; delete 1-arity `add-async-to-dispatch`; scope lazy handler warmup per server.
5. **Streamline MRTR, codecs, validators & `mcp-apps`:** Collapse `mrtr/=>` + `mrtr/=*>` into one `mrtr/=>`, default single keys to a rotatable `kid`, merge `Serializer` + `SchemaValidator` protocols, simplify `mcp-apps` handles/state, and reorder `README.md` around the 90% path.
