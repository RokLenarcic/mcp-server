(ns org.clojars.roklenarcic.mcp-server.json.cheshire
  (:require [cheshire.core :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common]))

(defn serde
  "Creates a Serializer backed by Cheshire. :decode-key-fn overrides the
   default safe key decoder. All other options, including :key-fn for writing,
   are passed to cheshire.core/generate-string."
  [options]
  (let [key-fn (if (contains? options :decode-key-fn)
                 (:decode-key-fn options)
                 (common/safe-key-fn))
        write-opts (dissoc options :decode-key-fn)]
    (common/json-serializer
     #(json/generate-string % write-opts)
     #(json/parse-string-strict % key-fn))))
