# MRTR Continuations

Multi Round-Trip Requests (MRTR) let modern handlers pause to ask the client for
input (elicitation, sampling, roots) and resume on a later request. Instead of
managing state tokens and branching by hand with `modern/input-required`, the
`mrtr` namespace lets you write multi-step flows as ordinary Clojure functions.

## Basic Usage

Define a function with `mrtr/defn` (taking only the domain arguments—not
`request`), pause for client input with `mrtr/=>`, and adapt it once into an
MCP handler with `mrtr/handler`:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
         '[org.clojars.roklenarcic.mcp-server.modern :as modern])

(mrtr/defn book-flight [{:keys [flight-id amount]}]
  (let [principal (current-user (mrtr/current-request))
        {:keys [seat confirmation]}
        (mrtr/=> {:seat (modern/elicitation-input "Seat?" seat-schema)
                  :confirmation (modern/elicitation-input "Book?" confirmation-schema)})]
    (if (and (= "accept" (:action confirmation))
             (true? (get-in confirmation [:content :confirmed])))
      (finish-booking principal flight-id amount (:content seat))
      "Booking declined.")))

;; Adapt once, then register as an ordinary tool/prompt/resource handler.
;; Place standard [request & args] middleware outside mrtr/handler.
(def booking-handler (mrtr/handler book-flight))
```

- `mrtr/handler` is a terminal adapter: it turns `(fn [& args] result)` into a
  standard MCP handler `(fn [request & args] result)`. Standard middleware
  (auth, logging, rate limiting) goes outside `(mrtr/handler ...)`.
- `mrtr/=>` takes a map of string or keyword keys to input request objects and
  pauses the handler. On retry, it evaluates to a map with the **same keys**,
  mapped to the client's raw result maps.
- Code before a suspension runs once; code after it runs when the client
  retries. Local bindings and intermediate values are captured automatically.
- Use `(mrtr/current-request)` to read the **active round's** `modern/Request`
  on either the initial call or a retry (throws `::mrtr/no-current-request`
  when called outside an active invocation). Call it in the round where you
  need it—do not capture the returned request or its per-round hooks
  (`req-cancelled-future`, `notification-sender`, etc.) across `=>` or `=*>`.
- `inputResponses` must be an object, `null`, or omitted. Missing answers become
  `nil`, and unexpected response keys are ignored. Decline and cancel responses
  are ordinary maps—inspect them and decide how to proceed (or prompt again
  with another `=>`).
- Multiple suspensions, branches, loops, and `CompletableFuture` return values
  all work. When offloading work to another thread (e.g.
  `CompletableFuture/supplyAsync` or `.thenApplyAsync`), use `bound-fn` or
  `mrtr/with-request` if the async callback calls `(mrtr/current-request)` (or
  read the current request before spawning the task within that same round).

## Control Flow & Boundaries

Suspensions work inside `let`, `do`, `if`, `case`, `loop`/`recur`, function
arguments, collection literals, and macros that expand to them (`when`, `cond`,
threading macros, etc.).

Like `core.async/go`, the transformation is lexical to the `mrtr/defn` body:

- **Unsupported boundaries** fail at compile time if a suspension appears inside
  them: nested `fn`, `letfn` bindings, `try`/`catch`/`finally`, `locking`,
  `binding`, reader metadata (`^{...}`), `mrtr/defn` parameter destructuring or
  `:pre`/`:post` assertions, and macros built on them (`for`, `future`,
  `with-open`, `with-redefs`).
- Those constructs work normally as long as no suspension occurs inside them:

```clojure
(mrtr/defn handler [arguments]
  (let [data (with-open [r (open-reader arguments)] (read-data r))
        answer (mrtr/=> {:confirmation (modern/elicitation-input "Proceed?" schema)})]
    (process data answer)))
```

- **Helper functions:** calling an ordinary helper does not suspend its caller;
  `=>` must appear inside the `mrtr/defn` itself. A helper's `input-required`
  result can still be returned directly in tail position.
- **Function `recur`:** `recur` to the function works before the first
  suspension, but not after one; use `loop`/`recur` for resumable loops.

## Storage and Portability

### Single Server (Default)

One-argument `(mrtr/handler f)` stores captured state in a process-local
in-memory store behind a random 256-bit token (15-minute TTL, ~10,000 entries).
Arbitrary Clojure/JVM values and closures can be captured with `=>`.

Expired entries are evicted lazily on lookup and during periodic automatic
sweeps on writes (`:cleanup-interval-ms`, default 1000 ms). No background thread
is started, so call `request-state/cleanup!` explicitly if an idle store needs
reclaiming (or configure a custom `memory-store`):

```clojure
(require '[org.clojars.roklenarcic.mcp-server.request-state :as rs])

(rs/cleanup! (::mrtr/store (meta booking-handler)))

;; Or configure capacity, cleanup throttle, and TTL explicitly:
(def store (rs/memory-store {:max-entries 1000 :cleanup-interval-ms 1000}))
(def booking-handler
  (mrtr/handler book-flight (rs/kv-provider store {:ttl-ms 600000})))
```

### Serialized Tokens & Multiple Servers

To keep state off the server heap—or share tokens across processes—pass a
stateless token provider (`aes-gcm-provider`, `hmac-provider`,
`ed25519-provider`) with a serializer, or a shared `kv-provider`.

For a single process where restarting may reset in-flight flows, start with
`:auto` instead of managing key material:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.serialization.edn :as edn])

;; Construct once and reuse; recreating the provider, restarting the process,
;; or routing a retry to another independently keyed process invalidates
;; in-flight tokens.
(def states
  (rs/aes-gcm-provider :auto {:serializer (edn/serde) :ttl-ms 600000}))

(def booking-handler (mrtr/handler book-flight states))
```

Use a **shared persistent key** when retries can land on a different server
instance or when in-flight flows must survive process restarts:

```clojure
(def shared-states
  (rs/aes-gcm-provider
    (rs/aes-key shared-aes-bytes)
    {:serializer (edn/serde) :ttl-ms 600000}))
```

Use a **key ring** when you also need zero-downtime key rotation (see
[Key Rotation & Nonce Limits](#key-rotation--nonce-limits) below).

HMAC and Ed25519 tokens are signed but readable by the client; AES-GCM encrypts
them. `rs/aes-key` accepts 16 or 32 bytes (or `:auto` for a random AES-128 key),
and `rs/hmac-key` accepts a string or byte array of at least 32 bytes (or
`:auto` for a random 256-bit key). `rs/generate-aes-key` defaults to 128 bits;
use `(rs/generate-aes-key 256)` to opt in to AES-256. EDN and Nippy preserve
more Clojure types than JSON (which is lossy for keywords, symbols, sets, etc.).

Token-size, expiry, and replay behavior:

- **Token size:** Signed and encrypted providers default `:max-token-bytes` to
  512 KiB (pass `nil` to opt out). Oversized incoming tokens are rejected as
  `:malformed` before decoding or crypto; oversized emissions throw `ex-info`
  with `:type ::rs/token-too-large`. KV handles are fixed-size (`k1.` plus 43
  Base64url characters). Token segments use canonical unpadded Base64url.
- **Expiry & errors:** `:ttl-ms` is a positive integer in milliseconds (default
  15 minutes). On recall, the binding is checked before expiry so wrong bindings
  fail with `:binding-mismatch` rather than revealing whether a token expired.
  Unusable tokens throw `ex-info` with the uniform message
  `"Invalid request state"` and `:type ::rs/invalid-state` plus a `:reason` in
  `ex-data` for server-side diagnostics (not client responses).
- **Replayable until expiry:** Valid tokens can be recalled any number of times
  until they expire; neither signing, encryption, nor `kv-provider` makes tokens
  single-use.

### Key Rotation & Nonce Limits

To rotate persistent keys without breaking in-flight retries, pass a key-ring
map with an active `:kid` (1–64 ASCII letters, digits, underscores, or hyphens)
and all currently accepted keys:

```clojure
(def states
  (rs/aes-gcm-provider
    {:kid "k2" :keys {"k1" old-aes-key "k2" new-aes-key}}
    {:serializer (edn/serde) :ttl-ms 600000}))

;; Ed25519 ring (omit both :kid and :private-key for a verify-only ring):
(def ed-states
  (rs/ed25519-provider
    {:kid "k2"
     :private-key new-private-key
     :public-keys {"k1" old-public-key "k2" new-public-key}}
    {:serializer (edn/serde)}))
```

Each token embeds its key ID and authenticates it with the signature or GCM
associated data; recall selects strictly that key and treats unknown IDs as
`:verification-failed`. Single-key and `:auto` providers use an empty key ID, so
switching from a single key to a key ring invalidates in-flight tokens—start
with a one-key ring if you plan to rotate later.

For a rolling rotation:

1. Distribute the new key in `:keys` / `:public-keys` to all readers while
   writers still emit under the old `:kid`.
2. Switch writers to the new `:kid` once every reader accepts it.
3. Retain retired keys until the last token issued with them has expired
   (remove a compromised key immediately instead of waiting for expiry).

With random 96-bit AES-GCM nonces, rotate well before `2^32` encryptions under a
single key, counting all writers sharing that key. AES-128 and AES-256 keys can
be mixed in the same ring.

For serialized storage, prefer **`mrtr/=*>`** over `mrtr/=>`:

```clojure
(mrtr/defn describe-items [config]
  (let [prefix (compute-prefix config)]
    (str prefix (mapv inc (:items (mrtr/=*> {:items (items-input)}))))))
```

| Macro | Globals in enclosing expression | Captured values |
| --- | --- | --- |
| `=>` | Evaluated before suspension and captured (including functions) | Unrestricted; provider must support them |
| `=*>` | Direct global Var references resolve after resumption | Checked plain data only |

With `=*>`:

- Direct global references (`str`, `mapv`, `inc`, or data vars) are not
  serialized; they resolve again after resumption. Use a `let` binding when you
  want to snapshot a var's value before suspending (like `prefix` above).
- Every captured value is validated at suspension time (even with memory
  storage). Allowed types are `nil`, booleans, strings, characters, keywords,
  symbols, standard Clojure numbers, and maps, vectors, lists, and sets of those
  values. Records, queues, lazy sequences, functions, Vars, and other objects
  are rejected with `::mrtr/non-portable-capture`.

Keep captured data focused, and note that continuations are ephemeral rather
than durable workflows: all servers must run the same definitions, and deploying
changed code can invalidate in-flight tokens.

## Binding Tokens to Callers

Continuation tokens are automatically bound to the MCP operation (method plus
tool/prompt name or resource URI), so a token cannot be replayed against a
different operation.

When your server authenticates users, define a reusable `additional-binding`
callback and pass it as the third argument to `mrtr/handler` across your
tools, prompts, and resources. It receives `(request & args)` once per
invocation and must return a value that stays equal across retries (mismatches
fail with `:binding-mismatch`).

Read verified caller identity attached by your auth middleware from
`modern/transport-meta` (the Ring request map on HTTP)—**never** from
client-controlled `modern/request-meta` (`params._meta`). If identity is
required, fail when it is missing rather than returning `nil` (which would bind
all unauthenticated callers to the same value):

```clojure
(defn caller-binding [request & _args]
  (let [principal (::principal (modern/transport-meta request))]
    (when-not (:id principal)
      (throw (ex-info "Authenticated caller required" {:type ::unauthenticated})))
    {:principal (:id principal)
     :tenant (:tenant principal)}))

(defn bound-mrtr-handler [f]
  (mrtr/handler f states caller-binding))

(def booking-handler (bound-mrtr-handler book-flight))
(def cancel-handler (bound-mrtr-handler cancel-flight))
```

Original tool arguments are not re-checked automatically; captured locals
preserve the values from the initial call. If you also want to bind a token to
salient request parameters without embedding them directly, include
`(rs/params-digest args)` in the map returned by `additional-binding`.

---

## Under the Hood & Troubleshooting

The rest of this guide covers implementation details, edge cases, and
testing notes.

### Compilation & Resumption

- The compiler lives in `mrtr.compiler` and uses
  `org.clojure/tools.analyzer.jvm` (1.3.2) to CPS-transform `mrtr/defn` bodies
  and compute minimal lexical captures. The generated functions use the
  runtime in `mrtr.analysis`, which does not load the compiler.
- Code after branches (`if`/`case`) becomes a single shared join step, so
  generated code grows linearly with the number of branches. Loops run through a
  trampoline in constant stack space.
- Subtrees without suspensions compile as written. Inferred type hints are
  carried across suspensions to avoid reflective interop on resumed values.
  Primitive parameter hints are supported; return type hints are rejected
  because a suspending call returns an `input-required` value.
- Continuation steps register at namespace load time (including AOT loading), so
  another JVM can resume a token without having executed the initial call. Step
  IDs hash the macroexpanded step body (up to local renaming), capture layout,
  and type hints.

### Captures & Edge Cases

- **Request map keys:** Keys must be strings or keywords and unique after
  conversion to strings (`:x` and `"x"` cannot appear in the same request map).
- **Mixing `=>` and `=*>`:** Both can be used in the same function, but a direct
  global reference spanning both in a single expression fails compilation with
  `::mrtr/mixed-suspension`; split the expression with `let`.
- **`=*>`, metadata, and errors:** Collection metadata and concrete collection
  identity are not part of the `=*>` contract. Capture errors carry `:capture`,
  `:path`, and `:class` in `ex-data`.
- **Surrounding locals:** `mrtr/defn` inside a `let` captures referenced outer
  locals into each token; redefining the function with different outer locals
  does not alter in-flight flows.
- **Unrestricted `=>` across JVMs:** If you need closures/objects with `=>`
  across JVMs, running identical AOT artifacts with Nippy's Java serialization
  allowlist configured for the captured classes can work, provided the full
  object graph is serializable and class-compatible. This library does not
  configure Nippy's allowlist, and `=*>` always enforces its plain-data check.

### Token Lifecycle & Direct Testing

- Requests without `requestState` always start a new chain. Invalid, expired, or
  unknown tokens fail without restarting.
- Tokens remain replayable until expiry (no single-use guarantee). Expired
  `memory-store` entries are evicted lazily on lookup and during throttled
  sweeps on `store!` (`:cleanup-interval-ms`, default 1000 ms); call
  `request-state/cleanup!` explicitly if an idle store needs reclaiming.
- `mrtr/handler` owns incoming `requestState` dispatch; use the low-level
  `modern/input-required` API directly if you need a custom state protocol.
- **Testing directly:** `mrtr/defn` functions can be called directly in unit
  tests (non-suspending paths return their value; suspending paths return an
  unencoded `input-required` value); wrap direct calls in
  `(mrtr/with-request req ...)` if the function calls `(mrtr/current-request)`.
  When calling an `mrtr/handler` directly outside HTTP/stdio dispatch, include
  `mcp/operation` (e.g. `{:method "tools/call" :name "my-tool"}`) in
  `modern/transport-meta`; missing operation metadata fails with
  `::mrtr/missing-operation`.
