(ns org.clojars.roklenarcic.mcp-server.serialization.fast-edn
  "EDN serialization using io.github.tonsky/fast-edn for reading (optional
   dependency, add it to your project to use this namespace)."
  (:require [fast-edn.core :as fast-edn]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]))

(defn serde
  "Creates an EDN Serializer that reads with fast-edn. opts are passed to
   fast-edn.core/read-string (e.g. :readers). Serialize only EDN data or tagged
   values with matching readers. Arbitrary JVM objects (including functions)
   may print as unreadable #object forms and will not round-trip. Metadata is
   not preserved."
  ([] (serde {}))
  ([opts]
   (with-meta
     (reify ser/Serializer
       (serialize [_ o] (edn/write-edn o))
       (deserialize [_ s] (ser/read-value #(fast-edn/read-string opts %) s)))
     {::ser/format :edn})))
