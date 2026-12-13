# Server Context, Application State & Legacy Sessions

`server/create-server` creates a mutable, library-owned server context atom from
an options map. Application data lives cleanly separated in `:state` (its own
atom), completely isolated from MCP configuration and internals.

Require `org.clojars.roklenarcic.mcp-server` as `mcp` to use documented option
vars with compile-time typo checking and REPL docstrings (for example,
`(doc mcp/supported-versions)`). Each server-option var holds a plain
`:kebab-case` keyword (`(= mcp/supported-versions :supported-versions)`), so
plain keyword maps and EDN configuration work identically. Unknown option keys
are rejected eagerly.

## Modern Server Context & Application State

Modern MCP (2026-07-28) has no protocol-level client sessions. All modern requests
served by an instance share the server atom and its `:state` atom. Handlers read
and mutate application data through `core/state` (and outside handlers via
`server/state`), and access the server atom for MCP operations (`server/add-tool`,
`server/subscription-listeners`, `server/configure!`) through `core/server`.
For application data:

```clojure
(defn my-tool-handler [request arguments]
  (let [state (core/state request)
        db-pool (:db-pool @state)]
    (swap! state update :calls (fnil inc 0))
    ...))
```

Because `core/state` holds only your application data, `reset!` is safe and
REPL inspection is clean with no internal library keys.

On HTTP and WebSocket, this state atom is shared across clients. Applications
manage per-user or per-workflow state, for example through a store in `:state`
keyed by authenticated identity or an explicit application handle.
Connection- and request-level transport limits live on the transport options
rather than being copied into per-connection context atoms. On stdio the
supplied server atom belongs to the running stream and naturally persists
across calls.

Request-specific client info, capabilities, input responses, and state are
exposed through `core/client-spec`, `core/request-meta`, `core/input-responses`,
and `core/request-state`. HTTP and WebSocket handshake middleware data is
available through `core/transport-meta`. These values are not written into the
shared server context or state.

## Updating Server Configuration at Runtime

Use `server/configure!` to update server configuration options on a live server
(or live legacy session) atom using the exact same option keys and validation
as `server/create-server`:

```clojure
(server/configure! server {:page-size 50
                           :params-validator (nnt/validator)})
```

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

On legacy HTTP and WebSocket, modifying the template affects future sessions.
Existing live sessions retain their own maps. For `:state`:
- If you pass a **map** (e.g. `:state {:report-count 0}`), each legacy client
  session gets its own cloned `(atom ...)` copy—mutating `(core/state exchange)`
  affects only that client. Shallow copies still share embedded objects like
  database pools.
- If you pass an **atom** (e.g. `:state (atom ...)`), that exact atom is shared
  across all legacy sessions.

When you modify a live session, the changes only affect that specific client connection.

**Planning Your Modifications:**
- Add tools/prompts to the template session **before** starting the transport if you want them available to all clients
- Add tools/prompts to individual live sessions **after** transport starts if you want client-specific functionality

This design allows you to provide different tools, prompts, and resources for different clients if needed.

## Adding Dependencies

The best time to add your application dependencies is during server creation via `:state`:

```clojure
(server/create-server
  {:server-info server-info
   :serde (json/serde {})
   :state {:db-pool db-pool
           :email-sender email-sender
           :duct-system system
           :config config}})
```

Your handlers can access these dependencies through `core/state`:

```clojure
(defn my-tool-handler [request arguments]
  (let [db-pool (:db-pool @(core/state request))]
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
