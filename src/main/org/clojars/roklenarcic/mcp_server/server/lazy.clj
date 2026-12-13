(ns org.clojars.roklenarcic.mcp-server.server.lazy
  "Lazy handler wrappers (`cold-handler` and `warm-handler`) for deferring
   namespace loading and handler initialization past MCP server startup.

   Handlers wrapped with `cold-handler` resolve on first invocation. Handlers
   wrapped with `warm-handler` also register in a global queue that is drained
   and warmed up on a single background daemon thread the next time a server
   starts (or when `warm-up!` is called directly)."
  (:require [clojure.tools.logging :as log])
  (:import (java.util.concurrent CompletableFuture)))

(def ^:private warm-queue
  "Pending {:target ... :resolve! ...} entries and the active warmup future."
  (atom {:entries []}))

(defn- validate-target!
  [target]
  (when-not (or (qualified-symbol? target) (fn? target))
    (throw (ex-info "Lazy handler target must be a qualified symbol or a 0-arg factory function"
                    {:target target}))))

(defn- resolve-target
  [target]
  (if (qualified-symbol? target)
    (let [v (requiring-resolve target)]
      (when-not v
        (throw (ex-info (str "Could not resolve handler var: " target)
                        {:target target})))
      (when-not (bound? v)
        (throw (ex-info (str "Resolved handler var is unbound: " target)
                        {:target target})))
      (when-not (ifn? @v)
        (throw (ex-info (str "Resolved handler var is not callable: " target)
                        {:target target :value @v})))
      v)
    (let [h (target)]
      (when-not (ifn? h)
        (throw (ex-info "Lazy handler factory did not return a callable handler"
                        {:target target :result h})))
      h)))

(defn- make-resolver
  [target]
  (validate-target! target)
  (let [lock (Object.)
        cached (volatile! nil)]
    (fn resolve! []
      (or @cached
          (locking lock
            (or @cached
                (let [handler (resolve-target target)]
                  (vreset! cached handler)
                  handler)))))))

(defn- wrap-resolver
  [resolve!]
  (fn
    ([] ((resolve!)))
    ([a] ((resolve!) a))
    ([a b] ((resolve!) a b))
    ([a b c] ((resolve!) a b c))
    ([a b c d] ((resolve!) a b c d))
    ([a b c d e] ((resolve!) a b c d e))
    ([a b c d e & more] (apply (resolve!) a b c d e more))))

(defn cold-handler
  "Wraps `target` in a lazy handler function that resolves on first invocation
   and caches the resolved handler.

   `target` must be either:
   - a namespace-qualified symbol (e.g. `'my.app.tools/search`), resolved via
     `requiring-resolve`, or
   - a 0-arg factory function returning a callable handler.

   The returned function can be used anywhere a handler is accepted (tools,
   prompts, lookup resources, completions, roots-changed callback, custom
   dispatch methods)."
  [target]
  (wrap-resolver (make-resolver target)))

(defn warm-handler
  "Like `cold-handler`, but also registers the handler in a global queue so the
   next server start (`start-server-on-streams`, `streams/run`,
   `http/ring-handler`, `websocket.ring/ring-handler`, `websocket/connect`, or
   an explicit `warm-up!` call) drains the queue and warms all registered
   handlers in order on a single background daemon thread.

   If the handler is invoked before background warmup reaches it, it resolves
   on demand without duplicate work."
  [target]
  (let [resolve! (make-resolver target)]
    (swap! warm-queue update :entries conj {:target target :resolve! resolve!})
    (wrap-resolver resolve!)))

(defn- take-warm-batch!
  []
  ;; Release ownership in the same swap that observes an empty queue.
  (let [[{:keys [entries]}] (swap-vals! warm-queue
                                        (fn [{:keys [entries] :as state}]
                                          (if (seq entries)
                                            (assoc state :entries [])
                                            {:entries []})))]
    entries))

(defn- drain-warm-queue!
  [entries ^CompletableFuture fut]
  (try
    (let [start-ns (System/nanoTime)]
      (log/debug "Warming up" (count entries) "queued handler(s)")
      (loop [batch entries
             warmed 0]
        (if (seq batch)
          (do
            (doseq [{:keys [target resolve!]} batch]
              (try
                (resolve!)
                (catch Throwable t
                  (log/error t "Failed to warm up handler:" target))))
            (recur (take-warm-batch!) (+ warmed (count batch))))
          (let [elapsed-ms (/ (- (System/nanoTime) start-ns) 1e6)]
            (log/debugf "Finished warming up %d handler(s) in %.1f ms" warmed elapsed-ms)))))
    (finally
      (swap! warm-queue (fn [state]
                          (if (identical? (:future state) fut)
                            (dissoc state :future)
                            state)))
      (.complete fut nil))))

(defn warm-up!
  "Resolves queued `warm-handler`s sequentially on a single background daemon
   thread. The thread drains new registrations until the queue is empty,
   including handlers registered while loading a target namespace.

   Returns nil when no handlers are queued, or a `CompletableFuture` that
   completes with nil once the warmup finishes. If there is already a warmup
   thread and more handlers are queued, the future waits for that run. Exceptions
   from individual handlers are logged and do not stop warmup."
  []
  (when (seq (:entries @warm-queue))
    (let [fut (CompletableFuture.)
          [{:keys [entries future]}] (swap-vals! warm-queue
                                                 (fn [{:keys [entries future] :as state}]
                                                   (if (and (seq entries) (nil? future))
                                                     {:entries [] :future fut}
                                                     state)))]
      (when (seq entries)
        (if future
          (.copy ^CompletableFuture future)
          (do
            (try
              (let [runner (bound-fn [] (drain-warm-queue! entries fut))]
                (doto (Thread. ^Runnable runner "mcp-server-warmup")
                  (.setDaemon true)
                  (.start)))
              (catch Throwable t
                (swap! warm-queue (fn [state]
                                    {:entries (into entries (:entries state))}))
                (.completeExceptionally fut t)
                (throw t)))
            (.copy fut)))))))
