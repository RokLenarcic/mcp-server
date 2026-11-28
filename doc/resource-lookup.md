# Lookup Map Resources

This implementation provides a simple resource management system using an in-memory lookup map. It's suitable for servers with a known set of resources that don't change frequently.

## Setup

Import the lookup namespace and configure the resource handler:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup])

(server/set-resources-handler session (lookup/lookup-map true))
```

The boolean parameter determines whether the server advertises subscription support to clients. Set it to `true` if you plan to notify clients about resource changes.

## Managing Resources

### Adding Resources

Add resources to either template sessions (before starting the server) or live sessions (during runtime):

```clojure
(lookup/add-resource session
                     (core/resource-desc "file:///a-resource.txt" 
                                         "My Resource" 
                                         "A big file of works" 
                                         "text/plain" 
                                         nil)
                     (fn [exchange uri]
                       ;; Resource handler function
                       "Resource content here"))
```

The resource handler function receives:
- `exchange`: The request context
- `uri`: The requested resource URI

### Removing Resources

Remove resources by their URI:

```clojure
(lookup/remove-resource session "file:///a-resource.txt")
```

### Automatic Notifications

When you add or remove resources from a live session, the client automatically receives a notification about the resource list change.

## Handler Response Types

Resource handlers can return different types of responses:

### Simple Responses

```clojure
;; String body with explicit MIME type
(core/resource "File content here" "text/plain" nil)

;; Binary data
(core/resource (byte-array [1 2 3 4]) "application/octet-stream" nil)

;; With custom URI (nil uses the request URI)
(core/resource "File content here" "text/plain" "file:///custom-path.txt")
```

### Custom Response Objects

For advanced use cases, implement `ResourceContents` (formerly
`ResourceResponse`). Return `nil` from `-res-meta` to omit `:_meta`:

```clojure
(reify org.clojars.roklenarcic.mcp-server.protocol/ResourceContents
  (-res-body [this] "Response body")
  (-res-mime [this] "text/plain")
  (-res-uri [this] "file:///custom-uri.txt")
  (-res-meta [this] {"com.example/source" "custom"}))
```

## Resource Subscriptions

If you enabled subscription support during setup, call this when a resource's
contents change. The caller can be a background job or watcher; it does not need
a request object.

```clojure
(server/notify-resource-changed session "file:///a-resource.txt")
```

For modern `subscriptions/listen`, pass the shared server context atom. The
server sends the update to active subscriptions that accepted the exact URI
string. Each HTTP subscription receives the update on the SSE response to its
own listen request. On stdio the subscriptions share an output, and each update
carries a subscription ID.

For legacy subscriptions, pass the live client session atom. The server checks
the provider's `subscribed?` method before notifying that session's client.

### Proposed provider-owned delivery

The current modern path uses the provider's `supports-subscriptions?` capability,
but it doesn't call the provider's `subscribe` method or apply any per-request
rules from `get-resource`. Filtering resource reads by user therefore does not
filter modern subscription delivery.

The proposed design puts individual resource subscriptions under the provider's
control:

1. When a client opens a subscription, the provider receives the requested URI
   and the listen `Request`. The provider decides whether to accept it and retains
   a notification target for that stream.
2. A background change reaches the provider through an implementation-specific
   entry point or event source. The producer needs access to the provider, not
   the original request. The provider selects the registrations to notify and
   sends through their retained targets. It decides when to check permissions
   and how to route updates by URI, user, tenant, or other application context.
3. When the stream ends, the provider removes that stream's registrations.
   Another stream subscribed to the same URI has its own registration.

The library would provide the stream-bound sender and termination signal, send
the acknowledgment before any updates, and attach the subscription ID on the
wire. The lookup provider would offer simple URI-based delivery for resources
shared by all clients. Custom providers could supply their own routing and
change sources. This provider-owned flow is a design proposal, not part of the
current API.

## Example Implementation

Here's a complete example showing a file-based resource system:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup]
         '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[clojure.string :as str])

(defn file-resource-handler [exchange uri]
  (try
    (let [content (slurp (str "/path/to/files/" (last (str/split uri #"/"))))]
      (core/resource content "text/plain" uri))
    (catch Exception e
      (core/resource-not-found uri))))

(defn setup-file-resources [session]
  (let [files ["config.txt" "data.json" "readme.md"]]
    (doseq [filename files]
      (lookup/add-resource session
                           (core/resource-desc (str "file:///" filename)
                                               filename
                                               (str "Content of " filename)
                                               "text/plain"
                                               nil)
                           file-resource-handler))))

;; Initialize with subscription support
(server/set-resources-handler session (lookup/lookup-map true))
(setup-file-resources session)
```

This example creates a resource handler that serves files from a local directory and provides proper error handling for missing files.
