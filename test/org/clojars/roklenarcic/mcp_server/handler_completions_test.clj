(ns org.clojars.roklenarcic.mcp-server.handler-completions-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.completions :as completions]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern-handler]
            [org.clojars.roklenarcic.mcp-server.modern :as modern])
  (:import (java.util.concurrent CompletableFuture)))

(deftest completion-invocation-test
  (doseq [modern? [false true]
          fallback? [false true]
          async? [false true]
          input-required? [false true]]
    (testing (str {:modern modern? :fallback fallback? :async async? :input-required input-required?})
      (let [seen (atom nil)
            response (if input-required?
                       (modern/input-required nil "state")
                       (c/completion-resp ["apple"] 1 false))
            handler (fn [request & args]
                      (reset! seen {:legacy? (c/legacy-exchange? request) :args args})
                      (if async? (CompletableFuture/completedFuture response) response))
            context (atom {::mcp/handlers (if fallback?
                                            {:def-completion handler}
                                            {:completions {["ref/prompt" "fruit"] handler}})})
            req-meta (when modern? {::mcp/exchange-fn modern-handler/create-exchange})
            result (completions/do-completion
                    context req-meta
                    {:ref {:type "ref/prompt" :name "fruit"}
                     :argument {:name "kind" :value "ap"}
                     :context {:arguments {:color "red"}}})
            result (if async? @result result)]
        (is (= {:invocation {:legacy? (not modern?)
                             :args (if fallback?
                                     ["ref/prompt" "fruit" "kind" "ap" {:arguments {:color "red"}}]
                                     ["kind" "ap" {:arguments {:color "red"}}])}
                :result (if input-required?
                          (c/internal-error nil (if modern?
                                                  "completion/complete does not support input-required"
                                                  "input-required is only supported under MCP 2026-07-28"))
                          {:completion response})}
               {:invocation @seen :result result}))))))
