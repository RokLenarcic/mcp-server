# Static Resources & Custom Resource Providers

MCP servers can serve resources either through **built-in static resources** (`server/resource-spec` + `server/add-resource`) or through a **custom dynamic provider** (`server/set-resources-provider`). The two modes are mutually exclusive so static registrations are never silently ignored.

## Built-In Static Resources

Choose a static resource when you know its URI in advance. Its handler still
runs on every read, so the content can change. By default, registering a static
resource advertises `{:subscribe true :listChanged true}` in server capabilities.

### Adding Resources

Use the server from the [Quick Start](../README.md#quick-start) or any
server created with `server/create-server`. You can also register specs
at startup with the `:resources` option.

```clojure
(require '[org.clojars.roklenarcic.mcp-server.server :as server]
         '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[weather :refer [srv]])

(server/add-resource srv
  (server/resource-spec "weather://cities" "cities"
                        (fn [_ {:keys [uri]}]
                          (core/resource "Bergen, Oslo, Paris" "text/plain" uri))
                        :description "Cities with a forecast"
                        :mime-type "text/plain"
                        :title "Available cities"
                        :_meta {"com.example/source" "demo"}))
```

The resource handler function uses the uniform 2-arity signature:
- `request`: `core/Request`
- `{:keys [uri]}`: map containing the requested resource URI

### Removing Resources

```clojure
(server/remove-resource srv "weather://cities")
```

### Automatic Notifications

When you add or remove a static resource on the server, initialized legacy clients and matching modern listeners automatically receive `notifications/resources/list_changed`. Set `mcp/auto-notify-list-changes?` to `false` to disable automatic delivery to modern listeners.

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

Return a collection for multiple items, or wrap them with envelope metadata via
`(core/resource-result items :_meta {...})`.

## Resource templates

A template advertises a pattern clients can fill in. It does **not** register
a read handler. Register the concrete URIs as static resources or supply a
[dynamic provider](#custom-dynamic-resource-providers) to handle them.

```clojure
(server/add-resource-template srv
  (server/resource-template "weather://forecast/{location}" "forecast"
                            :description "Weather by city"
                            :mime-type "text/plain"
                            :title "City forecast"
                            :annotations {:audience [:user :assistant] :priority 0.8}
                            :_meta {"com.example/category" "travel"}))
```

Pass `:resource-templates` at startup or call `server/add-resource-template`
to add or replace a template by name. Remove it with
`(server/remove-resource-template srv "forecast")`. To suggest values for
`location`, register a [completion handler](prompts-and-completions.md#completions)
using the template URI.

## Resource Subscriptions

Notify subscribed clients when a resource's contents change:

```clojure
(server/notify-resource-changed srv "weather://cities")
```

Pass the shared server to notify modern listeners and legacy sessions subscribed to the exact URI. To target just one legacy client, pass its legacy exchange. See [subscriptions and filtering](subscriptions.md).

## Custom Dynamic Resource Providers

For dynamic backends (filesystems, databases, APIs), implement composable protocols from `org.clojars.roklenarcic.mcp-server.resources` and install the provider with `(server/set-resources-provider srv provider)`. Use a server with no static resources, or remove them first.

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

(server/set-resources-provider srv my-provider)
```
