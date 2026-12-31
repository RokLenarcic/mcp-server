# Handlers, Requests & Errors

Tools, prompts, static resources, and completions all use `(fn [request params] ...)`.
The first argument gives you access to the current request. The second is a map
whose contents depend on what the client asked for:

| Handler | `params` example | Simple return value |
|---|---|---|
| [Tool](tools.md) | `{:location "Oslo"}` | `"Sunny"` |
| [Prompt](prompts-and-completions.md) | `{:location "Oslo"}` | `"What should I pack for Oslo?"` |
| [Static resource](resource-lookup.md) | `{:uri "weather://cities"}` | `"Oslo, Bergen"` |
| [Completion](prompts-and-completions.md#completions) | `{:ref {:type "ref/prompt" :name "packing"} :argument {:name "location" :value "Os"}}` | `["Oslo"]` |

Any of these handlers can also return a [`CompletableFuture`](async.md).

Use non-blank strings for names, resource URIs, URI templates, and completion
targets. Both the spec builders and `server/add-*` reject invalid identifiers
and non-callable handlers. `server/prompt-arg` also accepts a keyword and
converts it to a string.

## Application state

Use `:context` for data and dependencies that handlers share. The value is
passed through as-is. Read it with `core/context` inside handlers or
`server/context` outside. For example, count calls to the [Quick Start](../README.md#quick-start)
weather tool:

```clojure
(require '[weather :refer [get-weather location-schema]]
         '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.json.charred :as json]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(defn counted-weather [request args]
  (swap! (core/context request) update :calls inc)
  (get-weather request args))

(def counted-server
  (server/create-server
    {:server-info (server/server-info "Weather" "1.0.0")
     :serde (json/serde {})
     :context (atom {:calls 0})
     :tools [(server/tool "get_current_weather" location-schema counted-weather)]}))

@(server/context counted-server)
;; => {:calls 0} before the first call
```

All clients share this counter. For a separate counter per legacy session,
use `:session-context-fn #(atom {:calls 0})` and `core/session-context`
on `core/SessionScoped` requests. See [state and session scope](session.md) and
the [HTTP walkthroughs](../examples/README.md) to compare the counters.

The **server** owns MCP configuration and registrations. Use
`(core/server request)` inside handlers to access it. Pass it to operations
such as `server/add-tool` and `server/configure!`:

```clojure
;; Return at most 25 entries per page for built-in list operations.
(server/configure! counted-server {:page-size 25})
```

See the [server option reference](../src/main/org/clojars/roklenarcic/mcp_server.clj)
for supported keys and defaults. Pagination is off by default (`:page-size nil`). When another page is
available, the client can send the returned `nextCursor` as `cursor` on the
next call. Custom resource providers [manage their own cursors](resource-lookup.md#custom-dynamic-resource-providers).

## Request context

The `core/Request` interface works across protocol versions.

| Function | What it returns |
|---|---|
| `(core/client-spec request)` | `{:clientInfo ... :capabilities ... :protocolVersion ...}` |
| `(core/protocol-version request)` | The protocol version for this request. |
| `(core/transport-meta request)` | Transport data, including the Ring request and [middleware additions](http.md#authentication) for HTTP. |
| `(core/request-meta request)` | Client-supplied `params._meta` with top-level keys normalized to strings, or `nil`. Use `(core/meta-get m "com.example/trace-id")` for string/keyword lookup. |
| `(core/notification-sender request)` | A [notification function](subscriptions.md#request-scoped-notifications) if a channel is open. |
| `(core/input-responses request)` and `(core/request-state request)` | Answers and state from a [multi-round-trip request](mrtr.md). |

### Progress and cancellation

For long operations, report progress from inside the handler:

```clojure
(core/report-progress request {:progress 50 :total 100 :message "Halfway there"})
```

This returns `false` if the request has no progress token or sender, or if
the server has already recorded cancellation or completion. A `true` return
value does not confirm delivery. Serialization and
[inline writes](async.md#transport-level-async-options) can throw to the caller.
[Try it over HTTP](../examples/README.md#modern-discover-and-call-without-a-session).

`core/cancelled-future` returns a `CompletableFuture` that completes with
the cancellation reason, or `nil` if cancellation tracking is unavailable
(for example, modern HTTP JSON without `:register-cancel`). When cancellation
wins, the transport stops waiting for the result and discards any late reply
or error. It does not cancel the future you returned. Your handler decides
how to stop its work. With bounded dispatch, a running handler keeps its
slot until its result settles.

**On stdio**, the reader can process cancellation while a handler runs by
default. With `:executor nil`, [return a `CompletableFuture` promptly](async.md#cancellation-over-stdio)
so the reader can receive cancellation.

A callback can signal a worker to stop:

```clojure
(defn cancellation-flag [request]
  (let [cancelled? (atom false)]
    (when-let [cancelled (core/cancelled-future request)]
      (.thenAccept cancelled (fn [_reason] (reset! cancelled? true))))
    cancelled?))
```

Create one flag per invocation and check `@cancelled?` between work items.
Callbacks may run on a transport thread; use `.thenAcceptAsync` with
your executor for expensive cleanup.

## Error handling

| Situation | Return | Client sees |
|---|---|---|
| A tool ran but couldn't do the work | `(core/tool-error "No forecast available")` | A tool result with `:isError true` |
| Tool arguments fail validation | `(core/tool-error "Location is required")` | A tool result with `:isError true` |
| The request supplied malformed parameters | `(core/invalid-params "Tool arguments must be an object")` | JSON-RPC `-32602` |
| The URI doesn't exist | `(core/resource-not-found "weather://missing")` | JSON-RPC `-32002` (legacy) or `-32602` (modern) |
| The request is malformed | `(core/invalid-request "Request format not understood")` | JSON-RPC `-32600` |
| The server can't process the request | `(core/internal-error "Service temporarily unavailable")` | JSON-RPC `-32603` |

`invalid-params`, `invalid-request`, and `internal-error` accept an optional
second argument for error data. For an application-specific
code, use `(core/->JSONRPCError -32123 "Application error" {:detail "more info"})`.

The server logs uncaught exceptions using `clojure.tools.logging` and returns
`-32603` without exception details. In a trusted development environment, set
`:expose-error-messages? true` on `server/create-server` to include exception
messages.

## JSON serializers

Add your preferred parser to `:deps`, require the matching namespace under
`org.clojars.roklenarcic.mcp-server` as `json`, and pass `(json/serde {})` as
`:serde` as in the [Quick Start](../README.md#quick-start).

| Parser dependency | Adapter namespace suffix |
|---|---|
| `com.cnuernber/charred` | `json.charred` |
| `cheshire/cheshire` | `json.cheshire` |
| `metosin/jsonista` | `json.jsonista` |
| `org.babashka/json` | `json.babashka` |
| `org.clojure/data.json` | `json.clj-data` |

For a custom adapter, implement `serialize` and `deserialize` from
[`serialization/Serializer`](../src/main/org/clojars/roklenarcic/mcp_server/serialization.clj),
throwing on parse failure. For server `:serde`, deserialize JSON objects into
persistent Clojure maps, with protocol keys such as `"jsonrpc"`, `"method"`,
`"params"`, `"name"`, `"arguments"`, and `"_meta"` as unqualified keywords.
These requirements also apply when configuring a built-in adapter:
`{:key-fn identity}` leaves protocol keys as strings, and Charred's
`{:profile :mutable}` returns Java maps. Neither is suitable for server `:serde`.

The built-in adapters decode simple ASCII identifier keys
(`[A-Za-z_][A-Za-z0-9_-]*`, up to 256 characters)
as keywords. Reverse-DNS metadata keys such as `"com.example/trace-id"`, URLs,
and other non-identifiers stay strings. Qualified keyword and symbol **keys**
encode as `"namespace/name"`. For **values**, `json.clj-data` (including
`json.babashka` backed by data.json) writes only the name: `:order/open`
becomes `"open"`. Use an explicit string such as `"order/open"` when the
namespace matters.

`json.babashka` selects the native adapter for Cheshire, Charred, Jsonista
or data.json when you construct the serializer. Other `babashka.json` providers
such as `com.s-exp/oda` are rejected at construction. `:key-fn` controls decoding (`nil` or
`false` keeps string keys). Use `:encode-key-fn` for writing keys with
Cheshire, Jsonista or data.json. Other options follow the selected adapter.
For `json.clj-data`, a `nil` `:encode-key-fn` uses the default key encoder.

JSON has no numeric representation for `NaN` or infinity. The adapters keep
their providers' defaults: Cheshire and Jsonista write these values as
strings, while Charred and data.json throw. This also applies to ratios
that overflow when converted to doubles.

## Wire extensions

Builders check their options. Add extension fields to the returned maps with
`assoc` or `assoc-in`, using the field names the client expects.

```clojure
(assoc (core/tool-result {:type "vendor/chart" :points [2 3 5]})
       :vendor/revision 1)

(assoc (core/elicitation-input "Pick a seat" seat-schema)
       :method "vendor/pick")
```

Blocks with a custom non-blank string `:type` pass through as supplied.
Use explicit wrappers when a block looks like a result or message:

```clojure
(core/tool-result {:type "vendor/chart" :content [1 2]})
(core/prompt-result {:type "vendor/list" :messages ["x"]})
(core/prompt-result (core/message :user {:type "vendor/card" :role "admin" :content [1 2]}))
```

The server validates standard blocks and checks [MRTR client capabilities](mrtr.md#client-capabilities)
for standard methods. Check support for custom methods in your handler.
`core/input-required` accepts plain request maps, but `mrtr/=>` requires
`InputRequest` records. For a parameterless method, use
`(core/->InputRequest "vendor/pick" nil)` or `(assoc req :params nil)`.
Both omit `params` on the wire. `(dissoc req :params)` turns the record into
a plain map.

## Titles and metadata

Function options use kebab-case (`:output-schema`). Data maps use the MCP
field names (`:outputSchema`), with no case conversion. Result envelopes
accept a `:_meta` map or `nil`. The server preserves map entries, omits
`nil` metadata, and returns `-32603` for other metadata values.

| Spec or result | Helper | `:title` | `:_meta` |
|---|---|---|---|
| Tool definition | `server/tool` | yes | yes |
| Prompt definition | `server/prompt` | yes | yes |
| Resource description or spec | `core/resource-desc`, `server/resource-spec` | yes | yes |
| Resource template | `server/resource-template` | yes | yes |
| Resource link | `core/resource-link` | yes | yes |
| Content blocks and resource items | `core/*-content`, `core/resource` | n/a | yes |
| Result envelopes | `core/tool-result`, `core/tool-error`, `core/prompt-result`, `core/resource-result`, `core/completion-result` | n/a | yes |
