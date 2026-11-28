(ns org.clojars.roklenarcic.mcp-apps.promise
  "Internal promises settled by lifecycle events rather than by a chain.")

(defn deferred []
  (let [settle (volatile! nil)
        promise (js/Promise. (fn [resolve reject]
                               (vreset! settle {:resolve resolve :reject reject})))]
    ;; Callers may use callbacks instead of awaiting these promises. Keep a
    ;; rejection observable to callers without raising an unhandled rejection.
    (.catch promise (fn [_] nil))
    (assoc @settle :promise promise)))
