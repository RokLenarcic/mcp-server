(ns org.clojars.roklenarcic.mcp-server.json.babashka
  (:require [babashka.json :as json]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde [opts]
  ;; Our data.json adapter preserves namespaces and supports encoding options.
  (if (= 'org.clojure/data.json (json/get-provider))
    ((requiring-resolve 'org.clojars.roklenarcic.mcp-server.json.clj-data/serde) opts)
    (let [read-opts (merge {:key-fn (common/safe-key-fn)} opts)
          write-opts (dissoc opts :key-fn)]
      (reify ser/Serialization
        (serialize [this o] (rpc/json-serialize this o))
        (deserialize [this s] (rpc/json-deserialize this s))
        rpc/JSONSerialization
        (json-serialize [_ o] (json/write-str o write-opts))
        (json-deserialize [_ s]
          (common/read-json (fn [text]
                              (let [value (json/read-str text read-opts)]
                                ;; The Cheshire provider lazily parses top-level arrays.
                                (if (seq? value) (vec value) value)))
                            s))))))
