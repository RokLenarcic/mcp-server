(ns org.clojars.roklenarcic.mcp-server.json.cheshire
  (:require [cheshire.core :as json]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [options]
  (reify ser/Serialization
    (serialize [this o] (rpc/json-serialize this o))
    (deserialize [this s] (rpc/json-deserialize this s))
    rpc/JSONSerialization
    (json-serialize [this o]
      (json/generate-string o options))
    (json-deserialize [this s]
      (try
        (json/parse-string s keyword)
        (catch Exception e
          (log/debug "JSON Parse error" (ex-message e))
          e)))))
