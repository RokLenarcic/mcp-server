(ns org.clojars.roklenarcic.mcp-server.json.cheshire
  (:require [cheshire.core :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde
  "Creates a Serializer backed by Cheshire. options are passed to
   cheshire.core/generate-string only: parse-string-strict takes no options, so
   simple identifier keys are parsed as keywords and other keys remain strings."
  [options]
  (let [key-fn (common/safe-key-fn)
        parse-fn #(json/parse-string-strict % key-fn)]
    (reify ser/Serializer
      (serialize [_ o]
        (json/generate-string o options))
      (deserialize [_ s]
        (common/read-json parse-fn s)))))
