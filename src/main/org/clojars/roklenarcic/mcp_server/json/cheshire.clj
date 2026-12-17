(ns org.clojars.roklenarcic.mcp-server.json.cheshire
  (:require [cheshire.core :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]))

(defn serde
  "Creates a Serializer backed by Cheshire. options are passed to
   cheshire.core/generate-string only: parse-string-strict takes no options, so
   simple identifier keys are parsed as keywords and other keys remain strings."
  [options]
  (let [key-fn (common/safe-key-fn)]
    (common/json-serializer
     #(json/generate-string % options)
     #(json/parse-string-strict % key-fn))))
