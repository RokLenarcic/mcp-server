(ns ^:no-doc org.clojars.roklenarcic.mcp-server.mrtr.validation
  "Check handler composition without loading the MRTR runtime or resolving lazy targets."
  (:require [org.clojars.roklenarcic.mcp-server.mrtr :as-alias mrtr]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as-alias lazy]))

(defn- handler-meta [handler]
  (meta (if (var? handler) @handler handler)))

(defn check-entry! [f]
  (when-let [{:keys [target]} (::lazy/entry (handler-meta f))]
    (throw (ex-info "Place mrtr/handler inside the lazy-handler target namespace or factory so retries load the continuations"
                    {:target target}))))

(defn check-handler!
  ([handler] (check-handler! handler nil))
  ([handler kind]
   (when-let [owner (::mrtr/unwrapped (handler-meta handler))]
     (throw (ex-info (if (= :completion kind)
                       (str "Cannot register " owner ": completion/complete does not support input-required; use a plain function")
                       (str "Wrap " owner " with mrtr/handler before registration"))
                     {:type ::mrtr/unwrapped :function owner})))))
