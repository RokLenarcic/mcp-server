(ns org.clojars.roklenarcic.mcp-server.server
  "This namespace provides the main server implementation for MCP (Model Context Protocol).
   It includes server context management, spec builders, handler registration,
   and server lifecycle management."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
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
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.dispatch :as l.dispatch]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :refer [defalias ?assoc]]
            [org.clojars.roklenarcic.mcp-tools :as tools])
  (:import (clojure.lang IAtom)
           (java.util.concurrent Executor)))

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

(defn state
  "Returns the user application state atom from `server` (configured via `:state`
   in `create-server`). Contains only user application data, completely
   separated from internal library keys."
  [server]
  (:state @server))

(defn add-tool
  "Adds a tool to a server context and notifies subscribed clients.

   Parameters:
   - server: the server context (or legacy session) atom
   - tool-spec: tool specification map created with `tool`

   Returns the server context atom."
  [server tool-spec]
  (log/info "Adding tool:" (:name tool-spec))
  (let [tool (mcp-headers/validate-tool! tool-spec)]
    (swap! server (fn [s]
                    (-> s
                        (assoc-in [:handlers :tools (:name tool)]
                                  (tool-registry/with-preparation (mcp/params-validator s) tool))
                        (handler/cache-wire-list :tools))))
    (lazy/register! server (:handler tool)))
  server)

(defn- remove-handler! [server kind label item-name]
  (log/info (str "Removing " label ":") item-name)
  (swap! server
         (fn [s]
           (if (contains? (get-in s [:handlers kind]) item-name)
             (-> s
                 (update-in [:handlers kind] dissoc item-name)
                 (handler/cache-wire-list kind))
             s)))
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
  (swap! server (fn [s]
                  (-> s
                      (update-in [:handlers :prompts] assoc (:name prompt-spec) prompt-spec)
                      (handler/cache-wire-list :prompts))))
  (lazy/register! server (:handler prompt-spec))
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
         (fn [s]
           (when (get-in s [:handlers :resources-provider])
             (throw (ex-info "Cannot add static resources while a custom resources provider is configured"
                             {:uri uri})))
           (-> s
               (assoc-in [:handlers :resources uri] spec)
               (handler/cache-wire-list :resources))))
  (lazy/register! server handler)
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
    (swap! server (fn [s]
                    (-> s
                        (update-in [:handlers :resource-templates] assoc (:name spec) spec)
                        (handler/cache-wire-list :resource-templates)))))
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
    (swap! server update-in [:handlers :completions] assoc [type target] handler)
    (lazy/register! server handler)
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
    (swap! server update-in [:handlers :completions] dissoc [ref-type target])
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
      (when-not (ifn? handler)
        (throw (ex-info "Default completion handler must be callable or nil" {:handler handler})))
      (log/info "Setting default completion handler")
      (swap! server update :handlers assoc :def-completion handler)
      (lazy/register! server handler))
    (do
      (log/info "Unsetting default completion handler")
      (swap! server update :handlers dissoc :def-completion)))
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
             (fn [s]
               (when (seq (get-in s [:handlers :resources]))
                 (throw (ex-info "Cannot set a custom resources provider while static resources are registered"
                                 {:static-uris (vec (keys (get-in s [:handlers :resources])))})))
               (assoc-in s [:handlers :resources-provider] provider))))
    (do
      (log/info "Unsetting custom resources provider")
      (swap! server update :handlers dissoc :resources-provider)))
  server)

(def ^:private async-exempt-methods
  "Control-plane methods kept synchronous by `add-async-to-dispatch` so incoming
   client responses and cancellation notifications can unblock a saturated
   bounded executor."
  #{:client-resp "notifications/cancelled"})

(defn- executor-middleware? [mw]
  (and (vector? mw) (= rpc/wrap-executor (first mw))))

(defn make-dispatch
  "Creates a dispatch for JSON-RPC calls with the specified middleware.

   Parameters:
   - middleware: (optional) middleware stack to apply

   The dispatch has a legacy table and a modern table; the middleware is
   applied to all endpoints in both and retained so handlers added later with
   `assoc-method` automatically receive it.

   Returns a configured Dispatch."
  ([] (make-dispatch []))
  ([middleware] (rpc/with-middleware mcp-functions middleware)))

(defn- assoc-method* [dispatch method handler era]
  (let [mw-key (case era
                 :legacy :legacy-middleware
                 :modern :modern-middleware
                 (throw (ex-info "Era must be :legacy or :modern" {:era era})))
        era-wrapped (case era
                      :legacy (l.client/wrap-check-init handler)
                      :modern (h.modern/wrap-modern-request handler))
        era-mw (get dispatch mw-key)
        mw (if (async-exempt-methods method)
             (remove executor-middleware? era-mw)
             era-mw)]
    (assoc-in dispatch [era method] [(rpc/apply-middleware era-wrapped mw) :request])))

(defn- conj-warm-handler [dispatch handler]
  (if-let [entry (lazy/warm-entry handler)]
    (update dispatch :warm-handlers (fnil conj []) entry)
    dispatch))

(defn assoc-method
  "Adds a custom method handler to a dispatch.

   The handler is (fn [server-context req-meta params] result). Era specific
   middleware is applied automatically (legacy handlers require an initialized
   session; modern handlers get _meta validation, the shared server context atom,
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
   (let [dispatch (if (rpc/dispatch? dispatch) dispatch (plain-dispatch dispatch))]
     (-> dispatch
         (assoc-method* method handler :legacy)
         (assoc-method* method handler :modern)
         (conj-warm-handler handler))))
  ([dispatch method handler era]
   (let [dispatch (if (rpc/dispatch? dispatch) dispatch (plain-dispatch dispatch))]
     (-> dispatch
         (assoc-method* method handler era)
         (conj-warm-handler handler)))))

(defn- wrap-table-async
  [table executor]
  (into {}
        (map (fn [[method entry]]
               [method (if (async-exempt-methods method)
                         entry
                         (update entry 0 rpc/wrap-executor executor))]))
        table))

(defn add-async-to-dispatch
  "Makes handlers in the dispatch table run asynchronously with the provided
   `Executor` (strongly recommended to be bounded for remote or multi-client
   servers — see `doc/async.md` and `doc/dos-mitigation.md`).

   Control-plane methods (`:client-resp` and `\"notifications/cancelled\"`) are left
   synchronous so incoming client responses and cancellations can always unblock a
   saturated bounded executor (matching per-handler `CompletableFuture` mode). Keep
   cancellation callbacks lightweight and use `*Async` with your executor if
   chaining blocking or heavy work onto `sampling`, `elicitation`, or `list-roots`
   futures. `\"notifications/progress\"` remains wrapped on `executor`.

   Retains the executor middleware on `Dispatch` so custom methods added later
   with `assoc-method` also run on `executor`.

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

(defn- check-optional-fn! [k v]
  (when (and (some? v) (not (ifn? v)))
    (throw (ex-info (str k " must be a function or nil") {k v})))
  v)

(defn- check-boolean! [k v]
  (when-not (boolean? v)
    (throw (ex-info (str k " must be a boolean") {k v})))
  v)

(defn- check-server-info! [info]
  (when-not (map? info)
    (throw (ex-info ":server-info must be a map created by server/server-info" {:server-info info})))
  info)

(defn- check-serde! [serde]
  (ser/check-json-serializer! serde ":serde"))

(defn- check-params-validator! [v]
  (when (and (some? v) (not (satisfies? schema/SchemaValidator v)))
    (throw (ex-info ":params-validator must satisfy mcp-schema/SchemaValidator or be nil"
                    {:params-validator v})))
  v)

(defn- check-unknown-keys! [opts allowed label]
  (when-not (map? opts)
    (throw (ex-info (str label " expects an options map") {:opts opts})))
  (let [unknown (remove allowed (keys opts))]
    (when (seq unknown)
      (throw (ex-info (str "Unknown " label " option(s): " (pr-str (vec unknown)))
                      {:unknown (vec unknown)})))))

(def ^:private config-option-keys
  #{mcp/server-info
    mcp/serde
    mcp/dispatch
    mcp/supported-versions
    mcp/page-size
    mcp/params-validator
    mcp/expose-error-messages?
    mcp/max-content-stream-bytes
    mcp/subscriptions?
    mcp/max-subscription-listeners
    mcp/max-subscription-uris
    mcp/on-subscribe
    mcp/can-receive-event?
    mcp/auto-notify-list-changes?})

(def ^:private init-only-option-keys
  #{mcp/state
    mcp/tools
    mcp/prompts
    mcp/resources
    mcp/resource-templates
    mcp/completions
    mcp/default-completion-handler
    mcp/resources-provider})

(def ^:private create-option-keys
  (into config-option-keys init-only-option-keys))

(defn- validate-config-entry [[k v]]
  [k (case k
       :server-info (check-server-info! v)
       :serde (check-serde! v)
       :dispatch (normalize-dispatch v)
       :supported-versions (era/normalize-supported-versions v)
       :page-size (bounded/validate-limit :page-size v)
       :params-validator (check-params-validator! v)
       :expose-error-messages? (check-boolean! :expose-error-messages? v)
       :max-content-stream-bytes (bounded/validate-limit :max-content-stream-bytes v)
       :subscriptions? (check-boolean! :subscriptions? v)
       :max-subscription-listeners (bounded/validate-limit :max-subscription-listeners v)
       :max-subscription-uris (bounded/validate-limit :max-subscription-uris v)
       :on-subscribe (check-optional-fn! :on-subscribe v)
       :can-receive-event? (check-optional-fn! :can-receive-event? v)
       :auto-notify-list-changes? (check-boolean! :auto-notify-list-changes? v))])

(defn- validate-config-map [opts]
  (into {} (map validate-config-entry) (select-keys opts config-option-keys)))

(defn- normalize-state [state]
  (cond
    (nil? state) [(atom {}) false]
    (instance? IAtom state) [state true]
    (map? state) [(atom state) false]
    :else (throw (ex-info ":state must be a map, an atom, or nil" {:state state}))))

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
  "Creates a mutable server context atom. Modern (2026-07-28) requests share this
   atom; legacy HTTP and WebSocket sessions copy it into per-client session atoms
   at initialization.

   Takes an options map (see `org.clojars.roklenarcic.mcp-server` for documented
   option vars; plain `:kebab-case` keywords and `mcp/*` vars are identical):

   Required keys:
   - `:server-info` — map created with `server/server-info`
   - `:serde`       — JSON `serialization/Serializer` instance

   Optional configuration keys:
   - `:state`                      — application state: a map/record (wrapped in an
                                     atom and cloned per legacy session), an atom
                                     (shared as-is), or nil (defaults to `(atom {})`)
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
   - `:auto-notify-list-changes?`  — boolean (default true)

   Optional initial handler registrations:
   - `:tools`, `:prompts`, `:resources`, `:resource-templates`, `:completions`,
     `:default-completion-handler`, `:resources-provider`."
  [opts]
  (check-unknown-keys! opts create-option-keys "create-server")
  (when-not (contains? opts :server-info)
    (throw (ex-info "create-server requires :server-info" {})))
  (when-not (contains? opts :serde)
    (throw (ex-info "create-server requires :serde" {})))
  (let [validated (validate-config-map (merge default-config {:dispatch nil} opts))
        {:keys [server-info serde dispatch auto-notify-list-changes?]} validated
        [state-atom shared-state?] (normalize-state (:state opts))
        server (atom (merge (rpc/base-session server-info serde dispatch)
                            validated
                            {:state state-atom
                             ::mcp/wire-server-info [server-info (h.discover/->server-info server-info)]
                             ::mcp/shared-state? shared-state?
                             ::mcp/subscriptions (h.subscriptions/registry)
                             ::mcp/warmup (lazy/make-warmup)}))]
    (lazy/register-entries! server (:warm-handlers dispatch))
    (when-let [provider (:resources-provider opts)]
      (set-resources-provider server provider))
    (doseq [t (check-seq-opt! :tools (:tools opts))]
      (add-tool server t))
    (doseq [pr (check-seq-opt! :prompts (:prompts opts))]
      (add-prompt server pr))
    (doseq [r (check-seq-opt! :resources (:resources opts))]
      (add-resource server r))
    (doseq [rt (check-seq-opt! :resource-templates (:resource-templates opts))]
      (add-resource-template server rt))
    (doseq [comp (check-seq-opt! :completions (:completions opts))]
      (add-completion server comp))
    (when-let [def-comp (:default-completion-handler opts)]
      (set-completion-handler server def-comp))
    (when auto-notify-list-changes?
      (add-watch server ::subscriptions h.subscriptions/template-watcher))
    server))

(defn configure!
  "Updates server configuration options on a live server context (or legacy
   session) atom, using the same keys and validation as `create-server`.

   Accepts any subset of configuration keys: `:server-info`, `:serde`,
   `:dispatch`, `:supported-versions`, `:page-size`, `:params-validator`,
   `:expose-error-messages?`, `:max-content-stream-bytes`, `:subscriptions?`,
   `:max-subscription-listeners`, `:max-subscription-uris`, `:on-subscribe`,
   `:can-receive-event?`, `:auto-notify-list-changes?`.

   Returns the server atom."
  [server opts]
  (check-unknown-keys! opts config-option-keys "configure!")
  (let [validated (validate-config-map opts)]
    (when (seq validated)
      (swap! server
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
      (when-let [d (:dispatch validated)]
        (lazy/register-entries! server (:warm-handlers d)))
      (when (contains? validated :auto-notify-list-changes?)
        (if (:auto-notify-list-changes? validated)
          (add-watch server ::subscriptions h.subscriptions/template-watcher)
          (remove-watch server ::subscriptions)))))
  server)

(defn start-server-on-streams
  "Starts the MCP server using the provided input and output streams.
   Intended for trusted local stdio pipes; use HTTP or WebSocket transports
   for remote or untrusted peers (lines are unbounded).

   Parameters:
   - server: the server context atom from `create-server`
   - input-stream: input stream to read JSON-RPC messages from
   - output-stream: output stream to write JSON-RPC responses to
   - opts: (optional) options map with optional keys:
     - :client-req-timeout-ms: timeout in milliseconds for client request
       roundtrips (default 120000; nil disables)

   The server will run until input ends or the thread is interrupted.
   Interrupting the thread will cause the server to stop gracefully."
  ([server input-stream output-stream]
   (start-server-on-streams server input-stream output-stream {}))
  ([server input-stream output-stream opts]
   (streams/run server input-stream output-stream opts)))

(defn notify-resource-changed
  "Notifies clients that a resource has changed.

   Modern (2026-07-28) clients receive notifications/resources/updated on their
   subscriptions/listen streams if they subscribed to the URI. For a legacy
   session, the client is notified if subscriptions are enabled and the client
   has subscribed to this URI.

   Parameters:
   - server: the server context atom (or a live legacy session atom)
   - uri: URI of the resource that changed
   - opts (optional): map with optional `:meta` and `:fanout-executor` for
     modern subscription delivery"
  ([server uri] (notify/resource-updated server uri))
  ([server uri opts] (notify/resource-updated server uri opts)))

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
   - server: the server context atom (or a live legacy session atom)
   - kind: `:tools`, `:prompts`, or `:resources`
   - opts (optional): delivery options map (`:meta`, `:fanout-executor`) for
     modern subscriptions"
  ([server kind] (notify/list-changed server kind))
  ([server kind opts] (notify/list-changed server kind opts)))

(defn subscription-listeners
  "Returns a snapshot vector of active modern `subscriptions/listen` listener
   views (`{:request :subscription-id :accepted}`), or `[]` when the server
   context has no modern subscription registry.

   Useful for observability and enforcing per-principal caps inside
   `:on-subscribe`."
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

   Optional keyword arguments:
   - :instructions - instructions string for using the server
   - :logging      - minimum logging level for messages sent to client (nil
                     disables; valid levels: :debug, :info, :notice, :warning,
                     :error, :critical, :alert, :emergency)
   - :title        - human-readable display name (MCP 2025-11-25)
   - :description  - description of the server (MCP 2025-11-25)
   - :icons        - vector of icon maps created with `icon` (MCP 2025-11-25)
   - :website-url  - URL of the server's website (MCP 2025-11-25)
   - :cache        - map with :ttl-ms (default 0) and :scope (\"public\" or
                     \"private\", default \"private\") for modern cache hints
   - :extensions   - map of extension identifiers to settings maps advertised in
                     modern capabilities

   Note: Messages are always logged by the server according to your logging
   configuration, regardless of :logging. That option only affects messages
   explicitly sent to the client."
  [name version & {:keys [instructions title description icons website-url logging cache extensions]}]
  (let [logging (when (some? logging)
                  (or (h.logging/parse-level logging)
                      (throw (ex-info "logging must be a valid MCP log level or nil" {:logging logging}))))]
    (?assoc {:name name :version version}
            :instructions instructions
            :logging logging
            :title title
            :description description
            :icons icons
            :websiteUrl website-url
            :cache cache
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
   checked when the tool is added."
  [schema header-name]
  (let [errors (mcp-headers/property-errors header-name (or (:type schema) (get schema "type")))]
    (when (seq errors)
      (throw (ex-info (str "Invalid x-mcp-header " (pr-str header-name) ": " (str/join "; " errors))
                      {:header header-name :schema schema :errors errors})))
    (assoc schema :x-mcp-header header-name)))
