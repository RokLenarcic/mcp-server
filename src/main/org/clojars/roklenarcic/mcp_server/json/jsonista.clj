(ns org.clojars.roklenarcic.mcp-server.json.jsonista
  (:require [jsonista.core :as json]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [object-mapper-opts]
  (let [om (json/object-mapper (merge {:encode-key-fn true, :decode-key-fn (common/safe-key-fn)}
                                      object-mapper-opts))]
    (reify ser/Serialization
      (serialize [this o] (rpc/json-serialize this o))
      (deserialize [this s] (rpc/json-deserialize this s))
      rpc/JSONSerialization
      (json-serialize [this o]
        (json/write-value-as-string o om))
      (json-deserialize [this s]
        (common/read-json #(json/read-value % om) s)))))
