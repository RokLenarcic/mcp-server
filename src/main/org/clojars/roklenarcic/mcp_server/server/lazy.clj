(ns org.clojars.roklenarcic.mcp-server.server.lazy
  "Defer handler initialization until first use or explicit warmup."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.mrtr.validation :as mrtr-validation]
            [org.clojars.roklenarcic.mcp-server.util :as util]))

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
   - `:warm?` — include this handler in explicit `server/warmup!` calls
     (default true). Set to false to resolve only on first invocation.
     Starting a transport never triggers warmup.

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

(defn warmup!
  "Resolves eligible lazy handlers from a snapshot of `server` on the calling
   thread, without invoking them. Skips handlers with `:warm? false`. Logs
   individual failures and continues; a later call or request can retry them.
   Returns nil. For background warmup, submit this call to your executor."
  [server]
  (let [{:keys [handlers dispatch]} @server
        registered (concat (map :handler (mapcat #(vals (get handlers %)) [:tools :prompts :resources]))
                           (vals (:completions handlers))
                           [(:def-completion handlers) (:roots-changed-callback handlers)])]
    ;; Dispatch retains the original resolvers because middleware wraps its handlers.
    (doseq [{:keys [target resolve!]} (concat (keep warm-entry registered) (:warm-handlers dispatch))]
      (try
        (resolve!)
        (catch Exception e
          (log/error e "Failed to warm up handler:" target))))))
