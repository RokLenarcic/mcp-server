(ns org.clojars.roklenarcic.mcp-server.serialization.edn
  "EDN serialization using clojure.edn (no extra dependencies)."
  (:require [clojure.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn ^:no-doc write-edn [value]
  (binding [*print-length* nil *print-level* nil
            *print-readably* true *print-dup* false
            *print-meta* false *print-namespace-maps* false]
    (pr-str value)))

(defn ^:no-doc reader-serde [read-fn opts]
  (when-not (or (nil? opts) (map? opts))
    (throw (ex-info "EDN reader options must be a map or nil" {:opts opts})))
  (let [parse (partial read-fn (or opts {}))]
    (with-meta
      (reify ser/Serializer
        (serialize [_ o] (write-edn o))
        (deserialize [_ s] (ser/read-value parse s)))
      {::ser/format :edn})))

(defn serde
  "Creates an EDN Serializer. Pass nil or a map of clojure.edn/read-string
   options (e.g. :readers). Serialize only EDN data or tagged values with matching
   readers. Arbitrary JVM objects (including functions) may print as unreadable
   #object forms and will not round-trip. Metadata is not preserved."
  ([] (serde {}))
  ([opts] (reader-serde edn/read-string opts)))
