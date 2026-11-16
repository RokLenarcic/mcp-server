(ns org.clojars.roklenarcic.mcp-server.serialization.fast-edn
  "EDN serialization using io.github.tonsky/fast-edn for reading (optional
   dependency, add it to your project to use this namespace)."
  (:require [fast-edn.core :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde
  "Creates an EDN Serialization that reads with fast-edn. opts are passed to
   fast-edn.core/read-string (e.g. :readers)."
  ([] (serde {}))
  ([opts]
   (reify ser/Serialization
     (serialize [_ o]
       (binding [*print-length* nil *print-level* nil
                 *print-readably* true *print-dup* false
                 *print-meta* false *print-namespace-maps* false]
         (pr-str o)))
     (deserialize [_ s]
       (try (edn/read-string opts s)
            (catch Exception e e))))))
