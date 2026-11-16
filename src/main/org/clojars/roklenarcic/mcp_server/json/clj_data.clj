(ns org.clojars.roklenarcic.mcp-server.json.clj-data
  (:require [clojure.data.json :as json]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [options]
  (reify ser/Serialization
    (serialize [this o] (rpc/json-serialize this o))
    (deserialize [this s] (rpc/json-deserialize this s))
    rpc/JSONSerialization
    (json-serialize [this o]
      (json/write-str o options))
    (json-deserialize [this s]
      (try
        (json/read-str s (merge {:key-fn keyword} options))
        (catch Exception e
          (log/debug "JSON Parse error" (ex-message e))
          e)))))
