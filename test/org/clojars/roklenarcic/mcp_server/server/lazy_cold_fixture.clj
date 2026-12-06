(ns org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture
  (:import (java.util.concurrent CompletableFuture)))

(declare unbound-var)

(def not-callable 42)

(defn echo-tool [_exchange arguments]
  (str "cold:" (:msg arguments)))

(defn async-echo [_exchange arguments]
  (CompletableFuture/completedFuture (str "async:" (:msg arguments))))

(defn varargs-fn [& args]
  (vec args))
