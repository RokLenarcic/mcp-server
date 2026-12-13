(ns org.clojars.roklenarcic.mcp-server.json.clj-data
  (:require [clojure.data.json :as json]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.util Map Collection)))

(defn- write-key [k]
  (if (qualified-ident? k)
    (subs (str k) (if (keyword? k) 1 0))
    ((:key-fn json/default-write-options) k)))

(defn- write-value [v]
  (cond
    (qualified-ident? v) (write-key v)
    ;; Maps are handled by :value-fn, which also honors the caller's transform.
    (instance? Map v) v
    (or (instance? Collection v) (and (some? v) (.isArray (class v)))) (map write-value v)
    :else v))

(defn serde
  "Creates a data.json serializer. :key-fn decodes keys; :encode-key-fn encodes them."
  [options]
  (let [value-fn (get options :value-fn (:value-fn json/default-write-options))
        write-options (-> (dissoc options :encode-key-fn)
                          (assoc :key-fn (get options :encode-key-fn write-key)
                                 :value-fn (fn preserve-namespaces [k v]
                                             (let [value (value-fn k v)]
                                               (if (= value-fn value)
                                                 preserve-namespaces
                                                 (write-value value))))))
        read-options (merge {:key-fn (common/safe-key-fn)} (dissoc options :encode-key-fn))]
    (reify ser/Serialization
      (serialize [this o] (rpc/json-serialize this o))
      (deserialize [this s] (rpc/json-deserialize this s))
      rpc/JSONSerialization
      (json-serialize [this o]
        (json/write-str (write-value o) write-options))
      (json-deserialize [this s]
        (common/read-json #(json/read-str % read-options) s)))))
