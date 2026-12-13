(ns org.clojars.roklenarcic.mcp-server.handler-completions-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.completions :as completions]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as modern-handler]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.server :as server])
  (:import (clojure.lang ExceptionInfo)
           (java.util.concurrent CompletableFuture)))

(deftest completion-invocation-test
  (doseq [modern? [false true]
          fallback? [false true]
          async? [false true]
          input-required? [false true]]
    (testing (str {:modern modern? :fallback fallback? :async async? :input-required input-required?})
      (let [seen (atom nil)
            response (if input-required?
                       (c/input-required nil "state")
                       (c/completion-result ["apple"] :total 1 :has-more? false))
            handler (fn [request params]
                      (reset! seen {:legacy? (legacy/legacy-exchange? request) :params params})
                      (if async? (CompletableFuture/completedFuture response) response))
            context (atom {})
            _ (if fallback?
                (server/set-completion-handler context handler)
                (server/add-completion context (server/completion :prompt "fruit" handler)))
            req-meta (when modern? {::mcp/exchange-fn modern-handler/create-exchange})
            wire-params {:ref {:type "ref/prompt" :name "fruit"}
                         :argument {:name "kind" :value "ap"}
                         :context {:arguments {:color "red"}}}
            result (completions/do-completion
                    context req-meta
                    (assoc wire-params :_meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"}))
            result (if async? @result result)]
        (is (= {:invocation {:legacy? (not modern?) :params wire-params}
                :result (if input-required?
                          (c/internal-error nil (if modern?
                                                  "completion/complete does not support input-required"
                                                  "input-required is only supported under MCP 2026-07-28"))
                          response)}
               {:invocation @seen :result result}))))))

(deftest completion-spec-builder-and-registration-test
  (let [h (fn [_ _] (c/completion-result ["ok"]))]
    (is (= {:prompt {:ref {:type "ref/prompt" :name "code"} :handler h}
            :resource {:ref {:type "ref/resource" :uri "file:///{path}"} :handler h}}
           {:prompt (server/completion :prompt "code" h)
            :resource (server/completion :resource "file:///{path}" h)}))
    (is (thrown? ExceptionInfo (server/completion :other "x" h)))
    (let [ctx (doto (atom {})
                (server/add-completion (server/completion :prompt "code" h)))]
      (is (= {["ref/prompt" "code"] h} (get-in @ctx [::mcp/handlers :completions])))
      (server/remove-completion ctx :prompt "code")
      (is (= {} (get-in @ctx [::mcp/handlers :completions]))))))

(deftest completion-shorthand-and-envelope-test
  (are [input expected] (= expected (completions/completion-result input))
    (c/completion-result ["a"] :_meta {:trace "t"})
    {:completion {:values ["a"] :total 1 :hasMore false} :_meta {:trace "t"}}

    {:values ["a" "b"]}
    {:completion {:values ["a" "b"]}}

    ["a" "b"]
    {:completion {:values ["a" "b"] :total 2 :hasMore false}})

  (is (thrown? ExceptionInfo (completions/completion-result {:foo 1}))))

(deftest completion-resource-ref-test
  (testing "resource refs are routed by :uri to a specific handler"
    (let [seen (atom nil)
          handler (fn [_ params] (reset! seen params) (c/completion-result ["file-a"]))
          context (doto (atom {})
                    (server/add-completion (server/completion :resource "file:///a" handler)))
          params {:ref {:type "ref/resource" :uri "file:///a"}
                  :argument {:name "path" :value "f"}}
          result (completions/do-completion context nil params)]
      (is (= {:invocation params :result (c/completion-result ["file-a"])}
             {:invocation @seen :result result}))))

  (testing "the general handler receives the full wire params map"
    (let [context (doto (atom {})
                    (server/set-completion-handler (fn [_ {:keys [ref]}] (c/completion-result [(:uri ref)]))))]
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
    (let [context (doto (atom {})
                    (server/set-completion-handler (fn [_ _] (c/completion-result []))))]
      (are [params expected] (= (c/invalid-params expected)
                                (completions/do-completion context nil params))
        {:ref "bad" :argument {:name "a" :value ""}} "Param 'ref' must be an object"
        {:ref nil :argument {:name "a" :value ""}} "Param 'ref' must be an object"
        {:ref {:type "ref/prompt" :name "p"} :argument "bad"} "Param 'argument' must be an object"
        {:ref {:type "ref/prompt" :name "p"} :argument nil} "Param 'argument' must be an object"
        {:ref {:type "ref/prompt" :name "p"} :argument {:name "a" :value ""} :context []} "Param 'context' must be an object")))

  (testing "returns Invalid Params (-32602) for unknown target when completions are supported"
    (let [context (doto (atom {})
                    (server/add-completion (server/completion :prompt "known" (fn [_ _] (c/completion-result [])))))]
      (is (= (c/invalid-params "Completion ref/prompt/unknown not found")
             (completions/do-completion context nil
                                        {:ref {:type "ref/prompt" :name "unknown"}
                                         :argument {:name "a" :value ""}}))))))
