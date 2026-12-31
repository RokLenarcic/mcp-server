# Streamable HTTP with Ring

`http/ring-handler` turns the server you created with `server/create-server`
into a Ring handler. Mount it in an existing application or run it on its own
with a Ring adapter. It supports both synchronous (one-argument) and
asynchronous (three-argument) Ring.

## Run the weather server over HTTP

In the [Quick Start project](../README.md#quick-start), add
`ring/ring-jetty-adapter {:mvn/version "1.15.6"}` to `:deps` (Java 17+).
Save the following as `src/weather_http.clj`:

```clojure
(ns weather-http
  (:require [weather :refer [srv]]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.adapter.jetty :as jetty]))

(def handler
  (http/ring-handler srv {:allowed-hosts ["127.0.0.1" "localhost"]
                          :allowed-origins []}))

(defn -main [& _]
  (jetty/run-jetty handler {:host "127.0.0.1" :port 5557}))
```

Run `clojure -M -m weather-http` from the project directory. Connect an MCP
client to `http://127.0.0.1:5557/`, or call the tool from a second shell:

```sh
curl -fsS http://127.0.0.1:5557/ \
  -H 'Content-Type: application/json' \
  -H 'Accept: application/json, text/event-stream' \
  -H 'MCP-Protocol-Version: 2026-07-28' \
  -H 'Mcp-Method: tools/call' \
  -H 'Mcp-Name: get_current_weather' \
  -d '{
    "jsonrpc": "2.0", "id": 1, "method": "tools/call",
    "params": {
      "name": "get_current_weather", "arguments": {"location": "Oslo"},
      "_meta": {
        "io.modelcontextprotocol/protocolVersion": "2026-07-28",
        "io.modelcontextprotocol/clientCapabilities": {},
        "io.modelcontextprotocol/clientInfo": {"name": "curl", "version": "1"}
      }
    }
  }'
```

Look for `Oslo: sunny, 18°C` in `result.content[0].text`. Stop Jetty with
Ctrl-C. The separate [HTTP examples](../examples/README.md) demonstrate
discovery, progress notifications, and session management.

## Mount in an existing Ring app

Route the MCP path to `handler` before middleware that consumes the request
body or encodes responses as JSON. The MCP handler parses requests itself
and can return a stream of server-sent events (SSE). Route all HTTP methods
for that path, including `GET` and `DELETE` for legacy sessions:

```clojure
(defn with-mcp [app mcp-handler]
  (fn
    ([req]
     ((if (= "/mcp" (:uri req)) mcp-handler app) req))
    ([req respond raise]
     ((if (= "/mcp" (:uri req)) mcp-handler app) req respond raise))))
```

Use `(with-mcp app handler)` as the combined handler. Set the allowed hosts
and origins for the environment where the application runs.

## Protocol versions

By default, the endpoint accepts both modern (`2026-07-28`) and legacy
(`2025-11-25`, `2025-06-18`) clients. Set `:supported-versions #{"2026-07-28"}`
with `server/create-server` or `server/configure!` to accept only modern
clients. `ring-handler` creates its default session store on the first request
of either era received while legacy versions are enabled.

- **Modern:** Each request carries its own metadata. Modern POSTs ignore
  `Mcp-Session-Id`, even on a dual-era endpoint. A request can return
  JSON or open its own SSE stream. The protocol version, method and, for
  named operations, `Mcp-Name` headers must agree with the body. A tool can
  also require [mirrored argument headers](tools.md#http-header-mirroring).
  Each `tools/call` uses the tool definition from header validation, even
  when dispatch waits for Ring to open the SSE stream. Registering, replacing,
  or removing a tool affects subsequent requests.
- **Legacy:** Clients initialize a session and send its `Mcp-Session-Id`
  on subsequent requests. See [legacy HTTP session stores](legacy.md#legacy-http-session-store).

In both eras, `params._meta.progressToken` must be a string or integer if
present. Modern requests may include `io.modelcontextprotocol/clientInfo`
in `_meta` with string `name` and `version` fields. Modern HTTP rejects
invalid metadata with HTTP 400 and JSON-RPC `-32602` before choosing JSON
or SSE.

## Host and origin checks

By default, `ring-handler` does not filter destination hosts or origins.

- **Loopback, private-network, or IP-restricted endpoints:** Set `:allowed-hosts`
  to prevent browser DNS rebinding. Both Ring's `:server-name` and the hostname
  in `Host` must be on the list. Matching ignores case and the port. HTTP/1.x
  requests without `Host` get `403`, even if the adapter supplies a local
  `:server-name`. HTTP/2 and HTTP/3 may omit `Host`; the adapter must then
  expose the validated `:authority` hostname in `:server-name`. The handler
  ignores `X-Forwarded-Host`. If a proxy rewrites the host, validate the
  original hostname at the proxy.
- **Browser clients:** Set `:allowed-origins` to your web frontends. The
  example uses `[]` to reject requests with an `Origin` header while allowing
  non-browser clients that omit it.
- **Public HTTPS endpoints:** Authenticate and authorize every MCP request.
  If you use browser cookies, protect against CSRF separately.

## Authentication

Use Ring middleware to verify credentials and attach the principal to
the Ring request. A handler can read it with `core/transport-meta`.
Client-supplied `params._meta` is not a verified identity. Modern HTTP
requests share server state, so keep request identity on the request.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core])

(defn wrap-oauth [handler authenticate]
  (let [unauthorized {:status 401 :headers {"WWW-Authenticate" "Bearer"} :body "Unauthorized"}]
    (fn
      ([request]
       (if-let [principal (authenticate request)]
         (handler (assoc request ::principal principal))
         unauthorized))
      ([request respond raise]
       (if-let [principal (authenticate request)]
         (handler (assoc request ::principal principal) respond raise)
         (respond unauthorized))))))

(defn wrap-admin [handler]
  (fn [request arguments]
    (if (contains? (get-in (core/transport-meta request) [::principal :roles]) :admin)
      (handler request arguments)
      (core/tool-error "Administrator access required"))))
```

Mount `(wrap-oauth handler authenticate)` with your own `authenticate`
function. It should verify the bearer token on every request and return a
principal such as `{:user-id "42" :roles #{:admin}}` or `nil`. Wrap individual
tool handlers with `wrap-admin` to restrict their use. Both wrappers above use
the same namespace-qualified `::principal` key.

### Legacy session ownership

By default, the legacy HTTP store looks up sessions by `Mcp-Session-Id` alone.
For authenticated deployments, use `:legacy-session-owner` to bind each
session to the user who initialized it:

```clojure
(defn authenticated-handler [srv authenticate]
  (wrap-oauth
    (http/ring-handler srv {:legacy-session-owner #(get-in % [::principal :user-id])})
    authenticate))
```

Return a stable, immutable key unique to the verified user across tenants and
issuers. Use the same key after a token refresh or role change. The store
retains this key for the session's lifetime, so avoid using the token or the
entire Ring request.

The callback runs on legacy POST (including `initialize`), GET and DELETE.
Returning `nil` or `false` gives `403`. A different owner gets the same `404`
as an unknown session, without refreshing the session's idle timeout. Modern
POSTs skip this callback. Authentication middleware still applies to both eras.

## Ring handler options

Configure [transport writes](async.md#transport-level-async-options) with
`:outbound-executor` on `server/create-server`. Modern and legacy SSE writes
run off the calling thread by default. Explicit `nil` runs them inline,
so slow sockets can block notification senders and keep-alive timers.

Pass these options as the second argument to `http/ring-handler`. For limits,
buffers and intervals, omit the key for the default, use `nil` to disable the
limit or interval, or supply a positive integer.

| Option | Default | Effect |
|---|---|---|
| `:allowed-hosts` | `nil` | [Allowed hostnames](#host-and-origin-checks) without ports. Checks `:server-name` and `Host`; failures return `403`. |
| `:allowed-origins` | `nil` | Exact match against `Origin` when present. `[]` rejects any present origin. |
| `:legacy-session-owner` | `nil` | [Bind legacy sessions to a verified owner](#legacy-session-ownership) with `(fn [ring-request] owner-key)`. |
| `:max-request-body-bytes` | 4 MiB | Excess POST bodies return `413`. A decoded Ring `Reader` counts UTF-16 code units; enforce wire bytes at the HTTP server. |
| `:prefer-sse?` | `false` | Choose SSE over JSON for ordinary modern requests when both have positive `Accept` quality, regardless of relative weights. Requests requiring a stream always need an acceptable SSE type. |
| `:sse-keep-alive` | `15` | Seconds between keep-alive comments on modern SSE streams. |
| `:sse-buffer-size` | `256` modern, `1024` legacy | Maximum queued operations per modern SSE stream or per legacy session, for inline and asynchronous writes. Overflow closes the modern stream or terminates the legacy session. `nil` removes the limit. The legacy GET backlog has a separate `:sse-queue-capacity` limit. |
| `:register-cancel` | `nil` | `(fn [ring-request cancel] ...)` lets your adapter register a disconnect callback for modern JSON and SSE requests before the handler runs. |

If `cancel` wins while a modern JSON result is pending, the Ring handler
returns an empty `202` without waiting for the application's future. For SSE,
cancellation closes the stream after any active write finishes.

For `:legacy-sessions`, `:sse-retention`, `:sse-queue-capacity` and
`:sse-replay-capacity`, see the [legacy guide](legacy.md#legacy-http-session-store).
For long-lived subscriptions and remote deployments, see
[sync vs. async](async.md#transport-level-async-options) and
[deployment limits](dos-mitigation.md#when-to-stay-sync-vs-when-to-go-async).
