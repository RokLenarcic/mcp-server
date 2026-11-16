# MRTR suspension

Multi Round-Trip Requests let modern handlers obtain client input and complete
on a later request. The low-level `modern/input-required`, `input-responses`,
and `request-state` APIs support manual dispatch. The `mrtr` API
transforms functions into resumable steps with automatic lexical capture.

The library includes **`org.clojure/tools.analyzer.jvm` 1.3.2** for MRTR
compile-time analysis.

## Usage

```clojure
(require '[org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
         '[org.clojars.roklenarcic.mcp-server.modern :as modern])

(mrtr/defn book-flight [request {:keys [flight-id amount]}]
  (let [principal (current-user request)
        {:keys [seat confirmation]}
        (mrtr/=> {:seat (modern/elicitation-input "Seat?" seat-schema)
                  :confirmation (modern/elicitation-input "Book?" confirmation-schema)})]
    (if (and (= "accept" (:action confirmation))
             (true? (get-in confirmation [:content :confirmed])))
      (finish-booking principal flight-id amount (:content seat))
      "Booking declined.")))

;; Construct once, then register as the ordinary tool handler.
(def booking-handler (mrtr/wrap-mrtr book-flight))
```

`=>` takes a map of string or keyword keys to input requests. Keys must be unique
after conversion to strings; `:x` and `"x"` cannot appear in the same request map.
It ends the current
MCP request with an input-required result. On retry it evaluates to an answer map
with the **same key types**. Each value is the whole client result. Missing
answers become nil; unexpected keys are ignored. Decline/cancel are ordinary
maps and do not automatically terminate the operation. Inputs are not accumulated
or automatically reissued; explicitly call `=>` again when necessary.

The code before a suspension runs once. Code after it runs on retry. Multiple
suspensions, nested branches and loops work, including suspensions in function
arguments or collection expressions. Evaluation order is preserved and already
computed intermediate values survive retries. Destructuring and shadowing retain
ordinary lexical semantics. Only required locals and already-evaluated values
are captured. Var reads before a suspension preserve their original values;
reads after it see the current values. `CompletableFuture` handler results are
supported too.

## Control-flow boundaries

This resembles `core.async/go`'s lexical transformation, not a suspended JVM stack.
Supported control flow includes `let`, `do`, `if`, `case` and `loop`/`recur`, plus
macros expanding into supported forms (`when`, `cond`, threading macros, etc.).
Loop iterations run through a trampoline, so they do not accumulate stack frames.
Code following a branch is generated once and shared by every branch, so code
size grows linearly with the number of branches. Code without suspensions is
compiled exactly as written, and type hints carry across suspensions, so interop
on hinted values does not become reflective.
Primitive return hints are rejected because a suspending invocation returns an
input-required value. Primitive parameter hints remain supported.

Suspension **inside nested functions/callbacks, try/catch/finally, locking,
binding, or other unsupported constructs fails at compile time**. This includes
macros introducing those boundaries, such as `for`, `future`, `with-open` and
`with-redefs`, when their protected/deferred bodies contain a suspension.
Those constructs work normally when no suspension crosses their boundary:

```clojure
(mrtr/defn handler [_ arguments]
  (let [data (with-open [r (open-reader arguments)] (read-data r))
        answer (mrtr/=> {:confirmation (modern/elicitation-input "Proceed?" schema)})]
    (process data answer)))
```

Calling an ordinary helper does not suspend its caller. The `=>` must be visible
in the analyzed function, directly or through macro expansion. A helper returning
an input-required result can still be returned directly, but its result is not
automatically awaited as an expression. `recur` to the function itself works
before the first suspension; after a suspension it fails at compile time; use
`loop`/`recur` for resumable repetition.

`mrtr/defn` functions can also be called directly, for example from tests or
other helpers. A path that does not suspend returns its value; a suspending path
returns an input-required value that only `wrap-mrtr` can turn into a token.
Locals surrounding the definition (`(let [config ...] (mrtr/defn ...))`) are
captured into tokens when referenced by a continuation. Each flow keeps its
original values even if the definition is evaluated again with different locals.
These captures must also round-trip through the chosen state provider.

## Storage and portability

There are two suspension contracts, with the same map-in/map-out interface:

| Macro | Globals evaluated before suspension | Captured values |
| --- | --- | --- |
| `=>` | Saved as their evaluated values, including functions | Unrestricted; provider must support them |
| `=*>` | Direct global references in enclosing expressions resolve after resumption | Checked plain data only |

Use `=>` with process-local storage when retaining closures or arbitrary objects,
or a serialization-backed provider that supports the captured object graph.
Use `=*>` for data-oriented flows with serialization-backed storage:

```clojure
(mrtr/defn transform-items [_ _]
  (mapv inc (:items (mrtr/=*> {:items (items-input)}))))
```

Here `mapv` and `inc` remain global references, so neither function is serialized.
This applies to data-valued globals too: direct references can see a new value
after resumption. An explicit `let` binding snapshots a global's value instead.
Earlier computed expressions and side effects keep their evaluation order:

```clojure
(mrtr/defn describe-items [_ config]
  (let [prefix (compute-prefix config)]
    (str prefix (:items (mrtr/=*> {:items (items-input)})))))
```

`prefix` is computed once and captured. `str` is resolved after resumption.
Explicit local or computed functions are still captured and rejected by `=*>`;
construct them after suspension or use unrestricted `=>` with suitable storage.

At every `=*>`, captures are checked recursively, including with memory storage.
Allowed values are nil, booleans, strings, characters, keywords, symbols,
standard Clojure numbers, and maps, vectors, lists and sets of allowed values.
Records, lazy sequences, functions, Vars and other objects are rejected with
`::mrtr/non-portable-capture`; exception data includes `:capture`, `:path` and
`:class`. Collection metadata and concrete collection identity are outside this
contract. The selected serializer must preserve the types used; JSON remains
lossy for keywords, symbols, sets and other Clojure types.

Both macros can occur in the same function. A direct global reference spanning
both kinds of suspension in one expression is rejected with
`::mrtr/mixed-suspension`; split the expression into `let` bindings to specify
which values should be retained. The control-flow boundaries described above
apply to both macros.

One-argument `wrap-mrtr` uses a process-local memory KV provider. Captured objects
stay behind a secure random 256-bit handle. Arbitrary objects are supported;
retries must reach the same process. Default TTL is 15 minutes and approximate
capacity is 10000 entries. Expired entries retain objects until physical cleanup.
No background cleanup thread is started:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.request-state :as rs])
(rs/cleanup! (::mrtr/store (meta booking-handler)))

(def store (rs/memory-store {:max-entries 1000}))
(def booking-handler
  (mrtr/wrap-mrtr (rs/kv-provider store {:ttl-ms 600000}) book-flight))
```

For multiple processes, use a shared KV provider or a serialization-backed
provider with compatible serializers and shared keys:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.serialization.edn :as edn])
(def states (rs/aes-gcm-provider shared-aes-key
              {:serializer (edn/serde) :ttl-ms 600000}))
(def booking-handler (mrtr/wrap-mrtr states book-flight))
```

HMAC and Ed25519 tokens are signed but readable; AES-GCM encrypts tokens. Captures
must round-trip through the selected serializer. EDN and Nippy preserve more
Clojure types than JSON. Objects such as readers, callbacks and function values
generally need process-local storage. Keep captured operation data focused.
This includes a function-valued var selected as the callee of an expression whose
arguments suspend with `=>`. To avoid capturing a global callable, use `=*>`, or
obtain the input in a `let` binding before calling the function.

For unrestricted `=>` suspensions, another deployment option is to run the same
AOT-compiled application artifact on every server and configure Nippy's Java
serialization fallback allowlist to admit the captured function/closure classes
and their serializable dependencies. This may allow function and closure captures
to resume across JVMs: Java serialization stores object state, while the matching
AOT artifact supplies the generated classes. The entire captured object graph
must be serializable, and class compatibility must be maintained. Validate this
configuration across JVMs for your application; this library does not configure
the allowlist. This option does not change `=*>`, which always enforces its
plain-data capture contract.

All processes must load the same function definitions. Steps register at namespace
load, including AOT loading; no initial call is required before resuming. Compiler
details live in `mrtr.analysis`, while `mrtr` contains the public API/macros.
These are ephemeral continuations, not durable workflows: changing source can
invalidate outstanding tokens. An SSE response does not imply process affinity.

## Operation and caller binding

Tokens are automatically bound to `::mcp/operation` in `modern/transport-meta`:
method plus tool/prompt name or resource URI. HTTP and stdio dispatch derive this
from the parsed request. Cross-operation reuse fails before resuming.

An optional binding function receives the handler's arguments once per invocation:

```clojure
(def booking-handler
  (mrtr/wrap-mrtr states
    (fn [request _arguments] {:principal (current-user request)})
    book-flight))
```

Its result must remain equal throughout the chain; mismatches throw invalid-state
with reason `:binding-mismatch`. It is stored separately from operation identity,
checked before resuming, and reused for subsequent state, including async results.
Arguments are not compared automatically; captures preserve original values.

No `requestState` starts a new chain. Invalid, expired and unknown tokens fail
without restarting. Tokens remain reusable until expiry; there is no single-use
guarantee. `wrap-mrtr` owns incoming state dispatch; use manual handling when
implementing a separate application state protocol.
