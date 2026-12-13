(ns org.clojars.roklenarcic.mcp-server.serialization.edn
  "EDN serialization using clojure.edn (no extra dependencies)."
  (:require [clojure.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn ^:no-doc write-edn [value]
  (binding [*print-length* nil *print-level* nil
            *print-readably* true *print-dup* false
            *print-meta* false *print-namespace-maps* false]
    (pr-str value)))

(defn serde
  "Creates an EDN Serializer. opts are passed to clojure.edn/read-string
   (e.g. :readers). Serialize only EDN data or tagged values with matching
   readers. Arbitrary JVM objects (including functions) may print as unreadable
   #object forms and will not round-trip. Metadata is not preserved."
  ([] (serde {}))
  ([opts]
   (with-meta
     (reify ser/Serializer
       (serialize [_ o] (write-edn o))
       (deserialize [_ s] (ser/read-value #(edn/read-string (or opts {}) %) s)))
     {::ser/format :edn})))
