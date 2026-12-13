(ns org.clojars.roklenarcic.mcp-server.server
  "This namespace provides the main server implementation for MCP (Model Context Protocol).
   It includes session management, handler registration, and server lifecycle management."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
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
  "Adds a tool to a session and notifies the client.
   
   Parameters:
   - session: the session atom
   - tool-spec: tool specification map created with the 'tool' function
   
   Returns the session atom."
  [session tool-spec]
  (log/info "Adding tool:" (:name tool-spec))
  (let [tool (mcp-headers/validate-tool! tool-spec)]
    (swap! session update-in [mcp/handlers :tools] assoc (:name tool) tool))
  session)

(defn remove-tool
  "Removes a tool from a session and notifies the client.
   
   Parameters:
   - session: the session atom
   - tool-name: name of the tool to remove
   
   Returns the session atom."
  [session tool-name]
  (log/info "Removing tool:" tool-name)
  (swap! session update-in [mcp/handlers :tools] dissoc tool-name)
  session)

(defn add-prompt
  "Adds a prompt to a session and notifies the client.
   
   Parameters:
   - session: the session atom
   - prompt-spec: prompt specification map created with the 'prompt' function
   
   Returns the session atom."
  [session prompt-spec]
  (log/info "Adding prompt:" (:name prompt-spec))
  (swap! session update-in [mcp/handlers :prompts] assoc (:name prompt-spec) (h.prompts/->prompt prompt-spec))
  session)

(defn remove-prompt
  "Removes a prompt from a session and notifies the client.
   
   Parameters:
   - session: the session atom
   - prompt-name: name of the prompt to remove
   
   Returns the updated session atom."
  [session prompt-name]
  (log/info "Removing prompt:" prompt-name)
  (swap! session update-in [mcp/handlers :prompts] dissoc prompt-name)
  session)

(defn set-roots-changed-callback
  "Sets (or unsets if nil) a callback that is called whenever the client's roots change.
   
   Parameters:
   - session: the session atom
   - callback: function (fn [exchange] ...) to call on root changes, or nil to unset
   
   Returns the session atom."
  [session callback]
  (if callback
    (do (log/info "Setting roots changed callback")
        (swap! session update mcp/handlers assoc :roots-changed-callback callback))
    (do (log/info "Unsetting roots changed callback")
        (swap! session update mcp/handlers dissoc :roots-changed-callback)))
  session)

(defn add-resource-template
  "Add a resource template to a session.

   Parameters:
   - session: the session atom
   - uri-template: URI template string with placeholders
   - name: programmatic name for the template
   - description: description of what the template provides, or nil to omit
   - mime-type: MIME type of resources created from this template, or nil to omit
   - annotations: (optional) MCP Annotations map (:audience, :priority, :lastModified).
   A template with the same name as an existing one replaces it.

    Optional keyword arguments (MCP 2025-06-18):
   - :title - human-readable display name; clients SHOULD prefer it over name
     when present
   - :_meta - map of arbitrary metadata to attach to this template. Keys
     under :_meta are preserved verbatim on the wire.

   Optional keyword arguments (MCP 2025-11-25):
   - :icons - vector of icon maps for display in user interfaces. Each map
     has :src (required), and optionally :mimeType, :sizes, :theme (see server/icon).

   Returns the session atom."
  ([session uri-template name description mime-type]
   (add-resource-template session uri-template name description mime-type nil))
  ([session uri-template name description mime-type annotations & {:keys [title _meta icons]}]
   (log/info "Adding resource template:" name "for URI template:" uri-template)
   (let [spec (?assoc {:uriTemplate uri-template :name name}
                      :description description :mimeType mime-type
                      :annotations annotations :title title :_meta _meta :icons icons)]
     (swap! session update-in
            [mcp/handlers :resource-templates]
            (fn [templates]
              (conj (filterv #(not= name (:name %)) templates)
                    (h.resources/->resource-template spec)))))
   session))

(defn remove-resource-template
  "Remove a resource template from a session.
   
   Parameters:
   - session: the session atom
   - template-name: name of the template to remove
   
   Returns the session atom."
  [session template-name]
  (log/info "Removing resource template:" template-name)
  (swap! session update-in
         [mcp/handlers :resource-templates]
         (fn [templates] (filterv #(not= template-name (:name %)) templates)))
  session)

(defn add-completion
  "Adds a completion handler to a session.

   Parameters:
   - session: the session atom
   - ref-type: \"ref/resource\" or \"ref/prompt\"
   - ref-name: resource URI or prompt name
   - handler: completion handler function
              (fn [exchange name value context] core/completion-resp).
              context is the optional :context map sent by the client
              (MCP 2025-06-18) carrying previously-resolved arguments under
              :arguments, or nil if the client did not include one.

   Returns the updated session atom."
  [session ref-type ref-name handler]
  (log/info "Adding completion handler for" ref-type ref-name)
  (swap! session update-in [mcp/handlers :completions] assoc [ref-type ref-name] handler)
  session)

(defn remove-completion
  "Removes a completion handler from a session.
   
   Parameters:
   - session: the session atom
   - ref-type: type of reference
   - ref-name: name of the specific reference
   
   Returns the session atom."
  [session ref-type ref-name]
  (log/info "Removing completion handler for" ref-type ref-name)
  (swap! session update-in [mcp/handlers :completions] dissoc [ref-type ref-name])
  session)

(defn set-completion-handler
  "Sets (or unsets if nil) a general completion handler that is called if there are no
   specific completion handlers that match.

   Parameters:
   - session: the session atom
   - handler: general completion handler function
              (fn [exchange ref-type ref-name name value context] core/completion-resp)
              or nil to unset. context is the optional :context map sent by
              the client (MCP 2025-06-18) carrying previously-resolved
              arguments under :arguments, or nil if the client did not
              include one.

   Returns the session atom."
  [session handler]
  (if handler
    (do
      (log/info "Setting default completion handler")
      (swap! session update mcp/handlers assoc :def-completion handler))
    (do
      (log/info "Unsetting default completion handler")
      (swap! session update mcp/handlers dissoc :def-completion)))
  session)

(defn set-resources-handler
  "Sets (or unsets if nil) the main resources handler that will handle resource requests.
   
   Parameters:
   - session: the session atom
   - resources-proto: resources protocol object implementing the Resources interface, or nil to unset
   
   Returns the session atom."
  [session resources-proto]
  (if resources-proto
    (do
      (log/info "Setting resources handler")
      (swap! session update mcp/handlers assoc :resources resources-proto))
    (do
      (log/info "Unsetting resources handler")
      (swap! session update mcp/handlers dissoc :resources)))
  session)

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

   The handler is (fn [rpc-session req-meta params] result). Era specific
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

(defn make-session
  "Creates a mutable server context atom. Modern requests share this atom;
   HTTP legacy sessions copy its current map into their own atoms at initialization.
   Request-specific modern client metadata is kept separate from this context.
   
   Mandatory parameters:
   - server-info: map with :name, :version, :instructions, and optional :logging keys
   - json-serialization: json-rpc/JSONSerialization instance (see json package namespaces for implementations)

   Optional params (they have defaults):
   - context is a map of application data and server configuration. See
     `org.clojars.roklenarcic.mcp-server` for supported keys, including protocol
      version selection, resource limits, and development-only exception message exposure.
   - dispatch is RPC dispatch table, use make-dispatch to make your own"
  ([server-info json-serialization context]
   (make-session server-info json-serialization context nil))
  ([server-info json-serialization context dispatch]
   (let [on-sub (mcp/on-subscribe context)
         can-recv (mcp/can-receive-event? context)
         auto-notify? (get context mcp/auto-notify-list-changes? true)]
     (when (and (some? on-sub) (not (ifn? on-sub)))
       (throw (ex-info "on-subscribe must be a function or nil" {:on-subscribe on-sub})))
     (when (and (some? can-recv) (not (ifn? can-recv)))
       (throw (ex-info "can-receive-event? must be a function or nil" {:can-receive-event? can-recv})))
     (let [session (-> (rpc/base-session context server-info json-serialization (normalize-dispatch dispatch))
                       (assoc mcp/supported-versions (era/normalize-supported-versions (era/enabled-versions context)))
                       (assoc mcp/max-subscription-listeners (bounded/validate-limit mcp/max-subscription-listeners (get context mcp/max-subscription-listeners 1024) 0)
                              mcp/max-subscription-uris (bounded/validate-limit mcp/max-subscription-uris (get context mcp/max-subscription-uris 1024))
                              mcp/max-content-stream-bytes (bounded/validate-limit mcp/max-content-stream-bytes (mcp/max-content-stream-bytes context)))
                       (assoc ::mcp/subscriptions (h.subscriptions/registry))
                       (atom))]
       (when auto-notify?
         (add-watch session ::subscriptions h.subscriptions/template-watcher))
       session))))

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
   - session:    the session atom
   - page-size:  positive integer, or nil to disable pagination

   Returns the session atom."
  [session page-size]
  (when (some? page-size)
    (when-not (and (integer? page-size) (pos? page-size))
      (throw (ex-info "page-size must be a positive integer or nil"
                      {:page-size page-size}))))
  (swap! session assoc mcp/page-size page-size)
  session)

(defn set-params-validator
  "Enables tool parameter schema validation against each tool's :inputSchema.

   When set, every tools/call request is validated before the tool handler is
   invoked. If the arguments do not conform to the schema, an invalid-params
   JSON-RPC error is returned immediately and the handler is never called.

   Parameters:
   - session:   the session atom
   - validator: a SchemaValidator instance (from one of the schema/* adapter
                namespaces), or nil to disable validation

   Returns the session atom.

   Example:
     (require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt])
     (-> session
         (server/set-page-size 50)
         (server/set-params-validator (nnt/validator)))"
  [session validator]
  (if validator
    (do (log/info "Setting tool params validator")
        (swap! session assoc mcp/params-validator validator))
    (do (log/info "Unsetting tool params validator")
        (swap! session dissoc mcp/params-validator)))
  session)

(defn start-server-on-streams
  "Starts the MCP server using the provided input and output streams.
   
   Parameters:
   - session-template: session template to use for creating the actual session
   - input-stream: input stream to read JSON-RPC messages from
   - output-stream: output stream to write JSON-RPC responses to
    - opts: options map with optional keys:
      - :client-req-timeout-ms: timeout in milliseconds for client request roundtrips
      - :max-line-bytes: maximum UTF-8 bytes per incoming JSON-RPC line, excluding
        its terminator (default nil, unlimited)
   
   The server will run until input ends, a line exceeds the configured limit,
   or the thread is interrupted.
   Interrupting the thread will cause the server to stop gracefully."
  [session-template input-stream output-stream opts]
  (streams/run session-template input-stream output-stream opts))

(defn notify-resource-changed
  "Notifies clients that a resource has changed.

   Modern (2026-07-28) clients receive notifications/resources/updated on their
   subscriptions/listen streams if they subscribed to the URI. For a legacy
   session, the client is notified if subscriptions are enabled and the client
   has subscribed to this URI.

   Parameters:
   - session: the session atom (session template, or a legacy session)
   - uri: URI of the resource that changed
   - opts (optional): map with optional `:meta`, `:fanout-executor`,
     `:can-receive-event?` for modern subscription delivery"
  ([session uri] (notify/resource-updated session uri))
  ([session uri opts] (notify/resource-updated session uri opts)))

(defn notify-tools-list-changed
  "Notifies modern subscriptions/listen clients that the list of tools has
   changed (for events originating outside local `add-tool`/`remove-tool`, such
   as an external event bus in a multi-server deployment).

   Parameters:
   - session: the server context atom
   - opts (optional): delivery options map (`:meta`, `:fanout-executor`,
     `:can-receive-event?`)"
  ([session] (notify/list-changed session :tools))
  ([session opts] (notify/list-changed session :tools opts)))

(defn notify-prompts-list-changed
  "Notifies modern subscriptions/listen clients that the list of prompts has
   changed (for events originating outside local `add-prompt`/`remove-prompt`,
   such as an external event bus in a multi-server deployment).

   Parameters:
   - session: the server context atom
   - opts (optional): delivery options map (`:meta`, `:fanout-executor`,
     `:can-receive-event?`)"
  ([session] (notify/list-changed session :prompts))
  ([session opts] (notify/list-changed session :prompts opts)))

(defn notify-resources-list-changed
  "Notifies clients that the list of resources has changed (for resource
   providers that support list changed notifications).

   Parameters:
   - session: the session atom (session template, or a legacy session)
   - opts (optional): delivery options map for modern subscriptions"
  ([session] (notify/resources-list-changed session))
  ([session opts] (notify/resources-list-changed session opts)))

(defn subscription-listeners
  "Returns a snapshot vector of active modern `subscriptions/listen` listener
   views (`{:request :subscription-id :accepted}`), or `[]` when the session has
   no modern subscription registry.

   Useful for observability and enforcing per-principal caps inside
   `mcp/on-subscribe`."
  [session]
  (if-let [reg (::mcp/subscriptions @session)]
    (mapv h.subscriptions/listener-view (h.subscriptions/listeners reg))
    []))

(defn close-subscriptions
  "Gracefully ends modern subscriptions/listen streams for which
   `(pred listener)` returns a truthy value (e.g. on user/token revocation).
   `listener` is a map with `:request`, `:subscription-id`, and `:accepted`.
   Drops pending queued notifications by default."
  ([session pred] (close-subscriptions session pred nil))
  ([session pred opts]
   (some-> (::mcp/subscriptions @session) (h.subscriptions/close-where pred opts))))

(defn unsubscribe-resource
  "Removes `uri` from modern subscriptions/listen listeners for which
   `(pred listener)` returns a truthy value, without closing their streams."
  [session pred uri]
  (some-> (::mcp/subscriptions @session) (h.subscriptions/unsubscribe-uri pred uri)))

(defn stop-subscriptions
  "Gracefully ends all modern subscriptions/listen streams of the session
   template, e.g. on shutdown."
  [session]
  (some-> (::mcp/subscriptions @session) h.subscriptions/close-all))

(defn notify-elicitation-complete
  "Sends notifications/elicitation/complete to the client (MCP 2025-11-25,
   legacy sessions only; removed in 2026-07-28).

   Call this when an out-of-band URL-mode elicitation interaction completes on the
   server side, to inform the client that it may retry the original request.

   Parameters:
   - session: the session atom
   - elicitation-id: the elicitationId from the original elicitation/create request"
  [session elicitation-id]
  (rpc/send-notification session "notifications/elicitation/complete"
                         {:elicitationId elicitation-id}))

(defn exchange
  "Creates a legacy session-level RequestExchange for background client
   communication (logging, roots, sampling, elicitation) outside a handler.

   For stdio, supply the running server's session atom. For legacy HTTP,
   supply the actual live client session, not the server template. The session
   must have a transport sender installed for client communication.

   This does not represent an inbound request: it has no request params or
   progress token. Cancellation tracking is unavailable unless `req-meta`
   supplies `::mcp/cancelled-future`. Inside handlers, use the supplied exchange.

   It always creates a legacy exchange. For modern background resource
   notifications use notify-resource-changed or notify-resources-list-changed
   with the server context atom; these deliver through subscriptions."
  ([session] (exchange session nil))
  ([session req-meta] (l.client/create-req-session session req-meta {})))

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

(defn prompt
  "Creates a Prompt spec. Required args and optional args are maps of arg_name -> arg_description.

   Pass nil for description to omit it. Handler is (fn [exchange arguments] ... )

   Optional keyword arguments (MCP 2025-06-18):
   - :title - human-readable display name; clients SHOULD prefer it over name
     when present
   - :_meta - map of arbitrary metadata to attach to this prompt. Keys
     under :_meta are preserved verbatim on the wire.

   Optional keyword arguments (MCP 2025-11-25):
   - :icons - vector of icon maps for display in user interfaces. Each map
     has :src (required), and optionally :mimeType, :sizes, :theme (see server/icon)."
  [name description required-args optional-args handler & {:keys [title _meta icons]}]
  (?assoc (map-of name required-args optional-args handler)
          :description description :title title :_meta _meta :icons icons))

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
