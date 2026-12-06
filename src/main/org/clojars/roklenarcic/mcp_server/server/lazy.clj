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
  "Queue of {:target ... :resolve! ...} entries registered by `warm-handler`
   waiting to be warmed up on the next server start or `warm-up!` call."
  (atom []))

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
    (swap! warm-queue conj {:target target :resolve! resolve!})
    (wrap-resolver resolve!)))

(defn warm-up!
  "Atomically drains all handlers currently registered via `warm-handler` and
   resolves them sequentially on a single background daemon thread.

   Returns nil when the queue is empty, or a `CompletableFuture` that completes
   with nil once all drained handlers have finished warming up. Exceptions from
   individual handlers are logged and do not stop remaining handlers from
   warming up."
  []
  (when (seq @warm-queue)
    (let [[entries _] (swap-vals! warm-queue (constantly []))]
      (when (seq entries)
        (let [fut (CompletableFuture.)
              n (count entries)
              runner (bound-fn []
                       (let [start-ns (System/nanoTime)]
                         (log/debug "Warming up" n "handler(s)")
                         (try
                           (doseq [{:keys [target resolve!]} entries]
                             (try
                               (resolve!)
                               (catch Throwable t
                                 (log/error t "Failed to warm up handler:" target))))
                           (let [elapsed-ms (/ (- (System/nanoTime) start-ns) 1e6)]
                             (log/debugf "Finished warming up %d handler(s) in %.1f ms" n elapsed-ms))
                           (finally
                             (.complete fut nil)))))]
          (doto (Thread. ^Runnable runner "mcp-server-warmup")
            (.setDaemon true)
            (.start))
          fut)))))
