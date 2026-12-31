(ns org.clojars.roklenarcic.mcp-apps
  "ClojureScript helpers for the MCP Apps browser SDK."
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-apps.lifecycle :as lifecycle]
            [org.clojars.roklenarcic.mcp-apps.promise :as promise]
            [org.clojars.roklenarcic.mcp-apps.resize :as resize]
            [org.clojars.roklenarcic.mcp-apps.webmcp :as webmcp]
            [org.clojars.roklenarcic.mcp-apps.wire :refer [->js ->clj]]
            [org.clojars.roklenarcic.mcp-content :as content]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate]))

(def ^:private events
  {:tool-input "toolinput"
   :tool-input-partial "toolinputpartial"
   :tool-result "toolresult"
   :tool-cancelled "toolcancelled"
   :host-context-changed "hostcontextchanged"})

(defn- validate-handler! [[event handler]]
  (cond
    (not (contains? events event))
    (throw (ex-info "Unknown MCP Apps event" {:event event}))

    (and (some? handler) (not (ifn? handler)))
    (throw (ex-info "MCP Apps event handler must be callable or nil"
                    {:event event :handler handler}))))

(defn- optional-map! [k value]
  (when (and (some? value) (not (map? value)))
    (throw (ex-info (str "MCP Apps " k " must be a map or nil") {k value}))))

(defn- validate-connection! [info opts]
  (when-not (map? info)
    (throw (ex-info "MCP Apps info must be a map" {:info info})))
  (validate/identifier! "MCP Apps info" info :name)
  (validate/identifier! "MCP Apps info" info :version)
  (validate/check-unknown-keys! opts #{:handlers :sdk-options :transport :on-state-change
                                       :on-teardown :capabilities :tools :params-validator
                                       :webmcp? :webmcp-ancestor-origins}
                                "apps/connect!")
  (doseq [k [:handlers :capabilities :sdk-options]]
    (optional-map! k (get opts k)))
  (run! validate-handler! (:handlers opts))
  (doseq [k [:on-state-change :on-teardown]
          :let [callback (get opts k)]]
    (when (and (some? callback) (not (ifn? callback)))
      (throw (ex-info (str "MCP Apps " k " must be callable or nil") {k callback}))))
  (when-some [tools (:tools opts)]
    (when-not (sequential? tools)
      (throw (ex-info "MCP Apps :tools must be a sequential collection or nil" {:tools tools}))))
  (when-some [enabled? (:webmcp? opts)]
    (when-not (boolean? enabled?)
      (throw (ex-info "MCP Apps :webmcp? must be a boolean or nil" {:webmcp? enabled?}))))
  (when-some [origins (:webmcp-ancestor-origins opts)]
    (when-not (and (sequential? origins) (every? #(and (string? %) (not (str/blank? %))) origins))
      (throw (ex-info "MCP Apps :webmcp-ancestor-origins must be a sequential collection of non-blank strings or nil"
                      {:webmcp-ancestor-origins origins}))))
  (validate/params-validator! (:params-validator opts)))

(defn- build-listeners [lifecycle ^js signal raw-handlers]
  (mapv (fn [[event event-name]]
          (let [raw (get raw-handlers event)]
            [event-name
             (fn [js-params]
               (when-not (.-aborted signal)
                 (let [params (->clj js-params)]
                   (lifecycle/receive! lifecycle event params)
                   ;; on-state-change can disconnect synchronously.
                   (when (and raw (not (.-aborted signal)))
                     (try
                       (raw params)
                       (catch :default error
                         (js/console.error (str "MCP Apps " event " handler failed") error)))))))]))
        events))

(defn- prepare-tool [validator spec]
  ;; Supply a schema even for no-argument tools so the SDK passes {}.
  (let [{:keys [inputSchema] :as tool}
        (validate/tool! (cond-> spec
                          (and (map? spec) (not (contains? spec :inputSchema)))
                          (assoc :inputSchema {:type "object" :properties {}})))
        prepared (when validator (delay (schema/-prepare validator inputSchema)))]
    (assoc tool :parse-input
           (fn [input]
             (let [value (->clj input)]
               {:value value :errors (when validator (seq (schema/-validate validator @prepared value)))})))))

(defn- standard-schema [json-schema parse-input]
  (let [wire-schema (->js json-schema)]
    #js {"~standard"
         #js {:version 1
              :vendor "clojure-mcp-apps"
              :jsonSchema #js {:input (constantly wire-schema) :output (constantly wire-schema)}
              :validate (fn [input]
                          (let [{:keys [value errors]} (if parse-input (parse-input input) {:value input})]
                            (if errors
                              #js {:issues (into-array (map (fn [message] #js {:message message}) errors))}
                              #js {:value value})))}}))

(defn- invoke-app-tool [app lifecycle {:keys [handler]} args ^js signal request]
  ;; The SDK queues dispatch. Keep the final cancellation check and invocation synchronous.
  (when (or (not (:connected? (lifecycle/snapshot lifecycle))) (some-> signal .-aborted))
    (throw (lifecycle/abort-error)))
  (handler {:app app :signal signal :sdk-context request} args))

(defn- register-app-tool! [^js app lifecycle {:keys [name inputSchema outputSchema parse-input] :as tool}]
  (let [config (->js (select-keys tool [:title :description :annotations :_meta]))]
    (aset config "inputSchema" (standard-schema inputSchema parse-input))
    (when outputSchema
      (aset config "outputSchema" (standard-schema outputSchema nil)))
    (.registerTool app name config
                   (^:async fn [args request]
                     (await (:promise (:connection lifecycle)))
                     (let [signal (some-> request (aget "mcpReq") (aget "signal"))]
                       (->js (await (invoke-app-tool app lifecycle tool args signal request))))))))

(defn- make-app [info {:keys [capabilities sdk-options on-teardown]} lifecycle tools]
  ;; Set up resizing ourselves so disconnect! can stop the observer.
  (let [^js app (App. (->js info) (->js (or capabilities {})) (->js (assoc sdk-options :autoResize false)))]
    (run! #(register-app-tool! app lifecycle %) tools)
    (when on-teardown
      (set! (.-onteardown app)
            (^:async fn [params _extra]
              (let [result (await (on-teardown (->clj params)))]
                (->js (or result {}))))))
    app))

(deftype AppHandle [sdk-app lifecycle signal close!]
  IDeref
  (-deref [_] (lifecycle/snapshot lifecycle))
  ILookup
  (-lookup [this k] (-lookup this k nil))
  (-lookup [_ k not-found]
    (case k
      :app sdk-app
      :connection-promise (:promise (:connection lifecycle))
      not-found)))

(defn- validate-handle! [app]
  (when-not (instance? AppHandle app)
    (throw (ex-info "Expected an AppHandle returned by apps/connect!" {:app app}))))

(defn- in-iframe? []
  (and (exists? js/window)
       (some? (.-parent js/window))
       (not (identical? js/window (.-parent js/window)))))

(defn- transport-member [transport k]
  ;; Class-based transports may use private fields, so preserve the receiver.
  (let [v (aget transport k)]
    (if (fn? v) (.bind v transport) v)))

(defn- ^:async connect-transport! [^js app ^js transport ^js signal]
  ;; The SDK only passes the signal to the initialize request, not start or
  ;; the final initialized notification. Make those waits interruptible too.
  (let [{:keys [promise reject]} (promise/deferred)
        abort! #(reject (lifecycle/abort-error))
        interruptible (fn [p] (js/Promise.race #js [p promise]))
        access #js {:get (fn [target k]
                           (case k
                             "start" #(interruptible (.start transport))
                             "send" (fn [message opts] (interruptible (.send transport message opts)))
                             ;; ext-apps 2.0.4 calls close without awaiting it on failure.
                             ;; Leave the actual close to cleanup once connect settles.
                             "close" #(js/Promise.resolve)
                             (transport-member target k)))
                    :set (fn [target k v] (js/Reflect.set target k v))}]
    (.addEventListener signal "abort" abort!)
    (try
      (await (.connect app (js/Proxy. transport access) #js {:signal signal}))
      (finally
        (set! (.-get access) transport-member)
        (.removeEventListener signal "abort" abort!)))))

(defn- handshake! [^js app transport signal]
  (cond
    transport (connect-transport! app transport signal)
    (in-iframe?) (.connect app js/undefined #js {:signal signal})
    :else (throw (js/Error. "The default MCP Apps transport requires an iframe. Supply :transport outside an iframe."))))

(defn- start-connection! [info {:keys [on-state-change handlers transport sdk-options] :as opts}]
  (let [controller (js/AbortController.)
        signal (.-signal controller)
        lifecycle (lifecycle/create on-state-change)
        tools (mapv #(prepare-tool (:params-validator opts) %) (:tools opts))
        ^js app (make-app info opts lifecycle tools)
        listeners (build-listeners lifecycle signal handlers)
        stop-resize (volatile! nil)
        cleanup! (^:async fn [handshake]
                   (.abort controller)
                   (try
                     (run! (fn [[event handler]] (.removeEventListener app event handler)) listeners)
                     (when-let [stop @stop-resize] (stop))
                     (finally
                       (when handshake (await (.catch handshake (fn [_] nil))))
                       (when (.-transport app) (await (.close app))))))
        close! #(lifecycle/disconnect! lifecycle nil cleanup!)
        handle (AppHandle. app lifecycle signal close!)
        start! (fn []
                 (run! (fn [[event handler]] (.addEventListener app event handler)) listeners)
                 (handshake! app transport signal))
        ready! (fn []
                 ;; The transport can close during the final initialized notification.
                 (when (lifecycle/connecting? lifecycle)
                   (if-not (.-transport app)
                     (close!)
                     (do
                       (set! (.-onclose app) (fn [] (close!) nil))
                       (vreset! stop-resize (resize/start! app signal sdk-options))
                       (lifecycle/connected! lifecycle handle
                                             (->clj (.getHostContext app))
                                             (->clj (.getHostCapabilities app)))
                       (when (and (:webmcp? opts) (seq tools) (not (.-aborted signal)))
                         (webmcp/register-tools! tools signal (:webmcp-ancestor-origins opts)
                                                 #(invoke-app-tool app lifecycle %1 %2 %3 nil))))))
                 nil)]
    (-> (lifecycle/start-handshake! lifecycle start!)
        (.then ready!)
        (.catch (fn [error]
                  (lifecycle/disconnect! lifecycle error cleanup!)
                  nil)))
    handle))

(defn connect!
  "Starts connecting to the MCP Apps host and immediately returns a derefable
   handle. Pass app info as a map with non-blank strings for :name and :version.

   The handle supports:
   - `@app` — current linear lifecycle snapshot. Starts at `:stage :connecting`
     (`:connected? false`), then after the handshake completes moves forward
     through `:waiting-for-input`, `:inputs-finalized`, and `:completed` (or
     `:cancelled`). Closing moves through `:disconnecting` during cleanup
     to `:disconnected`, with `:error` set if the handshake failed.
   - `(:app handle)` — the underlying JS SDK `App` instance (available
     immediately, before the handshake finishes).
   - `(:connection-promise handle)` — JS promise resolving to the handle once
     the handshake completes, or rejecting if it fails or disconnects first.

   Early tool and host-context notifications arriving before the handshake
   completes are buffered so `@app`, `:on-state-change`, and
   `initial-tool-result` only observe tool state after `:context` and
   `:host-capabilities` are populated.

   Options:
   - :on-state-change - `(fn [before after] ...)` called on each snapshot change.
   - :on-teardown - `(fn [params] ...)` registered as `app.onteardown` before
     connecting; return a CLJS map (or nil for `{}`) or a JS promise of one.
   - :handlers - raw callbacks keyed by :tool-input, :tool-input-partial,
     :tool-result, :tool-cancelled, or :host-context-changed. Installed before
     connecting; callbacks receive keyword-keyed CLJS maps as events arrive.
   - :capabilities and :sdk-options - CLJS maps using the SDK's field names.
   - :tools - sequential collection of app-provided tool spec maps, registered
     before connecting. Handlers run only while connected.
     Each :handler takes (context arguments) and returns an MCP tool result
     map or a JS promise of one. Schemas are plain JSON Schema maps.
   - :params-validator - optional SchemaValidator for app tool arguments.
   - :webmcp? - also register :tools with window.toolManager or, if absent,
     document.modelContext after connecting. Defaults to false. WebMCP calls
     have nil :sdk-context and use the invocation's :signal when available.
   - :webmcp-ancestor-origins - trusted cross-origin ancestors for browser
     agent discovery via window.toolManager. Defaults to same-origin only.
     Embedders must also delegate the tool-composition permission.
   - :transport - SDK transport, required outside an iframe.

   Invalid app info or top-level options throw synchronously before connecting."
  ([info] (connect! info nil))
  ([info opts]
   (validate-connection! info opts)
   (start-connection! info opts)))

(defn initial-tool-result
  "Returns the app's one-time promise for the opening tool snapshot.
   Resolves at :completed or :cancelled (always after the handshake finishes);
   rejects with the handshake error if the handshake fails, or with AbortError
   if disconnected before either outcome. Later context changes or disconnection
   do not change the resolved value."
  [^AppHandle app]
  (validate-handle! app)
  (:promise (:outcome (.-lifecycle app))))

(defn disconnect!
  "Enters :disconnecting immediately, stops event delivery, cleans up auto-resize,
   and closes the connection. Retains published tool and host data. Repeated
   calls return the same JS promise, which settles at :disconnected and rejects
   if cleanup failed. Safe to call during the handshake."
  [app]
  (if (instance? AppHandle app)
    ((.-close! ^AppHandle app))
    (js/Promise.resolve nil)))

(defn- ^:async host-request! [^AppHandle app params send!]
  (validate-handle! app)
  ;; A failed handshake keeps its original error even though cleanup aborts the signal.
  (await (:connection-promise app))
  (when-not (:connected? @app) (throw (lifecycle/abort-error)))
  (let [^js signal (.-signal app)]
    (try
      (->clj (await (send! (.-sdk-app app) (->js params) #js {:signal signal})))
      (catch :default error
        ;; The SDK wraps aborts in its own error type.
        (throw (if (.-aborted signal) (lifecycle/abort-error) error))))))

(defn ^:async call-server-tool!
  "Calls a server tool through an app handle. Waits for the initial handshake
   if it is still in progress. Rejects with the handshake error if connecting
   failed, or with AbortError if disconnected. The tool name must be a non-blank
   string and arguments a CLJS map or nil. Invalid calls reject before waiting.
   Returns a JS promise of a keyword-keyed CLJS map. Tool failures resolve
   with :isError true; request failures reject."
  ([app tool-name] (call-server-tool! app tool-name nil))
  ([app tool-name arguments]
   (let [params (cond-> {:name tool-name}
                  (some? arguments) (assoc :arguments arguments))]
     (validate/identifier! "Server tool call" params :name)
     (optional-map! :arguments arguments)
     (host-request! app params (fn [^js sdk p opts] (.callServerTool sdk p opts))))))

(defn- content-blocks [value]
  (content/coerce-content-vec
   value (fn [item]
           (cond
             (string? item) (content/text-content item)
             (content/content-block? item) (content/normalize-block item)
             :else (throw (ex-info "Expected a string or MCP content block" {:value item}))))))

(defn ^:async send-message!
  "Sends a user message to the host's conversation, which may start a model turn.
   Accepts a string, an MCP content block, or a non-empty collection of either.
   Waits for connection and returns a promise of the host result map. Check
   :isError for delivery failure. Request errors reject; disconnect aborts."
  [app message]
  (let [blocks (content-blocks message)]
    (when (empty? blocks)
      (throw (ex-info "A message requires at least one content block" {:message message})))
    (host-request! app {:role "user" :content blocks}
                   (fn [^js sdk p opts] (.sendMessage sdk p opts)))))

(defn ^:async update-model-context!
  "Replaces this app's context for future model turns without starting a turn.
   Pass a map with optional :content (as in send-message!) and/or
   :structuredContent (a map). Waits for connection and returns a promise
   of the host acknowledgement map. Request errors reject; disconnect aborts."
  [app context]
  (when-not (map? context)
    (throw (ex-info "Model context must be a map" {:context context})))
  (validate/check-unknown-keys! context #{:content :structuredContent} "apps/update-model-context!")
  (let [{:keys [content structuredContent]} context]
    (optional-map! :structuredContent structuredContent)
    (host-request! app (cond-> {}
                         (some? content) (assoc :content (content-blocks content))
                         (some? structuredContent) (assoc :structuredContent structuredContent))
                   (fn [^js sdk p opts] (.updateModelContext sdk p opts)))))
