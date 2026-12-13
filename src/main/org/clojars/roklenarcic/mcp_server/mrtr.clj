(ns org.clojars.roklenarcic.mcp-server.mrtr
  "Lexically scoped MRTR suspension with automatic lexical capture.
   Define suspending functions with mrtr/defn and adapt the entry function once
   with mrtr/handler. => returns client answers on retry without rerunning the
   preceding code. Access the active round's core/Request with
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
  "Returns the active round's `core/Request` during an `mrtr/handler`
   invocation (or inside `mrtr/with-request`). Throws `ex-info` with
   `:type ::no-current-request` when no request is bound.

   Because this reads a dynamic binding, call it in the round where you need
   it rather than capturing the returned request (or its cancellation/progress
   hooks) across `=>`. When handing work off to another thread (such as
   `CompletableFuture/supplyAsync` or `.thenApplyAsync`), propagate the binding
   with `bound-fn`, `mrtr/with-request`, or capture the value locally within
   that single round."
  []
  (runtime/current-request))

(defmacro with-request
  "Evaluates `body` with `request` bound as `(current-request)`. Useful when
   calling a `mrtr/defn` directly in unit tests or propagating a round's request
   into an async callback on another thread. Like `binding`, cannot wrap a
   suspension (`=>`)."
  [request & body]
  `(binding [runtime/*current-request* ~request]
     ~@body))

(def ^:private handler-option-keys
  #{:provider :additional-binding :check-portable?})

(clojure.core/defn- validate-handler-opts! [opts]
  (when (some? opts)
    (when-not (map? opts)
      (throw (ex-info "mrtr/handler expects an options map" {:opts opts})))
    (let [unknown (remove handler-option-keys (keys opts))]
      (when (seq unknown)
        (throw (ex-info (str "Unknown mrtr/handler option(s): " (pr-str (vec unknown)))
                        {:unknown (vec unknown)}))))
    (when-some [ab (:additional-binding opts)]
      (when-not (ifn? ab)
        (throw (ex-info ":additional-binding must be a function or nil" {:additional-binding ab}))))
    (when-some [cp (:check-portable? opts)]
      (when-not (boolean? cp)
        (throw (ex-info ":check-portable? must be a boolean or nil" {:check-portable? cp}))))))

(clojure.core/defn handler
  "Adapts a function `(fn [& args] result)`—typically defined with `mrtr/defn`—
   into an MCP handler `(fn [request & args] result)` with continuation
   dispatch. Construct once.

   The adapted function does not receive `request` as an argument; instead,
   `request` is bound dynamically for the active round and read via
   `(mrtr/current-request)` on both the initial call and retries. Because this
   is a terminal adapter, place standard `[request & args]` middleware (auth,
   logging, rate limiting) outside `(mrtr/handler ...)`.

   Options map (all keys optional):
   - :provider - `request-state/StateProvider` used to emit and recall
     continuation tokens. Defaults to a process-local memory KV provider
     (15-minute TTL, 10000 entries). Construct and pass `(request-state/kv-provider store)`
     directly when you need to manage store capacity or call `request-state/cleanup!`.
     Note: the default memory store is shared across all callers of this handler,
     so one client invoking the initial step repeatedly can fill its capacity and
     block other users until expiry. For multi-tenant or public HTTP endpoints,
     prefer a stateless provider (e.g. `request-state/aes-gcm-provider`) or a
     custom `request-state/KVStore` enforcing per-user limits using `:binding`
     from `:additional-binding`.
   - :additional-binding - `(fn [request & args] ...)` called once per
     invocation; must return a value that stays equal across retries. Read
     verified caller identity from auth middleware in `core/transport-meta`,
     not client-controlled `core/request-meta` (`params._meta`); if identity is
     required, fail when it is missing rather than binding all unauthenticated
     callers to nil. Tokens are automatically bound to the dispatched operation
     (from `mcp/operation` in `core/transport-meta`).
   - :check-portable? - boolean controlling plain-data capture validation at
     suspension time. Defaults to `(request-state/serialized? provider)` (true
     for signed/encrypted providers, false for in-memory `kv-provider`). Set
     true to verify portability even with an in-memory store, or false to opt
     out when using a serializer configured for custom types.

   Retries invoke the continuation instead of the initial function. Missing
   input responses bind to nil; decline/cancel remain ordinary result maps.
   No inputs are automatically reissued or accumulated. Invalid tokens fail
   without restarting. Tokens are reusable until expiry. Plain values and
   CompletableFuture results work on initial and resumed invocations."
  ([f] (handler f nil))
  ([f opts]
   (validate-handler-opts! opts)
   (let [provider (or (:provider opts) (state/kv-provider (state/memory-store)))
         _ (when-not (satisfies? state/StateProvider provider)
             (throw (ex-info ":provider must satisfy request-state/StateProvider" {:provider provider})))
         check-portable? (if (some? (:check-portable? opts))
                           (:check-portable? opts)
                           (boolean (state/serialized? provider)))]
     (runtime/make-handler f provider (:additional-binding opts) check-portable?))))

(defmacro =>
  "Suspend for client input within mrtr/defn. Takes a map of string or keyword
   keys to InputRequest objects. Keys must be unique when converted to strings.
   On retry the expression evaluates to a map with those same keys and the
   client's whole result maps. Missing answers are nil; unexpected response
   keys are ignored. An empty map still suspends once: the client receives
   only requestState and the expression evaluates to {} on retry.

   Ordinary expressions, let, letfn bodies, do, if/case and loop/recur may
   contain suspension. Locals and intermediate expression values are saved
   automatically. Direct global Var reads in an enclosing expression (such as
   global callees and function arguments) are late-bound on resume; use a `let`
   binding to snapshot a Var's value before suspending. Inline `fn` and `#'var`
   expressions are not saved; they are evaluated after suspension, capturing
   their free locals instead. Locals surrounding the definition are captured
   too, preserving their values when the definition is evaluated again.

   When `:check-portable?` is enabled on `mrtr/handler` (the default for
   serialization-backed providers), captures are validated at suspension time
   against plain portable data: nil, booleans, strings, characters, keywords,
   symbols, standard Clojure numbers, and maps, vectors, lists, and sets of
   those values. Records, functions, lazy sequences, queues, and other objects
   are rejected with `::non-portable-capture` including capture name and path.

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
  ((compiler-var 'org.clojars.roklenarcic.mcp-server.mrtr.compiler/expand-suspension) requests))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/defn} defn
  "Defines a function containing => continuations with automatic lexical capture.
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
