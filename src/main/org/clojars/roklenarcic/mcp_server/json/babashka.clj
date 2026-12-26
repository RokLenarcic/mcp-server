(ns org.clojars.roklenarcic.mcp-server.json.babashka
  (:require [babashka.json :as json]
            [clojure.set :as set]))

(defn serde
  "Uses the native adapter for babashka.json's selected provider. :key-fn
   decodes keys; :encode-key-fn encodes them where supported. Other options
   are provider-specific."
  [opts]
  ;; Resolve only the installed provider, and build its mapper/writer once.
  (let [provider (json/get-provider)
        [adapter options]
        (case provider
          org.clojure/data.json ['org.clojars.roklenarcic.mcp-server.json.clj-data/serde opts]
          com.cnuernber/charred ['org.clojars.roklenarcic.mcp-server.json.charred/serde opts]
          metosin/jsonista ['org.clojars.roklenarcic.mcp-server.json.jsonista/serde
                            (set/rename-keys opts {:key-fn :decode-key-fn})]
          cheshire/cheshire ['org.clojars.roklenarcic.mcp-server.json.cheshire/serde
                             (-> opts
                                 (set/rename-keys {:key-fn :decode-key-fn})
                                 (set/rename-keys {:encode-key-fn :key-fn}))]
          (throw (ex-info (str "Unsupported babashka.json provider: " provider)
                          {:provider provider})))]
    ((requiring-resolve adapter) options)))
