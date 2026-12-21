(ns org.clojars.roklenarcic.mcp-server.json.clj-data
  (:require [clojure.data.json :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]))

(def ^:private default-key-fn (:key-fn json/default-write-options))

(defn- write-key [k]
  (if (qualified-ident? k)
    (subs (str k) (if (keyword? k) 1 0))
    (default-key-fn k)))

(defn serde
  "Creates a data.json serializer. :key-fn decodes keys; :encode-key-fn encodes them.
   By default, qualified keys retain their namespaces, but data.json writes keyword
   and symbol values as unqualified names. :value-fn applies only on write."
  [options]
  (let [opts (dissoc options :encode-key-fn :value-fn)
        write-options (cond-> (assoc opts :key-fn (or (:encode-key-fn options) write-key))
                        (some? (:value-fn options)) (assoc :value-fn (:value-fn options)))
        read-options (merge {:key-fn (common/safe-key-fn)} opts)]
    (common/json-serializer
     #(json/write-str % write-options)
     #(json/read-str % read-options))))
