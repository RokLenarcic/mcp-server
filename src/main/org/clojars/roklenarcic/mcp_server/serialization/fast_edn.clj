(ns org.clojars.roklenarcic.mcp-server.serialization.fast-edn
  "EDN serialization using io.github.tonsky/fast-edn for reading (optional
   dependency, add it to your project to use this namespace)."
  (:require [fast-edn.core :as fast-edn]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]))

(defn serde
  "Creates an EDN Serializer that reads with fast-edn. Pass nil or a map of
   fast-edn.core/read-string options (e.g. :readers). Serialize only EDN data or tagged
   values with matching readers. Keywords and symbols must print as a single
   readable identifier. Arbitrary JVM objects (including functions)
   may print as unreadable #object forms and will not round-trip. Metadata is
   not preserved."
  ([] (serde {}))
  ([opts] (edn/reader-serde fast-edn/read-string opts)))
