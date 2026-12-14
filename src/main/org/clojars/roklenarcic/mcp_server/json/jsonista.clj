(ns org.clojars.roklenarcic.mcp-server.json.jsonista
  (:require [jsonista.core :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [object-mapper-opts]
  (let [om (json/object-mapper (merge {:encode-key-fn true, :decode-key-fn (common/safe-key-fn)}
                                      object-mapper-opts))
        parse-fn #(json/read-value % om)]
    (reify ser/Serializer
      (serialize [_ o]
        (json/write-value-as-string o om))
      (deserialize [_ s]
        (common/read-json parse-fn s)))))
