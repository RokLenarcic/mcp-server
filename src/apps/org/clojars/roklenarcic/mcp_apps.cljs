(ns org.clojars.roklenarcic.mcp-apps
  "ClojureScript helpers for the MCP Apps browser SDK."
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            [org.clojars.roklenarcic.mcp-apps.opening :as opening]
            [org.clojars.roklenarcic.mcp-apps.promise :as promise]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate]))

(def ^:private events
  {:tool-input "toolinput"
   :tool-input-partial "toolinputpartial"
   :tool-result "toolresult"
   :tool-cancelled "toolcancelled"
   :host-context-changed "hostcontextchanged"})

(defn- ->js [data]
  (clj->js data :keyword-fn #(subs (str %) 1)))

(defn- ->clj [data]
  (js->clj data :keywordize-keys true))

(defn- abort-error []
  (js/DOMException. "MCP Apps connection stopped" "AbortError"))

(defn- validate-handler! [[event handler]]
  (cond
    (not (contains? events event))
    (throw (ex-info "Unknown MCP Apps event" {:event event}))

    (and (some? handler) (not (ifn? handler)))
    (throw (ex-info "MCP Apps event handler must be callable or nil"
                    {:event event :handler handler}))))

(defn- validate-handlers! [handlers]
  (when (some? handlers)
    (when-not (map? handlers)
      (throw (ex-info "MCP Apps :handlers must be a map or nil" {:handlers handlers})))
    (run! validate-handler! handlers)))

(defn- build-listeners [{:keys [opening ready? early-context ^js signal]} raw-handlers]
  (mapv (fn [[event event-name]]
          (let [raw (get raw-handlers event)]
            [event-name
             (fn [js-params]
               (when-not (.-aborted signal)
                 (let [params (->clj js-params)]
                   (if (= :host-context-changed event)
                     (if @ready?
                       (opening/update-context! opening params)
                       (vswap! early-context merge params))
                     (opening/receive! opening @ready? event params))
                   (when raw (raw params)))))]))
        events))

(defn- standard-schema [json-schema validator convert?]
  (let [wire-schema (->js json-schema)
        prepared (delay (schema/-prepare validator json-schema))]
    #js {"~standard"
         #js {:version 1
              :vendor "clojure-mcp-apps"
              :jsonSchema #js {:input (constantly wire-schema) :output (constantly wire-schema)}
              :validate (fn [value]
                          (let [v (if convert? (->clj value) value)]
                            (if-let [errors (and validator (seq (schema/-validate validator @prepared v)))]
                              #js {:issues (into-array (map (fn [message] #js {:message message}) errors))}
                              #js {:value v})))}}))

(defn- register-app-tool! [^js app validator spec]
  ;; Plain app specs may omit the schema. Supply one so the SDK passes even {}.
  (let [{:keys [name inputSchema outputSchema handler]}
        (validate/tool! (merge {:inputSchema {:type "object" :properties {}}} spec))
        config (->js (select-keys spec [:title :description :annotations :_meta]))]
    (aset config "inputSchema" (standard-schema inputSchema validator true))
    (when outputSchema
      (aset config "outputSchema" (standard-schema outputSchema nil false)))
    (.registerTool app name config
                   (fn [args request]
                     (let [context {:app app
                                    :signal (some-> request (aget "mcpReq") (aget "signal"))
                                    :sdk-context request}]
                       (.then (js/Promise.resolve (handler context args)) ->js))))))

(defn- make-app [info {:keys [capabilities sdk-options tools params-validator on-teardown]}]
  ;; Set up resizing ourselves so disconnect! can stop the observer.
  (let [^js app (App. (->js info) (->js (or capabilities {})) (->js (assoc sdk-options :autoResize false)))]
    (run! #(register-app-tool! app params-validator %) tools)
    (when on-teardown
      (set! (.-onteardown app)
            (fn [params _extra]
              (.then (js/Promise.resolve (on-teardown (->clj params)))
                     #(->js (or % {}))))))
    app))

(deftype AppHandle [conn]
  IDeref
  (-deref [_] (opening/snapshot (:opening conn)))
  ILookup
  (-lookup [this k] (-lookup this k nil))
  (-lookup [_ k not-found]
    (case k
      :app (:sdk-app conn)
      :connection-promise (:promise conn)
      not-found)))

(defn- measure-size [^js element]
  (let [^js style (.-style element)
        height (.-height style)]
    (try
      (set! (.-height style) "max-content")
      [(js/Math.ceil (.-innerWidth js/window))
       (js/Math.ceil (.-height (.getBoundingClientRect element)))]
      (finally (set! (.-height style) height)))))

(defn- make-resize-runner [^js app ^js element ^js signal frame]
  (let [previous-size (volatile! [0 0])]
    (fn []
      (vreset! frame nil)
      (when-not (.-aborted signal)
        (let [[width height :as size] (measure-size element)]
          (when (not= size @previous-size)
            (vreset! previous-size size)
            (.catch (.sendSizeChanged app #js {:width width :height height})
                    (fn [error]
                      (when-not (.-aborted signal)
                        (js/console.error "MCP Apps size notification failed" error))))))))))

(defn- attach-resize-observer! [^js observer ^js doc ^js signal schedule!]
  (let [element (.-documentElement doc)
        body (.-body doc)
        on-ready (when (and (nil? body) (fn? (.-addEventListener doc)))
                   (fn []
                     (when-not (.-aborted signal)
                       (when-let [ready-body (.-body doc)]
                         (.observe observer ready-body)
                         (schedule!)))))]
    (.observe observer element)
    (when body (.observe observer body))
    (when on-ready
      (.addEventListener doc "DOMContentLoaded" on-ready #js {:once true}))
    on-ready))

(defn- auto-resize-available? [sdk-options]
  (and (not (false? (:autoResize sdk-options)))
       (exists? js/ResizeObserver)
       (exists? js/window)
       (exists? js/document)
       (some? (.-documentElement js/document))))

(defn- setup-auto-resize! [^js app ^js signal]
  (let [^js doc js/document
        frame (volatile! nil)
        observer (volatile! nil)
        on-ready (volatile! nil)
        resize! (make-resize-runner app (.-documentElement doc) signal frame)
        schedule! (fn []
                    (when (and (nil? @frame) (not (.-aborted signal)))
                      (vreset! frame (js/requestAnimationFrame resize!))))
        stop! (fn []
                (when-let [^js obs @observer]
                  (vreset! observer nil)
                  (.disconnect obs))
                (when-let [listener @on-ready]
                  (vreset! on-ready nil)
                  (.removeEventListener doc "DOMContentLoaded" listener))
                (when-some [id @frame]
                  (js/cancelAnimationFrame id)
                  (vreset! frame nil)))]
    (try
      (let [^js obs (js/ResizeObserver. schedule!)]
        (vreset! observer obs)
        (vreset! on-ready (attach-resize-observer! obs doc signal schedule!))
        (schedule!)
        stop!)
      (catch :default error
        (stop!)
        (js/console.error "MCP Apps auto-resize setup failed" error)
        nil))))

(defn- make-cleanup [{:keys [^js sdk-app ^js controller started? stop-resize]} listeners]
  (delay
    (.abort controller)
    (when @started?
      (run! (fn [[event handler]] (.removeEventListener sdk-app event handler)) listeners))
    (.then (js/Promise.resolve)
           (fn []
             (when @started?
               (when-let [stop @stop-resize] (stop))
               (.close sdk-app))))))

(defn- create-connection [sdk-app on-state-change]
  (let [controller (js/AbortController.)]
    (merge (promise/deferred)
           {:sdk-app sdk-app
            :opening (opening/create on-state-change)
            :controller controller
            :signal (.-signal controller)
            :started? (volatile! false)
            :stop-resize (volatile! nil)
            :ready? (volatile! false)
            :early-context (volatile! nil)
            :close-promise (volatile! nil)})))

(defn- stop-connection! [{:keys [opening close-promise reject cleanup]}]
  (or @close-promise
      (let [clean @cleanup]
        (vreset! close-promise clean)
        (opening/stop! opening (abort-error))
        (reject (abort-error))
        clean)))

(defn- fail-connection! [{:keys [^js signal opening close-promise reject cleanup]} error]
  (let [aborted? (.-aborted signal)
        clean @cleanup]
    (when-not @close-promise
      (vreset! close-promise clean))
    (when-not aborted?
      (reject error)
      (opening/fail! opening error))
    (.catch ^js clean (fn [_] nil))))

(defn- in-iframe? []
  (and (exists? js/window)
       (some? (.-parent js/window))
       (not (identical? js/window (.-parent js/window)))))

(defn- start-transport! [{:keys [^js sdk-app ^js signal started?]} listeners transport]
  (when-not (.-aborted signal)
    (when-not (or transport (in-iframe?))
      (throw (js/Error. "The default MCP Apps transport requires an iframe. Supply :transport outside an iframe.")))
    (vreset! started? true)
    (run! (fn [[event handler]] (.addEventListener sdk-app event handler)) listeners)
    (.connect sdk-app (or transport js/undefined) #js {:signal signal})))

(defn- complete-connection! [{:keys [^js sdk-app ^js signal opening ready? early-context stop-resize resolve]} handle sdk-options]
  (when-not (.-aborted signal)
    (when (auto-resize-available? sdk-options)
      (vreset! stop-resize (setup-auto-resize! sdk-app signal)))
    (vreset! ready? true)
    (opening/connected! opening
                        (merge {} (->clj (.getHostContext sdk-app)) @early-context)
                        (or (->clj (.getHostCapabilities sdk-app)) {}))
    (when-not (.-aborted signal)
      (resolve handle))))

(defn- start-connection! [conn listeners {:keys [transport sdk-options]}]
  (let [handle (AppHandle. conn)
        ^js sdk-app (:sdk-app conn)]
    (set! (.-onclose sdk-app)
          (fn []
            ;; During startup, let connect's rejection preserve the handshake error.
            (when (:connected? (opening/snapshot (:opening conn)))
              ;; The SDK ignores this promise. disconnect! still returns the original.
              (.catch ^js (stop-connection! conn) (fn [_] nil)))))
    (-> (js/Promise.resolve)
        (.then #(start-transport! conn listeners transport))
        (.then #(complete-connection! conn handle sdk-options))
        (.catch #(fail-connection! conn %)))
    handle))

(defn connect!
  "Starts connecting to the MCP Apps host and immediately returns a derefable
   handle. Pass app info as a map with :name and :version.

   The handle supports:
   - `@app` — current linear lifecycle snapshot. Starts at `:stage :connecting`
     (`:connected? false`), then after the handshake completes moves forward
     through `:waiting-for-input`, `:inputs-finalized`, and `:completed` (or
     `:cancelled`), or `:failed` (with `:error`) if the handshake fails.
   - `(:app handle)` — the underlying JS SDK `App` instance (available
     immediately, before the handshake finishes).
   - `(:connection-promise handle)` — JS promise resolving to the handle once
     the handshake completes, or rejecting on failure or `disconnect!`.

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
   - :tools - app-provided tool spec maps, registered before connecting.
     Each :handler takes (context arguments) and returns an MCP tool result
     map or a JS promise of one. Schemas are plain JSON Schema maps.
   - :params-validator - optional SchemaValidator for app tool arguments.
   - :transport - SDK transport, required outside an iframe.

   Unknown top-level options throw before connecting."
  ([info] (connect! info nil))
  ([info {:keys [handlers on-state-change] :as opts}]
   (validate/check-unknown-keys! opts #{:handlers :sdk-options :transport :on-state-change
                                        :on-teardown :capabilities :tools :params-validator}
                                 "apps/connect!")
   (validate-handlers! handlers)
   (let [base (create-connection (make-app info opts) on-state-change)
         listeners (build-listeners base handlers)
         conn (assoc base :cleanup (make-cleanup base listeners))]
     (start-connection! conn listeners opts))))

(defn initial-tool-result
  "Returns the app's one-time promise for the opening tool snapshot.
   Resolves at :completed or :cancelled (always after the handshake finishes);
   rejects with the handshake error if the handshake fails, or with AbortError
   if disconnected before either outcome. Later context changes do not change
   the resolved value."
  [^AppHandle app]
  (:promise (:outcome (:opening (.-conn app)))))

(defn disconnect!
  "Stops event delivery, cleans up auto-resize, and closes the connection.
   Safe to call during the handshake or repeatedly; returns the same JS promise
   on repeated calls."
  [app]
  (if (instance? AppHandle app)
    (stop-connection! (.-conn ^AppHandle app))
    (js/Promise.resolve nil)))

(defn- call-tool! [^js app ^js signal tool-name arguments]
  (let [params (cond-> {:name tool-name}
                 (some? arguments) (assoc :arguments arguments))]
    (.then (.callServerTool app (->js params) #js {:signal signal})
           ->clj
           (fn [error]
             ;; The SDK wraps aborts in its own error type.
             (throw (if (.-aborted signal) (abort-error) error))))))

(defn call-server-tool!
  "Calls a server tool through an app handle. Waits for the initial handshake
   if it is still in progress. Rejects with the handshake error if connecting
   failed, or with AbortError if disconnected. Arguments are a CLJS map.
   Returns a JS promise of a keyword-keyed CLJS map. Tool failures resolve
   with :isError true; request failures reject."
  ([app tool-name] (call-server-tool! app tool-name nil))
  ([^AppHandle app tool-name arguments]
   (let [{:keys [^js sdk-app ^js signal ^js promise]} (.-conn app)]
     (.then promise
            (fn [_]
              (if (.-aborted signal)
                (js/Promise.reject (abort-error))
                (call-tool! sdk-app signal tool-name arguments)))))))
