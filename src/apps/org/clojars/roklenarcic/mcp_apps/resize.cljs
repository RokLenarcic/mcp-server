(ns org.clojars.roklenarcic.mcp-apps.resize
  "Like App.setupSizeChangedNotifications, but handles a missing body and
   cancels the queued animation frame on disconnect.")

(defn- measure [^js element]
  (let [^js style (.-style element)
        height (.-height style)]
    (try
      (set! (.-height style) "max-content")
      [(js/Math.ceil (.-innerWidth js/window))
       (js/Math.ceil (.-height (.getBoundingClientRect element)))]
      (finally (set! (.-height style) height)))))

(defn- ^:async notify-size! [^js app ^js signal width height]
  (try
    (await (.sendSizeChanged app #js {:width width :height height}))
    (catch :default error
      (when-not (.-aborted signal)
        (js/console.error "MCP Apps size notification failed" error)))))

(defn- observe! [app ^js signal ^js element]
  (let [frame (volatile! nil)
        previous (volatile! [0 0])
        resize! (fn []
                  (vreset! frame nil)
                  (when-not (.-aborted signal)
                    (let [[width height :as size] (measure element)]
                      (when (not= size @previous)
                        (vreset! previous size)
                        (notify-size! app signal width height)))))
        schedule! (fn []
                    (when (and (nil? @frame) (not (.-aborted signal)))
                      (vreset! frame (js/requestAnimationFrame resize!))))
        observer (js/ResizeObserver. schedule!)
        observe-body! (fn []
                        (when-let [body (.-body js/document)]
                          (.observe observer body)
                          (schedule!)))
        stop! (fn []
                (when-some [id @frame] (js/cancelAnimationFrame id))
                (.disconnect observer))]
    (try
      (.observe observer element)
      (schedule!)
      (if (.-body js/document)
        (observe-body!)
        (.addEventListener js/document "DOMContentLoaded" observe-body! #js {:once true :signal signal}))
      stop!
      (catch :default error
        (stop!)
        (throw error)))))

(defn start! [app signal sdk-options]
  (when (and (not (false? (:autoResize sdk-options)))
             (exists? js/ResizeObserver) (exists? js/window) (exists? js/document)
             (.-documentElement js/document))
    (try
      (observe! app signal (.-documentElement js/document))
      (catch :default error
        (js/console.error "MCP Apps auto-resize setup failed" error)
        nil))))
