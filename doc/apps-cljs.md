# ClojureScript MCP Apps helpers

The browser helpers live under `src/apps`, separate from the JVM server
sources and JAR. Add `src/apps` to your CLJS build's source paths and install
`@modelcontextprotocol/ext-apps` from npm. Add the Clojars dependency
`funcool/promesa` for async handling. The helpers use the SDK to connect to
the host; they don't implement an MCP transport themselves.

```clojure
(ns player.app
  (:require [org.clojars.roklenarcic.mcp-apps :as apps]
            [promesa.core :as p]))

(defn start! [render!]
  (apps/connect! {:name "Score Player" :version "1.0.0"}
    {:handlers {:tool-result (fn [result]
                               (render! (:structuredContent result)))}}))

(defn refresh! [connection score-id render!]
  (p/let [result (apps/call-server-tool! connection "refresh_score" {:id score-id})]
    (render! (:structuredContent result))))
```

`start!` returns a JavaScript promise of the connection. Keep that connection
for follow-up calls and pass it to `apps/disconnect!` when unmounting or
reloading the UI. The underlying SDK instance is available as `(:app connection)`
for APIs the helpers don't wrap.

`apps/call-server-tool!` returns a promise of a CLJS map. Tool failures resolve
with `:isError true`; transport and JSON-RPC failures reject. Arguments and
results use MCP field names, including namespaced keys under `:_meta`.

To run the CLJS tests from the repository root, use Node.js 20 or later:

```sh
npm ci
npm run test:apps
```

The test build uses `src/apps` and `test-apps`, separate from the JVM `test`
folder. It exercises the SDK handshake and tool calls against an in-memory
host in Node; no browser or external host is required.

For a browser build and a matching stdio server, see the runnable
[Melody Practice example](../examples/README.md#mcp-apps-build-and-open-melody-practice).
