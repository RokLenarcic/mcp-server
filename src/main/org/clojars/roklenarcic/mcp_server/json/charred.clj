(ns org.clojars.roklenarcic.mcp-server.json.charred
  (:require [charred.api :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [charred-options]
  (let [read-opts (merge {:key-fn (common/safe-key-fn)} charred-options)
        write-opts (dissoc charred-options :key-fn)]
    (reify ser/Serializer
      (serialize [_ o]
        (json/write-json-str o write-opts))
      (deserialize [_ s]
        (common/read-json #(json/read-json % read-opts) s)))))
