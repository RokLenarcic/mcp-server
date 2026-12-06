(ns org.clojars.roklenarcic.mcp-server.server.lazy-warm-fixture)

(defn warm-tool [_exchange arguments]
  (str "warm:" (:msg arguments)))
