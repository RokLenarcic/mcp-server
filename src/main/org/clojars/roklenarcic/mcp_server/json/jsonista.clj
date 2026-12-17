(ns org.clojars.roklenarcic.mcp-server.json.jsonista
  (:require [jsonista.core :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]))

(defn serde [object-mapper-opts]
  (let [om (json/object-mapper (merge {:encode-key-fn true, :decode-key-fn (common/safe-key-fn)}
                                      object-mapper-opts))]
    (common/json-serializer
     #(json/write-value-as-string % om)
     #(json/read-value % om))))
