# MCP Apps with Clojure and ClojureScript

An MCP App pairs a server tool with an HTML UI. The host calls the tool,
loads the linked `ui://` resource into an iframe, and passes the result
to the UI. The UI can then call more tools through the host.

Try [Melody Practice](../examples/README.md#mcp-apps-build-and-open-melody-practice)
for a working [Clojure server](../examples/example/apps.clj) and
[ClojureScript UI](../examples/apps/melody/src/example/melody_ui.cljs).

## Register the UI on the server

Use the **server** library for this part. In the [Quick Start](../README.md#try-it-at-the-repl)
REPL, register the HTML resource and link a tool to it with `apps/meta`.
This small example uses the browser's built-in disclosure control, so it
needs no frontend build:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.apps :as apps])

(def cities-uri "ui://weather/cities.html")
(def cities-html
  "<details><summary>Available cities</summary>Bergen, Oslo, Paris</details>")

(server/add-resource srv
  (server/resource-spec cities-uri "cities-ui"
                        (fn [_ _] (apps/html-resource cities-uri cities-html))
                        :mime-type apps/html-mime-type))

(server/add-tool srv
  (server/tool "show_cities" (server/obj-schema nil {} [])
               (fn [_ _] "Available cities: Bergen, Oslo, Paris")
               :description "Show cities with a forecast"
               :_meta (apps/meta cities-uri)))
```

Calling `show_cities` gives hosts without Apps support a text result.
Use `(apps/client-supports-apps? request)` when a fallback needs different
behavior. `apps/html-resource` also accepts CSP domain options
(`:connect-domains`, `:resource-domains`, `:frame-domains`, `:base-uri-domains`)
as well as `:permissions`, `:domain`, and `:prefers-border`.

For follow-up tools intended only for the UI, use `:_meta apps/app-only-meta`.
This is a visibility hint for the host, not server authorization.
If the tool also opens a UI, use
`:_meta (merge-with merge (apps/meta cities-uri) apps/app-only-meta)`.
Both helpers set `:ui`, so a plain `merge` would drop `:resourceUri`.

## Connect from ClojureScript

Use the **browser** library when your UI needs the opening tool's result
or wants to call other tools. The `apps` alias below refers to the browser
namespace in your ClojureScript project.

The browser helpers are packaged as `org.clojars.roklenarcic/mcp-apps`, a
ClojureScript source JAR with no Maven dependencies. It includes the shared
tool, content, and schema namespaces (`mcp-tools`, `mcp-content`, `mcp-schema`)
without bringing the JVM server or `tools.analyzer.jvm` onto the CLJS build
classpath.

Use **ClojureScript 1.12.145+** or **Shadow CLJS 3.6.0+** to compile `mcp-apps`.
The browser helpers use native `^:async` functions and `await`.

Add the Apps artifact to your CLJS project's `deps.edn`:

```clojure
{:deps {org.clojars.roklenarcic/mcp-apps {:mvn/version "1.0.107-beta1"}}}
```

When working from this checkout instead, add `src/apps` and `src/shared` to
the CLJS build's source paths, as in the [Melody build](../examples/apps/melody/shadow-cljs.edn).

The JAR declares the JavaScript SDK in `deps.cljs` for ClojureScript builds
that install `:npm-deps`. With Shadow CLJS or an app that manages its own npm
dependencies, install it in the app project:

```sh
npm install @modelcontextprotocol/ext-apps@2.0.4
```

Use the same release version if `mcp-apps` and `mcp-server` are on the same
classpath, since both contain the shared namespaces. The helpers return
native JavaScript promises and do not require
Promesa or a validator package. Those dependencies belong to the Melody example.

```clojure
(ns player.app
  (:require [org.clojars.roklenarcic.mcp-apps :as apps]))

(defn start! [render!]
  (let [app (apps/connect! {:name "Score Player" :version "1.0.0"})]
    (-> (apps/initial-tool-result app)
        (.then (fn [{:keys [stage output]}]
                 (when (= :completed stage)
                   (render! (:structuredContent output)))))
        (.catch (fn [error] (js/console.error error))))
    app))

(defn refresh! [app score-id render!]
  (.then (apps/call-server-tool! app "refresh_score" {:id score-id})
         (fn [result] (render! (:structuredContent result)))))
```

## Connection Lifecycle & Snapshots

`apps/connect!` starts the handshake over the default iframe
`PostMessageTransport` (or a custom `:transport`) and immediately returns a
derefable handle:

- **`@app`** — current lifecycle snapshot.
- **`(:app app)`** — the underlying JavaScript SDK `App` instance, available
  immediately before the handshake finishes. Call host-bound SDK methods only
  while `:connected?` is `true`.
- **`(:connection-promise app)`** — JS promise resolving to `app` once the
  handshake completes, or rejecting if it fails or the app disconnects first.

Pass `apps/connect!` an info map with non-blank strings for `:name` and
`:version`. It throws synchronously for invalid app info, unknown top-level
options, or invalid option types. `:capabilities` and `:sdk-options` are maps
using the SDK's field names. Optional settings may be `nil`.
Outside an iframe, supply a custom `:transport`. Otherwise the connection
enters `:disconnected` with an `:error` without sending `ui/initialize`.

Pass `:on-state-change (fn [before after] ...)` to observe every snapshot
transition. An app moves strictly forward through one linear lifecycle:

| `:stage` | `:connected?` | What's available |
| --- | --- | --- |
| `:connecting` | `false` | Initial state; `:context`, `:host-capabilities`, and `:input` are `nil`. |
| `:waiting-for-input` | `true` | Handshake complete; `:context`, `:host-capabilities`, and the latest `:input` preview (if any). Previews replace one another. |
| `:inputs-finalized` | `true` | `:input` contains the exact arguments (`{}` for no arguments), and `:input-final?` is `true`. |
| `:completed` | `true` | `:output` contains the full MCP tool result, including tool errors. |
| `:cancelled` | `true` | Whatever `:input` was available and the host's `:reason`, if provided. |
| `:disconnecting` | `false` | Cleanup is in progress. No new tool handlers run. `:error` holds the handshake failure, or `nil` for a normal close. |
| `:disconnected` | `false` | Cleanup has finished. Previously published data and `:error` are retained. |

Any active stage can enter `:disconnecting` once, followed by `:disconnected`.
Each transition updates `@app` before calling `:on-state-change`. The connection
and opening-tool promises settle before their corresponding callbacks.
Promise continuations run later, so `@app` can already be
at a newer stage. For example, disconnecting from the `:waiting-for-input`
callback leaves `:connection-promise` fulfilled and rejects the pending
`apps/initial-tool-result` with `AbortError`.

Early tool and host-context notifications that arrive before the handshake
finishes are buffered, so `@app`, `:on-state-change`, and
`apps/initial-tool-result` only see tool inputs and results once `:context` and
`:host-capabilities` are populated. Cancellation before final input skips
`:inputs-finalized`. Completion requires the final `tool-input` notification;
raw `:handlers` remain available if a host omits it.

`apps/initial-tool-result` resolves once to the `:completed` or `:cancelled`
snapshot, rejects with the handshake error if the handshake fails, or rejects
with `AbortError` if `apps/disconnect!` is called first. Later
`host-context-changed` notifications keep updating `:context` in `@app` without
changing the resolved promise. Disconnecting after completion or cancellation
also preserves that original outcome.

`:host-capabilities` is a keyword-keyed map of features the host advertised
(such as `:serverTools` or `:openLinks`), or `{}` if the host advertised none.
It is separate from the `:capabilities` option passed to `connect!`, which
describes what the app itself supports.

### Calling Server Tools, Teardown & Disconnecting

- **`apps/call-server-tool!`** takes the handle returned by `apps/connect!`, a
  non-blank tool name string, and an optional arguments map. Invalid calls
  reject before waiting for the handshake. Valid calls wait for the handshake
  if needed and resolve to a keyword-keyed CLJS map. Tool
  failures resolve with `:isError true`; transport and JSON-RPC failures reject.
  Calls reject with the handshake error if connecting fails, or with
  `AbortError` after `apps/disconnect!`. Arguments and results use MCP wire
  field names, including namespaced keys (e.g. `:example.org/id` encodes as
  `"example.org/id"`).
- **`:on-teardown`** registers `app.onteardown` before connecting so you can
  clean up resources (such as an `AudioContext` or timers) when the host sends
  `ui/resource-teardown` before unmounting the iframe. Return a CLJS map (or
  `nil` for `{}`) or a JS promise of one.
- **`:handlers`** installs raw event callbacks (`:tool-input`,
  `:tool-input-partial`, `:tool-result`, `:tool-cancelled`,
  `:host-context-changed`) before connecting; they see events as they arrive.
- **`apps/disconnect!`** immediately enters `:disconnecting`, aborts pending
  requests, removes listeners, and stops the auto-resize `ResizeObserver`.
  Cleanup waits for any pending handshake to settle and closes the transport
  if still attached. Repeated calls return the same promise. It settles after
  `@app` reaches `:disconnected` and rejects if cleanup failed, even when the
  host initiated the close.

## Sending messages and updating model context

After the handshake, check `(:host-capabilities @app)` for `:message` and
`:updateModelContext`. Each lists the content types the host supports, such
as `:text`, `:image`, or `:structuredContent`.

Use **`apps/send-message!`** (`ui/message`) to send a user message to the
conversation. The host may start a model turn. Pass a string, a content block,
or a non-empty collection of either. The helper supplies the `"user"` role.

```clojure
(require '[org.clojars.roklenarcic.mcp-content :as content])

(apps/send-message! app "Rewrite the selected paragraph.")
(apps/send-message! app ["Describe this chart."
                         (content/image-content png-bytes "image/png")])
```

Use **`apps/update-model-context!`** (`ui/update-model-context`) to share app
state for the next turn without starting one. Each update **replaces** the
previous context from this app. Supply `:content`, a `:structuredContent` map,
or both. This is separate from `(:context @app)`, which the host sends to the UI.

When a message depends on an update, wait for the host to acknowledge it first:

```clojure
(defn ^:async rewrite-selection! [app paragraph-id text]
  (await (apps/update-model-context! app
           {:content [(content/text-content text)]
            :structuredContent {:paragraphId paragraph-id}}))
  (let [result (await (apps/send-message! app "Rewrite the selected paragraph."))]
    (when (:isError result)
      (js/console.warn "The host could not deliver the message."))))
```

Both helpers follow `apps/call-server-tool!`: they wait for the handshake,
resolve to keyword-keyed maps, and reject on request errors or disconnection.
Message delivery failures can also resolve with `:isError true`.

## Tools provided by the app

Pass a sequential collection of tool specs as `:tools` to `apps/connect!`.
This lets the host discover and call tools that run in the iframe rather
than on the MCP server:

```clojure
(require '[org.clojars.roklenarcic.mcp-tools :as tools]
         '[org.clojars.roklenarcic.mcp-content :as content])

(def greet-tool
  (tools/tool "greet"
              (tools/obj-schema nil {:name (tools/str-schema nil nil)} ["name"])
              (fn [_ {:keys [name]}]
                (content/tool-result (str "Hello, " name "!")))
              :description "Greet someone by name"))

(apps/connect! {:name "Greeting App" :version "1.0.0"}
               {:tools [greet-tool]})
```

The `mcp-tools` and `mcp-content` builders work on both JVM and CLJS; the JVM
`server/tool` and `core/*` helpers alias them. You can also supply plain tool
maps with required keys `:name` and `:handler` and optional keys `:description`,
`:inputSchema`, `:title`, `:outputSchema`, `:annotations`, and `:_meta`.
If a plain app tool map omits `:inputSchema`, the app supplies
`{:type "object" :properties {}}`. An explicit schema, including the second
argument to `tools/tool`, must be a map. As with [server tools](tools.md#tool-schemas),
a missing root type defaults to `"object"` and other explicit types are rejected.
App and WebMCP registration use the same normalized schema.

The handler receives a request map with `:app` (the SDK instance), `:signal`
(an `AbortSignal` when supplied by the SDK, otherwise `nil`), and
`:sdk-context` (the original SDK request context),
followed by an arguments map (`{}` for no arguments). Return an MCP tool result
map or a native JS promise of one. App-provided tool calls do not affect the
opening-tool snapshot. The host decides whether to expose app tools to the
model.

In CLJS, `content/image-content`, `content/audio-content`, and
`content/resource` encode `js/Uint8Array` payloads as base64 immediately.
For example, `(content/tool-result (content/resource bytes "image/png" "file:///chart.png"))`
returns an embedded resource with a base64 `:blob`. If you already have a
base64 string, pass it as `{:blob encoded}` to `content/resource`; a bare
string creates a text resource.

Schemas are advertised as plain JSON Schema. **By default no schema
validation runs**, and no validator dependency or import is needed. To check
inputs, require `org.clojars.roklenarcic.mcp-schema` and pass an
implementation of its `SchemaValidator` protocol as `:params-validator`:

```clojure
(require '[org.clojars.roklenarcic.mcp-schema :as schema])

(def greet-validator
  (reify schema/SchemaValidator
    (-prepare [_ input-schema] input-schema)
    (-validate [_ _prepared-schema {:keys [name]}]
      (when-not (string? name)
        ["name must be a string"]))))

(apps/connect! {:name "Greeting App" :version "1.0.0"}
               {:tools [greet-tool] :params-validator greet-validator})
```

On the first call to each tool, the app invokes `-prepare` with the tool's
input schema as a CLJS map. On every call, `-validate` receives the same
prepared value and the current arguments map. Return `nil` on success or a
sequence of error strings to reject the request before the handler runs.
The validator doesn't change the arguments, and output
schemas are advertised but not checked. Melody demonstrates a general adapter
with [cfworker](../examples/apps/melody/src/example/cfworker_schema.cljs)
and an npm dependency scoped to the example.

### WebMCP

Set `:webmcp? true` to also expose the view's `:tools` to a WebMCP agent.
For example, [ChatGPT Desktop](https://github.com/openai/mcp-extensions/blob/main/docs/spec.md#webmcp)
can discover these tools in an expanded MCP App.

For most MCP Apps, use `:webmcp-ancestor-origins ["*"]`. Hosts may embed
your app through sandbox frames whose origins you don't know in advance.
`["*"]` allows browser agents to discover your tools under any embedding
origin. Using `greet-tool` from above:

```clojure
(apps/connect! {:name "Greeting App" :version "1.0.0"}
               {:tools [greet-tool]
                :webmcp? true
                :webmcp-ancestor-origins ["*"]})
```

`:webmcp?` defaults to `false` and needs no extra npm dependencies. After the
MCP Apps handshake, the library checks for `window.toolManager.registerTool`
([WebMCP draft](https://webmachinelearning.github.io/webmcp/)), then
`document.modelContext.registerTool`. It uses the first available API, or
skips WebMCP if neither exists. Registration failures log a warning per tool
and don't interrupt native MCP Apps calls. Disconnecting unregisters the tools.

With `window.toolManager`, the default `:webmcp-ancestor-origins` is `[]`
(same-origin ancestors only). Tools in a cross-origin iframe can register
successfully but remain invisible to the browser agent. Even with `["*"]`,
the host must delegate `tool-composition` to the iframe, for example with
`allow="tool-composition"`.

To restrict [cross-origin discovery](https://webmachinelearning.github.io/webmcp/#browser-agent-exposure)
to known hosts, replace `["*"]` with the origins of **all** trusted
cross-origin ancestors, including intermediate frames:

```clojure
{:tools [greet-tool]
 :webmcp? true
 :webmcp-ancestor-origins ["https://host.example" "https://sandbox.example"]}
```

The library passes this list as `composedUnderAncestorOrigins` only to
`window.toolManager`. It controls browser agent discovery, not which
other pages can call your tools directly.

Both paths share argument conversion, the prepared `:params-validator` schema,
and the handler. For WebMCP calls, `:sdk-context` is `nil` and `:signal` is
the invocation's `AbortSignal` when supplied. Return the usual MCP tool result:

- `:isError true` rejects the call with the first non-blank text block or `"Tool failed"`.
- Otherwise, `:structuredContent` becomes the return value when present.
- A single text block becomes a string. Other content becomes an array of blocks.

WebMCP omits `_meta` on the tool result, content blocks, and embedded resource
contents. It preserves application data, including any `_meta` fields inside
`:structuredContent` or extension payloads.

Give each tool a description (defaults to its title or name). The newer
`toolManager` API requires an output schema; it gets `{}` if the tool omits
`:outputSchema`.

## Testing

To run the CLJS tests from the repository root, use Node.js 20 or later:

```sh
npm ci
npm run test:apps
```

The test build uses `src/apps`, `src/shared`, and `test-apps`, separate from the
JVM `test` folder. It exercises the SDK handshake, tool calls, opening-tool
buffering, failure cleanup, and teardown against an in-memory host in Node; no
browser or external host is required.
