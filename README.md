# MCP Server

Build [Model Context Protocol](https://modelcontextprotocol.io/) servers with ordinary Clojure functions and plain data. Simple enough for a 20-line local `stdio` tool; hardened like a multi-tenant network service when exposed over HTTP or WebSocket.

- **[Plain data, zero lock-in](doc/handlers.md)** — handlers are `(fn [request params] ...)` returning strings or plain Clojure maps. Bring your own [JSON parser](doc/handlers.md#json-serializers), [JSON Schema validator](doc/tools.md#tool-parameter-validation), and Ring server—stdio needs no HTTP dependencies.
- **[Hardened against misbehaving clients](#multi-tenant--dos-isolation)** — bounded single-flight mailboxes, coalesced subscription updates, a bounded cache for JSON keys, and byte, queue, and session limits help isolate clients from one another.
- **[Sequential multi-step workflows](#ask-the-user-for-input)** — pause inside `let`, `if`, `case`, and `loop`/`recur` with `mrtr/=>` to ask for user input and resume across stateless HTTP retries, with optional [encrypted/signed tokens](doc/mrtr.md#serialized-tokens--multiple-servers) that hold zero state in server RAM.
- **[Fast startup & live REPL updates](doc/lazy-handlers.md)** — defer loading handlers until first use or an explicit `server/warmup!` call, or build a [GraalVM native binary](examples/README.md#building-weather-as-a-graalvm-native-binary). Add or remove tools live at the REPL with automatic `list_changed` notifications.
- **[Concurrent handlers by default](doc/async.md)** — return plain values or a `CompletableFuture`. The server uses virtual threads on Java 21+ and bounded pools on older JVMs. Supply your own executors or opt into inline execution.
- **[Dual-era protocol compatibility](doc/legacy.md)** — serve stateless `2026-07-28` and session-based `2025-11-25` / `2025-06-18` clients side by side on the same stdio, Streamable HTTP, or [WebSocket (beta)](doc/websocket.md) endpoint.
- **[Full-stack ClojureScript MCP Apps](#mcp-apps)** — pair server tools with interactive browser UIs using the zero-JVM-dependency [`mcp-apps`](doc/apps-cljs.md) ClojureScript library and shared `.cljc` specs.
- **[WebMCP support](doc/apps-cljs.md#webmcp)** — let browser agents discover and call tools in your MCP App using the same ClojureScript handlers and schemas.

[![mcp-server on Clojars](https://img.shields.io/clojars/v/org.clojars.roklenarcic/mcp-server.svg?label=mcp-server)](https://clojars.org/org.clojars.roklenarcic/mcp-server)
[![mcp-apps on Clojars](https://img.shields.io/clojars/v/org.clojars.roklenarcic/mcp-apps.svg?label=mcp-apps)](https://clojars.org/org.clojars.roklenarcic/mcp-apps)

**1.0.107-beta1** requires Clojure 1.12+ and Java 15+.
The [MCP Apps browser library](doc/apps-cljs.md#connect-from-clojurescript) requires ClojureScript 1.12.145+ or Shadow CLJS 3.6.0+.

[Release notes](CHANGELOG.md) · [Upgrading to 1.0](doc/version-migration.md) · [0.3.61 documentation](https://github.com/RokLenarcic/mcp-server/tree/v0.3.61#readme)

## Table of Contents

- [Quick Start](#quick-start) · [Try it at the REPL](#try-it-at-the-repl)
- [Transports](#transports) · [Run over HTTP](#streamable-http) · [Multi-tenant & DoS isolation](#multi-tenant--dos-isolation)
- [Building Your Server](#building-your-server) · [Tools](#tools) · [Prompts](#prompts) · [Resources & Completions](#resources--completions)
- [Interactive Features](#interactive-features) · [Ask the user for input](#ask-the-user-for-input) · [MCP Apps](#mcp-apps)
- [Runnable Examples](#runnable-examples)
- [Guides](#guides)
- [License](#license)

## Quick Start

Build a local server with one tool, `get_current_weather`. It returns a mock
forecast so you can try it without an API key.

Already in the repository? Run `clojure -X:examples :tool weather` from the
root to try the [bundled example](examples/README.md#weather-over-stdio).
To build your own, follow the steps below.

### 1. Add the dependencies

Create a `weather-demo` directory and save this as `weather-demo/deps.edn`.
This example uses Charred as the [JSON parser](doc/handlers.md#json-serializers).

```clojure
{:deps {org.clojure/clojure {:mvn/version "1.12.5"}
        org.clojars.roklenarcic/mcp-server {:mvn/version "1.0.107-beta1"}
        com.cnuernber/charred {:mvn/version "1.044"}}}
```

### 2. Define the tool and start the server

Save this as `weather-demo/src/weather.clj`:

```clojure
(ns weather
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(defn get-weather [_request {:keys [location]}]
  (str location ": sunny, 18°C"))

(def location-schema
  (server/obj-schema nil {:location (server/str-schema "City" nil)} ["location"]))

(def weather-tool
  (server/tool "get_current_weather" location-schema get-weather
               :description "Get a mock forecast for a city"))

(def srv
  (server/create-server
    {:server-info (server/server-info "Weather" "1.0.0")
     :serde (json/serde {})
     :tools [weather-tool]}))

(defn -main [& _]
  (server/start-server-on-streams srv System/in System/out))
```

`server/tool` pairs a function with a name and a schema that tells clients
what arguments to send. `server/create-server` registers the tool. `-main`
connects the server to standard input and output.

**[Server-side schema validation](doc/tools.md#tool-parameter-validation) is
opt-in.** The built-in validators support JSON Schema Draft 2020-12 only.
We recommend **NetworkNT** on Java 17+ or **Harrel** if you want to avoid
a Jackson dependency.

### 3. Connect a client

Run `clojure -M -m weather` from `weather-demo` with the Clojure CLI.
The server waits for messages on stdin. A quiet terminal is normal.
Stop it with Ctrl-C, then let your MCP client launch the same command
with `weather-demo` as its working directory.

For clients that use `mcpServers`, the entry looks like this:

```json
{
  "mcpServers": {
    "weather": {
      "command": "clojure",
      "args": ["-M", "-m", "weather"]
    }
  }
}
```

Call `get_current_weather` with `{"location":"Oslo"}`. The tool should
return **`Oslo: sunny, 18°C`**. You can also [send a request from a shell](examples/README.md#weather-over-stdio).

### Try it at the REPL

Run `clj` in `weather-demo`. Loading the namespace creates the server
without starting the stdio loop. Call the handler like any other function:

```clojure
(require '[weather :refer [srv get-weather location-schema]]
         '[org.clojars.roklenarcic.mcp-server.server :as server]
         '[org.clojars.roklenarcic.mcp-server.core :as core])

(get-weather nil {:location "Oslo"})
;; => "Oslo: sunny, 18°C"
```

All application handlers take `[request params]` and return plain values or maps—no server harness or mocks needed to unit-test them. Use `core` for [request data, progress, cancellation, and errors](doc/handlers.md), and `server` (`add-tool`, `remove-tool`, `configure!`) to mutate a running server live and automatically push `list_changed` notifications to connected clients.

## Transports

Use **stdio** when a local client launches your server. Keep stdout for MCP
messages and send logs to stderr. The server stops reading when the client
closes stdin. If startup is slow, [defer loading expensive handlers](doc/lazy-handlers.md)
or [build a native executable](examples/README.md#building-weather-as-a-graalvm-native-binary).

Need to [cancel a running stdio tool](doc/async.md#cancellation-over-stdio)?
The reader stays free by default. Check `core/cancelled-future` between
work items or use it to stop a pending operation.

Use **Streamable HTTP** for a running service. If you control both ends,
there's also a custom [WebSocket transport (beta)](doc/websocket.md).
All three accept `2026-07-28`, `2025-11-25`, and `2025-06-18` clients by
default. [Choose which versions to support](doc/legacy.md#configuring-supported-versions).

Timeouts and other durations use **whole seconds** unless the option name
specifies another unit. For example, `:timeout 30` means 30 seconds, while
`:cleanup-interval-ms 500` means half a second.

### Streamable HTTP

With Ring on the classpath, wrap the same `srv` in a Ring handler.
To try it locally, add `ring/ring-jetty-adapter {:mvn/version "1.15.6"}`
to `:deps` (Java 17+), restart the REPL and run:

```clojure
(require '[weather :refer [srv]]
         '[org.clojars.roklenarcic.mcp-server.server.http :as http]
         '[ring.adapter.jetty :as jetty])

(def handler
  (http/ring-handler srv {:allowed-hosts ["127.0.0.1" "localhost"]
                          :allowed-origins []}))

(def http-server
  (jetty/run-jetty handler {:host "127.0.0.1" :port 5557 :join? false}))
```

Connect a client to `http://127.0.0.1:5557/` or [try the curl request](doc/http.md#run-the-weather-server-over-http).
Stop Jetty with `(.stop http-server)`.

The example accepts local hostnames and rejects requests with an `Origin`
header. By default, `ring-handler` checks neither. See [mounting in an existing
Ring app](doc/http.md#mount-in-an-existing-ring-app), [host and origin checks](doc/http.md#host-and-origin-checks),
and [authentication](doc/http.md#authentication) for other deployments.

### Multi-tenant & DoS isolation

HTTP and WebSocket servers share dispatch limits across clients by default. You can also configure per-user limits to keep one client from filling the queue.

- **Single-flight mailboxes & coalesced subscriptions:** Each SSE or WebSocket mailbox runs one writer at a time. Each modern listener keeps at most one pending update per list kind or subscribed resource URI. Buffer usage grows with the number of distinct pending keys, not the number of updates. SSE writes pending updates in batches; WebSocket writes one per listener per turn.
- **[Bounded async dispatch](doc/async.md#fair-scheduling-across-clients):** Share limits across connections and transports, schedule fairly by user, and reject excess requests with JSON-RPC `429`. Cancellations and legacy client replies run inline even when workers are busy.
- **Safe JSON & schema boundaries:** By default, built-in JSON adapters convert a key to a Clojure keyword only if it matches `[A-Za-z_][A-Za-z0-9_-]*` and is at most 256 characters long. Other keys stay strings. Each decoder caches up to 8,192 keywords. The adapters turn `StackOverflowError`s from deeply nested JSON into parse errors. Schema validation runs offline directly over Clojure maps (no external `$ref` SSRF).
- **Explicit caps everywhere:** Request bodies (`:max-request-body-bytes`), WebSocket frames (`:max-message-bytes`), binary `InputStream` results (`:max-content-stream-bytes`, closing unconsumed streams on error), subscription listeners/URIs, legacy session counts and half-open `initialize` handshakes (`:init-timeout`), MRTR token sizes (`:max-token-bytes`), and list pagination (`:page-size`).

See [Denial of Service Mitigation & Choosing Sync vs. Async](doc/dos-mitigation.md) for tuning by deployment profile.

## Building Your Server

Run the [REPL setup](#try-it-at-the-repl) first, including after a restart.
These snippets update `srv` in the current process. For a client that launches its
own process, add the registrations after `srv` in `weather.clj`, include
the `core` alias from the REPL setup in `:require`, and restart the client.

### Tools

A tool performs an action or looks up data. Return a string for simple
text, or use `core/tool-result` to give the client structured data too:

```clojure
(defn forecast [request {:keys [location] :as args}]
  (core/tool-result (get-weather request args)
                    :structured {:location location :temperature 18}))

(server/add-tool srv (server/tool "forecast" location-schema forecast))

(:structuredContent (forecast nil {:location "Oslo"}))
;; => {:location "Oslo", :temperature 18}
```

See [tool options, schemas, validation and rich results](doc/tools.md).
To share a database connection or count calls, pass `:context` to
`server/create-server` and access it with [core/context](doc/handlers.md#application-state).

### Prompts

A [prompt](doc/prompts-and-completions.md) gives users a reusable message template:

```clojure
(server/add-prompt srv
  (server/prompt "packing"
                 (fn [_ {:keys [location]}]
                   (str "Check the weather in " location " and suggest what to pack."))
                 :arguments [(server/prompt-arg "location" :required true)]))
```

### Resources & Completions

A resource gives clients content they can read by URI. A completion
handler suggests values as a user fills in a prompt or resource template.

```clojure
(server/add-resource srv
  (server/resource-spec "weather://cities" "Cities" (fn [_ _] "Bergen, Oslo, Paris")))
```

See [how to suggest cities for the packing prompt](doc/prompts-and-completions.md#completions),
[serve dynamic resources](doc/resource-lookup.md), and
[notify subscribers when data changes](doc/subscriptions.md).

## Interactive Features

### Ask the user for input

With a `2026-07-28` client that supports forms, a tool can pause for user
input and resume on the next request. `mrtr/=>` preserves local values like
`location`, while `request` refers to the new request on retry:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.mrtr :as mrtr])

(mrtr/defn confirm-forecast [request {:keys [location]}]
  (let [form (server/obj-schema nil {:show (server/bool-schema "Show forecast?")} ["show"])
        {:keys [answer]} (mrtr/=> {:answer (core/elicitation-input location form)})]
    (if (and (= "accept" (:action answer)) (true? (get-in answer [:content :show])))
      (get-weather request {:location location})
      "Forecast cancelled.")))

(server/add-tool srv
  (server/tool "confirm_forecast" location-schema (mrtr/handler confirm-forecast)))
```

For multi-tenant or multi-server deployments, pass an encrypted or signed [stateless token provider](doc/mrtr.md#serialized-tokens--multiple-servers) (`aes-gcm-provider`, `hmac-provider`, `ed25519-provider`) so pending flows consume **zero server RAM** and survive across horizontally scaled instances. [Try the two-step outing planner](examples/README.md#mrtr-ask-for-input-and-retry) or read about [Multi Round-Trip Requests (MRTR)](doc/mrtr.md) and [supporting older clients](doc/legacy.md#writing-dual-era-handlers).

### MCP Apps

Give a tool an interactive UI by linking it to a `ui://` HTML resource.
An Apps-capable host renders it alongside the result. Other clients can
still use the text response.

Your UI can also provide tools that run in the iframe. Set `:webmcp? true`
in `apps/connect!` to register them with [WebMCP](doc/apps-cljs.md#webmcp).
For apps distributed across hosts, you'll usually want
`:webmcp-ancestor-origins ["*"]` so browser agents can discover the tools
regardless of which host embeds the app.

The [Melody Practice app](examples/README.md#mcp-apps-build-and-open-melody-practice)
plays a phrase in the browser and calls a server tool to get the next one.
See [registering the UI in Clojure](doc/apps-cljs.md#register-the-ui-on-the-server),
[connecting from ClojureScript](doc/apps-cljs.md#connect-from-clojurescript), and
[sending messages and updating model context](doc/apps-cljs.md#sending-messages-and-updating-model-context).

## Runnable Examples

From the repository root, run `clojure -X:examples :tool weather` or
replace `weather` with one of the following. The [example walkthroughs](examples/README.md)
include client requests and expected results.

| `:tool` | Try it |
|---|---|
| `weather` | [Call a local stdio tool](examples/README.md#weather-over-stdio) or [build a GraalVM native image](examples/README.md#building-weather-as-a-graalvm-native-binary) |
| `modern` | [Discover tools and stream progress over HTTP](examples/README.md#modern-discover-and-call-without-a-session) |
| `legacy` | [Initialize an HTTP session and track per-client state](examples/README.md#legacy-initialize-call-and-end-a-session) |
| `mrtr` | [Ask for input and resume a tool](examples/README.md#mrtr-ask-for-input-and-retry) |
| `apps` | [Build the Melody Practice UI first, then open it in a host](examples/README.md#mcp-apps-build-and-open-melody-practice) |

## Guides

| I want to… | Start here |
|---|---|
| Build handlers | [Tools and validation](doc/tools.md) · [Prompts and completions](doc/prompts-and-completions.md) · [Resources and templates](doc/resource-lookup.md) |
| Manage requests and data | [Request context and errors](doc/handlers.md) · [Application state and sessions](doc/session.md) · [JSON adapters](doc/handlers.md#json-serializers) |
| Interact with clients | [Multi-step requests](doc/mrtr.md) · [MCP Apps](doc/apps-cljs.md) · [Subscriptions and notifications](doc/subscriptions.md) |
| Run a service | [HTTP and authentication](doc/http.md) · [WebSocket](doc/websocket.md) · [Deployment and resource limits](doc/dos-mitigation.md) |
| Tune performance | [Fast startup with lazy handlers](doc/lazy-handlers.md) · [Sync and async execution](doc/async.md) |
| Extend the server | [Custom resource providers](doc/resource-lookup.md#custom-dynamic-resource-providers) · [JSON-RPC dispatch and middleware](doc/dispatch-and-middleware.md) |
| Upgrade or support older clients | [1.0 migration](doc/version-migration.md) · [Legacy protocol support](doc/legacy.md) |

The [server option reference](src/main/org/clojars/roklenarcic/mcp_server.clj)
lists configuration keys and defaults. The full JVM test suite requires Java 17+.

## License

This project is licensed under the [MIT License](LICENSE).

Copyright (c) 2025-2026 Rok Lenarčič
