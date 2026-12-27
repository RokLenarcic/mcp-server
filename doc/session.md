# Servers, application context and sessions

`server/create-server` creates one server. Pass that same value to any number
of transports. Every handler can get it back with `(core/server request)`.

| What you need | Access | Lifetime |
|---|---|---|
| MCP configuration and registered handlers | `core/server` | Server |
| Application dependencies and shared state | `core/context` | Server |
| Application data for a protocol session | `core/session-context` on `core/SessionScoped` | Legacy session |
| ID for background client communication | `legacy/session-id` on `legacy/LegacyExchange` | Legacy session |
| Transport-provided information | `core/transport-meta` | Depends on transport |
| Client capabilities and metadata | `core/client-spec`, `core/request-meta` | Current request |

## Application context

The server passes `:context` through unchanged. It can be a map, record, atom,
or any other value. It defaults to `nil`. The application decides which parts
are mutable.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.legacy :as legacy]
         '[org.clojars.roklenarcic.mcp-server.server :as server]
         '[org.clojars.roklenarcic.mcp-server.server.streams :as streams])

(def srv
  (server/create-server
    {:server-info server-info
     :serde serde
     :context {:db-pool db-pool :calls (atom 0)}
     :session-context-fn #(atom {:calls 0})}))

(defn count-call [request _]
  (let [{:keys [calls]} (core/context request)
        total (swap! calls inc)]
    (if (satisfies? core/SessionScoped request)
      (let [local (swap! (core/session-context request) update :calls inc)]
        (str "Session: " (:calls local) ", server: " total))
      (str "Server: " total))))

(server/add-tool srv (server/tool "count" {:type "object"} count-call))
```

`(server/context srv)` returns the same application value outside handlers.
The library does not copy, reset or close application-owned values.

## Legacy sessions

Each successful legacy `initialize` creates a session context by calling the
optional zero-argument `:session-context-fn` once. The result is retained as-is.
All requests in that session implement `core/SessionScoped`, even when the
factory is absent and `core/session-context` returns `nil`.

- **HTTP** identifies the session by `Mcp-Session-Id`. Concurrent POSTs and
  reconnected GET event streams share it until deletion or expiration.
- **WebSocket** ties a legacy session to the socket.
- **Stdio** ties a legacy session to one run of a stream pair.

The library keeps the handshake, client capabilities, logging level, roots and
legacy resource subscriptions local to the session. Modern requests do not
implement `SessionScoped`, even on a connection that also serves legacy
requests. For state that must follow a user across sessions or modern requests,
use an application store keyed by verified identity or an explicit workflow ID.

For background client communication, save the opaque string returned by
`(legacy/session-id request)` in the handler. For HTTP this is the
`Mcp-Session-Id`; WebSocket and stdio sessions also have IDs.
`(legacy/session-ids srv)` returns a snapshot of initialized session IDs
across transports.

```clojure
(when-let [exchange (legacy/session-exchange srv saved-id)]
  (legacy/list-roots exchange))

(legacy/set-roots-changed-callback srv
  (fn [exchange]
    (println "Roots changed for" (core/client-spec exchange))))
```

Look up the ID on the server that owns the session. Lookup returns `nil`
before `notifications/initialized` or after teardown. See
[out-of-band legacy exchanges](legacy.md#out-of-band-legacy-exchanges).

HTTP applications can supply `:legacy-sessions` to `http/ring-handler`.
[Custom stores](legacy.md#custom-session-stores) must preserve live session
identity, register `legacy.server.http/on-session-closed!` for removal on
close, and call `legacy.server.http/teardown-session!` for their own evictions,
including when `delete-session` removes an expired session and returns `nil`.
The HTTP DELETE route tears down only sessions returned by `delete-session`.

## Live configuration and registrations

`@srv` is a snapshot of the current definition. Use the registration functions
and `server/configure!` to change it:

```clojure
(server/configure! srv {:page-size 50})
(server/add-tool srv new-tool)
(server/remove-tool srv "old-tool")
```

Changes apply to subsequent operations on **all** transports, including
already-initialized clients. An operation that has selected a handler can
finish with that handler. Negotiated session state is not reset. List changes
notify initialized legacy clients and matching modern listeners (see
[subscriptions](subscriptions.md)). Use separate `create-server` calls for
independently configurable tool sets.

## Transport metadata

`core/transport-meta` exposes the HTTP Ring request, WebSocket handshake
metadata, or the `:transport-meta` map supplied to `streams/run`. Dispatch adds
`mcp/request-id` when present and `mcp/operation`. For HTTP, middleware can
attach identity to each request. On WebSocket, values attached at upgrade are
available across messages on that connection.

```clojure
(future (streams/run srv input-a output-a {:transport-meta {:source :a}}))
(future (streams/run srv input-b output-b {:transport-meta {:source :b}}))
```

Each run owns its sender and cancellation tracker. EOF closes only that
stream's listeners and legacy session. The caller owns the input and output
streams. For manual framing, create one `streams/connection` per pair, pass
it to `streams/process`, and call `streams/close-connection!` on teardown.
