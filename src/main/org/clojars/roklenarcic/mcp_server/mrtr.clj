(ns org.clojars.roklenarcic.mcp-server.mrtr
  "Lexically scoped MRTR suspension with automatic lexical capture.
   Define suspending functions with mrtr/defn and adapt the entry function once
   with mrtr/handler. => returns client answers on retry without rerunning the
   preceding code. Access the active round's modern/Request with
   (mrtr/current-request). Suspension does not cross ordinary function-call
   boundaries."
  (:refer-clojure :exclude [defn])
  (:require [org.clojars.roklenarcic.mcp-server.mrtr.analysis :as runtime]
            [org.clojars.roklenarcic.mcp-server.request-state :as state])
  (:import (clojure.lang Namespace Var)))

(clojure.core/defn- compiler-var [sym]
  ;; AOT needs the compiler while expanding macros, but should not emit classes for it.
  (binding [*compile-files* false]
    (requiring-resolve sym)))

(clojure.core/defn current-request
  "Returns the active round's `modern/Request` during an `mrtr/handler`
   invocation (or inside `mrtr/with-request`). Throws `ex-info` with
   `:type ::no-current-request` when no request is bound.

   Because this reads a dynamic binding, call it in the round where you need
   it rather than capturing the returned request (or its cancellation/progress
   hooks) across `=>` or `=*>`. When handing work off to another thread (such as
   `CompletableFuture/supplyAsync` or `.thenApplyAsync`), propagate the binding
   with `bound-fn`, `mrtr/with-request`, or capture the value locally within
   that single round."
  []
  (runtime/current-request))

(defmacro with-request
  "Evaluates `body` with `request` bound as `(current-request)`. Useful when
   calling a `mrtr/defn` directly in unit tests or propagating a round's request
   into an async callback on another thread. Like `binding`, cannot wrap a
   suspension (`=>` / `=*>`)."
  [request & body]
  `(binding [runtime/*current-request* ~request]
     ~@body))

(clojure.core/defn handler
  "Adapts a function `(fn [& args] result)`—typically defined with `mrtr/defn`—
   into an MCP handler `(fn [request & args] result)` with continuation
   dispatch. Construct once.

   The adapted function does not receive `request` as an argument; instead,
   `request` is bound dynamically for the active round and read via
   `(mrtr/current-request)` on both the initial call and retries. Because this
   is a terminal adapter, place standard `[request & args]` middleware (auth,
   logging, rate limiting) outside `(mrtr/handler ...)`.

   With one argument, uses a process-local memory KV provider (15-minute TTL,
   10000 entries). Its store is `::store` in function metadata; call
   `request-state/cleanup!` periodically. Captures may be arbitrary objects.
   Note: the 1-arity memory store is shared across all callers of this handler,
   so one client invoking the initial step repeatedly can fill its capacity and
   block other users until expiry. For multi-tenant or public HTTP endpoints,
   prefer a stateless provider (e.g. `request-state/aes-gcm-provider` with
   `mrtr/=*>`) or a custom `request-state/KVStore` enforcing per-user limits
   using `:binding` from `additional-binding`.

   With two arguments, uses the supplied StateProvider. Serialization-backed
   providers require serializable captures and the same definitions on every
   server that resumes tokens. Continuations are ephemeral, not durable workflows.

   With three arguments, `additional-binding` receives `(request & args)` once
   per invocation and returns a value (e.g. a map) that must remain equal across
   retries. Read verified caller identity from auth middleware in
   `modern/transport-meta`, not client-controlled `modern/request-meta`
   (`params._meta`); if identity is required, fail when it is missing rather
   than binding all unauthenticated callers to nil. Tokens are automatically
   bound to the dispatched operation (from `mcp/operation` in
   `modern/transport-meta`). Arguments are not compared automatically; captures
   preserve original values.

   Retries invoke the continuation instead of the initial function. Missing
   input responses bind to nil; decline/cancel remain ordinary result maps.
   No inputs are automatically reissued or accumulated. Invalid tokens fail
   without restarting. Tokens are reusable until expiry. Plain values and
   CompletableFuture results work on initial and resumed invocations."
  ([f]
   (let [store (state/memory-store)]
     (with-meta (handler f (state/kv-provider store nil)) {::store store})))
  ([f provider] (handler f provider nil))
  ([f provider additional-binding]
   (runtime/make-handler f provider additional-binding)))

(defmacro =>
  "Suspend for client input within mrtr/defn. Takes a map of string or keyword
   keys to InputRequest objects. Keys must be unique when converted to strings.
   On retry the expression evaluates to a map with those same keys and the
   client's whole result maps. Missing answers are nil; unexpected response
   keys are ignored. An empty map still suspends once: the client receives
   only requestState and the expression evaluates to {} on retry.

   Ordinary expressions, let, letfn bodies, do, if/case and loop/recur may
   contain suspension. Locals and intermediate expression values are saved
   automatically, including var values and callees evaluated before
   suspension. Inline fn and #'var expressions are not saved; they are
   evaluated after suspension, capturing their free locals instead. Captures
   must round-trip through the chosen provider. Locals surrounding the
   definition are captured too, preserving their values when the definition
   is evaluated again.

   Inferred type hints of saved values are kept, so interop on them does not
   reflect. A provider must therefore preserve their classes: a lossy
   serializer (e.g. JSON turning a Date into a string) fails on resume with a
   ClassCastException.

   Suspension inside nested fn, letfn bindings, try/finally, locking, binding,
   reader metadata (^{...}), parameter destructuring, :pre/:post assertions and
   other unsupported boundaries is rejected at compilation, as is recur to the
   function after a suspension. Ordinary helper calls do not suspend their
   callers."
  [requests]
  ((compiler-var 'org.clojars.roklenarcic.mcp-server.mrtr.compiler/expand-suspension) requests false))

(defmacro =*>
  "Checked, data-only suspension within mrtr/defn, with the same map-in/map-out
   interface as =>. Direct global Var reads in an enclosing expression are
   deferred across this suspension, including global callees and function
   arguments. Explicit locals and computed values retain their evaluated values.

   Captures are checked at suspension time, even with memory storage. Allowed:
   nil, booleans, strings, characters, keywords, symbols, standard Clojure numbers,
   maps, vectors, lists and sets containing only these values. Records, functions,
   lazy sequences and other objects are rejected with capture name and path.
   Metadata and concrete collection identity are not part of this contract.
   Choose a serializer that preserves the types you use; JSON is lossy.

   A global reference spanning both => and =*> in one expression is rejected;
   use let to separate the boundaries. Other control-flow restrictions match =>."
  [requests]
  ((compiler-var 'org.clojars.roklenarcic.mcp-server.mrtr.compiler/expand-suspension) requests true))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/defn} defn
  "Defines a function containing => or =*> continuations with automatic lexical capture.
   Accepts core/defn declarations and arities, except return type hints.
   Primitive parameter hints are supported. Generated continuations register
   when the namespace loads, including AOT loading, so another process can resume
   without executing the initial function. Fully macroexpanded step bodies,
   capture layout and type hints determine their IDs, with locals compared up
   to renaming; other changes can invalidate tokens.
   The function can also be called directly; a suspension is then returned as
   an input-required value that only mrtr/handler can encode."
  [name & declarations]
  (when-not (simple-symbol? name)
    (throw (ex-info "mrtr/defn requires a simple function name" {:name name})))
  (let [^Namespace target-ns *ns*
        previous (get (ns-map target-ns) name)
        ;; Resolve recursive references during analysis; the generated def applies metadata.
        ^Var self (intern target-ns (with-meta name nil))]
    (try
      ((compiler-var 'org.clojars.roklenarcic.mcp-server.mrtr.compiler/compile-definition) name declarations &env)
      (catch Throwable e
        ;; Only roll back the unbound placeholder this expansion introduced.
        (when (and (not (identical? previous self))
                   (identical? self (get (ns-map target-ns) name))
                   (not (.hasRoot self)))
          (ns-unmap target-ns name)
          (cond
            (var? previous) (.refer target-ns name previous)
            (class? previous) (.importClass target-ns name previous)))
        (throw e)))))
