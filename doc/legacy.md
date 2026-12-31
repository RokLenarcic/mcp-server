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

- **Era-neutral operations (`core`):** `core/server`, `core/context`,
  `core/transport-meta`, `core/request-meta`, `core/client-spec`,
  `core/protocol-version`, `core/report-progress`, `core/cancelled-future`,
  `core/notification-sender`, and `core/log-msg` work identically in both eras.
- **Legacy client RPC (`legacy`):** under legacy sessions, the same request
  object also implements `legacy/LegacyExchange`
  (`org.clojars.roklenarcic.mcp-server.legacy`).

Branch on `legacy/legacy-exchange?` when a handler needs client input in
both eras. This version of the [forecast example](../examples/README.md#manual-retry-confirm_forecast)
uses the same decision in both cases. An `"accept"` action means the user
submitted the form; check the boolean answer too.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.legacy :as legacy]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(def confirm-schema
  (server/obj-schema nil {:confirmed (server/bool-schema "Confirm")} ["confirmed"]))

(defn confirm-forecast [request {:keys [city]}]
  (let [question (str "Show the forecast for " city "?")
        finish (fn [{:keys [action content]}]
                 (if (and (= "accept" action) (true? (:confirmed content)))
                   (str "Mock forecast for " city ": sunny.")
                   "Forecast cancelled."))]
    (if (legacy/legacy-exchange? request)
      ;; Legacy: the client replies to a server request.
      (if-let [reply (legacy/elicitation request question confirm-schema)]
        (.thenApply reply finish)
        "Client does not support forms.")
      ;; Modern: the client retries the original call with its answer.
      (if-let [answers (core/input-responses request)]
        (finish (:confirm answers))
        (core/input-required {"confirm" (core/elicitation-input question confirm-schema)})))))
```

Returning `core/input-required` from a legacy request produces a JSON-RPC
internal error — there is no legacy MRTR emulation.

## Legacy Server-to-Client RPC

The client requests `list-roots`, `sampling`, `elicitation` and `elicitation-url`
live in `org.clojars.roklenarcic.mcp-server.legacy` and return a `CompletableFuture`.
If the client lacks the capability, `list-roots` returns a future containing
`[]`; the other methods return `nil`.

Each method accepts an optional final map with `:timeout` (positive integer
**seconds**, or `nil` to disable) and `:progress-callback` (a function of one
progress map). Omit `:timeout` to use the method's default:

| Method | Default | What the client must return |
|---|---:|---|
| `list-roots` | 30 s | Available roots |
| `sampling` | 300 s | Generated response, including any user review |
| `elicitation` | 900 s | Submitted form, decline, or cancellation |
| `elicitation-url` | 300 s | Decision to open the URL; browser interaction can finish later |

Use `:timeout` rather than calling `.orTimeout` on the returned future.
The timeout applies to the whole request, even if the client reports progress.
On expiry the timer thread attempts to send `notifications/cancelled` before
failing the future with `TimeoutException`. The server ignores late replies.
Keep synchronous continuations short so they don't delay other timers.

If handlers block waiting for a reply, **don't share their fixed-size pool
with `:outbound-executor` or `:scheduled-executor`**.
If every worker is waiting, none can send the request or run the timeout task. On JDK 21+, prefer
[virtual threads for blocking handlers](async.md#choosing-executors).

> [!WARNING]
> With `:executor nil` on stdio or WebSocket, **never deref**
> `@(legacy/elicitation ...)`, `@(legacy/sampling ...)`, or
> `@(legacy/list-roots ...)` inside a handler: blocking the reader prevents
> it from processing the client's reply until
> the request times out (indefinitely with `:timeout nil`). Compose on the returned `CompletableFuture` with
> `.thenApply` instead.

On legacy HTTP, the exchange routes progress, notifications and client
requests to its originating POST, even from an asynchronous callback.
If that stream has closed, the sender tries the session's GET stream,
then other open POSTs, then the queue.

### Listing Roots & Root Change Callbacks

If the client advertises `roots.listChanged: true`, `legacy/list-roots` caches
the first successful result until the client sends a roots-changed notification
or the session ends. Otherwise, each call asks the client for fresh roots.
Concurrent cache misses send independent requests, each with its own timeout,
cancellation and progress callback.

```clojure
;; Basic root listing
(.thenApply (legacy/list-roots exchange)
            (fn [roots]
              (mapv (fn [{:keys [name uri]}]
                      (println "Client root" name "at" uri))
                    roots)))

;; With progress callback
(.thenApply (legacy/list-roots exchange
                               {:timeout 10
                                :progress-callback
                                (fn [progress]
                                  (println "Root listing progress:" (:message progress)))})
            (fn [roots]
              (println "Got" (count roots) "roots")))

;; Register a callback for client roots changes. Pass nil or false to unset it.
(legacy/set-roots-changed-callback server (fn [exchange] ...))
```

### Sampling

`legacy/sampling` returns `nil` without sending a request if the client
doesn't advertise `sampling` or the negotiated version lacks a requested
feature. MCP `2025-06-18` supports one content block per message. With
`2025-11-25`, `legacy/sampling-message` also accepts an ordered sequence of
blocks. Use text, images or audio for ordinary messages. Embedded resources
and resource links belong inside a `tool_result` block. A sequence passed
to `legacy/sampling-request` still represents separate messages.

The client must advertise `sampling.tools` for `:tools`, `:toolChoice`,
or a history containing `tool_use` or `tool_result` blocks. Plain text
arrays need only `sampling`. Each assistant message with tool calls must
be followed immediately by a user message containing only tool results.
Use a distinct `:id` for each call in that turn and return exactly one
result with the matching `:toolUseId` for each call, in any order:

```clojure
(legacy/sampling-request
  ["What's the weather in Lund?"
   (legacy/sampling-message :assistant
     [{:type "tool_use" :id "call-1" :name "weather" :input {:city "Lund"}}])
   (legacy/sampling-message :user
     [{:type "tool_result" :toolUseId "call-1" :content "Sunny, 15 °C"}])]
  nil nil 256)
```

As with [tool return values](tools.md#tool-return-values), scalars become
text blocks. For example, `(legacy/sampling-message :user ["Sunny" 42])`
creates one message with two text blocks. A single `tool_result` content
item is wrapped in an array. Custom blocks keep their own fields, including
any `:content` they define.

`legacy/sampling` takes ownership of message `InputStream`s. It closes them
without reading them if the client lacks sampling support or the request
options are invalid. The server's `:max-content-stream-bytes` limit applies to
each stream before base64 encoding. Overflow closes the streams and throws
`ExceptionInfo` before sending the request.

`legacy/sampling-request` collects messages into a vector. Use it for streams
you've already opened: the server checks the whole history for unsupported
features before reading any streams. If you open streams lazily, pass a raw
map with a lazy `:messages` sequence. The server checks and encodes each
message in turn. If a later message is unsupported, earlier streams may
already have been read. The server closes streams in the realized prefix
and returns `nil` without sending a request.

Request text generation from a legacy client using `legacy/sampling-request`
and `legacy/model-preferences` (both emit wire camelCase maps; raw wire maps
also work unchanged):

```clojure
(def sampling-req
  (legacy/sampling-request
    [(legacy/sampling-message :user "Summarize the forecast in one sentence.")]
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
                         {:timeout 600
                          :progress-callback
                          (fn [{:keys [message progress total]}]
                            (println "Sampling progress:" message progress "/" total))})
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
            ["confirm"])
          {:timeout 120})
        (.thenApply (fn [{:keys [action content]}]
                      ;; action is "accept", "decline", or "cancel"
                      ;; content is the user's response map when action = "accept"
                      (case action
                        "accept"  (if (true? (:confirm content))
                                    (do-the-deletion content)
                                    (log-decline content))
                        "decline" (log-decline content)
                        "cancel"  (log-cancel)))))
```

For URL mode (`2025-11-25`), save the initiating session ID with the
interaction in your application. The client accepting the URL and the user
finishing in the browser are separate events:

```clojure
;; In a handler, for a client supporting URL mode.
(save-interaction! elicitation-id (legacy/session-id exchange))
(legacy/elicitation-url exchange "Connect your account to continue."
                        (connect-url elicitation-id) elicitation-id {:timeout 60})

;; Later, after verifying the browser callback, consume the saved interaction.
(when-let [id (take-interaction! elicitation-id)]
  (when-let [exchange (legacy/session-exchange server id)]
    (legacy/notify-elicitation-complete exchange elicitation-id)))
```

`save-interaction!`, `connect-url` and `take-interaction!` are application
functions. Keep the session ID on the server; use the separate interaction
identifier to correlate the callback.

### Cancelling Server Requests to the Client

Cancel an in-flight `legacy/list-roots`, `legacy/sampling`, `legacy/elicitation`
or `legacy/elicitation-url` future with `(.cancel future true)`
(`mayInterruptIfRunning = true`) to send `notifications/cancelled` to the
client automatically:

```clojure
(let [f (legacy/sampling exchange sampling-req)]
  (.cancel f true))
```

### Out-of-Band Legacy Exchanges

To contact a particular legacy client later, save `(legacy/session-id exchange)`
as `saved-id` inside the handler. Look up that ID on the same server to notify
only that client if it's still subscribed to the URI:

```clojure
(when-let [exchange (legacy/session-exchange server saved-id)]
  (server/notify-resource-changed exchange "file:///a-resource.txt"))
```

To [notify all subscribers](subscriptions.md#automatic--manual-notifications),
pass the server directly to `server/notify-resource-changed`.

To request roots from all initialized legacy clients, iterate over
`(legacy/session-ids server)`:

```clojure
(doseq [id (legacy/session-ids server)]
  (when-let [exchange (legacy/session-exchange server id)]
    (legacy/list-roots exchange)))
```

`legacy/session-exchange` returns `nil` for unknown, uninitialized or
disconnected sessions. Each successful lookup creates a fresh exchange with
the same client capabilities, session context, logging and notification
channel. `core/transport-meta` returns `{}`, `core/report-progress` returns
`false`, and `core/request-meta`, `core/cancelled-future`, `core/request-state`
and `core/input-responses` return `nil`. Inside handlers use the supplied
request to access request-specific data.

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
     :idle-timeout 1800         ; 30 minutes; nil = unlimited
     :init-timeout 30           ; 30 seconds; nil = no handshake deadline
     :cleanup-interval-ms 1000}))

(http/ring-handler server {:legacy-sessions sessions})

;; Reclaim expired sessions on demand:
(legacy-http/cleanup-sessions! sessions)
```

With [session ownership](http.md#legacy-session-ownership) enabled, use
`(legacy-http/for-owner sessions owner-key)` for direct lookup or deletion
by session ID. This view lists only that owner's sessions. The original
store lists all sessions and shares capacity and expiry cleanup across owners.
The option applies to HTTP requests; `legacy/session-exchange` is a trusted
server-side lookup and does not check the caller's identity.

- `:init-timeout` starts when the store registers a session after a successful
  `initialize`. The client must send `notifications/initialized` before this
  deadline. Session access and open streams do not extend it.
- `:idle-timeout` applies independently, including during the handshake.
  Accessing a session resets its idle timer. In-flight POST-SSE requests
  suspend idle expiry until the last POST-SSE stream detaches, when the timer
  restarts. A passive GET-SSE stream does not prevent idle expiry.
- The store checks expiry on lookup, listing, and cleanup. Call
  `cleanup-sessions!` periodically to reclaim sessions without new traffic.
- `:cleanup-interval-ms` sets the minimum time in milliseconds between automatic
  sweeps when adding sessions. `nil` removes the throttle.
- Legacy POST-SSE requests can be cancelled before Ring starts writing the
  response. If Ring never starts writing, the reservation expires after
  30 seconds. This deadline does not limit the handler's execution time.
- Use an **async (3-arity) Ring adapter** if legacy clients need live
  server-to-client messages over a long-lived GET-SSE stream. With a sync
  adapter, legacy clients must reconnect to drain queued messages.
- Each session has one writer for all GET and POST streams. It routes events
  when it drains the queue, preferring the originating POST, then GET, then
  another POST. Final responses go only to their originating POST. A stalled
  write delays the whole session, so set a container write timeout.
- A failed POST closes that stream, cancels its request if still active, and
  retries the event on another stream unless it was a final response or the
  originating POST was cancelled during the write.
  Cancelling a POST drops its queued request-specific events. Session events
  can still use another stream. The session writer closes detached streams.
  A failed GET leaves attempted events available for replay via
  `Last-Event-ID`. Unattempted events stay in the backlog for the next GET.
  POST frames omit `id:`; JSON-RPC responses keep the request ID.
- GET and POST event writes use the server's `:outbound-executor` after the
  initial header flush. Set it to `nil` to run writes inline.
- Legacy HTTP Ring handler options:
  - `:sse-buffer-size` — maximum queued operations per session, including events, GET replay/drain requests, stream closes and final responses (default: `1024`; `nil` removes the limit). On overflow, executor rejection or session deletion the session stops accepting work immediately. The writer fails pending client requests and closes the streams after any active write.
  - `:sse-retention` — maximum age of GET backlog and replay events in seconds (default: `120`; `nil` disables age-based eviction). Independent of client request timeouts.
  - `:sse-queue-capacity` — separate backlog for events awaiting a GET when no stream is available or a reconnect is awaiting replay (default: `1024`; oldest entries are evicted first).
  - `:sse-replay-capacity` — per-session replay buffer for `Last-Event-ID` resumability on GET reconnect (default: same as `:sse-queue-capacity`).
- Legacy POSTs require an `Accept` header allowing both `application/json` and
  `text/event-stream`; legacy GET streams require `text/event-stream`.

See [Servers, application context and sessions](session.md) for how
`core/SessionScoped` requests access per-session data via `core/session-context`.

### Custom session stores

`legacy-http/Sessions` is a registry of live objects in the owning JVM.
Return the exact `StreamableSession` passed to `add-session`. Its writer,
streams and pending requests cannot be serialized and restored.

When `:legacy-session-owner` is configured, `http/ring-handler` also requires
`legacy-http/OwnedSessions`. Implement `for-owner` to return a `Sessions`
view that keys registration, lookup, deletion and close callbacks by both
owner and session ID, and limits `all-sessions` to that owner. Capture the
owner in the view because initialization can finish asynchronously.

The store owns removal on close, including overflow and writer failure.
Register `legacy-http/on-session-closed!` **after insertion, outside any store
locks**. The callback runs immediately if teardown has already finished.
Remove the closed instance atomically so a late callback cannot remove a
replacement. For example, with an atom `entries` mapping IDs to sessions:

```clojure
;; In add-session, with org.clojars.roklenarcic.mcp-server aliased as mcp:
(let [sid (::mcp/id @(:session ss))
      [before _] (swap-vals! entries assoc sid ss)
      old (get before sid)]
  (legacy-http/on-session-closed! ss
    (fn [closed]
      (swap! entries
        (fn [m] (if (identical? closed (get m sid)) (dissoc m sid) m)))))
  (when (and old (not (identical? old ss)))
    (legacy-http/teardown-session! old "Session replaced"))
  ss)
```

`get-session` can hide closed sessions. For store-initiated evictions, call
`legacy-http/teardown-session!` outside store locks. HTTP DELETE handles
teardown for sessions returned by `delete-session`.

## Deprecated SEP-2577 Helpers & Unsupported Legacy Features

- **Deprecated in MCP `2026-07-28` ([SEP-2577](https://modelcontextprotocol.io/seps/2577-deprecate-roots-sampling-and-logging.md)):**
  - `legacy/sampling-input` and `legacy/roots-input` build modern MRTR input
    requests for sampling/roots; they still work but log a warning on first use.
    Unlike `legacy/sampling`, `legacy/sampling-input` has no server context
    and reads streams without `:max-content-stream-bytes`. Bound any streams
    before passing them to this builder.
  - `core/log-msg` sends client log notifications (under `2026-07-28`, only if
    the request included a log level in `_meta`, logging a deprecation warning
    on first use). Prefer stderr (stdio) or OpenTelemetry for modern servers.
- **Unsupported legacy features:**
  - **Tasks in `2025-11-25`:** not implemented.
  - **Automatic URL elicitation errors in `2025-11-25`:** return
    `URLElicitationRequiredError` (`-32042`) explicitly via
    `core/->JSONRPCError`.
