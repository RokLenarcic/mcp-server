(ns org.clojars.roklenarcic.mcp-server.server
  "This namespace provides the main server implementation for MCP (Model Context Protocol).
   It includes server context management, spec builders, handler registration,
   and server lifecycle management."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.common :as handler]
            [org.clojars.roklenarcic.mcp-server.handler.completions :as h.completions]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.notify :as notify]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as h.prompts]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as h.resources]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as h.subscriptions]
            [org.clojars.roklenarcic.mcp-server.handler.tools :as h.tools]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch :as l.dispatch]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [defalias map-of ?assoc]]
            [org.clojars.roklenarcic.mcp-tools :as tools]))

(def shared-functions
  "Era-neutral MCP handlers, shared by the legacy and modern dispatch tables."
  (-> {"notifications/cancelled" [handler/handle-request-cancelled :notification]
       "completion/complete" [h.completions/handler :request]}
      h.resources/add-resources-handlers
      h.prompts/add-prompt-handlers
      h.tools/add-tool-handlers))

(def mcp-functions
  "Core MCP dispatch: a Dispatch record with a :legacy table (initialize
   handshake, protocol versions 2025-11-25 and earlier) and a :modern table
   (per-request _meta, protocol version 2026-07-28)."
  (rpc/->Dispatch (l.dispatch/legacy-table shared-functions)
                  (h.modern/modern-table shared-functions)))

(defn- plain-dispatch
  "Makes a plain map (pre 2026-07-28 API) the legacy table, with the default modern table."
  [table]
  (rpc/->Dispatch (l.dispatch/wrap-table table) (:modern mcp-functions)))

(defn add-tool
  "Adds a tool to a server context and notifies subscribed clients.

   Parameters:
   - server: the server context (or legacy session) atom
   - tool-spec: tool specification map created with `tool`

   Returns the server context atom."
  [server tool-spec]
  (log/info "Adding tool:" (:name tool-spec))
  (let [tool (mcp-headers/validate-tool! tool-spec)]
    (swap! server update-in [mcp/handlers :tools] assoc (:name tool) tool))
  server)

(defn- remove-handler! [server kind label item-name]
  (log/info (str "Removing " label ":") item-name)
  (swap! server
         (fn [state]
           (if (contains? (get-in state [mcp/handlers kind]) item-name)
             (update-in state [mcp/handlers kind] dissoc item-name)
             state)))
  server)

(defn remove-tool
  "Removes a tool from a server context and notifies subscribed clients.

   Parameters:
   - server: the server context (or legacy session) atom
   - tool-name: name of the tool to remove

   Returns the server context atom."
  [server tool-name]
  (remove-handler! server :tools "tool" tool-name))

(defn add-prompt
  "Adds a prompt to a server context and notifies subscribed clients.

   Parameters:
   - server: the server context (or legacy session) atom
   - prompt-spec: prompt specification map created with `prompt`

   Returns the server context atom."
  [server prompt-spec]
  (log/info "Adding prompt:" (:name prompt-spec))
  (swap! server update-in [mcp/handlers :prompts] assoc (:name prompt-spec) prompt-spec)
  server)

(defn remove-prompt
  "Removes a prompt from a server context and notifies subscribed clients.

   Parameters:
   - server: the server context (or legacy session) atom
   - prompt-name: name of the prompt to remove

   Returns the server context atom."
  [server prompt-name]
  (remove-handler! server :prompts "prompt" prompt-name))

(defn add-resource
  "Adds a static resource to a server context and notifies subscribed clients.

   Built-in static resources work out of the box (advertising `:subscribe true`
   and `:listChanged true`) without configuring a custom provider. Throws if a
   custom resources provider is currently configured via `set-resources-provider`.

   Parameters:
   - server: the server context (or legacy session) atom
   - resource-spec: resource specification map created with `resource-spec`
     (must contain non-empty string `:uri` and callable `:handler`)

   Returns the server context atom."
  [server {:keys [uri handler] :as spec}]
  (when-not (and (string? uri) (seq uri))
    (throw (ex-info "Resource must have a non-empty string :uri" {:resource spec})))
  (when-not (ifn? handler)
    (throw (ex-info "Resource must have a callable :handler" {:resource spec})))
  (log/info "Adding resource:" uri)
  (swap! server
         (fn [state]
           (when (get-in state [mcp/handlers :resources-provider])
             (throw (ex-info "Cannot add static resources while a custom resources provider is configured"
                             {:uri uri})))
           (assoc-in state [mcp/handlers :resources uri] spec)))
  server)

(defn remove-resource
  "Removes a static resource from a server context and notifies subscribed
   clients if the resource was present.

   Parameters:
   - server: the server context (or legacy session) atom
   - uri: URI of the resource to remove

   Returns the server context atom."
  [server uri]
  (remove-handler! server :resources "resource" uri))

(defn add-resource-template
  "Adds a resource template to a server context and notifies subscribed clients.
   A template with the same `:name` as an existing one replaces it.

   Parameters:
   - server: the server context (or legacy session) atom
   - template-spec: template specification map created with `resource-template`

   Returns the server context atom."
  [server template-spec]
  (when-not (and (string? (:name template-spec)) (seq (:name template-spec)))
    (throw (ex-info "Resource template must have a non-empty string :name" {:template template-spec})))
  (let [spec (h.resources/->resource-template template-spec)]
    (log/info "Adding resource template:" (:name spec) "for URI template:" (:uriTemplate spec))
    (swap! server update-in [mcp/handlers :resource-templates] assoc (:name spec) spec))
  server)

(defn remove-resource-template
  "Removes a resource template from a server context.

   Parameters:
   - server: the server context (or legacy session) atom
   - template-name: name of the template to remove

   Returns the server context atom."
  [server template-name]
  (remove-handler! server :resource-templates "resource template" template-name))

(defn- completion-ref-type [ref-kind]
  (case ref-kind
    :prompt "ref/prompt"
    :resource "ref/resource"
    (throw (ex-info "Completion ref-kind must be :prompt or :resource" {:ref-kind ref-kind}))))

(defn add-completion
  "Adds a completion handler specification to a server context.

   Parameters:
   - server: the server context (or legacy session) atom
   - completion-spec: completion specification map created with `completion`
     (`{:ref {:type \"ref/prompt\" :name ...} :handler fn}` or
      `{:ref {:type \"ref/resource\" :uri ...} :handler fn}`)

   Returns the server context atom."
  [server {:keys [ref handler] :as spec}]
  (let [{:keys [type name uri]} ref
        target (case type
                 "ref/prompt" name
                 "ref/resource" uri
                 (throw (ex-info "Completion spec :ref must have :type \"ref/prompt\" or \"ref/resource\""
                                 {:spec spec})))]
    (when-not (some? target)
      (throw (ex-info "Completion spec :ref is missing target (:name or :uri)" {:spec spec})))
    (when-not (ifn? handler)
      (throw (ex-info "Completion spec must have a callable :handler" {:spec spec})))
    (log/info "Adding completion handler for" type target)
    (swap! server update-in [mcp/handlers :completions] assoc [type target] handler)
    server))

(defn remove-completion
  "Removes a completion handler from a server context.

   Parameters:
   - server: the server context (or legacy session) atom
   - ref-kind: `:prompt` or `:resource`
   - target: prompt name or resource/template URI

   Returns the server context atom."
  [server ref-kind target]
  (let [ref-type (completion-ref-type ref-kind)]
    (log/info "Removing completion handler for" ref-type target)
    (swap! server update-in [mcp/handlers :completions] dissoc [ref-type target])
    server))

(defn set-completion-handler
  "Sets (or unsets if nil) a default completion handler called when no specific
   completion handler matches the incoming ref.

   Parameters:
   - server: the server context (or legacy session) atom
   - handler: 2-arity completion handler
              `(fn [request {:keys [ref argument context]}] ...)` or nil to unset.

   Returns the server context atom."
  [server handler]
  (if handler
    (do
      (log/info "Setting default completion handler")
      (swap! server update mcp/handlers assoc :def-completion handler))
    (do
      (log/info "Unsetting default completion handler")
      (swap! server update mcp/handlers dissoc :def-completion)))
  server)

(defn set-resources-provider
  "Sets (or unsets if nil) a custom dynamic resources provider for the server.

   The provider must satisfy `resources/Resources` (`read-resource`) and may
   optionally compose `resources/ResourceListing`, `resources/ResourceSubscriptions`,
   and/or `legacy/LegacyResourceSubscriptions` to declare and provide listing
   and subscription features.

   Custom providers are mutually exclusive with built-in static resources
   (`add-resource`); throws if static resources are currently registered.

   Parameters:
   - server: the server context (or legacy session) atom
   - provider: object satisfying `resources/Resources`, or nil to unset

   Returns the server context atom."
  [server provider]
  (if provider
    (do
      (when-not (satisfies? res/Resources provider)
        (throw (ex-info "Resources provider must satisfy resources/Resources" {:provider provider})))
      (log/info "Setting custom resources provider")
      (swap! server
             (fn [state]
               (when (seq (get-in state [mcp/handlers :resources]))
                 (throw (ex-info "Cannot set a custom resources provider while static resources are registered"
                                 {:static-uris (vec (keys (get-in state [mcp/handlers :resources])))})))
               (assoc-in state [mcp/handlers :resources-provider] provider))))
    (do
      (log/info "Unsetting custom resources provider")
      (swap! server update mcp/handlers dissoc :resources-provider)))
  server)

(defn make-dispatch
  "Creates a dispatch for JSON-RPC calls with the specified middleware.

   Parameters:
   - middleware: (optional) middleware stack to apply

   The dispatch has a legacy table and a modern table; the middleware is
   applied to all endpoints in both. See documentation on customizing this
   dispatch.

   Returns a configured Dispatch."
  ([] (make-dispatch []))
  ([middleware] (rpc/with-middleware mcp-functions middleware)))

(defn assoc-method
  "Adds a custom method handler to a dispatch.

   The handler is (fn [server-context req-meta params] result). Era specific
   middleware is applied automatically: legacy handlers require an initialized
   session, modern handlers get _meta validation, the shared server context atom
   and result decoration.

   Parameters:
   - dispatch: Dispatch created with make-dispatch
   - method: method name string
   - handler: handler function
   - era: (optional) :legacy or :modern to add to one table only, default both

   Note that middleware given to make-dispatch is not applied to handlers added
   with this function; apply it with rpc/with-middleware if needed.

   Returns the updated Dispatch."
  ([dispatch method handler]
   (-> dispatch
       (assoc-method method handler :legacy)
       (assoc-method method handler :modern)))
  ([dispatch method handler era]
   (let [dispatch (if (rpc/dispatch? dispatch) dispatch (plain-dispatch dispatch))]
     (case era
       :legacy (assoc-in dispatch [:legacy method] [(l.client/wrap-check-init handler) :request])
       :modern (assoc-in dispatch [:modern method] [(h.modern/wrap-modern-request handler) :request])))))

(def ^:private async-exempt-methods
  "Control-plane methods kept synchronous by `add-async-to-dispatch` so incoming
   client responses and cancellation notifications can unblock a saturated
   bounded executor."
  #{:client-resp "notifications/cancelled"})

(defn- wrap-table-async
  [table executor]
  (into {}
        (map (fn [[method entry]]
               [method (if (async-exempt-methods method)
                         entry
                         (update entry 0 rpc/wrap-executor executor))]))
        table))

(defn add-async-to-dispatch
  "Makes handlers in the dispatch table run asynchronously with the provided executor.

   Control-plane methods (`:client-resp` and `\"notifications/cancelled\"`) are left
   synchronous so incoming client responses and cancellations can always unblock a
   saturated bounded executor (matching per-handler `CompletableFuture` mode). Keep
   cancellation callbacks lightweight and use `*Async` with your executor if
   chaining blocking or heavy work onto `sampling`, `elicitation`, or `list-roots`
   futures. `\"notifications/progress\"` remains wrapped on `executor`.

   WARNING: Prefer staying synchronous until your deployment actually needs async
   dispatch (see doc/async.md and doc/dos-mitigation.md). The 1-arity default
   executor is UNBOUNDED:
   - On JDK 21+, it uses `Executors/newVirtualThreadPerTaskExecutor`, which places
     no cap on concurrent handler executions (risking heap, CPU, or downstream
     connection-pool exhaustion under bursts).
   - On JDK < 21, it falls back to `Executors/newCachedThreadPool` (with daemon
     threads), which spawns unbounded OS threads and can crash the JVM under
     concurrent load.

   When combined with an async Ring adapter (3-arity) or stdio streams, there is
   no transport-level in-flight request cap. For any untrusted or remote endpoint,
   pass a bounded ExecutorService to the 2-arity form or enforce concurrency
   limits in your server/middleware/proxy.

   Parameters:
   - dispatch: the dispatch table to modify
   - executor: (optional) ExecutorService to use; strongly recommended for
     remote or multi-client servers. Defaults to an unbounded virtual-thread
     executor (JDK 21+) or unbounded daemon cached thread pool (JDK < 21).

   Returns the modified dispatch table."
  ([dispatch]
   (if (util/runtime-vthreads?)
     (log/warn "add-async-to-dispatch 1-arity uses an unbounded virtual-thread executor; pass a bounded executor or enforce concurrency limits for untrusted or remote endpoints")
     (log/warn "add-async-to-dispatch 1-arity uses an unbounded cached thread pool (Executors/newCachedThreadPool); pass a bounded ExecutorService for untrusted or remote endpoints"))
   (add-async-to-dispatch dispatch (util/new-daemon-task-executor "mcp-async-")))
  ([dispatch executor]
   (if (rpc/dispatch? dispatch)
     (-> dispatch
         (update :legacy wrap-table-async executor)
         (update :modern wrap-table-async executor))
     (wrap-table-async dispatch executor))))

(defn- normalize-dispatch
  "A plain map dispatch (pre 2026-07-28 API) is used as the legacy table; the
   default modern table is used alongside it."
  [dispatch]
  (cond
    (nil? dispatch) (make-dispatch)
    (rpc/dispatch? dispatch) dispatch
    :else (do (log/warn "Plain map dispatch table is treated as the legacy table; the default modern (2026-07-28) table is used alongside it. Use make-dispatch and assoc-method to customize both.")
              (plain-dispatch dispatch))))

(defn- check-optional-fn! [k v]
  (when (and (some? v) (not (ifn? v)))
    (throw (ex-info (str (name k) " must be a function or nil") {k v}))))

(defn- server-limits [context]
  {mcp/max-subscription-listeners (bounded/validate-limit mcp/max-subscription-listeners (get context mcp/max-subscription-listeners 1024) 0)
   mcp/max-subscription-uris (bounded/validate-limit mcp/max-subscription-uris (get context mcp/max-subscription-uris 1024))
   mcp/max-content-stream-bytes (bounded/validate-limit mcp/max-content-stream-bytes (mcp/max-content-stream-bytes context))})

(defn create-server
  "Creates a mutable server context atom. Modern (2026-07-28) requests share this
   atom; legacy HTTP sessions copy its current map into per-client session atoms
   at initialization. Request-specific modern client metadata is kept separate
   from this context.

   Mandatory parameters:
   - server-info: map with :name, :version, :instructions, and optional :logging keys
   - json-serialization: json-rpc/JSONSerialization instance (see json package namespaces for implementations)

   Optional params (they have defaults):
   - context: map of application data and server configuration. See
     `org.clojars.roklenarcic.mcp-server` for supported keys, including protocol
     version selection, resource limits, and development-only exception message exposure.
   - dispatch: RPC dispatch table; use `make-dispatch` to build a custom one."
  ([server-info json-serialization context]
   (create-server server-info json-serialization context nil))
  ([server-info json-serialization context dispatch]
   (check-optional-fn! :on-subscribe (mcp/on-subscribe context))
   (check-optional-fn! :can-receive-event? (mcp/can-receive-event? context))
   (let [server (-> (rpc/base-session context server-info json-serialization (normalize-dispatch dispatch))
                    (assoc mcp/supported-versions (era/normalize-supported-versions (era/enabled-versions context))
                           ::mcp/subscriptions (h.subscriptions/registry))
                    (merge (server-limits context))
                    (atom))]
     (when (get context mcp/auto-notify-list-changes? true)
       (add-watch server ::subscriptions h.subscriptions/template-watcher))
     server)))

(defn set-page-size
  "Enables cursor-based pagination for list operations (tools/list, prompts/list,
   resources/list, resources/templates/list).

   When page-size is nil (the default), pagination is disabled and all items are
   returned on every list call. If your server registers large catalogs of
   tools, prompts, or resources, set a page size to avoid response-amplification
   DoS (and use a custom indexed Resources provider for very large resource sets).
   When set to a positive integer, list responses include a :nextCursor
   field whenever more items follow the current page.

   Parameters:
   - server:    the server context atom
   - page-size: positive integer, or nil to disable pagination

   Returns the server context atom."
  [server page-size]
  (when (some? page-size)
    (when-not (and (integer? page-size) (pos? page-size))
      (throw (ex-info "page-size must be a positive integer or nil"
                      {:page-size page-size}))))
  (swap! server assoc mcp/page-size page-size)
  server)

(defn set-params-validator
  "Enables tool parameter schema validation against each tool's :inputSchema.

   When set, every tools/call request is validated before the tool handler is
   invoked. If the arguments do not conform to the schema, an invalid-params
   JSON-RPC error is returned immediately and the handler is never called.

   Parameters:
   - server:    the server context atom
   - validator: a SchemaValidator instance (from one of the schema/* adapter
                namespaces), or nil to disable validation

   Returns the server context atom.

   Example:
     (require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt])
     (-> server
         (server/set-page-size 50)
         (server/set-params-validator (nnt/validator)))"
  [server validator]
  (if validator
    (do (log/info "Setting tool params validator")
        (swap! server assoc mcp/params-validator validator))
    (do (log/info "Unsetting tool params validator")
        (swap! server dissoc mcp/params-validator)))
  server)

(defn start-server-on-streams
  "Starts the MCP server using the provided input and output streams.

   Parameters:
   - server: the server context atom from `create-server`
   - input-stream: input stream to read JSON-RPC messages from
   - output-stream: output stream to write JSON-RPC responses to
   - opts: options map with optional keys:
     - :client-req-timeout-ms: timeout in milliseconds for client request roundtrips
     - :max-line-bytes: maximum UTF-8 bytes per incoming JSON-RPC line, excluding
       its terminator (default nil, unlimited)

   The server will run until input ends, a line exceeds the configured limit,
   or the thread is interrupted.
   Interrupting the thread will cause the server to stop gracefully."
  [server input-stream output-stream opts]
  (streams/run server input-stream output-stream opts))

(defn notify-resource-changed
  "Notifies clients that a resource has changed.

   Modern (2026-07-28) clients receive notifications/resources/updated on their
   subscriptions/listen streams if they subscribed to the URI. For a legacy
   session, the client is notified if subscriptions are enabled and the client
   has subscribed to this URI.

   Parameters:
   - server: the server context atom (or a live legacy session atom)
   - uri: URI of the resource that changed
   - opts (optional): map with optional `:meta`, `:fanout-executor`,
     `:can-receive-event?` for modern subscription delivery"
  ([server uri] (notify/resource-updated server uri))
  ([server uri opts] (notify/resource-updated server uri opts)))

(defn notify-tools-list-changed
  "Notifies modern subscriptions/listen clients that the list of tools has
   changed (for events originating outside local `add-tool`/`remove-tool`, such
   as an external event bus in a multi-server deployment).

   Parameters:
   - server: the server context atom
   - opts (optional): delivery options map (`:meta`, `:fanout-executor`,
     `:can-receive-event?`)"
  ([server] (notify/list-changed server :tools))
  ([server opts] (notify/list-changed server :tools opts)))

(defn notify-prompts-list-changed
  "Notifies modern subscriptions/listen clients that the list of prompts has
   changed (for events originating outside local `add-prompt`/`remove-prompt`,
   such as an external event bus in a multi-server deployment).

   Parameters:
   - server: the server context atom
   - opts (optional): delivery options map (`:meta`, `:fanout-executor`,
     `:can-receive-event?`)"
  ([server] (notify/list-changed server :prompts))
  ([server opts] (notify/list-changed server :prompts opts)))

(defn notify-resources-list-changed
  "Notifies clients that the list of resources has changed (for built-in static
   resources or custom providers that support list changed notifications).

   Parameters:
   - server: the server context atom (or a live legacy session atom)
   - opts (optional): delivery options map for modern subscriptions"
  ([server] (notify/resources-list-changed server))
  ([server opts] (notify/resources-list-changed server opts)))

(defn subscription-listeners
  "Returns a snapshot vector of active modern `subscriptions/listen` listener
   views (`{:request :subscription-id :accepted}`), or `[]` when the server
   context has no modern subscription registry.

   Useful for observability and enforcing per-principal caps inside
   `mcp/on-subscribe`."
  [server]
  (if-let [reg (::mcp/subscriptions @server)]
    (mapv h.subscriptions/listener-view (h.subscriptions/listeners reg))
    []))

(defn close-subscriptions
  "Gracefully ends modern subscriptions/listen streams for which
   `(pred listener)` returns a truthy value (e.g. on user/token revocation).
   `listener` is a map with `:request`, `:subscription-id`, and `:accepted`.
   Drops pending queued notifications by default."
  ([server pred] (close-subscriptions server pred nil))
  ([server pred opts]
   (some-> (::mcp/subscriptions @server) (h.subscriptions/close-where pred opts))))

(defn unsubscribe-resource
  "Removes `uri` from modern subscriptions/listen listeners for which
   `(pred listener)` returns a truthy value, without closing their streams."
  [server pred uri]
  (some-> (::mcp/subscriptions @server) (h.subscriptions/unsubscribe-uri pred uri)))

(defn stop-subscriptions
  "Gracefully ends all modern subscriptions/listen streams on the server
   context, e.g. on shutdown."
  [server]
  (some-> (::mcp/subscriptions @server) h.subscriptions/close-all))

(defn server-info
  "Creates server information and capabilities configuration.

   Parameters:
   - name: server name string
   - version: server version string
   - instructions: instructions for using the server
   - logging: (optional) minimum logging level for messages sent to client
     Set to nil to disable sending log messages to client. Valid levels are:
     :debug, :info, :notice, :warning, :error, :critical, :alert, :emergency

   Note: Messages are always logged by the server according to your logging configuration,
   regardless of this setting. This only affects messages explicitly sent to the client."
  ([name version instructions]
   (server-info name version instructions nil))
  ([name version instructions logging]
   (let [logging (when (some? logging)
                   (or (h.logging/parse-level logging)
                       (throw (ex-info "logging must be a valid MCP log level or nil" {:logging logging}))))]
     (map-of name version logging instructions))))

(defn server-info-ext
  "Extends a server-info map with optional MCP 2025-11-25 implementation metadata.

   Parameters:
   - info: server-info map created with the server-info function

   Optional keyword arguments (MCP 2025-11-25):
   - :title - human-readable display name for the server/client implementation
   - :description - description of the server
   - :icons - vector of icon maps, each with :src (required), and optionally
     :mimeType, :sizes (vector of strings), and :theme (\"light\" or \"dark\")
   - :website-url - URL of the server's website

   Optional keyword arguments (MCP 2026-07-28):
   - :cache - map with :ttl-ms (freshness hint in milliseconds, default 0) and
     :scope (\"public\" or \"private\", default \"private\") used for ttlMs and
     cacheScope on list, read and discover results
   - :extensions - map of extension identifiers to settings maps, advertised in
     the capabilities"
  [info & {:keys [title description icons website-url cache extensions]}]
  (?assoc info :title title :description description :icons icons :websiteUrl website-url
          :cache cache :extensions extensions))

(defn icon
  "Creates an icon specification (MCP 2025-11-25) for use with tools, prompts,
   resources, resource templates, and server-info-ext.

   Parameters:
   - src: URI pointing to the icon resource (required). Can be an HTTPS URL
     or a data URI with base64-encoded image data.

   Optional keyword arguments:
   - :mime-type - MIME type of the icon (e.g., \"image/png\", \"image/svg+xml\")
   - :sizes - vector of size strings (e.g., [\"48x48\"], [\"any\"] for SVG)
   - :theme - theme preference (\"light\" or \"dark\")"
  [src & {:keys [mime-type sizes theme]}]
  (?assoc {:src src} :mimeType mime-type :sizes sizes :theme theme))

(defn prompt-arg
  "Creates a wire-shaped PromptArgument map for use in `prompt`'s `:arguments`.

   Parameters:
   - arg-name: argument name (string or keyword; stored as string)

   Optional keyword arguments:
   - :description - description of the argument
   - :required - boolean indicating whether the argument is required
   - :title - human-readable display name (MCP 2025-06-18)"
  [arg-name & {:keys [description required title]}]
  (?assoc {:name (clojure.core/name arg-name)}
          :description description :required required :title title))

(defn prompt
  "Creates a wire-shaped Prompt specification map for `add-prompt`.

   Parameters:
   - name: programmatic prompt name string
   - handler: 2-arity function `(fn [request arguments] ...)`

   Optional keyword arguments:
   - :description - description of what the prompt does
   - :arguments - vector of PromptArgument maps (see `prompt-arg`)
   - :title - human-readable display name (MCP 2025-06-18)
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps (see `icon`)"
  [name handler & {:keys [description arguments title _meta icons]}]
  (?assoc {:name name :handler handler}
          :description description
          :arguments (when (some? arguments) (vec arguments))
          :title title :_meta _meta :icons icons))

(defn resource-spec
  "Creates a wire-shaped static resource specification map for `add-resource`.

   Parameters:
   - uri: URI string identifying the resource
   - name: programmatic name string
   - handler: 2-arity function `(fn [request {:keys [uri]}] ...)`

   Optional keyword arguments:
   - :description - description of the resource
   - :mime-type - MIME type of the resource
   - :annotations - MCP Annotations map (:audience, :priority, :lastModified)
   - :title - human-readable display name (MCP 2025-06-18)
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps (see `icon`)
   - :size - size of the raw resource content in bytes"
  [uri name handler & {:keys [description mime-type annotations title _meta icons size]}]
  (assoc (c/resource-desc uri name
                          :description description :mime-type mime-type
                          :annotations annotations :title title :_meta _meta
                          :icons icons :size size)
         :handler handler))

(defn resource-template
  "Creates a wire-shaped resource template specification map for
   `add-resource-template`.

   Parameters:
   - uri-template: URI template string with placeholders (RFC 6570)
   - name: programmatic name string for the template

   Optional keyword arguments:
   - :description - description of what the template provides
   - :mime-type - MIME type of resources created from this template
   - :annotations - MCP Annotations map (:audience, :priority, :lastModified)
   - :title - human-readable display name (MCP 2025-06-18)
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps (see `icon`)"
  [uri-template name & {:keys [description mime-type annotations title _meta icons]}]
  (h.resources/->resource-template
   (?assoc {:uriTemplate uri-template :name name}
           :description description :mimeType mime-type
           :annotations annotations :title title :_meta _meta :icons icons)))

(defn completion
  "Creates a wire-shaped completion specification map for `add-completion`.

   Parameters:
   - ref-kind: `:prompt` or `:resource`
   - target: prompt name (for `:prompt`) or resource/template URI (for `:resource`)
   - handler: 2-arity function `(fn [request {:keys [ref argument context]}] ...)`"
  [ref-kind target handler]
  (let [ref (case ref-kind
              :prompt {:type "ref/prompt" :name target}
              :resource {:type "ref/resource" :uri target}
              (throw (ex-info "Completion ref-kind must be :prompt or :resource" {:ref-kind ref-kind})))]
    {:ref ref :handler handler}))

(defalias str-schema tools/str-schema)
(defalias num-schema tools/num-schema)
(defalias int-schema tools/int-schema)
(defalias bool-schema tools/bool-schema)
(defalias arr-schema tools/arr-schema)
(defalias obj-schema tools/obj-schema)
(defalias tool-annotations tools/tool-annotations)
(defalias tool tools/tool)
(defalias cold-handler lazy/cold-handler)
(defalias warm-handler lazy/warm-handler)
(defalias warm-up! lazy/warm-up!)

(defn mcp-header
  "Marks a property schema to be mirrored by clients into the
   Mcp-Param-{header-name} HTTP header (MCP 2026-07-28 x-mcp-header
   annotation), e.g.

     {:region (mcp-header (str-schema \"Region\" nil) \"Region\")}

   The schema must be a string, integer or boolean schema, optionally nullable
   (e.g. :type [\"string\" \"null\"]), and header-name a non-empty HTTP
   field-name token. Throws otherwise. Uniqueness of header names and that the
   property is reachable from the input schema root via `properties` only are
   checked when the tool is added."
  [schema header-name]
  (let [errors (mcp-headers/property-errors header-name (or (:type schema) (get schema "type")))]
    (when (seq errors)
      (throw (ex-info (str "Invalid x-mcp-header " (pr-str header-name) ": " (str/join "; " errors))
                      {:header header-name :schema schema :errors errors})))
    (assoc schema :x-mcp-header header-name)))
