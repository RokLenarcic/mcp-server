(ns ^:no-doc org.clojars.roklenarcic.mcp-spec-validation
  "Checks shared by spec builders and registration entry points.")

(defn- identifier! [label spec k]
  (let [value (get spec k)]
    (when-not (and (string? value) (seq value))
      (throw (ex-info (str label " must have a non-empty string " k)
                      {:field k :value value})))
    value))

(defn- handler! [label spec]
  (when-not (ifn? (:handler spec))
    (throw (ex-info (str label " must have a callable :handler")
                    {:field :handler :value (:handler spec)})))
  spec)

(defn tool! [spec]
  (identifier! "Tool" spec :name)
  (handler! "Tool" spec))

(defn prompt! [spec]
  (identifier! "Prompt" spec :name)
  (handler! "Prompt" spec))

(defn resource! [spec]
  (identifier! "Resource" spec :uri)
  (identifier! "Resource" spec :name)
  (handler! "Resource" spec))

(defn resource-template! [spec]
  (identifier! "Resource template" spec :name)
  (identifier! "Resource template" spec :uriTemplate)
  spec)

(defn completion-key! [{:keys [ref] :as spec}]
  (let [type (:type ref)
        k (case type
            "ref/prompt" :name
            "ref/resource" :uri
            (throw (ex-info "Completion spec :ref must have :type \"ref/prompt\" or \"ref/resource\""
                            {:spec spec})))
        target (identifier! "Completion spec :ref" ref k)]
    (handler! "Completion spec" spec)
    [type target]))
