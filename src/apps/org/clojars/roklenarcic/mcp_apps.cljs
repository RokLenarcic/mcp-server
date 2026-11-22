(ns org.clojars.roklenarcic.mcp-apps
  "ClojureScript helpers for the MCP Apps browser SDK."
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            [promesa.core :as p]))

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

(defn- listeners [handlers]
  (mapv (fn [[event handler]]
          (if-let [event-name (get events event)]
            [event-name #(handler (->clj %))]
            (throw (ex-info "Unknown MCP Apps event" {:event event}))))
        handlers))

(defn connect!
  "Connects to the MCP Apps host and returns a JS promise of a connection.
   Pass app info as a map with :name and :version. The connection exposes the
   underlying SDK object as :app. Use disconnect! before replacing it.

   Options:
   - :handlers - callbacks keyed by :tool-input, :tool-input-partial,
     :tool-result, :tool-cancelled, or :host-context-changed. Installed before
     connecting; each callback receives a keyword-keyed CLJS map.
   - :capabilities and :sdk-options - CLJS maps using the SDK's field names.
   - :transport - optional SDK transport instead of the iframe default."
  ([info] (connect! info nil))
  ([info {:keys [handlers capabilities sdk-options transport]}]
   (let [listeners (listeners handlers)
         ;; Set up resizing after connect so disconnect! can stop the observer.
         ^js app (App. (->js info) (->js (or capabilities {}))
                       (->js (assoc sdk-options :autoResize false)))
         stop-resize (volatile! nil)
         close (delay
                 (run! (fn [[event handler]] (.removeEventListener app event handler)) listeners)
                 (when-let [stop @stop-resize] (stop))
                 (.close app))]
     (run! (fn [[event handler]] (.addEventListener app event handler)) listeners)
     (p/catch (p/let [_ (if transport (.connect app transport) (.connect app))]
                (when (and (:autoResize sdk-options true) (exists? js/ResizeObserver))
                  (vreset! stop-resize (.setupSizeChangedNotifications app)))
                {:app app :close close})
              (fn [error]
                (p/handle @close (fn [_ _] (p/rejected error))))))))

(defn disconnect!
  "Removes the helper's listeners and closes the connection. Returns a JS
   promise. Repeated calls return the same promise."
  [{:keys [close]}]
  @close)

(defn call-server-tool!
  "Calls a tool on the connected MCP server through the host. Arguments are a
   CLJS map. Returns a JS promise of the result as a keyword-keyed CLJS map.
   Tool failures resolve with :isError true; request failures reject."
  ([connection tool-name] (call-server-tool! connection tool-name nil))
  ([{:keys [^js app]} tool-name arguments]
   (let [params (cond-> {:name tool-name}
                  (some? arguments) (assoc :arguments arguments))]
     (p/then (.callServerTool app (->js params)) ->clj))))
