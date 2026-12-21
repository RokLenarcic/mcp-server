(ns org.clojars.roklenarcic.mcp-server.server.lazy
  "Lazy handler wrapper (`lazy-handler`) for deferring namespace loading and
   handler initialization past MCP server startup, with per-server background
   warmup when a transport starts.

   Handlers wrapped with `(lazy-handler target)` (default `{:warm? true}`)
   resolve on a single background daemon thread scoped to the server they are
   registered on once its transport starts, or immediately on first invocation
   if called sooner. Pass `{:warm? false}` to resolve only on first invocation."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.mrtr.validation :as mrtr-validation]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util.concurrent CompletableFuture)))

(defn- validate-target!
  [target]
  (when-not (or (qualified-symbol? target) (fn? target))
    (throw (ex-info "Lazy handler target must be a qualified symbol or a 0-arg factory function"
                    {:target target}))))

(defn- validate-opts!
  [opts]
  (util/check-unknown-keys! opts #{:warm?} "lazy-handler" true)
  (util/check-boolean! :warm? (get opts :warm? true)))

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
    (fn resolve! [kind]
      (or @cached
          (locking lock
            (or @cached
                (let [handler (resolve-target target)]
                  (mrtr-validation/check-handler! handler kind)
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

(defn- handler-for-kind [{:keys [resolve!] :as entry} kind]
  (let [resolve-handler! #(resolve! kind)]
    (with-meta (wrap-resolver resolve-handler!)
      {::entry (assoc entry :resolve-handler! resolve-handler!)})))

(defn for-completion
  "Use completion-specific validation without changing the resolver or cache
   shared with other registrations of the same lazy handler."
  [handler]
  (if-let [entry (::entry (meta handler))]
    (handler-for-kind entry :completion)
    handler))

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
     (handler-for-kind {:target target :resolve! resolve! :warm? warm?} nil))))

(defn warm-entry
  "Returns `{:target ... :resolve! ...}` if `handler` is a lazy handler with
   `:warm? true`, or nil otherwise."
  [handler]
  (when-let [{:keys [warm? target resolve-handler!]} (::entry (meta handler))]
    (when warm?
      {:target target :resolve! resolve-handler!})))

(defn assoc-method
  "Replace warmup only for the eras being overwritten. A method registered
   for both eras still has just one warmup entry."
  [entries method eras handler]
  (let [keep-entry (fn [entry]
                     (if (= method (:method entry))
                       (let [remaining (reduce disj (:eras entry) eras)]
                         (when (seq remaining) (assoc entry :eras remaining)))
                       entry))
        retained (into [] (keep keep-entry) entries)]
    (if-let [entry (warm-entry handler)]
      (conj retained (assoc entry :method method :eras (set eras)))
      retained)))

(defn make-warmup
  "Creates a per-server warmup state atom."
  []
  (atom {:started? false :entries {} :next-order 0 :future nil}))

(defn- take-warm-batch!
  [warmup]
  ;; Release ownership (:future nil) in the same swap that observes an empty queue.
  (let [[{:keys [entries]}] (swap-vals! warmup
                                        (fn [{:keys [entries] :as state}]
                                          (if (seq entries)
                                            (assoc state :entries {})
                                            (assoc state :future nil))))]
    (sort-by :order (vals entries))))

(defn- warm-handler! [{:keys [target resolve!]}]
  (try
    (resolve!)
    (catch Exception t
      (log/error t "Failed to warm up handler:" target))))

(defn- warm-registration! [server {:keys [path source entries]}]
  ;; A registration can change while an earlier factory in this batch runs.
  (doseq [entry entries :while (identical? source (get-in @server path))]
    (warm-handler! entry)))

(defn- drain-warm-queue!
  [{:keys [warmup] :as server} ^CompletableFuture fut]
  (try
    (let [start-ns (System/nanoTime)]
      (loop []
        (when-let [batch (seq (take-warm-batch! warmup))]
          (run! #(warm-registration! server %) batch)
          (recur)))
      (log/debugf "Finished warmup in %.1f ms" (/ (- (System/nanoTime) start-ns) 1e6)))
    (finally
      (swap! warmup (fn [state]
                      (if (identical? (:future state) fut)
                        (assoc state :future nil)
                        state)))
      (.complete fut nil))))

(defn- launch-drain!
  [{:keys [warmup] :as server} ^CompletableFuture fut]
  (try
    (let [runner (bound-fn [] (drain-warm-queue! server fut))]
      (doto (Thread. ^Runnable runner "mcp-server-warmup")
        (.setDaemon true)
        (.start)))
    (catch Throwable t
      (swap! warmup assoc :future nil)
      (.completeExceptionally fut t)
      (throw t)))
  (.copy fut))

(defn- try-start-drain!
  [server prepare-state return-existing?]
  (when-let [warmup (:warmup server)]
    (let [fut (CompletableFuture.)
          new (swap! warmup
                     (fn [state]
                       (let [{:keys [started? entries future] :as s} (prepare-state state)]
                         (if (and started? (seq entries) (nil? future))
                           (assoc s :future fut)
                           s))))]
      (cond
        (identical? (:future new) fut)
        (launch-drain! server fut)

        (and return-existing? (:future new))
        (.copy ^CompletableFuture (:future new))))))

(defn sync-registration!
  "Reconcile a handler slot with the current definition, even when concurrent
   registrations finish out of order. Dispatch supplies a group of entries."
  ([server path]
   (sync-registration! server path #(when-let [entry (warm-entry %)] [entry])))
  ([server path entries-fn]
   (try-start-drain!
    server
    (fn [{:keys [next-order] :as state}]
      (let [source (get-in @server path)
            entries (entries-fn source)]
        (if (seq entries)
          (-> state
              (assoc-in [:entries path] {:path path :source source :entries entries :order next-order})
              (update :next-order inc))
          (update state :entries dissoc path))))
    false)
   nil))

(defn start-warmup!
  "Marks `server`'s warmup as started and drains any queued warm handlers
   sequentially on a single background daemon thread. Returns nil when no
   handlers are queued and no warmup is running, or a `CompletableFuture`
   that completes with nil once the active warmup finishes."
  [server]
  (try-start-drain! server #(assoc % :started? true) true))
