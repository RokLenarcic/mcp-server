# ClojureScript MCP Apps helpers

The browser helpers are packaged as `org.clojars.roklenarcic/mcp-apps`, a
ClojureScript source JAR with no Maven dependencies. It includes the shared
tool builders but does not bring the JVM server or `tools.analyzer.jvm` onto
the CLJS build classpath.

Add the Apps artifact to your CLJS project's `deps.edn` (replace `VERSION`
with a release version):

```clojure
{:deps {org.clojars.roklenarcic/mcp-apps {:mvn/version "VERSION"}}}
```

The JAR declares the JavaScript SDK in `deps.cljs` for ClojureScript builds
that install `:npm-deps`. With Shadow CLJS or an app that manages its own npm
dependencies, install it in the app project:

```sh
npm install @modelcontextprotocol/ext-apps@2.0.4
```

Use the same release version if `mcp-apps` and `mcp-server` are on the same
classpath, since both contain the shared tool builders. For a build from a
checkout instead of the JAR, add `src/apps` and `src/shared` to your CLJS
source paths. The helpers return native JavaScript promises and do not require
Promesa or a validator package. Those dependencies belong to the Melody example.

```clojure
(ns player.app
  (:require [org.clojars.roklenarcic.mcp-apps :as apps]))

(defn start! [render!]
  (let [app (apps/start-page-app! {:name "Score Player" :version "1.0.0"})]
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

`start!` returns one app object for the page's lifetime. The library disconnects on
`pagehide` and starts a fresh handshake with the same host if the browser
restores the page from its back/forward cache. Tool calls on the handle wait for
the current handshake. Calls made while the page is suspended, or interrupted
by a disconnect, reject with `AbortError`; they aren't retried. Pass the handle
to `apps/disconnect!` if you unmount the UI without leaving the page. That also
removes the page listeners and prevents future reconnects.

Use `(:app app)` to access the underlying JavaScript SDK `App` for methods the
wrapper doesn't expose. It's available immediately, before the handshake
finishes, and is the same instance after a reconnect. Call SDK methods that
require a connection only once connected. Let the page wrapper manage the
connection rather than calling `.connect` or `.close` on the SDK instance.

Dereference the app (`@app`) for its current snapshot, or pass
`:on-state-change (fn [before after] ...)` to get the snapshots for each change.
The opening tool goes through these stages:

| `:stage` | What's available |
| --- | --- |
| `:connecting` | Initial state; `:context`, `:host-capabilities`, and `:input` are `nil`. |
| `:waiting-for-input` | Initial host `:context`, `:host-capabilities`, and the latest input preview, if any. Previews replace one another. |
| `:inputs-finalized` | `:input` contains the exact arguments (`{}` for no arguments), and `:input-final?` is `true`. |
| `:completed` | `:output` contains the full MCP tool result, including tool errors. |
| `:cancelled` | Whatever input was available and the host's `:reason`, if provided. |

Early events are buffered for snapshots, so callbacks still see each reached
stage in order. Cancellation before final input skips `:inputs-finalized`.
Completion requires the final input notification; the library doesn't infer
empty arguments from a result alone. Raw handlers remain available if a host
omits the final input event.
`initial-tool-result` resolves once to the terminal snapshot, or rejects with
`AbortError` if you permanently disconnect first. Reconnecting doesn't replay
the opening stages or change the promise's result. The live `:context` can
still change afterward.

`:host-capabilities` is a keyword-keyed map of features the host advertised,
such as `:serverTools` or `:openLinks`. It's `{}` if the host advertises none.
Like `:context`, it retains its last known value while suspended and is replaced
on a successful reconnect. It's separate from the `:capabilities` option,
which describes what the app itself supports.

Raw `:handlers` still see events as they arrive, even during the handshake.
Use the optional `:on-connection-state` callback for transport status
(`:connecting`, `:connected`, `:suspended`, or `:failed` with `:error`).

For manual lifecycle control or a custom transport, use `apps/start-connection!`.
Its handle has a `:connection-promise` and can be passed to `apps/disconnect!`
even during setup. `apps/connect!` is shorthand for getting just that promise.
Pass the resolved connection to `apps/call-server-tool!` or `apps/disconnect!`.
The underlying SDK instance is available as `(:app connection)`.

`apps/call-server-tool!` returns a promise of a CLJS map. Tool failures resolve
with `:isError true`; transport and JSON-RPC failures reject. Arguments and
results use MCP field names, including namespaced keys under `:_meta`.

## Tools provided by the app

Pass `:tools` to `start-page-app!` (or `start-connection!`) to let the host
discover and call tools that run in the iframe, not on the MCP server:

```clojure
(require '[org.clojars.roklenarcic.mcp-tools :as tools])

(def greet-tool
  (tools/tool "greet"
              (tools/obj-schema nil {:name (tools/str-schema nil nil)} ["name"])
              (fn [_ {:keys [name]}]
                {:content [{:type "text" :text (str "Hello, " name "!")}]})
              :description "Greet someone by name"))

(apps/start-page-app! {:name "Greeting App" :version "1.0.0"}
                      {:tools [greet-tool]})
```

The `mcp-tools` and `mcp-content` builders work on both JVM and CLJS; the
existing JVM `server/tool` and `core/*` helpers alias them. You can also supply
plain wire maps directly.
Use the same descriptor keys as on the server: `:name`, `:description`,
`:inputSchema`, and optionally `:title`, `:outputSchema`, `:annotations`, and
`:_meta`. The handler receives a request map with `:app` (the SDK instance),
`:signal` (an `AbortSignal`), and `:sdk-context` (the original SDK request
context), followed by an arguments map (`{}` for no arguments). Return an MCP
tool result map or a native JS promise of one. The SDK registers the tools
before the handshake and keeps them across reconnects; these calls do not
affect the opening-tool snapshot. The host decides whether to expose app
tools to the model.

Schemas are advertised as plain JSON Schema. **By default no schema
validation runs**, and no validator dependency or import is needed. To check
inputs, require `org.clojars.roklenarcic.mcp-apps.schema` and pass an
implementation of its `SchemaValidator` protocol as `:params-validator`:

```clojure
(require '[org.clojars.roklenarcic.mcp-apps.schema :as schema])

(def greet-validator
  (reify schema/SchemaValidator
    (-validate [_ _input-schema {:keys [name]}]
      (when-not (string? name)
        ["name must be a string"]))))

(apps/start-page-app! {:name "Greeting App" :version "1.0.0"}
                      {:tools [greet-tool] :params-validator greet-validator})
```

`-validate` takes the tool's input schema and arguments as CLJS maps. Return
`nil` on success or a sequence of error strings to reject the request before
the handler runs. The validator doesn't change the arguments, and output
schemas are advertised but not checked. The example validator is specific to
`greet`; a general implementation can delegate to the app's chosen validator.
Melody demonstrates this with a [cfworker adapter](../examples/apps/melody/src/example/cfworker_schema.cljs)
and an npm dependency scoped to the example.

## Testing

To run the CLJS tests from the repository root, use Node.js 20 or later:

```sh
npm ci
npm run test:apps
```

The test build uses `src/apps`, `src/shared`, and `test-apps`, separate from the
JVM `test` folder. It exercises the SDK handshake, tool calls, and simulated page
lifecycle events against an in-memory host in Node; no browser or external host
is required.

For a browser build and a matching stdio server, see the runnable
[Melody Practice example](../examples/README.md#mcp-apps-build-and-open-melody-practice).
