(ns org.clojars.roklenarcic.mcp-server.json.jsonista
  (:require [clojure.tools.logging :as log]
            [jsonista.core :as json]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [object-mapper-opts]
  (let [om (json/object-mapper (merge {:encode-key-fn true, :decode-key-fn true}
                                      object-mapper-opts))]
    (reify ser/Serialization
      (serialize [this o] (rpc/json-serialize this o))
      (deserialize [this s] (rpc/json-deserialize this s))
      rpc/JSONSerialization
      (json-serialize [this o]
        (json/write-value-as-string o om))
      (json-deserialize [this s]
        (try
          (json/read-value s om)
          (catch Exception e
            (log/debug "JSON Parse error" (ex-message e))
            e))))))
