# Custom JSON-RPC Dispatch & Middleware

## Dispatch Table vs. Application Handlers

The server definition (`@server`) holds two registries with different responsibilities:

| Context key | Purpose | Configuration API |
|---|---|---|
| `:dispatch` (`mcp/dispatch`) | Routes JSON-RPC method names to protocol handlers, with separate `:legacy` and `:modern` tables and middleware stacks in a `json-rpc/Dispatch` record | `server/make-dispatch`, `server/assoc-method`, `server/assoc-notification`, `json-rpc/with-middleware`; pass as `:dispatch` to `server/create-server` |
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

Add custom requests with `server/assoc-method`, which automatically applies both
the era-specific middleware (initialization check for legacy; `_meta`
validation and result decoration for modern) and any middleware stack attached
to the dispatch:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server :as server])

(def last-update (atom nil))

(def custom-dispatch
  (-> (server/make-dispatch)
      (server/assoc-method "x/hello" (fn [_ _] {:hi true}))
      (server/assoc-notification "x/updated" (fn [_ params] (reset! last-update params)))))

(server/create-server
  {:server-info info
   :serde serde
   :dispatch custom-dispatch})
```

Return a result map to get automatic modern result decoration. A custom
request handler can instead return a complete JSON-RPC response map with
`:jsonrpc "2.0"` and either `:result` or `:error`. The server sets `:id` to
the incoming request ID and passes the rest through without adding MCP
metadata or cache hints.

Use `server/assoc-notification` for incoming messages without an `id`. The
handler inherits dispatch middleware and may return a `CompletableFuture`, but
its result is never sent as a JSON-RPC response. Legacy sessions must be
initialized. Modern notifications skip request `_meta` validation and result
decoration. Calling a notification method with an `id` returns `-32600`
(`Invalid Request`) without invoking the handler.

Both helpers accept an optional fourth argument, `:legacy` or `:modern`, to
register in only one table. Registering the same name again replaces its
handler and message kind in the selected tables.

The special key `:client-resp` represents replies to legacy server-to-client
requests. Only `server/assoc-notification` accepts it, with the era omitted
or set to `:legacy`. This replaces the built-in handler that completes pending
requests. To observe replies while keeping that behavior, use middleware.

A plain map dispatch (the pre-2026-07-28 API) is still accepted and used as the
legacy table.

## Cache hints for built-in methods

Pass `:cache-by-method` in the second argument to `server/make-dispatch` to
set client cache hints independently for each modern method. Use `[]` for the
first argument if you don't need middleware.

```clojure
(server/make-dispatch
  []
  {:cache-by-method
   {"server/discover" {:ttl-ms 60000 :scope "public"}
    "tools/list"      {:ttl-ms 5000 :scope "private"}}})
```

In this example, clients can reuse discovery results for one minute and keep
tool listings in a private cache for five seconds. Use `"public"` only for
results that can be shared across users. The other cacheable methods
(`prompts/list`, `resources/list`, `resources/templates/list`, and
`resources/read`) retain the defaults: `:ttl-ms 0` and `:scope "private"`.
The server adds these hints to completed results; it doesn't store responses.

Resource handlers and providers can override either field on the result.
For example, a `resources/read` handler can return
`{:contents ["live data"] :ttlMs 0 :cacheScope "private"}`. Use the wire
keys `:ttlMs` and `:cacheScope` on the result, outside `:contents`. An omitted
or `nil` field uses the configured default. Legacy resource responses omit
both fields.

## Dispatch Middleware

By default, [scheduling](async.md#fair-scheduling-across-clients)
happens before the entire middleware stack. Middleware runs on the same thread
as the handler it calls. Control messages, including cancellations, client
replies, initialization acknowledgments, progress and roots changes, still
run inline. Keep their middleware lightweight.

Dispatch handlers and middleware take **`[request params]`**. `params` is the
wire-shaped JSON-RPC input. The dispatch request is associative and provides:

- `:server` — the shared server in either protocol era.
- `:method`, `:item-type`, `:id` — method, message kind and request ID (`nil`
  for notifications).
- `:transport-meta` — transport metadata, including `mcp/operation` and, on
  requests, `mcp/request-id`.

Pass the request along with `assoc` or `update` so downstream handlers keep
the same lifecycle. Use your own namespaced keys for middleware data. The
concrete record type and other library fields are internal.

Tool, prompt, completion and resource handlers receive a `core/Request` view.
To pass a value to them, put it in `:transport-meta`, for example
`(handler (assoc-in request [:transport-meta ::tenant] tenant) params)`.
In a dispatch handler or middleware, call
`(org.clojars.roklenarcic.mcp-server.handler.common/exchange request params)`
to get that same public interface, including legacy capabilities when applicable.

Dispatch middleware also sees legacy client replies to server requests such
as `sampling/createMessage`, `elicitation/create`, and `roots/list`. These
replies have no wire method. Their `mcp/operation` is `{:method :client-resp}`
and `params` contains `:id` and either `:result` or `:error`. Guard string
operations on method names, for example:

```clojure
(defn extension-method? [{:keys [method]}]
  (and (string? method) (re-find #"^x/" method)))
```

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
  (fn check-credentials [request params]
    (if (get-in request [:transport-meta :user-id])
      (handler request params)
      (core/invalid-params "Wrong access."))))

(def dispatch (server/make-dispatch [[wrap-check-credentials]]))
```

### Customizing Error Handling

Dispatch automatically catches exceptions thrown by handlers or middleware
and failures of returned `CompletableFuture`s. It logs the cause and returns
`-32603` (`Internal server error`) for requests. Notifications, client replies
and cancelled requests receive no response. Set `:expose-error-messages?` on
the server to include exception messages in error responses. This also
includes the parser's exception message in `error.data` for JSON parse errors.

Deeply nested data can parse successfully but exhaust the stack during schema
validation or response encoding. A `StackOverflowError` during parsing returns
`-32700` (`Parse error`); during dispatch or response encoding it returns
`-32603` with the request ID. This includes failed futures. Other JVM `Error`s
propagate.

`json-rpc/wrap-error` is optional middleware. For example, `[rpc/wrap-error
:warn {:expose-message? false}]` logs exceptions from the wrapped handler at
`:warn` and hides their messages regardless of the server setting. Both
dispatch and `wrap-error` log failures after cancellation at `:debug`.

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
