(ns org.clojars.roklenarcic.mcp-server.server.lazy
  "Lazy handler wrapper (`lazy-handler`) for deferring namespace loading and
   handler initialization past MCP server startup, with per-server background
   warmup when a transport starts.

   Handlers wrapped with `(lazy-handler target)` (default `{:warm? true}`)
   resolve on a single background daemon thread scoped to the server they are
   registered on once its transport starts, or immediately on first invocation
   if called sooner. Pass `{:warm? false}` to resolve only on first invocation."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp])
  (:import (java.util.concurrent CompletableFuture)))

(defn- validate-target!
  [target]
  (when-not (or (qualified-symbol? target) (fn? target))
    (throw (ex-info "Lazy handler target must be a qualified symbol or a 0-arg factory function"
                    {:target target}))))

(defn- validate-opts!
  [opts]
  (when (some? opts)
    (when-not (map? opts)
      (throw (ex-info "Lazy handler options must be a map or nil" {:opts opts})))
    (let [unknown (remove #{:warm?} (keys opts))]
      (when (seq unknown)
        (throw (ex-info (str "Unknown lazy-handler option(s): " (pr-str (vec unknown)))
                        {:unknown (vec unknown)}))))
    (when (contains? opts :warm?)
      (when-not (boolean? (:warm? opts))
        (throw (ex-info ":warm? must be a boolean" {:warm? (:warm? opts)})))))
  (get opts :warm? true))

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

(defn lazy-handler
  "Wraps `target` in a lazy handler function that defers resolution until
   needed and caches the resolved handler.

   `target` must be either:
   - a namespace-qualified symbol (e.g. `'my.app.tools/search`), resolved via
     `requiring-resolve` (the resolved Var is cached so REPL redefinitions
     take effect), or
   - a 0-arg factory function returning a callable handler.

   Options (optional map):
   - `:warm?` — when `true` (default), registering this handler on a server
     queues it for sequential background warmup on a daemon thread scoped to
     that server when its transport starts (or immediately if already started).
     Set to `false` to resolve strictly on first invocation.

   The returned function forwards all arities and can be used anywhere a handler
   is accepted (tools, prompts, static resources, completions, legacy
   roots-changed callbacks, custom dispatch methods)."
  ([target] (lazy-handler target nil))
  ([target opts]
   (let [warm? (validate-opts! opts)
         resolve! (make-resolver target)]
     (with-meta (wrap-resolver resolve!)
       {::entry {:target target :resolve! resolve! :warm? warm?}}))))

(defn warm-entry
  "Returns `{:target ... :resolve! ...}` if `handler` is a lazy handler with
   `:warm? true`, or nil otherwise."
  [handler]
  (when-let [{:keys [warm? target resolve!]} (::entry (meta handler))]
    (when warm?
      {:target target :resolve! resolve!})))

(defn make-warmup
  "Creates a per-server warmup state atom."
  []
  (atom {:started? false :entries [] :future nil}))

(defn- take-warm-batch!
  [warmup]
  ;; Release ownership (:future nil) in the same swap that observes an empty queue.
  (let [[{:keys [entries]}] (swap-vals! warmup
                                        (fn [{:keys [entries] :as state}]
                                          (if (seq entries)
                                            (assoc state :entries [])
                                            (assoc state :entries [] :future nil))))]
    entries))

(defn- drain-warm-queue!
  [warmup entries ^CompletableFuture fut]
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
            (recur (take-warm-batch! warmup) (+ warmed (count batch))))
          (let [elapsed-ms (/ (- (System/nanoTime) start-ns) 1e6)]
            (log/debugf "Finished warming up %d handler(s) in %.1f ms" warmed elapsed-ms)))))
    (finally
      (swap! warmup (fn [state]
                      (if (identical? (:future state) fut)
                        (assoc state :future nil)
                        state)))
      (.complete fut nil))))

(defn- launch-drain!
  [warmup entries ^CompletableFuture fut]
  (try
    (let [runner (bound-fn [] (drain-warm-queue! warmup entries fut))]
      (doto (Thread. ^Runnable runner "mcp-server-warmup")
        (.setDaemon true)
        (.start)))
    (catch Throwable t
      (swap! warmup (fn [state]
                      (cond-> (update state :entries #(into entries %))
                        (identical? (:future state) fut) (assoc :future nil))))
      (.completeExceptionally fut t)
      (throw t)))
  (.copy fut))

(defn register-entries!
  "Registers warm lazy-handler entries on `server`. If warmup has already
   started for this server, immediately triggers/continues background draining."
  [server entries]
  (when (seq entries)
    (when-let [warmup (::mcp/warmup @server)]
      (let [fut (CompletableFuture.)
            entries-vec (vec entries)
            [old new] (swap-vals! warmup
                                  (fn [{:keys [started? future] :as state}]
                                    (let [combined (into (:entries state) entries-vec)]
                                      (if (and started? (nil? future))
                                        (assoc state :entries [] :future fut)
                                        (assoc state :entries combined)))))]
        (when (identical? (:future new) fut)
          (launch-drain! warmup (into (:entries old) entries-vec) fut)))))
  nil)

(defn register!
  "Registers `handler` for per-server background warmup if it is a warm
   `lazy-handler`."
  [server handler]
  (when-let [entry (warm-entry handler)]
    (register-entries! server [entry])))

(defn start-warmup!
  "Marks `server`'s warmup as started and drains any queued warm handlers
   sequentially on a single background daemon thread. Returns nil when no
   handlers are queued and no warmup is running, or a `CompletableFuture`
   that completes with nil once the active warmup finishes."
  [server]
  (when-let [warmup (::mcp/warmup @server)]
    (let [fut (CompletableFuture.)
          [old new] (swap-vals! warmup
                                (fn [{:keys [entries future] :as state}]
                                  (let [state (assoc state :started? true)]
                                    (if (and (seq entries) (nil? future))
                                      (assoc state :entries [] :future fut)
                                      state))))]
      (cond
        (identical? (:future new) fut)
        (launch-drain! warmup (:entries old) fut)

        (:future new)
        (.copy ^CompletableFuture (:future new))

        :else nil))))
