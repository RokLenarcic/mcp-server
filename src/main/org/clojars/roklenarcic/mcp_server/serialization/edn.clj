(ns org.clojars.roklenarcic.mcp-server.serialization.edn
  "EDN serialization using clojure.edn (no extra dependencies)."
  (:require [clojure.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]))

(defn serde
  "Creates an EDN Serialization. opts are passed to clojure.edn/read-string
   (e.g. :readers)."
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
