# Server Context & Legacy Sessions

`server/create-server` creates a mutable server context atom containing configuration,
handlers, and application data. Its scope depends on the protocol era and transport.

Require `org.clojars.roklenarcic.mcp-server` as `mcp` to use the documented
public keys and look them up at the REPL (for example, `(doc mcp/supported-versions)`).
The vars hold the existing keyword values: `mcp/supported-versions` is the same
key as `::mcp/supported-versions`, so existing Clojure and EDN configuration still works.

## Modern Server Context

Modern MCP (2026-07-28) has no protocol-level client sessions. All modern requests
served by an instance share the atom supplied to its transport. Handlers access
that exact atom with `core/context`, so mutations persist across calls:

```clojure
(defn my-tool-handler [request arguments]
  (let [context (core/context request)
        db-pool (:db-pool @context)]
    (swap! context update :calls (fnil inc 0))
    ...))
```

On HTTP and WebSocket, this context is shared across clients. Applications
manage per-user or per-workflow state, for example through a store in the
context keyed by authenticated identity or an explicit application handle.
Connection- and request-level transport limits live on the transport options
rather than being copied into per-connection context atoms. On stdio the
supplied atom belongs to the running server/stream and naturally persists
across calls.

Dispatch and handlers receive the live server context atom and can dereference it
to read current configuration. Request-specific client info, capabilities,
input responses, and state are exposed through `core/client-spec`,
`core/request-meta`, `core/input-responses`, and `core/request-state`.
HTTP and WebSocket handshake middleware data is available through
`core/transport-meta`. These values are not written into the shared context.

## Manual Configuration

Use `server/create-server` for most servers: it sets up the dispatch tables,
request tracking, and subscription registry. For a minimal server that only
serves tools, you can also supply a context atom directly:

```clojure
(ns example.manual-weather
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(defn start []
  (let [tool (server/tool "get_current_weather"
                          (server/obj-schema nil {} [])
                          (fn [_ _] "Sunny")
                          :description "Report the current weather")
        context (atom {mcp/server-info (server/server-info "Weather Service" "1.0.0" nil)
                       mcp/serde (json/serde {})
                       mcp/dispatch-table (server/make-dispatch)
                       mcp/handlers {:tools {(:name tool) tool}}})]
    (server/start-server-on-streams context System/in System/out {})))
```

`server/make-dispatch` returns a `json-rpc/Dispatch` record with method tables
for both eras. If you need subscriptions or want to customize the context without
recreating the library's setup, pass your application data and optional dispatch
table to `server/create-server` instead.

## Legacy Template vs Live Sessions

Understanding the difference between the shared server context and legacy per-client sessions is crucial when serving legacy (2025-*) clients.

### Server Context (Template for Legacy)

The server context atom is created by calling `server/create-server`. For legacy clients it:
- Is not connected to any client
- Serves as a blueprint copied into new legacy sessions
- Contains default configuration and registered handlers

### Live Legacy Sessions

Live sessions are created when clients connect:
- **Stream transport**: Uses the supplied atom directly; callers can explicitly copy the template
- **HTTP transport**: Creates a new atom for each initialized MCP session by copying the template
- **WebSocket transport**: Lazily clones a per-connection atom on the first legacy message (no session store needed since the connection itself binds the client)

### Important Implications

On legacy HTTP, modifying the template affects future sessions. Existing live
sessions retain their own maps. Copies are shallow: embedded mutable objects such
as atoms and database pools remain shared.

When you modify a live session, the changes only affect that specific client connection.

**Planning Your Modifications:**
- Add tools/prompts to the template session **before** starting the transport if you want them available to all clients
- Add tools/prompts to individual live sessions **after** transport starts if you want client-specific functionality

This design allows you to provide different tools, prompts, and resources for different clients if needed.

## Adding Dependencies

The best time to add your application dependencies is during server creation:

```clojure
(server/create-server server-info
                      (json/serde {})
                      ;; Add your dependencies here
                      {:db-pool db-pool
                       :email-sender email-sender
                       :duct-system system
                       :config config})
```

Your handlers can access these dependencies through the exchange object:

```clojure
(defn my-tool-handler [exchange arguments]
  (let [session (core/context exchange)
        db-pool (:db-pool @session)]
    ;; Use db-pool for database operations
    ...))
```

## Stream Transport Session Access

Stream transport uses only one session per server instance. Because
`streams/run` mutates the atom you pass in, you already hold a reference to
the live session — there is no separate "get session" step.

### Standard Approach

```clojure
(server/start-server-on-streams session-template System/in System/out {})
```

If you only need per-request access to the session, use the `exchange` object
inside your handlers — no need to hold a reference externally.

### Holding the Atom for Ongoing Control

Because `streams/run` operates on the atom you supply, retaining that atom
gives you full ongoing control over the running session — add or remove tools,
update resources, inspect state — at any time while `run` is blocking:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server.streams :as streams])

(def my-session (atom @session-template))

;; Start the server in a separate thread; my-session is the live session.
(future (streams/run my-session System/in System/out {}))

;; Later, from any thread:
(server/add-tool my-session new-tool)
(server/remove-tool my-session "old-tool")
```

If you want to preserve `session-template` unchanged for future connections,
pass a fresh copy: `(atom @session-template)`.

### Legacy HTTP Transport — Accessing Live Sessions

For legacy HTTP, every initialized MCP session has its own session atom.
By default, `http/ring-handler` creates an in-memory `Sessions` store when
legacy versions are enabled. Pass `:legacy-sessions` in `opts` to retain a
handle to the store and access all live legacy sessions:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
         '[org.clojars.roklenarcic.mcp-server.server.http :as http])

(let [sessions (legacy-http/memory-sessions-store)
      handler (http/ring-handler server (assoc opts :legacy-sessions sessions))]
  ;; Add the tool to every connected legacy session:
  (doseq [ss (legacy-http/all-sessions sessions)]
    (server/add-tool (:session ss) new-tool)))
```


## Root Changes

Monitor when the client's filesystem roots change (legacy sessions only):

```clojure
(legacy/set-roots-changed-callback session
  (fn [exchange]
    (println "Client roots changed")
    ;; Update available resources based on new roots
    ))
```
## Legacy Session Isolation

Each legacy HTTP session operates independently:

```clojure
;; This affects only session-1
(server/add-tool session-1 weather-tool)

;; This affects only session-2  
(server/add-tool session-2 calendar-tool)

;; session-1 has weather-tool but not calendar-tool
;; session-2 has calendar-tool but not weather-tool
```

This isolation enables:
- **User-specific tools**: Different tools for different users
- **Permission-based access**: Tools based on authentication level
- **A/B testing**: Different feature sets for different clients
- **Gradual rollouts**: New features for subset of clients

## Best Practices

1. **Initialize early**: Add core dependencies during template session creation
2. **Plan your scope**: Decide whether features should be global (template) or per-client (live session)
3. **Use lifecycle hooks**: Monitor important session changes
4. **Leverage isolation**: Use session isolation for user-specific features
5. **Handle cleanup**: If you add watchers or resources, clean them up appropriately

## Example: User-Specific Tool Loading

For the streams transport, create a fresh copy of the template per connection,
add user-specific tools before starting, then hold the atom for ongoing access:

```clojure
(defn start-user-session [template-session user-id input-stream output-stream]
  (let [session (atom @template-session)
        user-tools (load-user-tools user-id)]
    ;; Customise before the connection starts.
    (doseq [tool user-tools]
      (server/add-tool session tool))
    (swap! session assoc :user-id user-id)
    ;; Blocks until EOF/interrupt; session atom remains live throughout.
    (future (streams/run session input-stream output-stream {}))
    session))
```

For legacy HTTP, iterate `legacy.server.http/all-sessions` externally, as described in
[Legacy HTTP Transport — Accessing Live Sessions](#legacy-http-transport--accessing-live-sessions).

Modern HTTP and WebSocket have no initialize handshake or per-client protocol
session. Their server context is shared across clients; use authenticated
identity in `core/transport-meta` to select application-managed user state
and permissions.

This pattern allows you to create personalised MCP servers for different users
while sharing common infrastructure.
