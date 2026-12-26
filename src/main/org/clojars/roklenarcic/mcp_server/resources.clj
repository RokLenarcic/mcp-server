(ns org.clojars.roklenarcic.mcp-server.resources
  "Composable protocols shared by the built-in registry and custom providers.

   For static or in-memory resources, use `server/resource-spec` and
   `server/add-resource` directly without implementing a provider.

   Custom providers implement `Resources` (for `resources/read`) and may
   optionally compose:
   - `ResourceListing` — to serve `resources/list` and declare list-change
     notification support
   - `ResourceSubscriptions` — to advertise and filter modern (2026-07-28)
     `subscriptions/listen` resource URI subscriptions
   - `legacy/LegacyResourceSubscriptions` — to accept or reject legacy (2025-*)
     `resources/subscribe` and `resources/unsubscribe` requests. The server
     tracks subscribed URIs per session.")

(defprotocol Resources
  "Core protocol for resource providers serving `resources/read`.

   Methods receive a `core/Request` (which also implements `legacy/LegacyExchange`
   under legacy sessions)."

  (read-resource [this request uri]
    "Reads the resource content for `uri`.

     Parameters:
     - this: the resource provider instance
     - request: `core/Request` for accessing server/session context and metadata
     - uri: string URI of the requested resource

     Returns a resource read result, or a `CompletableFuture` of one:
     - a plain wire `ReadResourceResult` map (`{:contents [...] :_meta ...}`),
       resource contents map (`{:uri ... :text/:blob ...}`), String, `byte[]`,
       `InputStream`, or collection of them
     - `nil` when the resource does not exist (translated to Resource Not Found)
     - a `JSONRPCError`
     - a `core/input-required` result (MCP 2026-07-28 only)"))

(defprotocol ResourceListing
  "Optional protocol for custom resource providers that enumerate resources
   for `resources/list` and optionally emit `notifications/resources/list_changed`.

   Providers that do not implement `ResourceListing` return an empty resource
   list for `resources/list` and advertise `:listChanged false`."

  (list-resources [this request cursor]
    "Lists available resources with optional pagination.

     Parameters:
     - this: the resource provider instance
     - request: `core/Request` for accessing server/session context and metadata
     - cursor: optional pagination cursor (string or nil)

     Returns a map, `JSONRPCError`, or `CompletableFuture` of either. A result
     map contains:
      - :resources - sequential collection of resource description maps (see `core/resource-desc`)
     - :nextCursor - optional string cursor for the next page
     - :_meta - optional result metadata map
     - :ttlMs - optional non-negative integer cache lifetime in milliseconds (modern clients)
     - :cacheScope - optional \"public\" or \"private\" cache scope (modern clients)")

  (supports-list-changed? [this]
    "Returns true if this provider emits `notifications/resources/list_changed`,
     false otherwise."))

(defprotocol ResourceSubscriptions
  "Optional protocol for custom resource providers that support modern
   (2026-07-28) `subscriptions/listen` resource URI subscriptions.

   For legacy (2025-*) per-session `resources/subscribe` support, also implement
   `org.clojars.roklenarcic.mcp-server.legacy/LegacyResourceSubscriptions`."

  (supports-subscriptions? [this]
    "Returns true if this provider supports resource subscriptions, false
     otherwise.")

  (filter-subscriptions [this request uris]
    "Filters or validates requested resource URIs during `subscriptions/listen`.

     Called only when `supports-subscriptions?` is true and the client requested
     `resourceSubscriptions`. Runs before `mcp/on-subscribe` (if configured).

     Parameters:
     - this: the resource provider instance
     - request: `core/Request` for the incoming listen request (or nil if invoked
       without request middleware)
     - uris: deduplicated vector of requested URI strings

     Returns a sequential subset of `uris` (e.g. `uris` unchanged, a filtered
     sequence, or `[]`), or a `JSONRPCError` to reject the subscription."))

(defn listable?
  "True if `provider` implements `ResourceListing`."
  [provider]
  (satisfies? ResourceListing provider))

(defn list-changed-supported?
  "True if `provider` implements `ResourceListing` and advertises list-changed
   notifications."
  [provider]
  (boolean (and (satisfies? ResourceListing provider)
                (supports-list-changed? provider))))

(defn subscriptions-supported?
  "True if `provider` implements `ResourceSubscriptions` and advertises
   subscription support."
  [provider]
  (boolean (and (satisfies? ResourceSubscriptions provider)
                (supports-subscriptions? provider))))

(defn ^:no-doc list-changed?
  "Detects static resource and template changes when list notifications are
   enabled. A change in provider identity always invalidates the list."
  [old-handlers new-handlers]
  (let [old-provider (:resources-provider old-handlers)
        new-provider (:resources-provider new-handlers)]
    (if (identical? old-provider new-provider)
      (and (or (not= (:resources old-handlers) (:resources new-handlers))
               (not= (:resource-templates old-handlers) (:resource-templates new-handlers)))
           (or (nil? new-provider) (list-changed-supported? new-provider)))
      true)))
