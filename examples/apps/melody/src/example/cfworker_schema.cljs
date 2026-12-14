(ns example.cfworker-schema
  "Example adapter for @cfworker/json-schema."
  (:require ["@cfworker/json-schema" :refer [Validator]]
            [org.clojars.roklenarcic.mcp-schema :as schema]))

(defn- ->js [data]
  (clj->js data :keyword-fn #(subs (str %) 1)))

(defn validator
  "Validates tool arguments against the app's draft 2020-12 JSON Schemas."
  []
  (reify schema/SchemaValidator
    (-prepare [_ spec] (Validator. (->js spec) "2020-12"))
    (-validate [_ prepared arguments]
      (let [result (.validate ^js prepared (->js arguments))]
        (when-not (aget result "valid")
          (mapv (fn [issue] (str (aget issue "instanceLocation") ": " (aget issue "error")))
                (array-seq (aget result "errors"))))))))
