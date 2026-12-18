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

(defn- validate-handlers! [handlers]
  (run! (fn [event]
          (when-not (contains? events event)
            (throw (ex-info "Unknown MCP Apps event" {:event event}))))
        (keys handlers)))

(defn- build-listeners [raw-handlers opening ready? early-context ^js signal]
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

(defn- register-app-tool! [^js app validator {:keys [name inputSchema outputSchema handler] :as spec}]
  (validate/tool! spec)
  (let [config (->js (select-keys spec [:title :description :annotations :_meta]))]
    ;; Always supply an input schema so the SDK passes arguments (including {})
    ;; to the handler. Output schemas are advertised but not validated here.
    (aset config "inputSchema" (standard-schema (or inputSchema {:type "object" :properties {}}) validator true))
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

(deftype AppHandle [sdk-app opening connection-promise signal close]
  IDeref
  (-deref [_] (opening/snapshot opening))
  ILookup
  (-lookup [this k] (-lookup this k nil))
  (-lookup [_ k not-found]
    (case k
      :app sdk-app
      :connection-promise connection-promise
      not-found)))

(defn- make-cleanup [^js app ^js controller listeners {:keys [started? stop-resize]}]
  (delay
    (.abort controller)
    (when @started?
      (run! (fn [[event handler]] (.removeEventListener app event handler)) listeners))
    (.then (js/Promise.resolve)
           (fn []
             (when @started?
               (when-let [stop @stop-resize] (stop))
               (.close app))))))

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
   - :transport - optional SDK transport instead of the iframe default."
  ([info] (connect! info nil))
  ([info {:keys [handlers sdk-options transport on-state-change] :as opts}]
   (validate-handlers! handlers)
   (let [^js sdk-app (make-app info opts)
         opening (opening/create on-state-change)
         controller (js/AbortController.)
         signal (.-signal controller)
         started? (volatile! false)
         stop-resize (volatile! nil)
         ready? (volatile! false)
         early-context (volatile! nil)
         listeners (build-listeners handlers opening ready? early-context signal)
         {:keys [promise resolve reject]} (promise/deferred)
         cleanup (make-cleanup sdk-app controller listeners {:started? started? :stop-resize stop-resize})
         close (delay
                 (opening/stop! opening (abort-error))
                 (reject (abort-error))
                 @cleanup)
         handle (AppHandle. sdk-app opening promise signal close)]
     (set! (.-onclose sdk-app)
           (fn []
             ;; During startup, let connect's rejection preserve the handshake error.
             (when (:connected? (opening/snapshot opening))
               @close)))
     (-> (js/Promise.resolve)
         (.then (fn []
                  (when-not (.-aborted signal)
                    (vreset! started? true)
                    (run! (fn [[event handler]] (.addEventListener sdk-app event handler)) listeners)
                    (.connect sdk-app (or transport js/undefined) #js {:signal signal}))))
         (.then (fn []
                  (when-not (.-aborted signal)
                    (when (and (not (false? (:autoResize sdk-options))) (exists? js/ResizeObserver))
                      (vreset! stop-resize (.setupSizeChangedNotifications sdk-app)))
                    (vreset! ready? true)
                    (opening/connected! opening
                                        (merge {} (->clj (.getHostContext sdk-app)) @early-context)
                                        (or (->clj (.getHostCapabilities sdk-app)) {}))
                    (when-not (.-aborted signal)
                      (resolve handle)))))
         (.catch (fn [error]
                   (when-not (.-aborted signal)
                     (opening/fail! opening error))
                   (let [reject-connection (fn [_] (reject error))]
                     (.then ^js @cleanup reject-connection reject-connection)))))
     handle)))

(defn initial-tool-result
  "Returns the app's one-time promise for the opening tool snapshot.
   Resolves at :completed or :cancelled (always after the handshake finishes);
   rejects with the handshake error if the handshake fails, or with AbortError
   if disconnected before either outcome. Later context changes do not change
   the resolved value."
  [^AppHandle app]
  (:promise (:outcome (.-opening app))))

(defn disconnect!
  "Stops event delivery, cleans up auto-resize, and closes the connection.
   Safe to call during the handshake or repeatedly; returns the same JS promise
   on repeated calls."
  [app]
  (if (instance? AppHandle app)
    @(.-close ^AppHandle app)
    (js/Promise.resolve nil)))

(defn- call-tool! [^js app tool-name arguments]
  (let [params (cond-> {:name tool-name}
                 (some? arguments) (assoc :arguments arguments))]
    (.then (js/Promise.resolve (.callServerTool app (->js params))) ->clj)))

(defn call-server-tool!
  "Calls a server tool through an app handle. Waits for the initial handshake
   if it is still in progress. Rejects with AbortError if disconnected.
   Arguments are a CLJS map. Returns a JS promise of a keyword-keyed CLJS map.
   Tool failures resolve with :isError true; request failures reject."
  ([app tool-name] (call-server-tool! app tool-name nil))
  ([^AppHandle app tool-name arguments]
   (let [^js signal (.-signal app)]
     (if (.-aborted signal)
       (js/Promise.reject (abort-error))
       (.then ^js (.-connection-promise app)
              (fn [_]
                (if (.-aborted signal)
                  (js/Promise.reject (abort-error))
                  (call-tool! (.-sdk-app app) tool-name arguments))))))))
