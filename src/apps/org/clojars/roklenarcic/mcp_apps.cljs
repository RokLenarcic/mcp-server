(ns org.clojars.roklenarcic.mcp-apps
  "ClojureScript helpers for the MCP Apps browser SDK."
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            [org.clojars.roklenarcic.mcp-apps.opening :as opening]
            [org.clojars.roklenarcic.mcp-apps.promise :as promise]
            [org.clojars.roklenarcic.mcp-apps.schema :as schema]))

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

(defn- listeners [handlers ^js signal]
  (mapv (fn [[event handler]]
          (if-let [event-name (get events event)]
            [event-name #(when-not (.-aborted signal) (handler (->clj %)))]
            (throw (ex-info "Unknown MCP Apps event" {:event event}))))
        handlers))

(defn- standard-schema [json-schema validator]
  (let [wire-schema (->js json-schema)]
    #js {"~standard"
         #js {:version 1
              :vendor "clojure-mcp-apps"
              :jsonSchema #js {:input (constantly wire-schema) :output (constantly wire-schema)}
              :validate (fn [value]
                          (if-let [errors (and validator (seq (schema/-validate validator json-schema (->clj value))))]
                            #js {:issues (into-array (map (fn [message] #js {:message message}) errors))}
                            #js {:value value}))}}))

(defn- register-app-tool! [^js app validator {:keys [name inputSchema outputSchema handler] :as spec}]
  (when-not (and (string? name) (seq name) (ifn? handler))
    (throw (ex-info "App tool requires a name and a handler" {:name name})))
  (let [config (->js (select-keys spec [:title :description :annotations :_meta]))]
    ;; Always supply an input schema so the SDK passes arguments (including {})
    ;; to the handler. Output schemas are advertised but not validated here.
    (aset config "inputSchema" (standard-schema (or inputSchema {:type "object" :properties {}}) validator))
    (when outputSchema
      (aset config "outputSchema" (standard-schema outputSchema nil)))
    (.registerTool app name config
                   (fn [args request]
                     (let [context {:app app :signal (aget request "mcpReq" "signal") :sdk-context request}]
                       (.then (js/Promise.resolve (handler context (->clj args))) ->js))))))

(defn- make-app [info {:keys [capabilities sdk-options tools params-validator]}]
  ;; Set up resizing ourselves so disconnect! can stop the observer.
  (let [^js app (App. (->js info) (->js (or capabilities {})) (->js (assoc sdk-options :autoResize false)))]
    (run! #(register-app-tool! app params-validator %) tools)
    app))

(defn- make-attempt-cleanup [^js app ^js controller listeners {:keys [started? stop-resize]}]
  (delay
    (.abort controller)
    (when @started?
      (run! (fn [[event handler]] (.removeEventListener app event handler)) listeners))
    (.then (js/Promise.resolve)
           (fn []
             (when @started?
               (when-let [stop @stop-resize] (stop))
               (.close app))))))

(defn- finish-attempt-connect! [^js app ^js signal {:keys [sdk-options stop-resize close resolve]}]
  (when-not (.-aborted signal)
    (when (and (not (false? (:autoResize sdk-options))) (exists? js/ResizeObserver))
      (vreset! stop-resize (.setupSizeChangedNotifications app)))
    (resolve {:app app :close close})))

(defn- start-attempt! [^js app {:keys [handlers sdk-options transport]} previous-close]
  (let [controller (js/AbortController.)
        signal (.-signal controller)
        listeners (listeners handlers signal)
        started? (volatile! false)
        stop-resize (volatile! nil)
        {:keys [promise resolve reject]} (promise/deferred)
        cleanup (make-attempt-cleanup app controller listeners {:started? started? :stop-resize stop-resize})
        close (delay (reject (abort-error)) @cleanup)
        settled (-> (js/Promise.resolve previous-close)
                    (.catch (constantly nil))
                    (.then (fn []
                             (when-not (.-aborted signal)
                               (vreset! started? true)
                               (run! (fn [[event handler]] (.addEventListener app event handler)) listeners)
                               (.connect app (or transport js/undefined) #js {:signal signal}))))
                    (.then #(finish-attempt-connect! app signal
                                                     {:sdk-options sdk-options :stop-resize stop-resize
                                                      :close close :resolve resolve}))
                    (.catch (fn [error]
                              (let [reject-connection (fn [_] (reject error))]
                                (.then ^js @cleanup reject-connection reject-connection)))))]
    {:connection-promise promise :close close ::settled settled}))

(defn start-connection!
  "Starts connecting to the MCP Apps host and immediately returns a handle.
   Pass app info as a map with :name and :version. The handle's
   :connection-promise resolves to the connection (with the SDK object under
   :app). Pass the handle to disconnect! to stop even during the handshake;
   if the promise hasn't resolved yet, it rejects with AbortError.

   Options:
   - :handlers - callbacks keyed by :tool-input, :tool-input-partial,
     :tool-result, :tool-cancelled, or :host-context-changed. Installed before
     connecting; callbacks receive keyword-keyed CLJS maps and may run before
     the connection promise resolves.
   - :capabilities and :sdk-options - CLJS maps using the SDK's field names.
   - :tools - app-provided tool spec maps, registered before connecting.
     Each :handler takes (context arguments) and returns an MCP tool result
     map or a JS promise of one. Schemas are plain JSON Schema maps.
   - :params-validator - optional SchemaValidator for app tool arguments.
   - :transport - optional SDK transport instead of the iframe default."
  ([info] (start-connection! info nil))
  ([info opts]
   (dissoc (start-attempt! (make-app info opts) opts nil) ::settled)))

(defn connect!
  "Connects to the MCP Apps host and returns a JS promise of a connection.
   See start-connection! for options, or use it to stop a pending connection."
  ([info] (connect! info nil))
  ([info opts] (:connection-promise (start-connection! info opts))))

(deftype PageApp [sdk-app opening current close]
  IDeref
  (-deref [_] (opening/snapshot opening))
  ILookup
  (-lookup [this k] (-lookup this k nil))
  (-lookup [_ k not-found] (if (= k :app) sdk-app not-found)))

(defn initial-tool-result
  "Returns the page app's one-time promise for the opening tool snapshot.
   Resolves at :completed or :cancelled; rejects if permanently disconnected
   before either outcome. Later context changes do not change the result."
  [^PageApp app]
  (:promise (:outcome (.-opening app))))

(defn disconnect!
  "Stops event delivery and closes the connection. Accepts the handle from
   start-page-app!, start-connection!, or a resolved connection. For a page
   app, also removes the page listeners so it won't reconnect. Returns a JS
   promise; repeated calls return the same promise."
  [connection]
  (if-let [close (if (instance? PageApp connection)
                   (.-close ^PageApp connection)
                   (:close connection))]
    @close
    (js/Promise.resolve nil)))

(defn- report-connection-state! [callback status error]
  (when callback
    (try
      (callback (cond-> {:status status} error (assoc :error error)))
      (catch :default e
        (js/console.error "MCP Apps connection state callback failed" e)))))

(defn- opening-handlers [raw-handlers opening ready? early-context]
  (reduce (fn [handlers event]
            (let [raw (get raw-handlers event)]
              (assoc handlers event
                     (fn [params]
                       (if (= :host-context-changed event)
                         (if @ready?
                           (opening/update-context! opening params)
                           (vswap! early-context merge params))
                         (opening/receive! opening @ready? event params))
                       (when raw (raw params))))))
          (or raw-handlers {})
          (keys events)))

(defn- observe-attempt!
  [{:keys [attempt active? ^js sdk-app opening ready? early-context on-connection-state]}]
  (report-connection-state! on-connection-state :connecting nil)
  (-> ^js (:connection-promise attempt)
      (.then (fn []
               (when (active?)
                 (vreset! ready? true)
                 (opening/connected! opening
                                     (merge {} (->clj (.getHostContext sdk-app)) @early-context)
                                     (or (->clj (.getHostCapabilities sdk-app)) {}))
                 (when (active?)
                   (report-connection-state! on-connection-state :connected nil)))))
      (.catch (fn [error]
                (when (active?)
                  (report-connection-state! on-connection-state :failed error))))))

(defn- suspend-page-attempt! [state]
  (if-let [attempt (:attempt @state)]
    (let [closed (disconnect! attempt)
          settled (::settled attempt)
          ;; Wait for handshake cleanup even if close rejects.
          cleanup (-> (js/Promise.all #js [closed settled])
                      (.finally (constantly settled)))]
      (vreset! state {:cleanup cleanup})
      cleanup)
    (:cleanup @state)))

(defn- open-page-attempt! [{:keys [^js sdk-app opening state opts]}]
  (when-not (:attempt @state)
    (let [{:keys [handlers on-connection-state]} opts
          ready? (volatile! false)
          early-context (volatile! nil)
          attempt-opts (assoc opts :handlers (opening-handlers handlers opening ready? early-context))
          attempt (start-attempt! sdk-app attempt-opts (:cleanup @state))]
      (vswap! state assoc :attempt attempt :cleanup nil)
      (observe-attempt! {:attempt attempt
                         :active? #(identical? attempt (:attempt @state))
                         :sdk-app sdk-app
                         :opening opening
                         :ready? ready?
                         :early-context early-context
                         :on-connection-state on-connection-state}))))

(defn- make-page-events [{:keys [state opts] :as ctx}]
  (let [on-connection-state (:on-connection-state opts)]
    {:hide! (fn [_]
              (when (:attempt @state)
                (.catch ^js (suspend-page-attempt! state) #(js/console.error "Could not disconnect MCP app" %))
                (report-connection-state! on-connection-state :suspended nil)))
     :show! (fn [^js event]
              (when (.-persisted event)
                (open-page-attempt! ctx)))}))

(defn- make-page-closer [^js page {:keys [hide! show!]} opening state]
  (delay
    (.removeEventListener page "pagehide" hide!)
    (.removeEventListener page "pageshow" show!)
    (opening/stop! opening (abort-error))
    (or (suspend-page-attempt! state) (js/Promise.resolve nil))))

(defn start-page-app!
  "Starts an iframe app and immediately returns a derefable app for tool calls.
   Closes on pagehide and reconnects to the same host when restored from the
   back/forward cache. Use disconnect! to stop permanently (e.g. on unmount).
   (:app handle) gives the underlying SDK App immediately. The instance is
   reused across reconnects; leave connect and close to the page handle.

   Takes the same options as start-connection!, except :transport (a fresh
   default iframe transport is used for each connection). :on-state-change
   receives the previous and new snapshots. Deref starts at :connecting;
   after the handshake snapshots progress through :waiting-for-input,
   :inputs-finalized, and :completed, or :cancelled at either tool stage.
   :host-capabilities is nil until the first handshake and refreshed on
   reconnect, alongside :context.
   Raw :handlers still see events as they arrive. :on-connection-state is
   optional and reports transport status separately from opening stages."
  ([info] (start-page-app! info nil))
  ([info {:keys [on-state-change transport] :as opts}]
   (when transport
     (throw (ex-info "Use start-connection! for a custom transport" {})))
   (let [;; Reuse the SDK App so request IDs aren't reused after restoring.
         ^js sdk-app (make-app info opts)
         opening (opening/create on-state-change)
         state (volatile! {})
         ^js page js/window
         ctx {:sdk-app sdk-app :opening opening :state state :opts opts}
         {:keys [hide! show!] :as events} (make-page-events ctx)
         close (make-page-closer page events opening state)]
     (.addEventListener page "pagehide" hide!)
     (.addEventListener page "pageshow" show!)
     (try
       (open-page-attempt! ctx)
       (PageApp. sdk-app opening #(:attempt @state) close)
       (catch :default error
         @close
         (throw error))))))

(defn- call-tool! [{:keys [^js app]} tool-name arguments]
  (let [params (cond-> {:name tool-name}
                 (some? arguments) (assoc :arguments arguments))]
    (.then (js/Promise.resolve (.callServerTool app (->js params))) ->clj)))

(defn- call-page-tool! [current tool-name arguments]
  (if-let [attempt (current)]
    (let [check-active! (fn []
                          (when-not (identical? attempt (current))
                            (throw (abort-error))))]
      (-> ^js (:connection-promise attempt)
          (.then (fn [connection]
                   (check-active!)
                   (call-tool! connection tool-name arguments)))
          (.then (fn [result]
                   (check-active!)
                   result)
                 (fn [error]
                   (check-active!)
                   (throw error)))))
    (js/Promise.reject (abort-error))))

(defn call-server-tool!
  "Calls a tool through a page app, a connection handle, or a resolved connection.
   A page app waits for its current handshake. Calls made while suspended
   or interrupted by a disconnect reject with AbortError and are not replayed.
   Arguments are a CLJS map. Returns a JS promise of a keyword-keyed CLJS map.
   Tool failures resolve with :isError true; request failures reject."
  ([connection tool-name] (call-server-tool! connection tool-name nil))
  ([connection tool-name arguments]
   (cond
     (instance? PageApp connection)
     (call-page-tool! (.-current ^PageApp connection) tool-name arguments)

     (:connection-promise connection)
     (.then ^js (:connection-promise connection) #(call-tool! % tool-name arguments))

     :else (call-tool! connection tool-name arguments))))
