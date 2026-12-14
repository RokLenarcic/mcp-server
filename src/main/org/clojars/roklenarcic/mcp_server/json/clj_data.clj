(ns org.clojars.roklenarcic.mcp-server.json.clj-data
  (:require [clojure.data.json :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.util Collection Map)))

(def ^:private default-key-fn (:key-fn json/default-write-options))
(def ^:private ^Class object-array-class (class (object-array 0)))

(defn- write-key [k]
  (if (qualified-ident? k)
    (subs (str k) (if (keyword? k) 1 0))
    (default-key-fn k)))

(defn- needs-write-value? [v]
  (cond
    (qualified-ident? v) true
    (instance? Map v) false
    (or (instance? Collection v) (.isInstance object-array-class v))
    (reduce (fn [_ x] (if (needs-write-value? x) (reduced true) false)) false v)
    :else false))

(defn- write-value [v]
  (cond
    (qualified-ident? v) (write-key v)
    ;; Maps are handled by :value-fn, which also honors the caller's transform.
    (instance? Map v) v
    (or (instance? Collection v) (.isInstance object-array-class v))
    (if (needs-write-value? v)
      (map write-value v)
      v)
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
        read-options (merge {:key-fn (common/safe-key-fn)} (dissoc options :encode-key-fn))
        parse-fn #(json/read-str % read-options)]
    (reify ser/Serializer
      (serialize [_ o]
        (json/write-str (write-value o) write-options))
      (deserialize [_ s]
        (common/read-json parse-fn s)))))
