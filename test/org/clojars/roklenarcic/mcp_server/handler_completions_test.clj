(ns org.clojars.roklenarcic.mcp-server.handler-completions-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.completions :as completions]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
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
            context (test-in/test-server)
            _ (if fallback?
                (server/set-completion-handler context handler)
                (server/add-completion context (server/completion :prompt "fruit" handler)))
            target (if modern? context (runtime/new-session context {}))
            wire-params {:ref {:type "ref/prompt" :name "fruit"}
                         :argument {:name "kind" :value "ap"}
                         :context {:arguments {:color "red"}}}
            result (completions/do-completion
                    (request/create target)
                    (cond-> wire-params modern? (assoc :_meta (test-in/modern-meta))))
            result (if async? @result result)]
        (is (= {:invocation {:legacy? (not modern?) :params wire-params}
                :result (if input-required?
                          (c/internal-error (if modern?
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
    (let [ctx (doto (test-in/test-server)
                (server/add-completion (server/completion :prompt "code" h)))]
      (is (= {["ref/prompt" "code"] h} (get-in @ctx [:handlers :completions])))
      (server/remove-completion ctx :prompt "code")
      (is (= {} (get-in @ctx [:handlers :completions]))))))

(deftest remove-missing-completion-is-a-no-op-test
  (let [ctx (test-in/test-server)
        changes (atom [])]
    (add-watch (:definition ctx) ::changes
               (fn [_ _ _ new] (swap! changes conj (get-in new [:handlers :completions]))))
    (server/remove-completion ctx :prompt "code")
    (server/add-completion ctx (server/completion :prompt "code" identity))
    (server/remove-completion ctx :resource "code")
    (server/remove-completion ctx :prompt "code")
    (server/remove-completion ctx :prompt "code")
    (is (= [{["ref/prompt" "code"] identity} {}] @changes))))

(deftest completion-shorthand-and-envelope-test
  (are [input expected] (= expected (completions/completion-result input))
    (c/completion-result ["a"] :_meta {:trace "t"})
    {:completion {:values ["a"] :total 1 :hasMore false} :_meta {:trace "t"}}

    {:completion {:values ["a" "b"]}}
    {:completion {:values ["a" "b"]}}

    {:completion {:values ["a"] :hasMore false} :_meta nil}
    {:completion {:values ["a"] :hasMore false}}

    ["a" "b"]
    {:completion {:values ["a" "b"] :total 2 :hasMore false}})

  (are [invalid] (thrown? ExceptionInfo (completions/completion-result invalid))
    {:foo 1}
    {:values ["a" "b"]}
    {:completion nil}
    {:completion {}}
    {:completion {:values "one"}}
    {:completion {:values ["a" nil]}}
    {:completion {:values [1]}}
    {:completion {:values [] :total -1}}
    {:completion {:values [] :hasMore "yes"}}
    {:completion {:values []} :_meta false}
    ["a" false]))

(deftest completion-page-limit-test
  (let [page (mapv str (range 100))
        more (conj page "100")
        lazy-more #(concat more (lazy-seq (throw (AssertionError. "Read past the page probe"))))]
    (are [result expected] (= expected (completions/completion-result result))
      {:completion {:values page}}
      {:completion {:values page}}

      {:completion {:values (lazy-more)}}
      {:completion {:values page :hasMore true}}

      (lazy-more)
      {:completion {:values page :hasMore true}}

      {:completion {:values more :total 120} :_meta {:trace "t"}}
      {:completion {:values page :total 120 :hasMore true} :_meta {:trace "t"}}

      more
      {:completion {:values page :total 101 :hasMore true}})))

(deftest completion-resource-ref-test
  (let [seen (atom [])
        handler (fn [value] (fn [_ params] (swap! seen conj params) (c/completion-result [value])))
        context (doto (test-in/test-server)
                  (server/add-completion (server/completion :resource "file:///a" (handler "file-a")))
                  (server/set-completion-handler (handler "fallback")))
        params (fn [uri] {:ref {:type "ref/resource" :uri uri} :argument {:name "path" :value "f"}})]
    (are [uri expected] (= (c/completion-result [expected])
                           (completions/do-completion (request/create context) (params uri)))
      "file:///a" "file-a"
      "file:///b" "fallback")
    (is (= [(params "file:///a") (params "file:///b")] @seen))))

(deftest completion-errors-and-validation-test
  (let [params {:ref {:type "ref/prompt" :name "p"} :argument {:name "a" :value ""}}]
    (testing "returns method not found (-32601) when no completion handlers are configured"
      (are [handlers] (= (c/->JSONRPCError parse/METHOD_NOT_FOUND "Method 'completion/complete' not found." nil)
                         (completions/do-completion (request/create (atom {:handlers handlers})) params))
        {}
        {:completions {}}))

    (testing "invalid fields never reach a specific or fallback handler"
      (let [handler (fn [_ _] (throw (AssertionError. "Unexpected completion invocation")))
            context (doto (test-in/test-server)
                      (server/add-completion (server/completion :prompt "p" handler))
                      (server/set-completion-handler handler))
            invoke #(completions/do-completion (request/create context) (merge params %))]
        (are [override expected] (= (c/invalid-params expected) (invoke override))
          {:ref "bad"} "Param 'ref' must be an object"
          {:ref nil} "Param 'ref' must be an object"
          {:argument "bad"} "Param 'argument' must be an object"
          {:argument nil} "Param 'argument' must be an object"
          {:context []} "Param 'context' must be an object")
        (are [override] (= parse/INVALID_PARAMS (:code (invoke override)))
          {:ref {}}
          {:ref {:type "ref/unknown" :name "p"}}
          {:ref {:type "ref/prompt"}}
          {:ref {:type "ref/prompt" :name 123}}
          {:ref {:type "ref/resource" :name "p"}}
          {:ref {:type "ref/resource" :uri []}}
          {:argument {:value ""}}
          {:argument {:name 123 :value ""}}
          {:argument {:name "a"}}
          {:argument {:name "a" :value []}})
        (are [arguments] (= parse/INVALID_PARAMS (:code (invoke {:context {:arguments arguments}})))
          nil [] false {:name 1} {"x" nil} {:a "ok" :b false})))

    (testing "returns Invalid Params (-32602) for unknown target when completions are supported"
      (let [context (doto (test-in/test-server)
                      (server/add-completion (server/completion :prompt "known" (fn [_ _] (c/completion-result [])))))]
        (is (= (c/invalid-params "Completion ref/prompt/unknown not found")
               (completions/do-completion (request/create context) (assoc-in params [:ref :name] "unknown"))))))))
