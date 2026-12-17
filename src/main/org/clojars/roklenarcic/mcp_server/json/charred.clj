(ns org.clojars.roklenarcic.mcp-server.json.charred
  (:require [charred.api :as json]
            [org.clojars.roklenarcic.mcp-server.json.common :as common])
  (:import (java.io StringWriter)))

(defn serde [charred-options]
  ;; Avoid charred.api/parse-json-fn: without a custom :parser-fn it shares an
  ;; unsynchronized, unbounded CanonicalStrings/CanonicalKeywords table across calls.
  (let [read-opts (merge {:key-fn (common/safe-key-fn)} charred-options)
        write-fn (json/write-json-fn (dissoc charred-options :key-fn))]
    (common/json-serializer
     (fn [o]
       (let [w (StringWriter.)]
         (write-fn w o)
         (.toString w)))
     #(json/read-json % read-opts))))
