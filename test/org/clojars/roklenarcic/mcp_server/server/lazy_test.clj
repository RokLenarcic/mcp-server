(ns org.clojars.roklenarcic.mcp-server.server.lazy-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
            [org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util.concurrent Executor)))

(defn- unload-ns! [ns-sym]
  (remove-ns ns-sym)
  (dosync (alter @#'clojure.core/*loaded-libs* disj ns-sym)))

(defn- make-test-server
  ([] (make-test-server {}))
  ([extra]
   (server/create-server
    (merge {:server-info (server/server-info "LazyTest" "1.0")
            :serde (charred/serde {})}
           extra))))

(defn- tool-spec [tool-name handler]
  (server/tool tool-name (server/obj-schema nil {} []) handler :description tool-name))

(deftest target-and-opts-validation-test
  (testing "lazy-handler rejects invalid targets eagerly"
    (are [bad-target]
         (thrown-with-msg? clojure.lang.ExceptionInfo #"qualified symbol or a 0-arg factory"
                           (server/lazy-handler bad-target))
      nil
      'unqualified
      :keyword
      "string"
      42
      {}))

  (testing "lazy-handler rejects invalid options eagerly"
    (are [bad-opts]
         (thrown? clojure.lang.ExceptionInfo
                  (server/lazy-handler (fn [] identity) bad-opts))
      :not-a-map
      {:unknown true}
      {:warm? "yes"}
      {:warm? nil})))

(deftest cold-lazy-handler-symbol-test
  (let [ns-sym 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture]
    (unload-ns! ns-sym)
    (let [echo (server/lazy-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/echo-tool {:warm? false})
          async-h (server/lazy-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/async-echo {:warm? false})
          varargs (server/lazy-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/varargs-fn {:warm? false})]
      (is (nil? (find-ns ns-sym)) "namespace is not loaded until first invocation")
      (is (= {:first "cold:hi"
              :loaded? true
              :async "async:yo"
              :arities [[] [1] [1 2] [1 2 3] [1 2 3 4] [1 2 3 4 5] [1 2 3 4 5 6 7]]}
             {:first (echo nil {:msg "hi"})
              :loaded? (some? (find-ns ns-sym))
              :async @(async-h nil {:msg "yo"})
              :arities [(varargs)
                        (varargs 1)
                        (varargs 1 2)
                        (varargs 1 2 3)
                        (varargs 1 2 3 4)
                        (varargs 1 2 3 4 5)
                        (varargs 1 2 3 4 5 6 7)]})))))

(deftest cold-lazy-handler-factory-test
  (let [calls (atom 0)
        h (server/lazy-handler (fn []
                                 (swap! calls inc)
                                 (fn [_ex args] (str "built:" (:x args))))
                               {:warm? false})]
    (is (= {:before 0
            :first "built:1"
            :second "built:2"
            :after 1}
           {:before @calls
            :first (h nil {:x 1})
            :second (h nil {:x 2})
            :after @calls}))))

(deftest resolution-errors-and-retry-test
  (testing "symbol resolution errors"
    (are [sym pattern]
         (thrown-with-msg? clojure.lang.ExceptionInfo pattern
                           ((server/lazy-handler sym {:warm? false}) nil {}))
      'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/does-not-exist #"Could not resolve handler var"
      'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/unbound-var #"unbound"
      'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/not-callable #"not callable"))

  (testing "factory returning non-callable fails without poisoning cache"
    (let [attempt (atom 0)
          h (server/lazy-handler (fn []
                                   (if (= 1 (swap! attempt inc))
                                     nil
                                     (fn [_ex args] (:ok args))))
                                 {:warm? false})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"did not return a callable"
                            (h nil {:ok true})))
      (is (= {:result :recovered :attempts 2}
             {:result (h nil {:ok :recovered})
              :attempts @attempt})))))

(defn- recording-handler [builds id]
  (server/lazy-handler (fn [] (swap! builds conj id) (constantly id))))

(deftest transport-startup-leaves-handlers-cold-test
  (let [events (atom [])
        srv (make-test-server {:executor (reify Executor (execute [_ _] (swap! events conj :submitted)))
                               :tools [(tool-spec "t" (recording-handler events :tool))]})]
    (http/ring-handler srv)
    (ws-ring/ring-handler srv {})
    @((:close! (ws/connect srv {:send-fn (fn [_])} {})))
    (server/start-server-on-streams srv (ByteArrayInputStream. (byte-array 0)) (ByteArrayOutputStream.))
    (server/add-tool srv (tool-spec "late" (recording-handler events :late)))
    (is (= [[] nil #{:tool :late}]
           [@events (server/warmup! srv) (set @events)]))))

(deftest explicit-warmup-test
  (let [builds (atom [])
        record #(recording-handler builds %)
        shared (record :shared)
        cold (server/lazy-handler (fn [] (swap! builds conj :cold) (constantly :ok)) {:warm? false})
        srv (make-test-server
             {:tools [(tool-spec "t" shared) (tool-spec "cold" cold)]
              :prompts [(server/prompt "p" shared) (server/prompt "other" (record :prompt))]
              :resources [(server/resource-spec "test://r" "r" (record :resource))]
              :completions [(server/completion :prompt "p" (record :completion))]
              :default-completion-handler (record :default)
              :dispatch (server/assoc-method (server/make-dispatch) "x/test" (record :dispatch))})
        other (make-test-server {:tools [(tool-spec "t" (record :other-server))]})]
    (legacy/set-roots-changed-callback srv (record :roots))
    (server/warmup! srv)
    (server/warmup! srv)
    (is (= {:shared 1 :prompt 1 :resource 1 :completion 1 :default 1 :dispatch 1 :roots 1}
           (frequencies @builds)))
    (reset! builds [])
    (server/warmup! other)
    (is (= [:ok [:other-server :cold]] [(cold nil {}) @builds]))))

(deftest warmup-is-synchronous-and-retries-failures-test
  (let [ns-sym 'org.clojars.roklenarcic.mcp-server.server.lazy-warm-fixture
        _ (unload-ns! ns-sym)
        attempts (atom [])
        flaky (server/lazy-handler (fn []
                                     (when (= 1 (count (swap! attempts conj (Thread/currentThread))))
                                       (throw (ex-info "boom" {})))
                                     (constantly :recovered)))
        warm (server/lazy-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-warm-fixture/warm-tool)
        srv (make-test-server {:tools [(tool-spec "flaky" flaky) (tool-spec "warm" warm)]})]
    (log-test/with-log
      (server/warmup! srv)
      (is (= {:attempts [(Thread/currentThread)] :loaded? true :errors ["boom"]}
             {:attempts @attempts :loaded? (some? (find-ns ns-sym))
              :errors (for [{:keys [level throwable]} (log-test/the-log) :when (= :error level)]
                        (ex-message throwable))})))
    (server/warmup! srv)
    (is (= [:recovered "warm:ok" 2] [(flaky nil {}) (warm nil {:msg "ok"}) (count @attempts)]))))

(deftest warmup-uses-one-registration-snapshot-test
  (let [srv (make-test-server)
        builds (atom [])
        record #(recording-handler builds %)]
    (server/add-tool srv (tool-spec "removed" (record :removed)))
    (server/remove-tool srv "removed")
    (server/add-tool srv (tool-spec "parent"
                                    (server/lazy-handler
                                     (fn []
                                       (swap! builds conj :parent)
                                       (server/add-prompt srv (server/prompt "child" (record :child)))
                                       identity))))
    (server/warmup! srv)
    (is (= [[:parent] nil [:parent :child]]
           [@builds (server/warmup! srv) @builds]))))

(deftest dispatch-warmup-follows-method-and-era-test
  (let [builds (atom [])
        record #(recording-handler builds %)
        dispatch (-> (server/make-dispatch)
                     (server/assoc-method "x/first" (record :overwritten))
                     (server/assoc-notification "x/first" identity :legacy)
                     (server/assoc-method "x/first" identity :modern)
                     (server/assoc-notification "x/second" (record :legacy))
                     (server/assoc-method "x/second" (record :modern) :modern)
                     (rpc/with-middleware [(fn [handler] (fn [& args] (apply handler args)))]))
        srv (make-test-server {:dispatch (server/assoc-method dispatch "x/old" (record :old))})]
    (server/configure! srv {:dispatch dispatch})
    (server/warmup! srv)
    (is (= {:legacy 1 :modern 1} (frequencies @builds)))))

(deftest lazy-handler-warmup-and-concurrent-call-resolve-once-test
  (let [started (promise)
        release (promise)
        builds (atom 0)
        h (server/lazy-handler (fn []
                                 (deliver started true)
                                 (deref release 5000 nil)
                                 (swap! builds inc)
                                 (fn [_ex args] (str "val:" (:v args)))))
        srv (make-test-server {:tools [(tool-spec "concurrent" h)]})
        warmup (future (server/warmup! srv))]
    (try
      (is (true? (deref started 5000 false)))
      (let [caller (future (h nil {:v 99}))]
        (deliver release true)
        (is (= [nil "val:99" 1]
               [(deref warmup 5000 ::timeout) (deref caller 5000 ::timeout) @builds])))
      (finally
        (deliver release true)))))
