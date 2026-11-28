(ns example.cfworker-schema
  "Example adapter for @cfworker/json-schema."
  (:require ["@cfworker/json-schema" :refer [Validator]]
            [org.clojars.roklenarcic.mcp-apps.schema :as schema]))

(defn- ->js [data]
  (clj->js data :keyword-fn #(subs (str %) 1)))

(defn validator
  "Validates tool arguments against the app's draft 2020-12 JSON Schemas."
  []
  (let [for-schema (memoize (fn [spec] (Validator. (->js spec) "2020-12")))]
    (reify schema/SchemaValidator
      (-validate [_ spec arguments]
        (let [^js validator (for-schema spec)
              result (.validate validator (->js arguments))]
          (when-not (aget result "valid")
            (mapv (fn [issue] (str (aget issue "instanceLocation") ": " (aget issue "error")))
                  (array-seq (aget result "errors")))))))))
