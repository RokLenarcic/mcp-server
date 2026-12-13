# Lazy Handlers (Fast Startup)

MCP clients—especially stdio clients such as Claude Desktop and Claude Code—launch
your server process and enforce a startup timeout while waiting for `initialize`
and initial discovery (`tools/list`, `server/discover`). Loading heavy Clojure
namespaces, compiling schemas, or initializing dependencies eagerly before
starting the transport can push startup past that timeout.

`server/cold-handler` and `server/warm-handler` (aliased from
`org.clojars.roklenarcic.mcp-server.server.lazy`) let you register tool, prompt,
resource, completion, and dispatch metadata immediately while deferring handler
namespace loading and initialization past server startup.

## Basic Usage

Keep lightweight metadata (tool names, descriptions, and schemas) in your
entrypoint namespace without requiring heavy implementation namespaces in its
`ns` `:require` form, and wrap the handlers with `server/warm-handler` or
`server/cold-handler`:

```clojure
(ns my.app.main
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))
;; Do not :require my.app.tools.search or my.app.tools.export here.

(def search-tool
  (server/tool "search"
               (server/obj-schema nil {:query (server/str-schema "Query" nil)} ["query"])
               ;; Loads on a background thread once the transport starts (or on first call)
               (server/warm-handler 'my.app.tools.search/handle)
               :description "Search documents"))

(def export-tool
  (server/tool "export_pdf"
               (server/obj-schema nil {:id (server/str-schema "Report ID" nil)} ["id"])
               ;; Loads only if a client actually invokes export_pdf
               (server/cold-handler
                 (fn []
                   (let [make-exporter (requiring-resolve 'my.app.tools.export/make-handler)]
                     (make-exporter {:dpi 300}))))
               :description "Export report as PDF"))

(defn -main [& _]
  (let [server (-> (server/create-server
                    (server/server-info "My App" "1.0.0" nil)
                    (json/serde {})
                    {})
                   (server/add-tool search-tool)
                   (server/add-tool export-tool))]
    ;; Responds to initialize and tools/list immediately; warms search-tool in the background.
    (server/start-server-on-streams server System/in System/out {})))
```

If your entrypoint namespace still `:require`s the implementation namespace,
Clojure loads that namespace before `main` even runs and defeats lazy loading.

## Cold vs. Warm Handlers

| Wrapper | When it resolves | Good for |
|---|---|---|
| `server/cold-handler` | On first invocation only | Rarely used tools, optional heavy dependencies, admin-only operations |
| `server/warm-handler` | On a single background daemon thread after the transport starts, or immediately on first invocation if called sooner | Frequently used tools where you want fast startup *and* low first-call latency |

Warm handlers are warmed sequentially in registration order, so register the
most likely first-called handlers earlier.

## Target Forms

Both `cold-handler` and `warm-handler` accept two kinds of `target`:

- **Namespace-qualified symbol** (e.g. `'my.app.tools/search`): resolved via
  `requiring-resolve`. The resolved Var itself is cached (not its dereferenced
  value), so re-evaluating the target `defn` at the REPL continues to take
  effect without re-registering the tool.
- **0-arg factory function** (e.g. `(fn [] ...)`): called once on success and
  its returned callable handler is cached. Use a factory when you need to pass
  configuration, close over shared state, or build a wrapped handler lazily.

Invalid target shapes (anything other than a qualified symbol or function) throw
`ex-info` immediately when calling `cold-handler` or `warm-handler`. At resolve
time, a missing var, unbound var, or non-callable value/factory result also
throws `ex-info`.

## Where Lazy Handlers Work

The returned wrapper forwards all arities, so it can be passed anywhere the
library accepts a handler function:

- Tools (`server/tool`)
- Prompts (`server/prompt`)
- Static resources (`server/resource-spec`)
- Completions (`server/completion`, `server/set-completion-handler`)
- Legacy roots-changed callbacks (`legacy/set-roots-changed-callback`)
- Custom dispatch methods (`server/assoc-method`)

Both synchronous handlers and asynchronous handlers returning
`CompletableFuture` work unchanged.

## Background Warmup and `warm-up!`

Handlers wrapped with `server/warm-handler` register in a **process-global**
queue. Starting any built-in transport automatically calls `server/warm-up!`
after validating its options:

- `server/start-server-on-streams` / `streams/run` (just before entering the read loop)
- `http/ring-handler` (when constructing the Ring handler)
- `ws-ring/ring-handler` (when constructing the Ring WebSocket handler)
- `ws/connect` (when opening a standalone WebSocket connection)

`server/warm-up!` resolves queued handlers sequentially on a single background
daemon thread named `"mcp-server-warmup"`. The thread keeps draining the queue
until it is empty, including registrations made while loading target namespaces:

- Because it runs on a daemon thread, an unfinished warmup will not block JVM
  shutdown if the client disconnects early.
- Dynamic bindings active when `warm-up!` is called are conveyed to the warmup
  thread via `bound-fn`.
- `warm-up!` returns `nil` when the queue is empty, or a `CompletableFuture`
  that completes with `nil` once all drained handlers have finished warming up.

Call `(server/warm-up!)` directly if you register new `warm-handler`s after a
transport has already started, build a custom transport, or want to await
warmup in tests:

```clojure
(server/add-tool session new-warm-tool)
(server/warm-up!) ; returns a CompletableFuture (or nil if nothing was queued)
```

## Concurrency, Errors, and Wrappers

- **Single resolution under concurrency:** Resolution uses double-checked
  locking per handler. If a client invokes a `warm-handler` while background
  warmup is already resolving it (or two requests arrive at the same time), the
  namespace or factory resolves once without duplicate work.
- **No cache poisoning on failure:** If a resolution fails (for example, a
  transient startup error or a factory throwing), the failure is not cached and
  a subsequent invocation retries resolution. During background warmup,
  exceptions from individual handlers are logged with `clojure.tools.logging`
  and do not prevent the remaining queued handlers from warming up.
- **Composing with wrappers:**
  - Place lightweight authorization or logging wrappers *outside* the lazy
    handler (e.g. `(wrap-admin (server/cold-handler 'my.app/admin-tool))`) so
    rejected requests do not trigger loading the handler.
  - Place heavy adapters—such as `mrtr/handler`, whose namespace pulls in
    `clojure.tools.analyzer.jvm`—*inside* the target namespace or a 0-arg
    factory function rather than outside the lazy wrapper. That keeps `mrtr`
    off the startup path and ensures the namespace (and its registered
    continuations) is loaded even if a retry arrives on a cold server:

```clojure
;; Preferred when the target namespace already defines an adapted handler:
(server/warm-handler 'my.app.confirm/confirm-handler)

;; Or build it lazily in a 0-arg factory when wiring shared providers/bindings:
(server/warm-handler
  (fn []
    (let [mrtr-handler (requiring-resolve 'org.clojars.roklenarcic.mcp-server.mrtr/handler)
          confirm (requiring-resolve 'my.app.confirm/confirm)]
      (mrtr-handler confirm shared-state-provider))))
```
