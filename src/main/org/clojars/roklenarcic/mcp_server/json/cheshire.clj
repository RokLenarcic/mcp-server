(ns org.clojars.roklenarcic.mcp-server.json.cheshire
  (:require [cheshire.core :as json]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde
  "Creates a Serialization backed by Cheshire. options are passed to
   cheshire.core/generate-string only: parse-string-strict takes no options, so
   simple identifier keys are parsed as keywords and other keys remain strings."
  [options]
  (let [key-fn (common/safe-key-fn)]
    (reify ser/Serialization
      (serialize [this o] (rpc/json-serialize this o))
      (deserialize [this s] (rpc/json-deserialize this s))
      rpc/JSONSerialization
      (json-serialize [this o]
        (json/generate-string o options))
      (json-deserialize [this s]
        (common/read-json #(json/parse-string-strict % key-fn) s)))))
