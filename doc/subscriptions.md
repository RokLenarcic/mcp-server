# Subscriptions, Notifications & ACL Hooks

## Request-Scoped Notifications

Inside a handler, `core/notification-sender` returns a sender function
`(fn [method params] ...)` for emitting JSON-RPC notifications over the active
request's channel (for example, a modern HTTP SSE response stream or stdio). It
returns `nil` when no notification channel is available (such as an HTTP
request answered with plain JSON). Serialization and inline writes can throw
to the caller. [Queued writes](async.md#transport-level-async-options) can fail
after the sender returns, so its return value does not confirm delivery.

## Modern `subscriptions/listen` Streams

Modern (`2026-07-28`) clients open `subscriptions/listen` streams to receive
list-changed (`tools`, `prompts`, `resources`) and `resources/updated`
notifications:

- **HTTP:** each listen request owns its own SSE response stream.
- **WebSocket:** multiplexed over the connection (up to `:max-subscriptions`,
  default `16` per connection).
- **Stdio:** shared over the output stream and tagged by subscription ID.

Each listener uses the `:serde` in effect when it opens to serialize
notifications. Changing `:serde` with `server/configure!` applies to newly
opened listeners; existing listeners keep their original serializer.

### Automatic & Manual Notifications

By default (`:auto-notify-list-changes? true`), adding or removing tools,
prompts, static resources, or resource templates on the shared server
automatically notifies matching modern listeners and initialized legacy
sessions. Installing, replacing, or removing a resource provider also triggers
`notifications/resources/list_changed`, regardless of provider support for
list-change notifications.
Re-registering the same instance sends no notification. For changes within
a provider, see [Wiring a dynamic provider](resource-lookup.md#wiring-a-dynamic-provider)
for an example that starts and stops an application-owned watch.

For changes originating outside the server (background jobs, database triggers,
external event buses), pass the server to notify both modern and legacy clients:

```clojure
;; Notify all modern and legacy clients subscribed to this URI
(server/notify-resource-changed server "file:///a-resource.txt")

;; Notify subscribers of a list change (:tools, :prompts, or :resources)
(server/notify-list-changed server :resources)
```

In multi-server deployments where local mutations are broadcast through an
external event bus, pass `:auto-notify-list-changes? false` to
`server/create-server` to disable automatic notifications for both protocol
eras. Call `server/notify-list-changed` once per event on each server, including
the server where the change originated.

`(server/stop-subscriptions server)` gracefully closes currently registered
streams. Requests still in admission can register afterward.

### Revoking Active Subscriptions

Use `server/close-subscriptions` to end matching modern streams, for example
when a user's access is revoked. Closing a stream drops pending notifications.
Pass `{:error json-rpc-error}` as the third argument to end the stream with
an error instead of the normal completion result.

Use `server/unsubscribe-resource` to remove a single URI while leaving the
stream and other subscriptions open. Once it returns, new publications for
that URI no longer match the affected listeners. Earlier or concurrent
publications may still be delivered, including updates waiting for asynchronous
fan-out or a mailbox write. Neither operation can recall a notification already
being sent.

Both functions take a predicate that receives the same listener view as
`server/subscription-listeners` and `:can-receive-event?`: a map with `:request`,
`:subscription-id`, and `:accepted`. In this view, `"resourceSubscriptions"`
in `:accepted` is a set of currently subscribed URIs when present. To check
membership, use `(contains? (get-in listener [:accepted "resourceSubscriptions"]) uri)`.

For example, if Ring middleware attaches a verified `::principal` to the request:

```clojure
(let [matches-user? (fn [{:keys [request]}]
                      (= user-id (:id (::principal (core/transport-meta request)))))]
  ;; Revoke access to just this resource:
  (server/unsubscribe-resource server matches-user? "file:///a-resource.txt"))

(let [matches-user? (fn [{:keys [request]}]
                      (= user-id (:id (::principal (core/transport-meta request)))))]
  ;; Revoke all active streams for this user:
  (server/close-subscriptions server matches-user?))
```

## Subscription ACL & Filtering Hooks

Three composable hooks let you check authorization and resource existence
and apply soft per-tenant limits to modern `subscriptions/listen` streams:

### 1. Provider-Level URI Filtering (`resources/ResourceSubscriptions`)

Custom dynamic resource providers can implement
`org.clojars.roklenarcic.mcp-server.resources/ResourceSubscriptions`:

- `(supports-subscriptions? [this])` — declares whether resource subscriptions
  are advertised.
- `(filter-subscriptions [this request uris])` — runs during
  `subscriptions/listen` **before** `:on-subscribe`. Receives the incoming
  `core/Request` and the deduplicated vector of requested URI strings; returns
  a sequential subset of those URI strings or a `JSONRPCError` to reject the
  listen request. To accept no resource URIs, return an empty collection such
  as `[]`. Invalid returns cause an internal error before acknowledgement.

See [Static Resources & Custom Resource Providers](resource-lookup.md) for a
full example.

### 2. Admission Control (`:on-subscribe`)

Pass `:on-subscribe (fn [request accepted] ...)` to `server/create-server` (or
`server/configure!`). It runs after capability and provider URI filtering,
before the subscription is acknowledged.

- `request` is the incoming `core/Request` (read verified caller identity from
  `core/transport-meta`).
- `accepted` is the filtered map of accepted notification kinds and resource
  URIs. Here and in the acknowledgement, `"resourceSubscriptions"` is an
  ordered vector when present.
- Return the (optionally further filtered) `accepted` map to acknowledge, or
  return a `JSONRPCError` to reject the subscription. The hook cannot add
  notification kinds or restore URIs removed by the provider. Invalid returns
  such as `nil` or `false` cause an internal error without opening a stream.

This example sets a **soft limit** of five active subscriptions per user.
`server/subscription-listeners` returns a snapshot. Concurrent requests can
each see fewer than five listeners before any of them registers, so the count
can exceed five. The hook rejects new requests while it sees five or more
listeners. Excess listeners stay active until they close and are removed
normally. The server-wide `:max-subscription-listeners` limit is enforced
atomically at registration.

```clojure
(server/create-server
  {:server-info info
   :serde serde
   :on-subscribe
   (fn [request accepted]
     (let [uid (:id (::principal (core/transport-meta request)))
           active (count (filter #(= uid (:id (::principal (core/transport-meta (:request %)))))
                                 (server/subscription-listeners (core/server request))))]
       (if (>= active 5)
         (core/->JSONRPCError -32000 "Per-user subscription limit reached" {:limit 5})
         accepted)))})
```

### 3. Delivery-Time Eligibility (`:can-receive-event?`)

Configure `:can-receive-event? (fn [listener event] ...)` through
`server/create-server` or `server/configure!`. The server-level callback runs
before enqueuing each matching modern subscription notification and cannot be
overridden per call. Pass `:meta` to `server/notify-resource-changed` or
`server/notify-list-changed` to supply event-specific information to the callback:

- `listener` — map with `:request`, `:subscription-id`, and `:accepted`.
- `event` — `{:type :list-changed :kind ... :meta ...}` or
  `{:type :resource-updated :uri ... :meta ...}`.

Return value controls delivery:

| Return value | Behavior |
|---|---|
| `:allow` (or any other truthy value) | Deliver the notification to this listener. |
| `:skip` (or `nil` / `false`) | Drop this event for this listener; keep subscription open. |
| `:unsubscribe` | Skip this event and remove the URI or list kind from future matches. Earlier or concurrent publications may still be delivered. |
| `:close` | Immediately close this listener and drop pending notifications. |

If `:can-receive-event?` throws an `Exception`, that event is skipped for that
listener. If your callback performs I/O, pass `:fanout-executor` to
`notify-resource-changed` / `notify-list-changed`. The default `:outbound-executor`
keeps SSE and WebSocket writes off the fan-out thread.

## Subscription Limits

Configure in `server/create-server` or `server/configure!`. Each
`subscriptions/listen` handler uses the configuration it reads when it starts.
Changes affect subsequent calls, even if an earlier admission hook is still
running. Lowering the listener limit does not evict existing listeners.

- `:subscriptions?` — boolean enabling modern `subscriptions/listen` (default:
  `true`). Set to `false` on synchronous Ring servers to reject
  `subscriptions/listen` with `-32000` and omit `listChanged` / `subscribe`
  from `server/discover`.
- `:max-subscription-listeners` — server-wide cap across HTTP, stdio and WebSocket
  (default: `1024`; `nil` = unlimited; excess gets `-32000`).
- `:max-subscription-uris` (default: `1024`; `nil` = unlimited) — for modern
  `subscriptions/listen`, limits URI entries per request, including duplicates
  (excess gets `-32602`). Because updates coalesce per list kind and per
  subscribed URI, this also bounds pending updates per listener. For legacy
  sessions, it limits distinct subscribed URIs as described below.

## Legacy Resource Subscriptions

Legacy (`2025-*`) clients use `resources/subscribe` and `resources/unsubscribe`.
The built-in registry accepts subscriptions to registered URIs. [Custom
providers](resource-lookup.md#custom-dynamic-resource-providers) can implement
`legacy/LegacyResourceSubscriptions` to check existence and authorization.
Both hooks can return a value directly or through a `CompletableFuture`.
A `JSONRPCError` or exception leaves the subscription unchanged. Any other
result, including `nil`, passes the provider check.

Each legacy session can subscribe to up to `:max-subscription-uris` distinct
URIs. The server checks capacity when adding the URI after the provider hook
succeeds. If two requests compete for the last slot, the first to add its URI
wins. A new URI at capacity gets `-32000` with `data.limit`. Subscribing again
to the same URI uses no extra slot. Unsubscribing frees the slot.

Each request uses the limit in effect when its handler started. Lowering it
does not evict existing subscriptions. `:max-subscription-listeners` applies
only to modern listeners.

The server tracks subscribed URIs per session. Replacing the provider does
not reset membership or recheck authorization on delivery. Clients can still
unsubscribe after a resource or provider is removed. Ending the session
discards its subscriptions without calling `unsubscribe` for each URI.
