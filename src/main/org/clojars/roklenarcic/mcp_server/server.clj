(ns org.clojars.roklenarcic.mcp-server.server
  "This namespace provides the main server implementation for MCP (Model Context Protocol).
   It includes server context management, spec builders, handler registration,
   and server lifecycle management."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-schema :as schema]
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
            [org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch :as l.dispatch]
            [org.clojars.roklenarcic.mcp-server.mrtr.validation :as mrtr-validation]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [defalias ?assoc]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate]
            [org.clojars.roklenarcic.mcp-tools :as tools])
  (:import (java.util.concurrent Executor)))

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
  "Adds a tool to a server context and notifies subscribed clients.

   Parameters:
   - server: the shared server
   - tool-spec: tool specification map created with `tool`

   Returns the server."
  [server tool-spec]
  (validate/tool! tool-spec)
  (mrtr-validation/check-handler! (:handler tool-spec))
  (log/info "Adding tool:" (:name tool-spec))
  (let [tool (mcp-headers/validate-tool! tool-spec)]
    (swap! (runtime/definition-atom server) #(assoc-cached-handler % :tools (:name tool)
                                                                   (tool-registry/with-preparation (mcp/params-validator %) tool)))
    (lazy/sync-registration! server [:handlers :tools (:name tool) :handler]))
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
          (if (compare-and-set! definition s updated)
            (lazy/sync-registration! server (cond-> (conj path item-name)
                                              (not completion?) (conj :handler)))
            (recur @definition))))))
  server)

(defn remove-tool
  "Removes a tool from a server context and notifies subscribed clients.

   Parameters:
   - server: the shared server
   - tool-name: name of the tool to remove

   Returns the server."
  [server tool-name]
  (remove-handler! server :tools "tool" tool-name))

(defn add-prompt
  "Adds a prompt to a server context and notifies subscribed clients.

   Parameters:
   - server: the shared server
   - prompt-spec: prompt specification map created with `prompt`

   Returns the server."
  [server prompt-spec]
  (let [{:keys [name handler] :as spec} (validate/prompt! prompt-spec)]
    (mrtr-validation/check-handler! handler)
    (log/info "Adding prompt:" name)
    (swap! (runtime/definition-atom server) assoc-cached-handler :prompts name spec)
    (lazy/sync-registration! server [:handlers :prompts name :handler]))
  server)

(defn remove-prompt
  "Removes a prompt from a server context and notifies subscribed clients.

   Parameters:
   - server: the shared server
   - prompt-name: name of the prompt to remove

   Returns the server."
  [server prompt-name]
  (remove-handler! server :prompts "prompt" prompt-name))

(defn add-resource
  "Adds a static resource to a server context and notifies subscribed clients.

   Built-in static resources work out of the box (advertising `:subscribe true`
   and `:listChanged true`) without configuring a custom provider. Throws if a
   custom resources provider is currently configured via `set-resources-provider`.

   Parameters:
   - server: the shared server
   - resource-spec: resource specification map created with `resource-spec`
     (must contain non-blank strings `:uri` and `:name` and a callable `:handler`)

   Returns the server."
  [server resource-spec]
  (let [{:keys [uri handler] :as spec} (mc/normalize-resource-annotations "Resource" (validate/resource! resource-spec))]
    (mrtr-validation/check-handler! handler)
    (log/info "Adding resource:" uri)
    (swap! (runtime/definition-atom server)
           (fn [s]
             (when (get-in s [:handlers :resources-provider])
               (throw (ex-info "Cannot add static resources while a custom resources provider is configured"
                               {:uri uri})))
             (assoc-cached-handler s :resources uri spec)))
    (lazy/sync-registration! server [:handlers :resources uri :handler]))
  server)

(defn remove-resource
  "Removes a static resource from a server context and notifies subscribed
   clients if the resource was present.

   Parameters:
   - server: the shared server
   - uri: URI of the resource to remove

   Returns the server."
  [server uri]
  (remove-handler! server :resources "resource" uri))

(defn add-resource-template
  "Adds a resource template to a server context and notifies subscribed clients.
   A template with the same `:name` as an existing one replaces it.

   Parameters:
   - server: the shared server
   - template-spec: template specification map created with `resource-template`

   Returns the server."
  [server template-spec]
  (let [spec (h.resources/->resource-template template-spec)]
    (log/info "Adding resource template:" (:name spec) "for URI template:" (:uriTemplate spec))
    (swap! (runtime/definition-atom server) assoc-cached-handler :resource-templates (:name spec) spec))
  server)

(defn remove-resource-template
  "Removes a resource template from a server context.

   Parameters:
   - server: the shared server
   - template-name: name of the template to remove

   Returns the server."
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
   - server: the shared server
   - completion-spec: completion specification map created with `completion`
     (`{:ref {:type \"ref/prompt\" :name ...} :handler fn}` or
      `{:ref {:type \"ref/resource\" :uri ...} :handler fn}`)

   Returns the server."
  [server spec]
  (let [[type target :as completion-key] (validate/completion-key! spec)
        handler (lazy/for-completion (:handler spec))]
    (mrtr-validation/check-handler! handler :completion)
    (log/info "Adding completion handler for" type target)
    (swap! (runtime/definition-atom server) update-in [:handlers :completions] assoc completion-key handler)
    (lazy/sync-registration! server [:handlers :completions completion-key])
    server))

(defn remove-completion
  "Removes a completion handler from a server context.

   Parameters:
   - server: the shared server
   - ref-kind: `:prompt` or `:resource`
   - target: prompt name or resource/template URI

   Returns the server."
  [server ref-kind target]
  (remove-handler! server :completions "completion handler" [(completion-ref-type ref-kind) target]))

(defn set-completion-handler
  "Sets (or unsets if nil) a default completion handler called when no specific
   completion handler matches the incoming ref.

   Parameters:
   - server: the shared server
   - handler: 2-arity completion handler
              `(fn [request {:keys [ref argument context]}] ...)` or nil to unset.

   Returns the server."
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
  (lazy/sync-registration! server [:handlers :def-completion])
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
   - server: the shared server
   - provider: object satisfying `resources/Resources`, or nil to unset

   Returns the server."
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

(def ^:private async-exempt-methods
  "Keep handshake ordering and allow replies/cancellations to unblock a saturated executor."
  #{:client-resp "notifications/cancelled" "notifications/initialized"})

(defn- executor-middleware? [mw]
  (and (vector? mw) (= rpc/wrap-executor (first mw))))

(defn make-dispatch
  "Creates a dispatch for JSON-RPC calls with the specified middleware and options.

   Parameters:
   - middleware: (optional) middleware stack to apply
   - opts: (optional) `:cache-by-method` maps built-in modern method names
     (`server/discover`, `tools/list`, `prompts/list`, `resources/list`,
     `resources/templates/list`, `resources/read`) to cache defaults:
     `:ttl-ms` (non-negative integer, default 0) and `:scope` (\"private\",
     the default, or \"public\"). Result fields `:ttlMs` and `:cacheScope`
     override the corresponding defaults.

   The dispatch has a legacy table and a modern table; the middleware is
   applied to all endpoints in both and retained so handlers added later with
   `assoc-method` or `assoc-notification` automatically receive it.

   Returns a configured Dispatch."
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
                      :legacy (l.dispatch/wrap-init-check method handler)
                      :modern (if (= kind :notification)
                                handler
                                (h.modern/wrap-modern-request handler)))
        era-mw (get dispatch mw-key)
        mw (if (async-exempt-methods method)
             (remove executor-middleware? era-mw)
             era-mw)]
    (assoc-in dispatch [era method] [(rpc/apply-middleware era-wrapped mw) kind])))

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
  "Adds a custom JSON-RPC request handler to a dispatch. For notifications
   (messages without an id), use `assoc-notification`.

   The handler is (fn [server-context req-meta params] result). Era specific
   middleware is applied automatically (legacy session methods require initialization;
   modern handlers get _meta validation, the shared server,
   and result decoration), followed by any middleware already configured on
   `dispatch` via `make-dispatch`, `json-rpc/with-middleware`, or
   `add-async-to-dispatch`.

   Parameters:
   - dispatch: Dispatch created with make-dispatch
   - method: method name string
   - handler: handler function (may be wrapped with `lazy-handler`)
   - era: (optional) :legacy or :modern to add to one table only, default both

   Returns the updated Dispatch."
  ([dispatch method handler]
   (register-method dispatch method handler :request [:legacy :modern]))
  ([dispatch method handler era]
   (register-method dispatch method handler :request [era])))

(defn assoc-notification
  "Adds a custom JSON-RPC notification handler to both dispatch tables or
   just the specified era (:legacy or :modern). A call with an id is rejected.

   As with `assoc-method`, the handler takes [server-context req-meta params]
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

(defn- wrap-table-async
  [table executor]
  (into {}
        (map (fn [[method entry]]
               [method (cond-> (rpc/dispatch-entry entry)
                         (not (async-exempt-methods method)) (update 0 rpc/wrap-executor executor))]))
        table))

(defn add-async-to-dispatch
  "Makes handlers in the dispatch table run asynchronously with the provided
   `Executor` (strongly recommended to be bounded for remote or multi-client
   servers — see `doc/async.md` and `doc/dos-mitigation.md`).

   `notifications/initialized` runs inline before subsequent requests.
   Control-plane methods (`:client-resp` and `\"notifications/cancelled\"`) are left
   synchronous so incoming client responses and cancellations can always unblock a
   saturated bounded executor (matching per-handler `CompletableFuture` mode). Keep
   cancellation callbacks lightweight and use `*Async` with your executor if
   chaining blocking or heavy work onto `sampling`, `elicitation`, or `list-roots`
   futures. `\"notifications/progress\"` remains wrapped on `executor`.

   Retains the executor middleware on `Dispatch` so custom methods added later
   with `assoc-method` or `assoc-notification` also run on `executor`.

   Parameters:
   - dispatch: the Dispatch (or plain dispatch table) to modify
   - executor: a `java.util.concurrent.Executor` (must be non-nil)

   Returns the modified Dispatch."
  [dispatch executor]
  (when-not (instance? Executor executor)
    (throw (ex-info "add-async-to-dispatch requires a java.util.concurrent.Executor"
                    {:executor executor})))
  (if (rpc/dispatch? dispatch)
    (let [mw [[rpc/wrap-executor executor]]]
      (-> dispatch
          (update :legacy wrap-table-async executor)
          (update :modern wrap-table-async executor)
          (update :legacy-middleware #(into mw %))
          (update :modern-middleware #(into mw %))))
    (wrap-table-async dispatch executor)))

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

(defn- check-string-fields! [spec fields]
  (doseq [k fields
          :let [v (get spec k)]
          :when (and (some? v) (not (string? v)))]
    (throw (ex-info (str k " must be a string") {k v}))))

(defn- check-icon! [{:keys [sizes theme] :as icon}]
  (validate/identifier! "Icon" icon :src)
  (check-string-fields! icon [:mimeType])
  (when (and (some? sizes) (not (and (vector? sizes) (every? string? sizes))))
    (throw (ex-info ":sizes must be a vector of strings" {:sizes sizes})))
  (when (and (some? theme) (not (#{"light" "dark"} theme)))
    (throw (ex-info ":theme must be \"light\" or \"dark\"" {:theme theme})))
  icon)

(defn- check-server-info! [info]
  (when-not (map? info)
    (throw (ex-info ":server-info must be a map created by server/server-info" {:server-info info})))
  (doseq [k [:name :version]
          :let [v (get info k)]]
    (when-not (and (string? v) (not (str/blank? v)))
      (throw (ex-info (str ":server-info " k " must be a non-blank string") {k v}))))
  (check-string-fields! info [:instructions :title :description :websiteUrl])
  (when-some [icons (:icons info)]
    (when-not (and (vector? icons) (every? map? icons))
      (throw (ex-info ":icons must be a vector of icon maps" {:icons icons})))
    (run! check-icon! icons))
  (when-some [extensions (:extensions info)]
    (when-not (and (map? extensions)
                   (every? (fn [[id settings]]
                             (and (or (keyword? id) (and (string? id) (not (str/blank? id))))
                                  (map? settings)))
                           extensions))
      (throw (ex-info ":extensions must map extension identifiers to settings maps" {:extensions extensions}))))
  (if-some [level (:logging info)]
    (assoc info :logging (or (h.logging/parse-level level)
                             (throw (ex-info ":logging must be a valid MCP log level or nil" {:logging level}))))
    info))

(defn- check-params-validator! [v]
  (when (and (some? v) (not (satisfies? schema/SchemaValidator v)))
    (throw (ex-info ":params-validator must satisfy mcp-schema/SchemaValidator or be nil"
                    {:params-validator v})))
  v)

(def ^:private config-validators
  {mcp/server-info check-server-info!
   mcp/serde #(ser/check-json-serializer! % ":serde")
   mcp/dispatch normalize-dispatch
   mcp/supported-versions era/normalize-supported-versions
   mcp/page-size #(bounded/validate-limit :page-size %)
   mcp/params-validator check-params-validator!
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
  {:supported-versions era/supported-versions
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
  "Creates one server shared across transports and protocol sessions. Deref
   the server to inspect its current definition. Registration and configuration
   changes apply to existing sessions as well as future ones.

   Takes an options map (see `org.clojars.roklenarcic.mcp-server` for documented
   option vars; plain `:kebab-case` keywords and `mcp/*` vars are identical):

   Required keys:
   - `:server-info` — map created with `server/server-info`
   - `:serde`       — JSON `serialization/Serializer` instance

   Optional configuration keys:
   - `:context`                    — shared application value, passed through as-is
   - `:session-context-fn`         — zero-argument factory for legacy session context
   - `:dispatch`                   — `json-rpc/Dispatch` from `make-dispatch`
   - `:supported-versions`         — non-empty set/seq of implemented version strings
   - `:page-size`                  — positive int for list pagination, or nil (disabled)
   - `:params-validator`           — `SchemaValidator` instance, or nil (disabled)
   - `:expose-error-messages?`     — boolean (default false)
   - `:max-content-stream-bytes`   — positive int, or nil (unlimited, default)
   - `:subscriptions?`             — boolean (default true)
   - `:max-subscription-listeners` — positive int (default 1024), or nil (unlimited)
   - `:max-subscription-uris`      — positive int (default 1024), or nil (unlimited)
   - `:on-subscribe`               — admission callback `(fn [request accepted] ...)`
   - `:can-receive-event?`         — delivery eligibility callback `(fn [listener event] ...)`
   - `:auto-notify-list-changes?`  — automatically notify modern and legacy clients of list changes (default true)

   Optional initial handler registrations:
   - `:tools`, `:prompts`, `:resources`, `:resource-templates`, `:completions`,
     `:default-completion-handler`, `:resources-provider`."
  [opts]
  (util/check-unknown-keys! opts create-option-keys "create-server")
  (when-not (contains? opts :server-info)
    (throw (ex-info "create-server requires :server-info" {})))
  (when-not (contains? opts :serde)
    (throw (ex-info "create-server requires :serde" {})))
  (util/check-optional-fn! :session-context-fn (:session-context-fn opts))
  (let [validated (validate-config-map (merge default-config {:dispatch nil} opts))
        {:keys [server-info serde dispatch]} validated
        definition (merge (rpc/base-session server-info serde dispatch)
                          validated
                          {::mcp/wire-server-info [server-info (h.discover/->server-info server-info)]})
        server (runtime/create definition opts (h.subscriptions/registry) (lazy/make-warmup))]
    (lazy/sync-registration! server [:dispatch] :warm-handlers)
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
  "Updates the shared definition using the same keys and validation as `create-server`.

   Accepts any subset of configuration keys: `:server-info`, `:serde`,
   `:dispatch`, `:supported-versions`, `:page-size`, `:params-validator`,
   `:expose-error-messages?`, `:max-content-stream-bytes`, `:subscriptions?`,
   `:max-subscription-listeners`, `:max-subscription-uris`, `:on-subscribe`,
   `:can-receive-event?`, `:auto-notify-list-changes?`.

   Returns the server."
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
                          ::mcp/wire-server-info [info (h.discover/->server-info info)])))))
      (when (contains? validated :dispatch)
        (lazy/sync-registration! server [:dispatch] :warm-handlers))))
  server)

(defn start-server-on-streams
  "Starts the MCP server using the provided input and output streams.
   Intended for trusted local stdio pipes; use HTTP or WebSocket transports
   for remote or untrusted peers (lines are unbounded).

   Parameters:
   - server: the shared server from `create-server`
   - input-stream: input stream to read JSON-RPC messages from
   - output-stream: output stream to write JSON-RPC responses to
   - opts: (optional) options map with optional keys:
      - :transport-meta: map made available via core/transport-meta

   The server will run until input ends or the thread is interrupted.
   Interrupting the thread will cause the server to stop gracefully."
  ([server input-stream output-stream]
   (start-server-on-streams server input-stream output-stream {}))
  ([server input-stream output-stream opts]
   (streams/run server input-stream output-stream opts)))

(defn- check-resource-uri! [uri]
  (when-not (and (string? uri) (not (str/blank? uri)))
    (throw (ex-info "Resource URI must be a non-blank string" {:uri uri}))))

(defn- check-notify-options! [opts]
  (util/check-unknown-keys! opts #{:meta :fanout-executor} "Notification" true)
  (util/check-optional-executor! :fanout-executor (:fanout-executor opts)))

(defn notify-resource-changed
  "Notifies clients that a resource has changed.

   Modern (2026-07-28) clients receive notifications/resources/updated on their
   subscriptions/listen streams if they subscribed to the URI. For a legacy
   session, the client is notified if subscriptions are enabled and the client
   has subscribed to this URI.

   Parameters:
   - server: the shared server, or a `legacy/LegacyExchange` to target one client
   - uri: URI of the resource that changed
   - opts (optional): map with optional `:meta` and `:fanout-executor` for
     modern subscription delivery"
  ([server uri] (notify-resource-changed server uri nil))
  ([server uri opts]
   (check-resource-uri! uri)
   (check-notify-options! opts)
   (notify/resource-updated server uri opts)))

(defn notify-list-changed
  "Notifies clients that the list of `kind` (`:tools`, `:prompts`, or
   `:resources`) has changed (for events originating outside local `add-*` /
   `remove-*`, such as a dynamic resource provider or an external event bus in
   a multi-server deployment).

   Supports both protocol eras uniformly: notifies modern `subscriptions/listen`
   clients opted into that list change and initialized legacy sessions (for
   `:resources`, when built-in static resources or the configured provider
   supports list-changed notifications).

   Parameters:
   - server: the shared server, or a `legacy/LegacyExchange` to target one client
   - kind: `:tools`, `:prompts`, or `:resources`
   - opts (optional): delivery options map (`:meta`, `:fanout-executor`) for
     modern subscriptions"
  ([server kind] (notify/list-changed server kind))
  ([server kind opts]
   (check-notify-options! opts)
   (notify/list-changed server kind opts)))

(defn subscription-listeners
  "Returns a snapshot vector of active modern `subscriptions/listen` listener
   views (`{:request :subscription-id :accepted}`), or `[]` when the server
   context has no modern subscription registry.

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
   Drops pending queued notifications by default. Pass `:drop-pending? false`
   to drain them first, or `:error` to finish with a JSONRPCError."
  ([server pred] (close-subscriptions server pred nil))
  ([server pred opts]
   (util/check-unknown-keys! opts #{:drop-pending? :error} "close-subscriptions" true)
   (util/check-boolean! :drop-pending? (get opts :drop-pending? true))
   (some-> (:subscriptions server) (h.subscriptions/close-where pred opts))))

(defn unsubscribe-resource
  "Removes `uri` from modern subscriptions/listen listeners for which
   `(pred listener)` returns a truthy value, without closing their streams.
   Future publications no longer match. Earlier or concurrent publications
   may still deliver notifications after this function returns."
  [server pred uri]
  (check-resource-uri! uri)
  (some-> (:subscriptions server) (h.subscriptions/unsubscribe-uri pred uri)))

(defn stop-subscriptions
  "Gracefully ends all modern subscriptions/listen streams on the server
   context, e.g. on shutdown."
  [server]
  (some-> (:subscriptions server) h.subscriptions/close-all))

(defn server-info
  "Creates server information and capabilities configuration.

   Parameters:
   - name: non-blank server name string
   - version: non-blank server version string

   Optional keyword arguments:
   - :instructions - instructions string for using the server
   - :logging      - minimum logging level for messages sent to client (nil
                     disables; accepts keywords or their string names: :debug,
                     :info, :notice, :warning, :error, :critical, :alert, :emergency)
   - :title        - human-readable display name (MCP 2025-11-25)
   - :description  - description of the server (MCP 2025-11-25)
   - :icons        - vector of icon maps created with `icon` (MCP 2025-11-25)
   - :website-url  - URL of the server's website (MCP 2025-11-25)
   - :extensions   - map of extension identifiers to settings maps advertised in
                     modern capabilities

   Note: Messages are always logged by the server according to your logging
   configuration, regardless of :logging. That option only affects messages
   explicitly sent to the client."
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
  "Creates an icon specification (MCP 2025-11-25) for use with tools, prompts,
   resources, resource templates, and `server-info`.

   Parameters:
   - src: URI pointing to the icon resource (required). Can be an HTTPS URL
     or a data URI with base64-encoded image data.

   Optional keyword arguments:
   - :mime-type - MIME type of the icon (e.g., \"image/png\", \"image/svg+xml\")
   - :sizes - vector of size strings (e.g., [\"48x48\"], [\"any\"] for SVG)
   - :theme - theme preference (\"light\" or \"dark\")"
  [src & {:keys [mime-type sizes theme] :as opts}]
  (validate/check-unknown-keys! opts #{:mime-type :sizes :theme} "icon")
  (check-icon! (?assoc {:src src} :mimeType mime-type :sizes sizes :theme theme)))

(defn prompt-arg
  "Creates a wire-shaped PromptArgument map for use in `prompt`'s `:arguments`.

   Parameters:
   - arg-name: argument name (string or keyword; stored as string)

   Optional keyword arguments:
   - :description - description of the argument
   - :required - boolean indicating whether the argument is required
   - :title - human-readable display name (MCP 2025-06-18)"
  [arg-name & {:keys [description required title] :as opts}]
  (validate/check-unknown-keys! opts #{:description :required :title} "prompt-arg")
  (?assoc {:name (clojure.core/name arg-name)}
          :description description :required required :title title))

(defn prompt
  "Creates a wire-shaped Prompt specification map for `add-prompt`.

   Parameters:
   - name: non-blank string identifying the prompt
   - handler: 2-arity function `(fn [request arguments] ...)`

   Optional keyword arguments:
   - :description - description of what the prompt does
   - :arguments - vector of PromptArgument maps (see `prompt-arg`)
   - :title - human-readable display name (MCP 2025-06-18)
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps (see `icon`)"
  [name handler & {:keys [description arguments title _meta icons] :as opts}]
  (validate/check-unknown-keys! opts #{:description :arguments :title :_meta :icons} "prompt")
  (validate/prompt!
   (?assoc {:name name :handler handler}
           :description description
           :arguments arguments
           :title title :_meta _meta :icons icons)))

(defn resource-spec
  "Creates a wire-shaped static resource specification map for `add-resource`.

   Parameters:
   - uri: non-blank URI string identifying the resource
   - name: non-blank programmatic name string
   - handler: 2-arity function `(fn [request {:keys [uri]}] ...)`

   Optional keyword arguments:
   - :description - description of the resource
   - :mime-type - MIME type of the resource
   - :annotations - MCP Annotations map (:audience, :priority, :lastModified)
   - :title - human-readable display name (MCP 2025-06-18)
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps (see `icon`)
   - :size - size of the raw resource content in bytes"
  {:arglists '([uri name handler & {:keys [description mime-type annotations title _meta icons size]}])}
  [uri name handler & opts]
  (validate/resource! (assoc (apply c/resource-desc uri name opts) :handler handler)))

(defn resource-template
  "Creates a wire-shaped resource template specification map for
   `add-resource-template`.

   Parameters:
   - uri-template: non-blank URI template string with placeholders (RFC 6570)
   - name: non-blank programmatic name string for the template

   Optional keyword arguments:
   - :description - description of what the template provides
   - :mime-type - MIME type of resources created from this template
   - :annotations - MCP Annotations map (:audience, :priority, :lastModified)
   - :title - human-readable display name (MCP 2025-06-18)
   - :_meta - map of arbitrary metadata preserved verbatim on the wire
   - :icons - vector of icon maps (see `icon`)"
  [uri-template name & {:keys [description mime-type annotations title _meta icons] :as opts}]
  (validate/check-unknown-keys! opts #{:description :mime-type :annotations :title :_meta :icons} "resource-template")
  (h.resources/->resource-template
   (?assoc {:uriTemplate uri-template :name name}
           :description description :mimeType mime-type
           :annotations annotations :title title :_meta _meta :icons icons)))

(defn completion
  "Creates a wire-shaped completion specification map for `add-completion`.

   Parameters:
   - ref-kind: `:prompt` or `:resource`
   - target: non-blank string giving the prompt name or resource/template URI
   - handler: 2-arity function `(fn [request {:keys [ref argument context]}] ...)`"
  [ref-kind target handler]
  (let [ref {:type (completion-ref-type ref-kind)
             (if (= :prompt ref-kind) :name :uri) target}
        spec {:ref ref :handler handler}]
    (validate/completion-key! spec)
    spec))

(defalias str-schema tools/str-schema)
(defalias num-schema tools/num-schema)
(defalias int-schema tools/int-schema)
(defalias bool-schema tools/bool-schema)
(defalias arr-schema tools/arr-schema)
(defalias obj-schema tools/obj-schema)
(defalias tool-annotations tools/tool-annotations)
(defalias tool tools/tool)
(defalias lazy-handler lazy/lazy-handler)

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
