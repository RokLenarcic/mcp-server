# Static Resources & Custom Resource Providers

MCP servers can serve resources either through **built-in static resources** (`server/resource-spec` + `server/add-resource`) or through a **custom dynamic provider** (`server/set-resources-provider`). The two modes are mutually exclusive so static registrations are never silently ignored.

## Built-In Static Resources

Static resources work out of the box—no separate lookup namespace or provider setup is required. Registering a static resource automatically advertises `{:subscribe true :listChanged true}` in server capabilities.

### Adding Resources

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server :as server]
         '[org.clojars.roklenarcic.mcp-server.core :as core])

(server/add-resource server
                     (server/resource-spec "file:///a-resource.txt" "My Resource"
                                           (fn [request {:keys [uri]}]
                                             ;; Resource handler function
                                             "Resource content here")
                                           :description "A big file of works"
                                           :mime-type "text/plain"))
```

The resource handler function uses the uniform 2-arity signature:
- `request`: `core/Request`
- `{:keys [uri]}`: map containing the requested resource URI

### Removing Resources

```clojure
(server/remove-resource server "file:///a-resource.txt")
```

### Automatic Notifications

When you add or remove a static resource on a server context atom (or live legacy session atom), subscribed clients automatically receive `notifications/resources/list_changed` (unless `mcp/auto-notify-list-changes?` is set to `false`).

## Handler Response Types

Resource handlers and `read-resource` implementations can return:

### Simple Responses

```clojure
;; Plain string (defaults to "text/plain" and the request URI)
"File content here"

;; String body with explicit MIME type
(core/resource "File content here" "text/plain" nil)

;; Binary data (byte[] or InputStream)
(core/resource (byte-array [1 2 3 4]) "application/octet-stream" nil)

;; With custom URI (nil uses the request URI)
(core/resource "File content here" "text/plain" "file:///custom-path.txt")
```

### Plain Wire Maps

```clojure
{:uri "file:///custom-uri.txt"
 :mimeType "text/plain"
 :text "Response body"
 :_meta {"com.example/source" "custom"}}
```

Or wrap multiple items with envelope metadata via `(core/resource-result items :_meta {...})`.

## Resource Subscriptions

Notify subscribed clients when a resource's contents change:

```clojure
(server/notify-resource-changed server "file:///a-resource.txt")
```

For modern `subscriptions/listen`, pass the shared server context atom. The server sends the update to active subscriptions that accepted the exact URI string. For legacy sessions, pass the live client session atom.

## Custom Dynamic Resource Providers

For dynamic backends (filesystems, databases, APIs), implement composable protocols from `org.clojars.roklenarcic.mcp-server.resources` and install the provider with `(server/set-resources-provider server provider)`.

- **`resources/Resources`** (required): `(read-resource [this request uri])` — returns resource contents (or `nil` for Resource Not Found, a `JSONRPCError`, `core/input-required` under 2026-07-28, or a `CompletableFuture` of any of those).
- **`resources/ResourceListing`** (optional): `(list-resources [this request cursor])` and `(supports-list-changed? [this])`. Providers that omit `ResourceListing` return `{:resources []}` on `resources/list` and advertise `:listChanged false`.
- **`resources/ResourceSubscriptions`** (optional): `(supports-subscriptions? [this])` and `(filter-subscriptions [this request uris])` — lets the provider declare modern subscription support and filter or reject requested URIs during `subscriptions/listen`.
- **`legacy/LegacyResourceSubscriptions`** (optional, in `org.clojars.roklenarcic.mcp-server.legacy`): `(subscribe [this exchange uri])`, `(unsubscribe [this exchange uri])`, and `(subscribed? [this exchange uri])` for legacy 2025-* `resources/subscribe`.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.resources :as res]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(def my-provider
  (reify
    res/Resources
    (read-resource [_ _request uri]
      (when (= uri "app://status")
        (core/resource "ok" "text/plain" uri)))

    res/ResourceListing
    (list-resources [_ _request _cursor]
      {:resources [(core/resource-desc "app://status" "status"
                                       :description "Service status"
                                       :mime-type "text/plain")]})
    (supports-list-changed? [_] false)

    res/ResourceSubscriptions
    (supports-subscriptions? [_] true)
    (filter-subscriptions [_ _request uris]
      (filterv #(= "app://status" %) uris))))

(server/set-resources-provider server my-provider)
```
