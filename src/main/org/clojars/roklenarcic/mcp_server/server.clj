(ns org.clojars.roklenarcic.mcp-server.server
  "Server configuration, dispatch, handler registration and notifications."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.common :as handler]
            [org.clojars.roklenarcic.mcp-server.handler.completions :as h.completions]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as h.discover]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.notify :as notify]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as h.prompts]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as h.resources]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as h.subscriptions]
            [org.clojars.roklenarcic.mcp-server.handler.tools :as h.tools]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch :as l.dispatch]
            [org.clojars.roklenarcic.mcp-server.mrtr.validation :as mrtr-validation]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.server.scheduler :as scheduler]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate]
            [org.clojars.roklenarcic.mcp-tools :as tools])
  (:import (java.util.concurrent ScheduledExecutorService)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(def shared-functions
  "Era-neutral MCP handlers, shared by the legacy and modern dispatch tables."
  {"notifications/cancelled" [handler/handle-request-cancelled :notification]
   "completion/complete" [h.completions/do-completion :request]
   "tools/list" [h.tools/tools-list :request]
   "tools/call" [h.tools/tools-call :request]
   "prompts/list" [h.prompts/prompts-list :request]
   "prompts/get" [h.prompts/prompts-get :request]
   "resources/list" [h.resources/resources-list :request]
   "resources/read" [h.resources/resources-read :request]
   "resources/templates/list" [h.resources/templates-list :request]})

(def mcp-functions
  "Core MCP dispatch: a Dispatch record with a :legacy table (initialize
   handshake, protocol versions 2025-11-25 and earlier) and a :modern table
   (per-request _meta, protocol version 2026-07-28)."
  (rpc/dispatch (l.dispatch/legacy-table shared-functions)
                (h.modern/modern-table shared-functions)))

(defn- plain-dispatch
  "Makes a plain map (pre 2026-07-28 API) the legacy table, with the default modern table."
  [table]
  (rpc/dispatch (l.dispatch/wrap-table table) (:modern mcp-functions)))

(defn context
  "Returns the :context value supplied to create-server, as-is."
  [server]
  (:context server))

(defn- assoc-cached-handler [s kind k v]
  (-> s
      (assoc-in [:handlers kind k] v)
      (handler/cache-wire-list kind)))

(defn add-tool
  "Registers a `tool` spec by name, notifies subscribers and returns the server."
  [server tool-spec]
  (let [tool (mcp-headers/validate-tool! (validate/tool! tool-spec))]
    (mrtr-validation/check-handler! (:handler tool))
    (log/info "Adding tool:" (:name tool))
    (swap! (runtime/definition-atom server) #(assoc-cached-handler % :tools (:name tool)
                                                                   (tool-registry/with-preparation (mcp/params-validator %) tool))))
  server)

(defn- remove-handler! [server kind label item-name]
  (log/info (str "Removing " label ":") item-name)
  (let [definition (runtime/definition-atom server)
        path [:handlers kind]
        completion? (= kind :completions)]
    ;; Even swapping in the same definition would trigger its watches.
    (loop [s @definition]
      (when (contains? (get-in s path) item-name)
        (let [updated (cond-> (update-in s path dissoc item-name)
                        (not completion?) (handler/cache-wire-list kind))]
          (when-not (compare-and-set! definition s updated)
            (recur @definition))))))
  server)

(defn remove-tool
  "Removes a tool if present, notifies subscribers of changes and returns the server."
  [server tool-name]
  (remove-handler! server :tools "tool" tool-name))

(defn add-prompt
  "Registers a `prompt` spec by name, notifies subscribers and returns the server."
  [server prompt-spec]
  (let [{:keys [name handler] :as spec} (validate/prompt! prompt-spec)]
    (mrtr-validation/check-handler! handler)
    (log/info "Adding prompt:" name)
    (swap! (runtime/definition-atom server) assoc-cached-handler :prompts name spec))
  server)

(defn remove-prompt
  "Removes a prompt if present, notifies subscribers of changes and returns the server."
  [server prompt-name]
  (remove-handler! server :prompts "prompt" prompt-name))

(defn add-resource
  "Registers a static `resource-spec` by URI, notifies subscribers and returns
   the server. Static resources support subscriptions and list changes.
   Throws if a custom resources provider is configured."
  [server resource-spec]
  (let [{:keys [uri handler] :as spec} (mc/normalize-resource-annotations "Resource" (validate/resource! resource-spec))]
    (mrtr-validation/check-handler! handler)
    (log/info "Adding resource:" uri)
    (swap! (runtime/definition-atom server)
           (fn [s]
             (when (get-in s [:handlers :resources-provider])
               (throw (ex-info "Cannot add static resources while a custom resources provider is configured"
                               {:uri uri})))
             (assoc-cached-handler s :resources uri spec))))
  server)

(defn remove-resource
  "Removes a static resource if present, notifies subscribers of changes and
   returns the server."
  [server uri]
  (remove-handler! server :resources "resource" uri))

(defn add-resource-template
  "Adds or replaces a `resource-template` by name, notifies subscribers and
   returns the server."
  [server template-spec]
  (let [spec (h.resources/->resource-template template-spec)]
    (log/info "Adding resource template:" (:name spec) "for URI template:" (:uriTemplate spec))
    (swap! (runtime/definition-atom server) assoc-cached-handler :resource-templates (:name spec) spec))
  server)

(defn remove-resource-template
  "Removes a resource template by name and returns the server."
  [server template-name]
  (remove-handler! server :resource-templates "resource template" template-name))

(defn- completion-ref-type [ref-kind]
  (case ref-kind
    :prompt "ref/prompt"
    :resource "ref/resource"
    (throw (ex-info "Completion ref-kind must be :prompt or :resource" {:ref-kind ref-kind}))))

(defn add-completion
  "Registers a `completion` spec by reference type and target. Returns the server."
  [server spec]
  (let [[type target :as completion-key] (validate/completion-key! spec)
        handler (lazy/for-completion (:handler spec))]
    (mrtr-validation/check-handler! handler :completion)
    (log/info "Adding completion handler for" type target)
    (swap! (runtime/definition-atom server) update-in [:handlers :completions] assoc completion-key handler)
    server))

(defn remove-completion
  "Removes a completion handler by `:prompt` name or `:resource` URI and
   returns the server."
  [server ref-kind target]
  (remove-handler! server :completions "completion handler" [(completion-ref-type ref-kind) target]))

(defn set-completion-handler
  "Sets the fallback `completion` handler for unmatched refs, or clears it
   with nil. Returns the server."
  [server handler]
  (if (some? handler)
    (do
      (when-not (ifn? handler)
        (throw (ex-info "Default completion handler must be callable or nil" {:handler handler})))
      (mrtr-validation/check-handler! handler :completion)
      (log/info "Setting default completion handler")
      (swap! (runtime/definition-atom server) update :handlers assoc :def-completion (lazy/for-completion handler)))
    (do
      (log/info "Unsetting default completion handler")
      (swap! (runtime/definition-atom server) update :handlers dissoc :def-completion)))
  server)

(defn set-resources-provider
  "Installs a `resources/Resources` provider, or clears it with nil. Returns
   the server. Installing a provider while static resources exist throws.

   Optional protocols: `resources/ResourceListing`, `resources/ResourceSubscriptions`
   and `legacy/LegacyResourceSubscriptions`."
  [server provider]
  (if (some? provider)
    (do
      (when-not (satisfies? res/Resources provider)
        (throw (ex-info "Resources provider must satisfy resources/Resources" {:provider provider})))
      (log/info "Setting custom resources provider")
      (swap! (runtime/definition-atom server)
             (fn [s]
               (when (seq (get-in s [:handlers :resources]))
                 (throw (ex-info "Cannot set a custom resources provider while static resources are registered"
                                 {:static-uris (vec (keys (get-in s [:handlers :resources])))})))
               (assoc-in s [:handlers :resources-provider] provider))))
    (do
      (log/info "Unsetting custom resources provider")
      (swap! (runtime/definition-atom server) update :handlers dissoc :resources-provider)))
  server)

(defn make-dispatch
  "Creates a Dispatch applying middleware to both protocol eras, including
   handlers added later with `assoc-method` or `assoc-notification`.

   `:cache-by-method` maps modern method names (`server/discover`, `tools/list`,
   `prompts/list`, `resources/list`, `resources/templates/list`, `resources/read`)
   to `:ttl-ms` (non-negative integer, default 0) and `:scope` (\"private\" by
   default or \"public\"). Result fields `:ttlMs` and `:cacheScope` take precedence."
  ([] (make-dispatch []))
  ([middleware] (rpc/with-middleware mcp-functions middleware))
  ([middleware opts]
   (util/check-unknown-keys! opts #{:cache-by-method} "make-dispatch")
   (let [modern (h.modern/modern-table shared-functions (get opts :cache-by-method {}))]
     (rpc/with-middleware (assoc mcp-functions :modern modern) middleware))))

(defn- assoc-method* [dispatch method handler kind era]
  (let [mw-key (case era
                 :legacy :legacy-middleware
                 :modern :modern-middleware
                 (throw (ex-info "Era must be :legacy or :modern" {:era era})))
        era-wrapped (case era
                      :legacy (l.dispatch/wrap-legacy-method method handler kind)
                      :modern (if (= kind :notification)
                                handler
                                (h.modern/wrap-modern-request handler)))]
    (assoc-in dispatch [era method] [(rpc/apply-middleware era-wrapped (get dispatch mw-key) method) kind])))

(defn- register-method [dispatch method handler kind eras]
  (when-not (or (string? method) (= :client-resp method))
    (throw (ex-info "Method must be a string or :client-resp" {:method method})))
  (when (and (= :client-resp method) (or (= :request kind) (not= [:legacy] eras)))
    (throw (ex-info "Use assoc-notification with :legacy for :client-resp"
                    {:method method :kind kind :eras eras})))
  (when-not (ifn? handler)
    (throw (ex-info "Handler must be callable" {:method method :handler handler})))
  (mrtr-validation/check-handler! handler)
  (let [dispatch (if (rpc/dispatch? dispatch) dispatch (plain-dispatch dispatch))
        registered (reduce #(assoc-method* %1 method handler kind %2) dispatch eras)]
    (update registered :warm-handlers lazy/assoc-method method eras handler)))

(defn assoc-method
  "Returns a Dispatch with a request handler `(fn [request params] ...)`
   for the named method. Specify :legacy or :modern to limit it to one era.
   Use `assoc-notification` for messages without an id.

   The handler inherits dispatch middleware. The associative dispatch request
   provides :server, :id, :method, :item-type and :transport-meta. Use
   `handler.common/exchange` with both arguments to get a `core/Request`.
   Legacy methods require initialization where applicable. Modern methods
   get _meta validation and result decoration."
  ([dispatch method handler]
   (register-method dispatch method handler :request [:legacy :modern]))
  ([dispatch method handler era]
   (register-method dispatch method handler :request [era])))

(defn assoc-notification
  "Adds a custom JSON-RPC notification handler to both dispatch tables or
   just the specified era (:legacy or :modern). A call with an id is rejected.

   As with `assoc-method`, the handler takes [request params]
   and inherits dispatch middleware, including the legacy initialization check
   where applicable.
   The method is a string or :client-resp for legacy client replies.
   The :client-resp key replaces the built-in reply handler in the legacy
   table only; omit the era or specify :legacy.
   Modern notifications skip request _meta validation and result decoration.
   The handler may return a CompletableFuture; no JSON-RPC response is sent."
  ([dispatch method handler]
   (register-method dispatch method handler :notification
                    (if (= :client-resp method) [:legacy] [:legacy :modern])))
  ([dispatch method handler era]
   (register-method dispatch method handler :notification [era])))

(defn- normalize-dispatch
  "A plain map dispatch (pre 2026-07-28 API) is used as the legacy table; the
   default modern table is used alongside it."
  [dispatch]
  (cond
    (nil? dispatch) (make-dispatch)
    (rpc/dispatch? dispatch) dispatch
    (map? dispatch) (do (log/warn "Plain map dispatch table is treated as the legacy table; the default modern (2026-07-28) table is used alongside it. Use make-dispatch and assoc-method to customize both.")
                        (plain-dispatch dispatch))
    :else (throw (ex-info ":dispatch must be a json-rpc/Dispatch or nil" {:dispatch dispatch}))))

(defn- check-server-info! [info]
  (when-not (map? info)
    (throw (ex-info ":server-info must be a map created by server/server-info" {:server-info info})))
  (doseq [k [:name :version]
          :let [v (get info k)]]
    (when-not (and (string? v) (not (str/blank? v)))
      (throw (ex-info (str ":server-info " k " must be a non-blank string") {k v}))))
  (validate/string-fields! info [:instructions :title :description :websiteUrl])
  (validate/icons! (:icons info))
  (when-some [extensions (:extensions info)]
    (when-not (and (map? extensions)
                   (every? (fn [[id settings]]
                             (and (or (keyword? id) (and (string? id) (not (str/blank? id))))
                                  (map? settings)))
                           extensions))
      (throw (ex-info ":extensions must map extension identifiers to settings maps" {:extensions extensions}))))
  (let [info (validate/normalize-descriptor info [:title :description :icons :websiteUrl :instructions :logging :extensions])]
    (if-some [level (:logging info)]
      (assoc info :logging (or (h.logging/parse-level level)
                               (throw (ex-info ":logging must be a valid MCP log level or nil" {:logging level}))))
      info)))

(def ^:private config-validators
  {mcp/server-info check-server-info!
   mcp/serde #(ser/check-json-serializer! % ":serde")
   mcp/dispatch normalize-dispatch
   mcp/supported-versions era/normalize-supported-versions
   mcp/page-size #(bounded/validate-limit :page-size %)
   mcp/params-validator validate/params-validator!
   mcp/expose-error-messages? #(util/check-boolean! :expose-error-messages? %)
   mcp/max-content-stream-bytes #(bounded/validate-limit :max-content-stream-bytes %)
   mcp/subscriptions? #(util/check-boolean! :subscriptions? %)
   mcp/max-subscription-listeners #(bounded/validate-limit :max-subscription-listeners %)
   mcp/max-subscription-uris #(bounded/validate-limit :max-subscription-uris %)
   mcp/on-subscribe #(util/check-optional-fn! :on-subscribe %)
   mcp/can-receive-event? #(util/check-optional-fn! :can-receive-event? %)
   mcp/auto-notify-list-changes? #(util/check-boolean! :auto-notify-list-changes? %)})

(def ^:private config-option-keys
  (set (keys config-validators)))

(def ^:private init-only-option-keys
  #{mcp/context
    mcp/session-context-fn
    mcp/executor
    mcp/scheduling
    mcp/scheduled-executor
    mcp/outbound-executor
    mcp/tools
    mcp/prompts
    mcp/resources
    mcp/resource-templates
    mcp/completions
    mcp/default-completion-handler
    mcp/resources-provider})

(def ^:private create-option-keys
  (into config-option-keys init-only-option-keys))

(defn- validate-config-map [opts]
  (into {}
        (map (fn [[k v]] [k ((config-validators k) v)]))
        (select-keys opts config-option-keys)))

(defn- check-seq-opt! [k v]
  (when (and (some? v) (not (sequential? v)) (not (set? v)))
    (throw (ex-info (str k " must be a sequential collection, set, or nil") {k v})))
  v)

(def ^:private default-config
  {:dispatch nil
   :supported-versions era/supported-versions
   :page-size nil
   :params-validator nil
   :expose-error-messages? false
   :max-content-stream-bytes nil
   :subscriptions? true
   :max-subscription-listeners 1024
   :max-subscription-uris 1024
   :on-subscribe nil
   :can-receive-event? nil
   :auto-notify-list-changes? true})

(defn create-server
  "Creates a server shared across transports and sessions. Deref it to inspect
   the current definition. Registrations and configuration changes apply live.

   Requires `:server-info` from `server-info` and a JSON `:serde`. Supply
   `:tools`, `:prompts`, etc. to register handlers at creation. See
   `org.clojars.roklenarcic.mcp-server` for all options and defaults.
   Handlers and dispatch middleware run asynchronously by default. Set
   :executor nil for inline handlers, :outbound-executor nil for inline SSE
   and WebSocket writes, or :scheduling to tune the server-wide limits.
   See doc/async.md for executor requirements.
   Option vars and plain keywords are interchangeable."
  [opts]
  (util/check-unknown-keys! opts create-option-keys "create-server")
  (when-not (contains? opts :server-info)
    (throw (ex-info "create-server requires :server-info" {})))
  (when-not (contains? opts :serde)
    (throw (ex-info "create-server requires :serde" {})))
  (util/check-optional-fn! :session-context-fn (:session-context-fn opts))
  (when-some [scheduler (:scheduled-executor opts)]
    (when-not (instance? ScheduledExecutorService scheduler)
      (throw (ex-info ":scheduled-executor must be a java.util.concurrent.ScheduledExecutorService or nil"
                      {:scheduled-executor scheduler}))))
  (when-some [outbound (:outbound-executor opts)]
    (util/check-optional-executor! :outbound-executor outbound)
    (util/check-rejection-policy! :outbound-executor outbound))
  (let [opts (background/with-defaults opts)
        validated (validate-config-map (merge default-config opts))
        {:keys [server-info serde dispatch]} validated
        definition (merge (rpc/base-session server-info serde dispatch)
                          validated
                          {::mcp/wire-server-info [server-info (h.discover/->server-info server-info)]})
        execute-handler (scheduler/create (:executor opts) (:scheduling opts))
        server (runtime/create definition opts (h.subscriptions/registry) execute-handler)]
    (when-some [provider (:resources-provider opts)]
      (set-resources-provider server provider))
    (let [register-all! (fn [k register!]
                          (run! #(register! server %) (check-seq-opt! k (get opts k))))]
      (register-all! :tools add-tool)
      (register-all! :prompts add-prompt)
      (register-all! :resources add-resource)
      (register-all! :resource-templates add-resource-template)
      (register-all! :completions add-completion))
    (when-some [def-comp (:default-completion-handler opts)]
      (set-completion-handler server def-comp))
    (add-watch (:definition server) ::subscriptions (notify/definition-watcher server))
    server))

(defn configure!
  "Updates supplied `create-server` options and returns the server. Context,
   session-context factory, executors, scheduling and initial registrations are creation-only.
   See `org.clojars.roklenarcic.mcp-server` for option details."
  [server opts]
  (util/check-unknown-keys! opts config-option-keys "configure!")
  (let [validated (validate-config-map opts)
        definition (runtime/definition-atom server)]
    (when (seq validated)
      (swap! definition
             (fn [s]
               (let [updated (merge s validated)
                     info (:server-info validated)]
                 (cond-> updated
                   (not (identical? (mcp/params-validator s) (mcp/params-validator updated)))
                   (-> (tool-registry/refresh-preparations)
                       (handler/cache-wire-list :tools))

                   (contains? validated :server-info)
                   (assoc ::mcp/logging-level (:logging info)
                          ::mcp/wire-server-info [info (h.discover/->server-info info)])))))))
  server)

(def ^{:arglists '([server ^InputStream is ^OutputStream os]
                   [server ^InputStream is ^OutputStream os opts])} start-server-on-streams
  "Runs the server on trusted local stdio until EOF or interruption. Lines are
   unbounded; use HTTP or WebSocket for untrusted peers. Pass `:transport-meta`
   in opts to expose a map via `core/transport-meta` on every request.

   EOF drains outstanding responses without waiting for cancelled requests'
   handler futures. An interrupt stops dispatch after the current read or handler returns.
   Shutdown drains responses; another interrupt cancels pending requests.
   Active writes finish before return. Both streams remain open for the caller."
  streams/run)

(defn- check-resource-uri! [uri]
  (when-not (and (string? uri) (not (str/blank? uri)))
    (throw (ex-info "Resource URI must be a non-blank string" {:uri uri}))))

(defn- check-notification! [target opts]
  (when-not (or (runtime/server? target) (legacy/legacy-exchange? target))
    (throw (ex-info "Notification target must be a server or a legacy/LegacyExchange"
                    {:target-type (type target)})))
  (util/check-unknown-keys! opts #{:meta :fanout-executor} "Notification" true)
  (util/check-optional-executor! :fanout-executor (:fanout-executor opts)))

(defn notify-resource-changed
  "Sends notifications/resources/updated to subscribers of uri. Pass the server
   or a `legacy/LegacyExchange` to target one legacy client. Modern delivery
   accepts `:meta` and `:fanout-executor`."
  ([server uri] (notify-resource-changed server uri nil))
  ([server uri opts]
   (check-resource-uri! uri)
   (check-notification! server opts)
   (notify/resource-updated server uri opts)))

(defn notify-list-changed
  "Reports external changes to `:tools`, `:prompts` or `:resources` to modern
   subscribers and initialized legacy sessions. Legacy resource notifications
   require list-change support. Pass a `legacy/LegacyExchange` instead of the
   server to target one client. Modern delivery accepts `:meta` and `:fanout-executor`."
  ([server kind] (notify-list-changed server kind nil))
  ([server kind opts]
   (check-notification! server opts)
   (notify/list-changed server kind opts)))

(defn subscription-listeners
  "Returns a snapshot vector of active modern `subscriptions/listen` listener
   views (`{:request :subscription-id :accepted}`), or `[]` when the server
   context has no modern subscription registry. In each view, `:accepted`
   holds the current `\"resourceSubscriptions\"` URIs as a set when present.

   Useful for observability and soft per-principal limits in `:on-subscribe`.
   Concurrent requests can exceed those limits because the snapshot is taken
   before registration."
  [server]
  (if-let [reg (:subscriptions server)]
    (mapv h.subscriptions/listener-view (h.subscriptions/listeners reg))
    []))

(defn close-subscriptions
  "Gracefully ends modern subscriptions/listen streams for which
   `(pred listener)` returns a truthy value (e.g. on user/token revocation).
   `listener` is a map with `:request`, `:subscription-id`, and `:accepted`.
   Drops pending notifications. `:error` must be a JSONRPCError or nil
   (normal completion)."
  ([server pred] (close-subscriptions server pred nil))
  ([server pred opts]
   (util/check-callable! :pred pred)
   (util/check-unknown-keys! opts #{:error} "close-subscriptions" true)
   (when-some [error (:error opts)]
     (when-not (instance? JSONRPCError error)
       (throw (ex-info ":error must be a JSONRPCError or nil" {:error error}))))
   (some-> (:subscriptions server) (h.subscriptions/close-where pred opts))))

(defn unsubscribe-resource
  "Removes `uri` from modern subscriptions/listen listeners for which
   `(pred listener)` returns a truthy value, without closing their streams.
   Future publications no longer match. Earlier or concurrent publications
   may still deliver notifications after this function returns."
  [server pred uri]
  (util/check-callable! :pred pred)
  (check-resource-uri! uri)
  (some-> (:subscriptions server) (h.subscriptions/unsubscribe-uri pred uri)))

(defn stop-subscriptions
  "Gracefully ends currently registered modern subscriptions/listen streams.
   Pending registrations can still complete afterward."
  [server]
  (some-> (:subscriptions server) h.subscriptions/close-all))

(defn server-info
  "Creates server info from non-blank name and version strings. `:icons` is
   a vector of `icon` maps. `:extensions` maps extension IDs to settings
   advertised in modern capabilities.

   `:logging` controls client notifications independently of local logging.
   Legacy sessions use it as the default level and can override it with
   `logging/setLevel`. Modern requests must specify `io.modelcontextprotocol/logLevel`
   in `_meta`; messages must meet both the server and request thresholds.
   Use nil to disable client logging, or a keyword or string naming an MCP level:
   debug, info, notice, warning, error, critical, alert or emergency."
  [name version & {:keys [instructions title description icons website-url logging extensions] :as opts}]
  (validate/check-unknown-keys! opts #{:instructions :title :description :icons :website-url :logging :extensions}
                                "server-info")
  (check-server-info!
   (?assoc {:name name :version version}
           :instructions instructions
           :logging logging
           :title title
           :description description
           :icons icons
           :websiteUrl website-url
           :extensions extensions)))

(defn icon
  "Creates an icon from a URI, e.g. an HTTPS URL or base64 data URI.
   `:sizes` is a vector such as [\"48x48\"] or [\"any\"] for SVG.
   `:theme` is \"light\" or \"dark\"."
  [src & {:keys [mime-type sizes theme] :as opts}]
  (validate/check-unknown-keys! opts #{:mime-type :sizes :theme} "icon")
  (validate/icon! (?assoc {:src src} :mimeType mime-type :sizes sizes :theme theme)))

(defn prompt-arg
  "Creates a prompt argument. Non-blank string and keyword names are stored as strings.
   Set `:required true` to reject requests missing this argument."
  [arg-name & {:keys [description required title] :as opts}]
  (validate/check-unknown-keys! opts #{:description :required :title} "prompt-arg")
  (validate/prompt-argument!
   (?assoc {:name (if (keyword? arg-name) (name arg-name) arg-name)}
           :description description :required required :title title)))

(defn prompt
  "Creates a spec for `add-prompt` with a non-blank name and handler
   `(fn [request arguments] ...)`. Supply `:arguments` as `prompt-arg` maps
   and `:icons` as `icon` maps. `:_meta` is preserved on the wire."
  [name handler & {:keys [description arguments title _meta icons] :as opts}]
  (validate/check-unknown-keys! opts #{:description :arguments :title :_meta :icons} "prompt")
  (validate/prompt!
   (?assoc {:name name :handler handler}
           :description description
           :arguments arguments
           :title title :_meta _meta :icons icons)))

(defn resource-spec
  "Creates a static spec for `add-resource` with a non-blank URI and name,
   handler `(fn [request {:keys [uri]}] ...)` and `core/resource-desc` options."
  {:arglists '([uri name handler & {:keys [description mime-type annotations title _meta icons size]}])}
  [uri name handler & opts]
  (validate/resource! (assoc (apply c/resource-desc uri name opts) :handler handler)))

(defn resource-template
  "Creates a named RFC 6570 URI template for `add-resource-template`.
   Accepts the `core/resource-desc` options except `:size`."
  [uri-template name & {:keys [description mime-type annotations title _meta icons] :as opts}]
  (validate/check-unknown-keys! opts #{:description :mime-type :annotations :title :_meta :icons} "resource-template")
  (h.resources/->resource-template
   (?assoc {:uriTemplate uri-template :name name}
           :description description :mimeType mime-type
           :annotations annotations :title title :_meta _meta :icons icons)))

(defn completion
  "Creates a spec for `add-completion` targeting a `:prompt` name or
   `:resource` URI/template. Handler: `(fn [request {:keys [ref argument context]}] ...)`."
  [ref-kind target handler]
  (let [ref {:type (completion-ref-type ref-kind)
             (if (= :prompt ref-kind) :name :uri) target}
        spec {:ref ref :handler handler}]
    (validate/completion-key! spec)
    spec))

;; Keep docs and arglists literal so editors can index them without loading the namespace.
(def ^{:arglists '([description format] [description format enum pattern min-length max-length])}
  str-schema
  "Creates a string JSON Schema with optional format, enum, pattern and length bounds."
  tools/str-schema)

(def ^{:arglists '([description]
                   [description minimum maximum exclusive-minimum exclusive-maximum multiple-of])}
  num-schema
  "Creates a number JSON Schema with optional inclusive or exclusive bounds and multipleOf."
  tools/num-schema)

(def ^{:arglists '([description]
                   [description minimum maximum exclusive-minimum exclusive-maximum multiple-of])}
  int-schema
  "Creates an integer JSON Schema with optional inclusive or exclusive bounds and multipleOf."
  tools/int-schema)

(def ^{:arglists '([description])} bool-schema
  "Creates a boolean JSON Schema with an optional description."
  tools/bool-schema)

(def ^{:arglists '([description item-schema] [description item-schema unique? min-items max-items])}
  arr-schema
  "Creates an array JSON Schema with an item schema and optional uniqueness and size constraints."
  tools/arr-schema)

(def ^{:arglists '([description properties required]
                   [description properties required additional-properties pattern-properties])}
  obj-schema
  "Creates an object JSON Schema with a property schema map and a vector of required names.
   Optionally sets additionalProperties and patternProperties."
  tools/obj-schema)

(def ^{:arglists '([& {:keys [title read-only-hint destructive-hint idempotent-hint open-world-hint] :as opts}])}
  tool-annotations
  "Creates a ToolAnnotations map (MCP wire keys) for the :annotations option of tool.
   All hints are optional; omitted hints are left out.

   - :title - human-readable title for the tool
   - :read-only-hint - the tool does not modify its environment
   - :destructive-hint - the tool may perform destructive updates
   - :idempotent-hint - repeated calls with the same arguments have no additional effect
   - :open-world-hint - the tool interacts with an open world of external entities"
  tools/tool-annotations)

(def ^{:arglists '([name input-schema handler & {:keys [description title annotations output-schema _meta icons] :as opts}])}
  tool
  "Creates a tool specification from a non-blank string name, object JSON Schema, and a
   local (fn [request arguments] ...) handler. The request and result contracts
   depend on where the tool is registered (server or app). A missing root
   type defaults to \"object\"; any other explicit type is rejected.

   Optional keyword arguments:
   - :description - human-readable description of what the tool does
   - :title - human-readable display name
   - :annotations - behavior hints, see tool-annotations
   - :output-schema - JSON Schema for the result's :structuredContent
   - :_meta - arbitrary tool metadata (wire keys are preserved)
   - :icons - vector of icon maps (supported by the JVM server)"
  tools/tool)

(def ^{:arglists '([target] [target opts])} lazy-handler
  "Wraps `target` in a lazy handler function that defers resolution until
   needed and caches the resolved handler.

   `target` must be either:
   - a namespace-qualified symbol (e.g. `'my.app.tools/search`), resolved via
     `requiring-resolve` (the resolved Var is cached so REPL redefinitions
     take effect), or
   - a 0-arg factory function returning a callable handler.

   Options (optional map):
   - `:warm?` — include this handler in explicit `server/warmup!` calls
     (default true). Set to false to resolve only on first invocation.
     Starting a transport never triggers warmup.

   The returned function forwards all arities and can be used anywhere a handler
   is accepted (tools, prompts, static resources, completions, legacy
   roots-changed callbacks, custom dispatch methods)."
  lazy/lazy-handler)

(def ^{:arglists '([server])} warmup!
  "Resolves eligible lazy handlers from a snapshot of `server` on the calling
   thread, without invoking them. Skips handlers with `:warm? false`. Logs
   individual failures and continues; a later call or request can retry them.
   Returns nil. For background warmup, submit this call to your executor."
  lazy/warmup!)

(defn mcp-header
  "Marks a property schema to be mirrored by clients into the
   Mcp-Param-{header-name} HTTP header (MCP 2026-07-28 x-mcp-header
   annotation), e.g.

     {:region (mcp-header (str-schema \"Region\" nil) \"Region\")}

   The schema must be a string, integer or boolean schema, optionally nullable
   (e.g. :type [\"string\" \"null\"]), and header-name a non-empty HTTP
   field-name token. Throws otherwise. Uniqueness of header names and that the
   property is reachable from the input schema root via `properties` only are
   checked when the tool is added. Replaces an existing annotation, or uses
   the schema's `type` key style when adding one."
  [schema header-name]
  (let [schema-keys (set (when (map? schema) (keys schema)))
        type (or (when (schema-keys :type) (:type schema))
                 (when (schema-keys "type") (get schema "type")))
        errors (mcp-headers/property-errors header-name type)]
    (when (seq errors)
      (throw (ex-info (str "Invalid x-mcp-header " (pr-str header-name) ": " (str/join "; " errors))
                      {:header header-name :schema schema :errors errors})))
    (cond
      (schema-keys "x-mcp-header")
      (cond-> (assoc schema "x-mcp-header" header-name)
        (schema-keys :x-mcp-header) (dissoc :x-mcp-header))

      (or (schema-keys :x-mcp-header) (schema-keys :type))
      (assoc schema :x-mcp-header header-name)

      :else
      (assoc schema "x-mcp-header" header-name))))
