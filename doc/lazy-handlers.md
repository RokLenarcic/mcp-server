# Lazy Handlers (Fast Startup)

MCP clients—especially stdio clients such as Claude Desktop and Claude Code—launch
your server process and enforce a startup timeout while waiting for `initialize`
and initial discovery (`tools/list`, `server/discover`). Loading heavy Clojure
namespaces, compiling schemas, or initializing dependencies eagerly before
starting the transport can push startup past that timeout.

`server/lazy-handler` (aliased from `org.clojars.roklenarcic.mcp-server.server.lazy`)
lets you register tool, prompt, resource, completion, and dispatch metadata
immediately while deferring handler namespace loading and initialization past
server startup.

## Basic Usage

Keep lightweight metadata (tool names, descriptions, and schemas) in your
entrypoint namespace without requiring heavy implementation namespaces in its
`ns` `:require` form, and wrap the handlers with `server/lazy-handler`:

```clojure
(ns my.app.main
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))
;; Do not :require my.app.tools.search or my.app.tools.export here.

(def search-tool
  (server/tool "search"
               (server/obj-schema nil {:query (server/str-schema "Query" nil)} ["query"])
               ;; Warm by default: loads on a background thread once this server's transport starts (or on first call)
               (server/lazy-handler 'my.app.tools.search/handle)
               :description "Search documents"))

(def export-tool
  (server/tool "export_pdf"
               (server/obj-schema nil {:id (server/str-schema "Report ID" nil)} ["id"])
               ;; Cold: loads only if a client actually invokes export_pdf
               (server/lazy-handler
                 (fn []
                   (let [make-exporter (requiring-resolve 'my.app.tools.export/make-handler)]
                     (make-exporter {:dpi 300})))
                 {:warm? false})
               :description "Export report as PDF"))

(defn -main [& _]
  (let [server (server/create-server
                {:server-info (server/server-info "My App" "1.0.0")
                 :serde (json/serde {})
                 :tools [search-tool export-tool]})]
    ;; Responds to initialize and tools/list immediately; warms search-tool in the background.
    (server/start-server-on-streams server System/in System/out)))
```

If your entrypoint namespace still `:require`s the implementation namespace,
Clojure loads that namespace before `main` even runs and defeats lazy loading.

## Warm vs. Cold Modes

| Mode | When it resolves | Good for |
|---|---|---|
| `(server/lazy-handler target)` (default `:warm? true`) | On a single per-server background daemon thread after the server's transport starts, or immediately on first invocation if called sooner | Frequently used tools where you want fast startup *and* low first-call latency |
| `(server/lazy-handler target {:warm? false})` | On first invocation only | Rarely used tools, optional heavy dependencies, admin-only operations |

Warm handlers are warmed sequentially in registration order, so register the
most likely first-called handlers earlier.

## Target Forms

`lazy-handler` accepts two kinds of `target`:

- **Namespace-qualified symbol** (e.g. `'my.app.tools/search`): resolved via
  `requiring-resolve`. The resolved Var itself is cached (not its dereferenced
  value), so re-evaluating the target `defn` at the REPL continues to take
  effect without re-registering the tool.
- **0-arg factory function** (e.g. `(fn [] ...)`): called once on success and
  its returned callable handler is cached. Use a factory when you need to pass
  configuration, close over shared state, or build a wrapped handler lazily.

Invalid targets or option maps throw `ex-info` immediately when calling
`lazy-handler`. At resolve time, a missing var, unbound var, or non-callable
value/factory result also throws `ex-info`.

## Where Lazy Handlers Work

The returned wrapper forwards all arities, so it can be passed anywhere the
library accepts a handler function:

- Tools (`server/tool`)
- Prompts (`server/prompt`)
- Static resources (`server/resource-spec`)
- Completions (`server/completion`, `server/set-completion-handler`)
- Legacy roots-changed callbacks (`legacy/set-roots-changed-callback`)
- Custom dispatch methods (`server/assoc-method`, `server/assoc-notification`)

Both synchronous handlers and asynchronous handlers returning
`CompletableFuture` work unchanged.

## Per-Server Background Warmup

Warmup is **scoped to each server**—there is no process-global queue and no
manual `warm-up!` step. Starting any built-in transport automatically starts
warmup for that server after validating its options:

- `server/start-server-on-streams` / `streams/run` (just before entering the read loop)
- `http/ring-handler` (when constructing the Ring handler)
- `ws-ring/ring-handler` (when constructing the Ring WebSocket handler)
- `ws/connect` (when opening a standalone WebSocket connection)

Warmup resolves that server's queued handlers sequentially on a single
background daemon thread named `"mcp-server-warmup"`. If new warm handlers are
registered on that server after its transport has already started (including
transitively while loading a target namespace), they are warmed automatically:

- Because it runs on a daemon thread, an unfinished warmup will not block JVM
  shutdown if the client disconnects early.
- Dynamic bindings active when the transport starts are conveyed to the warmup
  thread via `bound-fn`.
- Starting a second server in the same JVM warms only its own handlers.
- Removing or replacing a registration skips its pending warmup. A factory
  already running is allowed to finish. If another registration still uses the
  same handler (including in another protocol era), it still warms up.

## Concurrency, Errors, and Wrappers

- **Single resolution under concurrency:** Resolution uses double-checked
  locking per handler. If a client invokes a lazy handler while background
  warmup is already resolving it (or two requests arrive at the same time), the
  namespace or factory resolves once without duplicate work.
- **No cache poisoning on failure:** If a resolution fails (for example, a
  transient startup error or a factory throwing), the failure is not cached and
  a subsequent invocation retries resolution. During background warmup,
  exceptions from individual handlers are logged with `clojure.tools.logging`
  and do not prevent the remaining queued handlers from warming up.
- **Composing with wrappers:**
  - Place lightweight authorization or logging wrappers *outside* a cold lazy
    handler (e.g. `(wrap-admin (server/lazy-handler 'my.app/admin-tool {:warm? false}))`)
    so rejected requests do not trigger loading the handler.
  - Wrap the `[request params]` function with `mrtr/handler` *inside* the
    target namespace or a 0-arg factory. Loading the namespace registers
    continuations even if a retry arrives on a cold server. Only expanding
    `mrtr/defn` loads `clojure.tools.analyzer.jvm`.

```clojure
;; Preferred when the target namespace already defines an adapted handler:
(server/lazy-handler 'my.app.confirm/confirm-handler)

;; Or build it lazily in a 0-arg factory when wiring shared providers/bindings:
(server/lazy-handler
  (fn []
    (let [mrtr-handler (requiring-resolve 'org.clojars.roklenarcic.mcp-server.mrtr/handler)
          confirm (requiring-resolve 'my.app.confirm/confirm)]
      (mrtr-handler confirm {:provider shared-state-provider}))))
```
