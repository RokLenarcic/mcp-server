# MRTR Continuations & Request State

Multi Round-Trip Requests (MRTR) let a tool ask the user a question and
continue when the client sends back the answer. With `mrtr/defn` you can
keep the whole interaction in one function, including local bindings.

Try the [runnable walkthrough](../examples/README.md#mrtr-ask-for-input-and-retry):
`confirm_forecast` handles one retry explicitly, while `plan_outing` remembers
the chosen activity through a second round of confirmation.

MRTR requires MCP `2026-07-28`. For `2025-*` clients, use
[legacy client RPC](legacy.md#writing-dual-era-handlers).

## Basic Usage

Define a handler with `mrtr/defn` using the usual `[request params]` arguments,
pause for client input with `mrtr/=>`, and wrap it once with `mrtr/handler`
to handle retries:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
         '[org.clojars.roklenarcic.mcp-server.core :as core])

(def seat-schema
  {:type "object" :properties {:seat {:type "string" :enum ["window" "aisle"]}}
   :required ["seat"]})

(def confirmation-schema
  {:type "object" :properties {:confirmed {:type "boolean"}} :required ["confirmed"]})

(mrtr/defn book-flight [request {:keys [flight-id]}]
  (let [{:keys [seat confirmation]}
        (mrtr/=> {:seat (core/elicitation-input "Seat preference?" seat-schema)
                  :confirmation (core/elicitation-input (str "Book " flight-id "?") confirmation-schema)})
        choice (get-in seat [:content :seat])]
    (core/report-progress request {:progress 1 :total 1 :message "Received your answers"})
    (if (and (= "accept" (:action seat)) (#{"window" "aisle"} choice)
             (= "accept" (:action confirmation)) (true? (get-in confirmation [:content :confirmed])))
      (str "Booked " flight-id " with a seat preference of " choice " (demo only).")
      "Booking declined.")))

;; Adapt once, then register as an ordinary tool/prompt/resource handler.
;; Place standard [request & args] middleware outside mrtr/handler.
(def booking-handler (mrtr/handler book-flight))
```

This asks both questions in **one round**. To make the second question depend
on the first answer, use two successive `mrtr/=>` calls, as in the
[outing planner](../examples/example/mrtr.clj).

Register `booking-handler` with the server. Registering `book-flight` directly
as a tool, prompt, or static resource throws at registration time. If an
intermediary function returns an unencoded continuation, the server responds
with an internal error instead of sending captured values to the client.

- `mrtr/handler` calls the function on the initial request and resumes the
  saved continuation on retry. Put middleware (auth, logging, rate limiting)
  outside `(mrtr/handler ...)` so it runs on every round.
- `mrtr/=>` takes a map of string or keyword keys to input request objects and
  pauses the handler. On retry, it evaluates to a map with the **same keys**,
  mapped to the client's raw result maps.
- Code before a suspension runs once; code after it runs when the client
  retries. Local bindings and intermediate values are captured automatically.
- **The first parameter always refers to the active round's request.** It
  must be a simple symbol in each arity (`request`, `req`, `_`, etc.).
  The compiler passes it separately to every step, including loops and
  branches. In the example, `flight-id` comes from the original call and
  `report-progress` uses the retry's progress token.
- `inputResponses` must be an object, `null`, or omitted. Missing answers become
  `nil`, and unexpected response keys are ignored. Decline and cancel responses
  are ordinary maps—inspect them and decide how to proceed (or prompt again
  with another `=>`).
- Multiple suspensions, branches, loops, and `CompletableFuture` return values
  all work.

Only the first parameter is refreshed. An alias like `(let [r request] ...)`,
a cancellation future, or a closure created before `=>` still holds the old
round's value and may fail to serialize. Read hooks and create
callbacks **after** `=>` if they need the retry's request.

### Client capabilities

Use `core/elicitation-input` for forms or `core/elicitation-url-input` to
open a URL. `legacy/sampling-input` and `legacy/roots-input` are deprecated
under SEP-2577. If the client did not declare the required capability (e.g.
`elicitation`), the request fails with `-32021` (`MissingRequiredClientCapability`).
Both `:mode :url` and `:mode "url"` require explicit `elicitation.url` support.
For [sampling](legacy.md#sampling), `:tools`, `:toolChoice`, and tool-use
or tool-result blocks require `sampling.tools`. A multi-block message
without tools only requires `sampling`. Hand-written sampling requests accept
the same scalar shorthands as `legacy/sampling-message`. For example,
`{:role :user :content ["Sunny" 42]}` becomes one message with two text blocks.
Returning `input-required` to a legacy client produces an internal error.

## Control Flow & Boundaries

Suspensions work inside `let`, `letfn` bodies, `do`, `if`, `case`, `loop`/`recur`,
function arguments, collection literals, and macros that expand to them (`when`,
`cond`, threading macros, etc.).

On retry, MRTR rebuilds the `letfn` helpers the step uses, including mutually
recursive helpers. The provider only needs to store their closed-over values.
If a helper needs the retry's request, pass it as an argument after `=>`;
closing over it would save the original request. A function copied into a
`let` binding or stored in a collection is still an ordinary closure capture.

Like `core.async/go`, the transformation is lexical to the `mrtr/defn` body:

- **Unsupported boundaries** fail at compile time if a suspension appears inside
  them: nested `fn`, `letfn` bindings, `try`/`catch`/`finally`, `locking`,
  `binding`, reader metadata (`^{...}`), `mrtr/defn` parameter destructuring or
  `:pre`/`:post` assertions, and macros built on them (`for`, `future`,
  `with-open`, `with-redefs`).
- Those constructs work normally as long as no suspension occurs inside them:

```clojure
(mrtr/defn handler [_ arguments]
  (let [data (with-open [r (open-reader arguments)] (read-data r))
        answer (mrtr/=> {:confirmation (core/elicitation-input "Proceed?" schema)})]
    (process data answer)))
```

- **Function `recur`:** `recur` to the function works before the first
  suspension, but not after one; use `loop`/`recur` for resumable loops.

With `tools.analyzer.jvm` 1.3.4, Clojure 1.12 qualified Java method and constructor
values such as `String/.length`, `Integer/parseInt`, and `String/new` fail to
compile inside `mrtr/defn` when passed as functions. Wrap the call in an
ordinary function instead:

```clojure
(mrtr/defn string-lengths [_ strings]
  (mapv (fn [^String s] (.length s)) strings))
```

### Delegating to another function

Both `defn` and `mrtr/defn` can call a suspending helper. Wrap the entry
function once with `mrtr/handler`. If the helper suspends, return its
`input-required` value intact. The call doesn't have to be in tail position:

```clojure
(require '[clojure.tools.logging :as log])

(mrtr/defn confirm [request {:keys [flight-id]}]
  (let [{:keys [answer]}
        (mrtr/=> {:answer (core/elicitation-input (str "Book " flight-id "?")
                                                  confirmation-schema)})]
    (if (and (= "accept" (:action answer)) (true? (get-in answer [:content :confirmed])))
      "Booking confirmed."
      "Booking declined.")))

(defn start-booking [request args]
  (let [result (confirm request args)]
    (log/info "Requested booking confirmation")
    result))

(def confirm-handler (mrtr/handler start-booking))
```

The log runs **when `confirm` asks for input**. On retry, `mrtr/handler`
resumes `confirm` just after `=>` and returns its final string directly.
It never returns to `start-booking`, even if you define `start-booking` with
`mrtr/defn`.

For example, `(str "Result: " (confirm request args))` would stringify the
suspension immediately and could expose captured values. To format the final
answer, put that code after `=>` inside `confirm`, or move `=>` into the
caller and use an ordinary helper to build the input request.

## Storage and Portability

### Single Server (Default)

One-argument `(mrtr/handler f)` stores captured state in a process-local
in-memory store behind a random 256-bit token (15-minute TTL, ~10,000 entries).
Arbitrary Clojure/JVM values and closures can be captured with `=>`.

Expired entries are evicted lazily on lookup and during periodic automatic
sweeps on writes (`:cleanup-interval-ms`, default 1000 ms). Expired entries count
toward capacity until removed, so a full store can reject writes while automatic
cleanup is throttled. No background thread is started; pass your own
`memory-store` via `request-state/kv-provider` when you want to configure
capacity/TTL or call `request-state/cleanup!` explicitly:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.request-state :as rs])

(def store (rs/memory-store {:max-entries 1000 :cleanup-interval-ms 1000}))
(def booking-handler
  (mrtr/handler book-flight {:provider (rs/kv-provider store {:ttl 600})}))

;; Reclaim idle expired entries when needed:
(rs/cleanup! store)
```

### Serialized Tokens & Multiple Servers

To keep state off the server heap—or share tokens across processes—pass a
stateless token provider (`aes-gcm-provider`, `hmac-provider`,
`ed25519-provider`) with a serializer, or a shared `kv-provider`:

| Provider | `requestState` contents | Client can read the value |
|---|---|---|
| `hmac-provider` | serialized value + HMAC-SHA256 | yes |
| `ed25519-provider` | serialized value + Ed25519 signature | yes |
| `aes-gcm-provider` | AES-GCM encrypted value (128- or 256-bit key) | no |
| `kv-provider` | random 256-bit handle, value kept in a `KVStore` (`memory-store` provided) | no |

Choose a provider and serializer that can round-trip the values your handlers
capture. MRTR passes captures directly to the provider. For example, the EDN
serializer realizes `(map f xs)` at suspension and reads it back as a list,
while the default memory store keeps the original lazy sequence.

When `=>` suspends inside `doseq` over a vector, the continuation can capture
an internal `clojure.lang.ArrayChunk`. The EDN and fast-EDN serializers cannot
read it back, so the retry fails with `Invalid request state`. Use an explicit
`loop` over `(seq items)` with `(next xs)` so the remaining items and accumulated
answers can round-trip as ordinary EDN data:

```clojure
(mrtr/defn review-items [_ {:keys [items schema]}]
  (loop [xs (seq items) answers []]
    (if (seq xs)
      (let [item (first xs)
            {:keys [answer]}
            (mrtr/=> {:answer (core/elicitation-input (str "Review " (pr-str item)) schema)})]
        (recur (next xs) (conj answers answer)))
      answers)))
```

Use JSON as the state provider's `:serializer` only if you know every captured
local, intermediate value, and `:additional-binding` will round-trip as intended.
With all built-in JSON adapters, captured keyword values resume as strings:
if `status` was `:open` before `=>`, `(= status :open)` is false after resuming.
Symbols also become strings and sets become arrays. With `json.clj-data`
(including `json.babashka` backed by data.json), `:order/open` and `:ticket/open`
both become `"open"`. Use distinct strings for identities in JSON bindings.

The server's wire `:serde` is independent of the state provider's `:serializer`.
To preserve Clojure keywords across suspensions, use the default memory store
or one of these state serializers:

- `org.clojars.roklenarcic.mcp-server.serialization.edn/serde` (no extra dependency)
- `org.clojars.roklenarcic.mcp-server.serialization.fast-edn/serde` (`io.github.tonsky/fast-edn`)
- `org.clojars.roklenarcic.mcp-server.serialization.nippy/serde` (`com.taoensso/nippy`, base64url encoded)

> [!NOTE]
> The EDN adapters round-trip EDN data (not arbitrary JVM objects) and do not
> preserve metadata. Both reject keywords and symbols that don't print as a
> single readable identifier before issuing a token. Tagged literals must also
> have readable tags: for example, `#_` discards a form. Keep arbitrary user text
> as strings rather than converting it to keywords or symbols.
> `serialization.nippy/serde` applies `:serializable-allowlist`
> from `thaw-opts` (or `taoensso.nippy/*thaw-serializable-allowlist*` by default)
> to both freezing and thawing; allowlisted Java `Serializable` objects that
> contain disallowed nested classes can still thaw as `{:nippy/unthawable ...}`
> maps. Only thaw trusted or authenticated Nippy data: base64url is not
> authentication, and a permissive `:serializable-allowlist` in `thaw-opts` is
> unsafe. Passing Clojure `nil` directly to any built-in deserializer throws
> `EOFException`; serialize `nil` first to round-trip it.

For a single process where restarting may reset in-flight flows, start with
`:auto` instead of managing key material:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.serialization.edn :as edn])

;; Construct once and reuse; recreating the provider, restarting the process,
;; or routing a retry to another independently keyed process invalidates
;; in-flight tokens.
(def states
  (rs/aes-gcm-provider :auto {:serializer (edn/serde) :ttl 600}))

(def booking-handler (mrtr/handler book-flight {:provider states}))
```

Use a **shared persistent key** when retries can land on a different server
instance or when in-flight flows must survive process restarts:

```clojure
(def shared-states
  (rs/aes-gcm-provider
    (rs/aes-key shared-aes-bytes)
    {:serializer (edn/serde) :ttl 600}))
```

Use a **key ring** when you also need zero-downtime key rotation (see
[Key Rotation & Nonce Limits](#key-rotation--nonce-limits) below).

HMAC and Ed25519 tokens are signed but readable by the client; AES-GCM encrypts
them. `rs/aes-key` accepts 16 or 32 bytes (or `:auto` for a random AES-128 key),
`rs/hmac-key` accepts a string or byte array of at least 32 bytes (or `:auto`
for a random 256-bit key), and `rs/ed25519-provider` accepts `:auto`, a
`java.security.KeyPair` (e.g. from `rs/ed25519-key-pair`), or a key-ring map.
`rs/generate-aes-key` defaults to 128 bits; use `(rs/generate-aes-key 256)` to
opt in to AES-256.

Token-size, expiry, and replay behavior:

- **Token size:** Signed and encrypted providers default `:max-token-bytes` to
  512 KiB (pass `nil` to opt out). Oversized incoming tokens are rejected as
  `:malformed` before decoding or crypto; oversized emissions throw `ex-info`
  with `:type ::rs/token-too-large`. KV handles are fixed-size (`k1.` plus 43
  Base64url characters). Token segments use canonical unpadded Base64url.
- **Expiry & errors:** `:ttl` is a positive integer in seconds. Omitting it or
  passing `nil` uses the default of 900 seconds (15 minutes). Custom KV stores
  receive `expires-at` as an absolute timestamp in epoch milliseconds.
  On recall, the binding is checked before expiry so wrong bindings
  fail with `:binding-mismatch` rather than revealing whether a token expired.
  For unusable tokens, `rs/recall-state` throws `ex-info` with the uniform message
  `"Invalid request state"` and `:type ::rs/invalid-state` plus a `:reason` in
  `ex-data` for server-side diagnostics (not client responses).
- **Replayable until expiry:** Valid tokens can be recalled any number of times
  until they expire; neither signing, encryption, nor `kv-provider` makes tokens
  single-use.

### Key Rotation & Nonce Limits

Single-key and `:auto` providers embed the default key ID `"default"`
(`rs/default-kid`), so upgrading from a single persistent key to a key ring
rotates with **zero invalidated in-flight tokens**:

```clojure
(def states
  (rs/aes-gcm-provider
    {:kid "k2" :keys {"default" old-aes-key "k2" new-aes-key}}
    {:serializer (edn/serde) :ttl 600}))

;; Ed25519 ring:
(def ed-states
  (rs/ed25519-provider
    {:kid "k2"
     :private-key new-private-key
     :public-keys {"default" old-public-key "k2" new-public-key}}
    {:serializer (edn/serde)}))
```

Each token embeds its key ID (1–64 ASCII letters, digits, underscores, or
hyphens) and authenticates it with the signature or GCM associated data; recall
selects strictly that key and treats unknown IDs as `:verification-failed`.

For a rolling rotation:

1. Distribute the new key in `:keys` / `:public-keys` to all readers while
   writers still emit under the old `:kid` (or `"default"`).
2. Switch writers to the new `:kid` once every reader accepts it.
3. Retain retired keys until the last token issued with them has expired
   (remove a compromised key immediately instead of waiting for expiry).

With random 96-bit AES-GCM nonces, rotate well before `2^32` encryptions under a
single key, counting all writers sharing that key. AES-128 and AES-256 keys can
be mixed in the same ring.

### Globals and Captures

With `mrtr/=>`:

```clojure
(mrtr/defn describe-items [_ config]
  (let [prefix (compute-prefix config)]
    (str prefix (mapv inc (:items (mrtr/=> {:items (items-input)}))))))
```

**Direct global references** (`str`, `mapv`, `inc`, or data vars) in an
enclosing expression are late-bound after resumption rather than captured.
Use a `let` binding when you want to snapshot a var's value before suspending
(like `prefix` above).

Keep captured data focused, and note that continuations are ephemeral rather
than durable workflows: all servers must run the same definitions, and deploying
changed code can invalidate in-flight tokens.

## Binding Tokens to Callers

Continuation tokens are automatically bound to the MCP operation (method plus
tool/prompt name or resource URI), so a token cannot be replayed against a
different operation.

When your server authenticates users, define a reusable `:additional-binding`
callback and pass it in the options map to `mrtr/handler` across your tools,
prompts, and resources. It receives `(request & args)` once per invocation and
must return a value that stays equal across retries (mismatches fail with
`:binding-mismatch`).

Read verified caller identity attached by your auth middleware from
`core/transport-meta` (the Ring request map on HTTP)—**never** from
client-controlled `core/request-meta` (`params._meta`). If identity is
required, fail when it is missing rather than returning `nil` (which would bind
all unauthenticated callers to the same value):

```clojure
(defn caller-binding [request & _args]
  (let [principal (::principal (core/transport-meta request))]
    (when-not (:id principal)
      (throw (ex-info "Authenticated caller required" {:type ::unauthenticated})))
    {:principal (:id principal)
     :tenant (:tenant principal)}))

(defn bound-mrtr-handler [f]
  (mrtr/handler f {:provider states :additional-binding caller-binding}))

(def booking-handler (bound-mrtr-handler book-flight))
(def cancel-handler (bound-mrtr-handler cancel-flight))
```

Original tool arguments are not re-checked automatically; captured locals
preserve the values from the initial call. If you also want to bind a token to
salient request parameters without embedding them directly, include
`(rs/params-digest args)` in the map returned by `additional-binding`.

## Low-Level `core/input-required` API

If you prefer explicit state management over `mrtr/defn`, return
`core/input-required` directly and read echoed state with `core/request-state`
and responses with `core/input-responses`:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.request-state :as rs]
         '[org.clojars.roklenarcic.mcp-server.serialization.edn :as edn])

(def states (rs/aes-gcm-provider :auto {:serializer (edn/serde) :ttl 600}))
(def schema {:type "object" :properties {:confirmed {:type "boolean"}}
             :required ["confirmed"]})

(fn [request {:keys [paths]}]
  (let [principal (::principal (core/transport-meta request))
        _ (when-not (:id principal)
            (throw (ex-info "Authenticated caller required" {})))
        binding {:principal (:id principal) :operation ["tools/call" "delete-files"]
                 :paths paths}]
    (if-let [token (core/request-state request)]
      (let [{:keys [step]} (rs/recall-state states binding token)
            {:keys [confirm]} (core/input-responses request)]
        (if (and (= 1 step) (= "accept" (:action confirm))
                 (true? (get-in confirm [:content :confirmed])))
          (str "Confirmed deletion of " (count paths) " files (demo only).")
          "Cancelled"))
      (core/input-required {"confirm" (core/elicitation-input "Delete?" schema)}
                           (rs/emit-state states binding {:step 1})))))
```

`rs/recall-state` throws `ex-info` with message `"Invalid request state"`,
`:type ::rs/invalid-state`, and `:reason` in `#{:missing :malformed
:verification-failed :expired :binding-mismatch :not-found}` (keep `:reason` in
server logs, not client error responses).

---

## Under the Hood & Troubleshooting

The rest of this guide covers implementation details, edge cases, and
testing notes.

### Compilation & Resumption

- The compiler lives in `mrtr.compiler` and uses
   `org.clojure/tools.analyzer.jvm` on demand at compile time to
  CPS-transform `mrtr/defn` bodies and compute minimal lexical captures. The
  generated functions use the runtime in `mrtr.analysis`, which does not load
  the compiler. Applications that do not compile MRTR functions at runtime
  (including AOT-only deployments) can exclude `org.clojure/tools.analyzer.jvm`
  and its transitive dependencies from their runtime classpath (keep it on the
  AOT build classpath).
- Code after branches (`if`/`case`) becomes a single shared join step, so
  generated code grows linearly with the number of branches. Loops run through a
  trampoline in constant stack space.
- Subtrees without suspensions compile as written. Inferred type hints are
  carried across suspensions to avoid reflective interop on resumed values.
  Primitive parameter hints are supported; return type hints are rejected
  because a suspending call returns an `input-required` value.
- Continuation steps register at namespace load time (including AOT loading), so
  another JVM can resume a token without having executed the initial call.
- All step IDs in one `mrtr/defn` share a digest of the macroexpanded step
  bodies, capture layouts, type hints, and references between steps. The
  digest distinguishes lists from vectors and preserves the evaluation order
  of expressions in map and set literals after macroexpansion. Changing
  any step, even one the caller has already passed, invalidates outstanding
  tokens for the whole definition across all arities. The digest uses the
  fully qualified names of referenced Vars. Renaming a namespace alias keeps
  tokens valid; pointing it at a different Var changes the digest. Namespace
  constants embedded by macros such as `clojure.tools.logging/info` contribute
  their registered namespace name. Renaming locals or editing code before the
  first suspension preserves tokens as long as the generated steps stay the same.
- **Quoted code:** Ordinary `#(...)` functions have stable local names in the
  digest. But `assert` quotes its test for the failure message, so a step like
  `(assert (every? #(pos? %) xs))` also includes the reader-generated argument
  name as literal data. Recompiling identical source can then invalidate tokens
  even when the assertion passes. Use `(assert (every? pos? xs))` or an explicit
  `(fn [x] ...)` inside the assertion. JVMs loading the same AOT-compiled
  artifact share the step IDs computed at build time.

**Upgrade note:** Recompiling with a compiler that qualifies symbols in the
digest can invalidate tokens issued by earlier builds even when the source
is unchanged. If those flows must finish, route retries to the original build
until the tokens expire.

### Captures & Edge Cases

- **Request map keys:** Keys must be strings or keywords and unique after
  conversion to strings (`:x` and `"x"` cannot appear in the same request map).
- **Surrounding locals:** `mrtr/defn` inside a `let` captures referenced outer
  locals into each token; redefining the function with different outer locals
  does not alter in-flight flows.
- **Custom types across JVMs:** Configure the same EDN `:readers` or Nippy
  allowlist for the captured classes on every server.

### Token Lifecycle & Direct Testing

- An omitted or `null` `requestState` starts a new chain. Otherwise, `requestState`
  must be a string. For a wrong type, invalid or expired token, binding mismatch,
  or obsolete continuation, `mrtr/handler` returns `-32602` (`Invalid request state`)
  without restarting the chain. The reason is logged at `DEBUG` and is never
  included in the response, even with `:expose-error-messages?` enabled.
- Tokens remain replayable until expiry (no single-use guarantee). Expired
  `memory-store` entries are evicted lazily on lookup and during throttled
  sweeps on `store!` (`:cleanup-interval-ms`, default 1000 ms); call
  `request-state/cleanup!` explicitly if an idle store needs reclaiming.
- `mrtr/handler` owns incoming `requestState` dispatch; use the low-level
  `core/input-required` API directly if you need a custom state protocol.
- **Testing directly:** Call the function with a request as the first argument,
  e.g. `(book-flight req {:flight-id "123"})`. Non-suspending paths return
  their value; suspending paths return an unencoded `input-required` value.
  When calling an `mrtr/handler` directly outside HTTP/stdio dispatch, include
  `mcp/operation` (e.g. `{:method "tools/call" :name "my-tool"}`) in
  `core/transport-meta`; missing operation metadata fails with
  `::mrtr/missing-operation`.
