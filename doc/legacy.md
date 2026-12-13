# Legacy 2025 Support & Dual-Era Handlers

MCP has two distinct protocol eras that `mcp-server` serves side by side on the
same HTTP, WebSocket, or stdio endpoint:

| MCP version | Era | Model |
|---|---|---|
| [`2026-07-28`](https://modelcontextprotocol.io/specification/2026-07-28) | **Modern** | Stateless requests carrying client metadata in `params._meta`; multi-round-trip client input via `core/input-required`. |
| [`2025-11-25`](https://modelcontextprotocol.io/specification/2025-11-25) | **Legacy** | Stateful `initialize` handshake, per-client session atom, and server-to-client RPC (`sampling`, `elicitation`, `list-roots`). |
| [`2025-06-18`](https://modelcontextprotocol.io/specification/2025-06-18) | **Legacy** | Same stateful session model as `2025-11-25`. |

## Configuring Supported Versions

By default, all three versions are enabled. Pass `:supported-versions` to
`server/create-server` (or `server/configure!`) to restrict which versions a
server accepts:

```clojure
;; Modern-only server (recommended when you do not need 2025-* clients)
(server/create-server
  {:server-info info
   :serde (json/serde {})
   :supported-versions #{"2026-07-28"}})
```

The selection applies to HTTP, WebSocket, and stdio, and `server/discover`
advertises only the enabled versions, newest first. Unknown versions and empty
selections are rejected. When only `"2026-07-28"` is enabled,
`http/ring-handler` skips creating a legacy HTTP session store automatically.

## Writing Dual-Era Handlers

Register your tools, prompts, resources, and completions once. Every handler
receives a unified `core/Request` (`org.clojars.roklenarcic.mcp-server.core`):

- **Era-neutral operations (`core`):** `core/server`, `core/state`,
  `core/transport-meta`, `core/request-meta`, `core/client-spec`,
  `core/protocol-version`, `core/report-progress`, `core/cancelled-future`,
  `core/notification-sender`, and `core/log-msg` work identically in both eras.
- **Legacy client RPC (`legacy`):** under legacy sessions, the same request
  object also implements `legacy/LegacyExchange`
  (`org.clojars.roklenarcic.mcp-server.legacy`).

Branch on `legacy/legacy-exchange?` only when a handler needs client input in
both eras:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.legacy :as legacy]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(defn confirm-schema []
  (server/obj-schema nil {:ok (server/bool-schema "Confirm")} ["ok"]))

(defn delete-files [request {:keys [paths]}]
  (if (legacy/legacy-exchange? request)
    ;; Legacy: server-to-client elicitation request
    (some-> (legacy/elicitation request "Delete these files?" (confirm-schema))
            (.thenApply (fn [{:keys [action]}]
                          (if (= "accept" action) (do (delete! paths) "Deleted") "Cancelled"))))
    ;; Modern: multi round-trip request (MRTR)
    (if-let [{:keys [confirm]} (core/input-responses request)]
      (if (= "accept" (:action confirm)) (do (delete! paths) "Deleted") "Cancelled")
      (core/input-required {"confirm" (core/elicitation-input "Delete these files?" (confirm-schema))}))))
```

Returning `core/input-required` from a legacy request produces a JSON-RPC
internal error — there is no legacy MRTR emulation.

## Legacy Server-to-Client RPC

All functions below live in `org.clojars.roklenarcic.mcp-server.legacy` and
return a `CompletableFuture` (or `nil` if the client did not advertise support
for the capability).

> [!WARNING]
> On synchronous stdio (`server/start-server-on-streams`), **never deref**
> `@(legacy/elicitation ...)`, `@(legacy/sampling ...)`, or
> `@(legacy/list-roots ...)` inside a handler: the stdio read loop is the only
> thread reading the client's reply, so blocking it deadlocks until
> `:client-req-timeout-ms`. Compose on the returned `CompletableFuture` with
> `.thenApply` instead.

### Listing Roots & Root Change Callbacks

If the client advertises `roots.listChanged`, results from `legacy/list-roots`
are cached until the client sends a roots-changed notification.

```clojure
;; Basic root listing
(.thenApply (legacy/list-roots exchange)
            (fn [roots]
              (mapv (fn [{:keys [name uri]}]
                      (println "Client root" name "at" uri))
                    roots)))

;; With progress callback
(.thenApply (legacy/list-roots exchange
                               (fn [progress]
                                 (println "Root listing progress:" (:message progress))))
            (fn [roots]
              (println "Got" (count roots) "roots")))

;; Register callback for client roots changes
(legacy/set-roots-changed-callback session (fn [exchange] ...))
```

### Sampling

Request text generation from a legacy client using `legacy/sampling-request`
and `legacy/model-preferences` (both emit wire camelCase maps; raw wire maps
also work unchanged):

```clojure
(def sampling-req
  (legacy/sampling-request
    [(core/message :user
                   (core/embedded-content
                     (core/resource "Complex sampling param"
                                    "text/plain"
                                    "file://some-file.txt")
                     {:annotations (core/content-annotations :priority 0.5 :audience :assistant)}))]
    (legacy/model-preferences [{:name "claude-3"}] nil nil)
    "System prompt"
    15555)) ; maxTokens

;; Basic execution (returns nil if client doesn't support sampling)
(some-> (legacy/sampling exchange sampling-req)
        (.thenApply (fn [{:keys [role content model stopReason]}]
                      ...)))

;; With progress callback
(some-> (legacy/sampling exchange
                         sampling-req
                         (fn [{:keys [message progress total]}]
                           (println "Sampling progress:" message progress "/" total)))
        (.thenApply (fn [sampling-result]
                      (println "Generation complete:" (:content sampling-result)))))
```

### Elicitation (Form & URL Mode)

Ask a legacy client's user for structured input (flat object schema with
primitive properties):

```clojure
(some-> (legacy/elicitation
          exchange
          "Please confirm before deleting these files:"
          (server/obj-schema
            "Confirmation"
            {:confirm (server/bool-schema "Confirm deletion")
             :reason  (server/str-schema "Optional comment" nil)}
            ["confirm"]))
        (.thenApply (fn [{:keys [action content]}]
                      ;; action is "accept", "decline", or "cancel"
                      ;; content is the user's response map when action = "accept"
                      (case action
                        "accept"  (do-the-deletion content)
                        "decline" (log-decline content)
                        "cancel"  (log-cancel)))))
```

For out-of-band interactions (such as signing in at a URL), use
`legacy/elicitation-url` and notify completion later with
`legacy/notify-elicitation-complete`:

```clojure
(legacy/elicitation-url exchange
                        "Connect your account to continue."
                        "https://auth.example.com/connect"
                        elicitation-id)

;; Later, once the user finishes in the browser
(legacy/notify-elicitation-complete session elicitation-id)
```

### Cancelling Server Requests to the Client

Cancel an in-flight `legacy/list-roots`, `legacy/sampling`, or
`legacy/elicitation` future with `(.cancel future true)`
(`mayInterruptIfRunning = true`) to send `notifications/cancelled` to the
client automatically:

```clojure
(let [f (legacy/sampling exchange sampling-req)]
  (.cancel f true))
```

### Out-of-Band Legacy Exchanges

To send legacy session-level messages (logging, roots, sampling, elicitation)
from background code outside a handler, construct an exchange from the running
stdio session atom or a live legacy HTTP client session atom via
`legacy/exchange`:

```clojure
(let [ex (legacy/exchange live-session)]
  (legacy/list-roots ex))
```

The HTTP server template does not identify a client. An out-of-band exchange
has no inbound request params, progress token, or cancellation tracking. Inside
handlers, always use the `request` argument passed to you.

## Legacy HTTP Session Store

When legacy versions are enabled, `http/ring-handler` automatically creates an
in-memory session store (`org.clojars.roklenarcic.mcp-server.legacy.server.http/memory-sessions-store`).
Pass `:legacy-sessions` in `http/ring-handler` options to customize bounds or
supply a custom `legacy-http/Sessions` implementation:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
         '[org.clojars.roklenarcic.mcp-server.server.http :as http])

(def sessions
  (legacy-http/memory-sessions-store
    {:max-sessions 50000        ; nil = unlimited; full store returns HTTP 503
     :idle-timeout-ms 1800000   ; 30 minutes; nil = unlimited
     :init-timeout-ms 30000     ; 30s for half-initialized sessions; nil = unlimited
     :cleanup-interval-ms 1000}))

(http/ring-handler server {:legacy-sessions sessions})

;; Reclaim expired sessions on demand:
(legacy-http/cleanup-sessions! sessions)
```

- In-flight POST-SSE requests keep a session alive while passive GET-SSE
  streams expire on inactivity.
- Use an **async (3-arity) Ring adapter** if legacy clients need live
  server-to-client messages over a long-lived GET-SSE stream. With a sync
  adapter, legacy clients must reconnect to drain queued messages.
- Legacy HTTP Ring handler options:
  - `:client-req-timeout-ms` — legacy server-to-client request timeout in ms (default: `120000`; `nil` disables).
  - `:sse-queue-capacity` — per-session buffer for server-to-client messages queued while no SSE stream is attached (default: `1024`).
  - `:sse-replay-capacity` — per-session replay buffer for `Last-Event-ID` resumability on GET reconnect (default: same as `:sse-queue-capacity`).
- Legacy POSTs require an `Accept` header allowing both `application/json` and
  `text/event-stream`; legacy GET streams require `text/event-stream`.

See [Server Context, Application State & Legacy Sessions](session.md) for how
legacy sessions clone the server template and `:state` maps.

## Deprecated SEP-2577 Helpers & Unsupported Legacy Features

- **Deprecated in MCP `2026-07-28` ([SEP-2577](https://modelcontextprotocol.io/seps/2577-deprecate-roots-sampling-and-logging.md)):**
  - `legacy/sampling-input` and `legacy/roots-input` build modern MRTR input
    requests for sampling/roots; they still work but log a warning on first use.
  - `core/log-msg` sends client log notifications (under `2026-07-28`, only if
    the request included a log level in `_meta`, logging a deprecation warning
    on first use). Prefer stderr (stdio) or OpenTelemetry for modern servers.
- **Unsupported legacy features:**
  - **Tasks in `2025-11-25`:** not implemented.
  - **Automatic URL elicitation errors in `2025-11-25`:** return
    `URLElicitationRequiredError` (`-32042`) explicitly via
    `core/->JSONRPCError`.
