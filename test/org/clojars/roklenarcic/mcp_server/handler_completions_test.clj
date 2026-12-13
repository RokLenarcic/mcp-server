(ns org.clojars.roklenarcic.mcp-server.handler-completions-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.completions :as completions]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern-handler]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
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
                       (c/completion-result ["apple"] :total 1 :has-more? false))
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
                          response)}
               {:invocation @seen :result result}))))))

(deftest completion-shorthand-and-envelope-test
  (are [input expected] (= expected (completions/completion-result input))
    (c/completion-result ["a"] :_meta {:trace "t"})
    {:completion {:values ["a"] :total 1 :hasMore false} :_meta {:trace "t"}}

    {:values ["a" "b"]}
    {:completion {:values ["a" "b"]}}

    ["a" "b"]
    {:completion {:values ["a" "b"] :total 2 :hasMore false}})

  (is (thrown? clojure.lang.ExceptionInfo (completions/completion-result {:foo 1}))))

(deftest completion-resource-ref-test
  (testing "resource refs are routed by :uri to a specific handler"
    (let [seen (atom nil)
          handler (fn [_ _ _ _] (reset! seen :specific) (c/completion-result ["file-a"]))
          context (atom {::mcp/handlers {:completions {["ref/resource" "file:///a"] handler}}})
          result (completions/do-completion context nil
                                            {:ref {:type "ref/resource" :uri "file:///a"}
                                             :argument {:name "path" :value "f"}})]
      (is (= {:invocation :specific :result (c/completion-result ["file-a"])}
             {:invocation @seen :result result}))))

  (testing "the general handler receives the resource uri as its target"
    (let [context (atom {::mcp/handlers {:def-completion (fn [_ _ target _ _ _] (c/completion-result [target]))}})]
      (is (= (c/completion-result ["file:///a"])
             (completions/do-completion context nil
                                        {:ref {:type "ref/resource" :uri "file:///a"}
                                         :argument {:name "path" :value "f"}}))))))

(deftest completion-errors-and-validation-test
  (testing "returns method not found (-32601) when no completion handlers are configured"
    (are [handlers] (= (c/->JSONRPCError parse/METHOD_NOT_FOUND "Method 'completion/complete' not found." nil)
                       (completions/do-completion (atom {::mcp/handlers handlers}) nil
                                                  {:ref {:type "ref/prompt" :name "p"}
                                                   :argument {:name "a" :value ""}}))
      {}
      {:completions {}}))

  (testing "rejects non-map ref, argument, or context with Invalid Params (-32602)"
    (let [context (atom {::mcp/handlers {:def-completion (fn [_ _ _ _ _ _] (c/completion-result []))}})]
      (are [params expected] (= (c/invalid-params expected)
                                (completions/do-completion context nil params))
        {:ref "bad" :argument {:name "a" :value ""}} "Param 'ref' must be an object"
        {:ref nil :argument {:name "a" :value ""}} "Param 'ref' must be an object"
        {:ref {:type "ref/prompt" :name "p"} :argument "bad"} "Param 'argument' must be an object"
        {:ref {:type "ref/prompt" :name "p"} :argument nil} "Param 'argument' must be an object"
        {:ref {:type "ref/prompt" :name "p"} :argument {:name "a" :value ""} :context []} "Param 'context' must be an object")))

  (testing "returns Invalid Params (-32602) for unknown target when completions are supported"
    (let [context (atom {::mcp/handlers {:completions {["ref/prompt" "known"] (fn [_ _ _ _] (c/completion-result []))}}})]
      (is (= (c/invalid-params "Completion ref/prompt/unknown not found")
             (completions/do-completion context nil
                                        {:ref {:type "ref/prompt" :name "unknown"}
                                         :argument {:name "a" :value ""}}))))))
