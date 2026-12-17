# Custom JSON-RPC Dispatch & Middleware

## Dispatch Table vs. Application Handlers

The server definition (`@server`) holds two registries with different responsibilities:

| Context key | Purpose | Configuration API |
|---|---|---|
| `:dispatch` (`mcp/dispatch`) | Routes JSON-RPC method names to protocol handlers, with separate `:legacy` and `:modern` tables in a `json-rpc/Dispatch` record that retains middleware stacks for `assoc-method` | `server/make-dispatch`, `server/assoc-method`, `json-rpc/with-middleware`; pass as `:dispatch` to `server/create-server` |
| `:handlers` | Holds application tools, prompts, static resources / custom resource provider, templates, and completion callbacks | `server/add-tool`, `server/add-prompt`, `server/add-resource`, `server/set-resources-provider`, `server/add-resource-template`, `server/add-completion`, `server/set-completion-handler` (or declaratively in `server/create-server`) |

For example, a tool call follows this path:

```text
JSON-RPC "tools/call" with params.name = "weather"
  → transport selects the legacy or modern dispatch table
  → built-in tools-call handler validates and routes the operation
  → looks up "weather" under [:handlers :tools]
  → calls its application :handler with the unified core/Request and arguments
```

The application registry has roughly this shape (entries are absent until
configured):

```clojure
{:tools {"weather" {:name "weather"
                    :description "Get weather"
                    :inputSchema weather-schema
                    :handler weather-handler}}
 :prompts {"summarize" {:name "summarize"
                        :arguments []
                        :handler summarize-handler}}
 :resources-provider resources-provider ; implements the Resources protocol
 :resource-templates {"document" {:name "document" :uriTemplate "file:///{name}"}}
 :completions {["ref/prompt" "summarize"] completion-handler}
 :def-completion fallback-completion-handler}
```

Static resources are stored by URI under `:resources`. A server can use either
static resources or a custom `:resources-provider`.

Use the `server/add-*` / `server/remove-*` registration APIs to manage
`:handlers`. Adding a tool registers an application callback under a name;
adding a dispatch method defines a JSON-RPC endpoint.

## Adding Custom JSON-RPC Methods

`server/make-dispatch` returns a `json-rpc/Dispatch` record containing both a
`:legacy` and a `:modern` table; middleware passed to it is applied to both and
retained on the `Dispatch` record.

Add custom methods with `server/assoc-method`, which automatically applies both
the era-specific middleware (initialization check for legacy; `_meta`
validation and result decoration for modern) and any middleware stack attached
to the dispatch:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server :as server])

(def custom-dispatch
  (-> (server/make-dispatch)
      (server/assoc-method "x/hello" (fn [rpc-session req-meta params] {:hi true}))
      (server/add-async-to-dispatch bounded-executor)))

(server/create-server
  {:server-info info
   :serde serde
   :dispatch custom-dispatch})
```

A plain map dispatch (the pre-2026-07-28 API) is still accepted and used as the
legacy table.

## Dispatch Middleware

Dispatch handlers and dispatch middleware follow a Ring-like pattern with three
arguments:

- `rpc-session`: the shared server (modern) or per-client protocol session atom (legacy).
  To access the same server in either era, use `core/server` on the request returned by `handler.common/exchange`.
- `req-meta`: transport/request metadata (Ring request map + `mcp/request-id` + `mcp/operation`)
- `params`: parsed JSON-RPC method params (wire-shaped)

Wrap a dispatch with `json-rpc/with-middleware` (or pass middleware directly to
`server/make-dispatch`):

```clojure
(require '[org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
         '[org.clojars.roklenarcic.mcp-server.core :as core])

(rpc/with-middleware dispatch [[middleware1]
                               [middleware2 :param1 :param2]])

;; Or apply only to one era (:legacy or :modern):
(rpc/with-middleware dispatch [[modern-only-mw]] :modern)
```

Middleware composes in Reitit order — `middleware1` is outermost:

```clojure
(-> handler
    (middleware2 :param1 :param2)
    (middleware1))
```

Example HTTP credential middleware reading identity attached to the Ring
request map by your authentication middleware:

```clojure
(defn wrap-check-credentials [handler]
  (fn check-credentials [rpc-session req-meta params]
    (if (:user-id req-meta)
      (handler rpc-session req-meta params)
      (core/invalid-params "Wrong access."))))

(def dispatch (server/make-dispatch [[wrap-check-credentials]]))
```

### Customizing Error Handling

Uncaught handler exceptions are caught by `json-rpc/wrap-error`, logged on the
server, and returned as `-32603` (`Internal server error`). `wrap-error`
respects `:expose-error-messages?` on the server context unless its options map
explicitly sets `:expose-message?` for the wrapped handler.

## Advertising Modern MCP Extensions

In the modern era (`2026-07-28`), advertise
[MCP extensions](https://modelcontextprotocol.io/extensions/overview) your
application implements by passing `:extensions` to `server/server-info`:

```clojure
(server/server-info "My Service" "1.0.0"
                    :extensions {"io.example/custom" {:enabled true}})
```

The map is advertised in `server/discover` capabilities. Advertising a
capability does not implement the extension's behavior (combine it with
`server/assoc-method` when the extension defines custom JSON-RPC methods). The
library does not implement the Tasks extension.
