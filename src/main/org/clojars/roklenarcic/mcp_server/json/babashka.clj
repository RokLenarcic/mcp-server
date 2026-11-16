(ns org.clojars.roklenarcic.mcp-server.json.babashka
  (:require [babashka.json :as json]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [opts]
  (reify ser/Serialization
    (serialize [this o] (rpc/json-serialize this o))
    (deserialize [this s] (rpc/json-deserialize this s))
    rpc/JSONSerialization
    (json-serialize [this o]
      (json/write-str o opts))
    (json-deserialize [this s]
      (try
        (json/read-str s (merge {:key-fn keyword} opts))
        (catch Exception e
          (log/debug "JSON Parse error" (ex-message e))
          e)))))
