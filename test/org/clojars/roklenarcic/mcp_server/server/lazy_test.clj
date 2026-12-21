(ns org.clojars.roklenarcic.mcp-server.server.lazy-test
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
            [org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io BufferedReader PipedInputStream PipedOutputStream)
           (java.util.concurrent CompletableFuture CountDownLatch TimeUnit)))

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

(deftest warm-up-order-daemon-and-error-isolation-test
  (let [ns-sym 'org.clojars.roklenarcic.mcp-server.server.lazy-warm-fixture]
    (unload-ns! ns-sym)
    (let [order (atom [])
          thread-info (atom nil)
          h1 (server/lazy-handler (fn []
                                    (reset! thread-info {:name (.getName (Thread/currentThread))
                                                         :daemon? (.isDaemon (Thread/currentThread))})
                                    (swap! order conj :h1)
                                    (fn [_ _] :r1)))
          h-bad (server/lazy-handler (fn []
                                       (swap! order conj :bad)
                                       (throw (ex-info "boom" {}))))
          h2 (server/lazy-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-warm-fixture/warm-tool)
          h3 (server/lazy-handler (fn []
                                    (swap! order conj :h3)
                                    (fn [_ _] :r3)))
          srv (make-test-server {:tools [(tool-spec "t1" h1)
                                         (tool-spec "tbad" h-bad)
                                         (tool-spec "t2" h2)
                                         (tool-spec "t3" h3)]})]
      (is (= {:order-before [] :ns-before nil}
             {:order-before @order :ns-before (find-ns ns-sym)}))
      (log-test/with-log
        (let [^CompletableFuture fut (lazy/start-warmup! srv)]
          (is (instance? CompletableFuture fut))
          (.get fut 5 TimeUnit/SECONDS)
          (is (nil? (lazy/start-warmup! srv)) "second start-warmup! is a no-op once drained")
          (is (= {:order [:h1 :bad :h3]
                  :thread {:name "mcp-server-warmup" :daemon? true}
                  :ns-loaded? true
                  :results [:r1 "warm:ok" :r3]
                  :error-messages ["boom"]}
                 {:order @order
                  :thread @thread-info
                  :ns-loaded? (some? (find-ns ns-sym))
                  :results [(h1 nil {}) (h2 nil {:msg "ok"}) (h3 nil {})]
                  :error-messages (into []
                                        (keep (fn [{:keys [level throwable]}]
                                                (when (= :error level)
                                                  (ex-message throwable))))
                                        (log-test/the-log))}))))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                            (h-bad nil {}))))))

(deftest per-server-isolation-and-post-start-registration-test
  (testing "starting one server only warms its own registered lazy handlers"
    (let [a-ran (CountDownLatch. 1)
          b-builds (atom 0)
          srv-a (make-test-server {:tools [(tool-spec "a" (server/lazy-handler
                                                           (fn [] (.countDown a-ran) (fn [_ _] :a))))]})
          srv-b (make-test-server {:tools [(tool-spec "b" (server/lazy-handler
                                                           (fn [] (swap! b-builds inc) (fn [_ _] :b))))]})]
      (http/ring-handler srv-a)
      (is (.await a-ran 5 TimeUnit/SECONDS))
      (is (= 0 @b-builds) "server B's handler is untouched when server A starts")
      (.get ^CompletableFuture (lazy/start-warmup! srv-b) 5 TimeUnit/SECONDS)
      (is (= 1 @b-builds))))

  (testing "registering a warm handler on an already-started server warms it automatically"
    (let [srv (make-test-server)
          late-ran (CountDownLatch. 1)]
      (http/ring-handler srv)
      (server/add-tool srv (tool-spec "late" (server/lazy-handler
                                              (fn [] (.countDown late-ran) (fn [_ _] :late)))))
      (is (.await late-ran 5 TimeUnit/SECONDS)))))

(defn- recording-handler [builds id]
  (server/lazy-handler (fn [] (swap! builds conj id) (constantly id))))

(deftest removed-and-replaced-registrations-test
  (let [builds (atom [])
        record #(recording-handler builds %)
        srv (make-test-server
             {:tools [(tool-spec "t" (record :tool))]
              :prompts [(server/prompt "p" (record :prompt))]
              :resources [(server/resource-spec "test://r" "r" (record :resource))]
              :completions [(server/completion :prompt "p" (record :completion))]
              :default-completion-handler (record :default)
              :dispatch (server/assoc-method (server/make-dispatch) "x/old" (record :dispatch))})]
    (legacy/set-roots-changed-callback srv (record :roots))
    (server/remove-tool srv "t")
    (server/add-prompt srv (server/prompt "p" (constantly nil)))
    (server/remove-resource srv "test://r")
    (server/remove-completion srv :prompt "p")
    (server/set-completion-handler srv nil)
    (legacy/set-roots-changed-callback srv nil)
    (server/configure! srv {:dispatch nil})
    (is (nil? (lazy/start-warmup! srv)))
    (is (empty? @builds))))

(deftest warmup-follows-live-registrations-test
  (let [builds (atom [])
        record #(recording-handler builds %)
        shared (record :shared)
        srv (make-test-server)]
    (server/add-tool srv (tool-spec "first" (server/lazy-handler
                                             (fn []
                                               (server/remove-tool srv "removed")
                                               (server/add-prompt srv (server/prompt "p" (record :replacement)))
                                               identity))))
    (server/add-tool srv (tool-spec "removed" (record :removed)))
    (server/add-prompt srv (server/prompt "p" (record :replaced)))
    (server/add-tool srv (tool-spec "shared" shared))
    (server/add-prompt srv (server/prompt "shared" shared))
    (server/remove-tool srv "shared")
    (.get ^CompletableFuture (lazy/start-warmup! srv) 5 TimeUnit/SECONDS)
    (is (= [:shared :replacement] @builds))))

(deftest dispatch-warmup-follows-method-and-era-test
  (let [builds (atom [])
        record #(recording-handler builds %)
        dispatch (-> (server/make-dispatch)
                     (server/assoc-method "x/first" (record :overwritten))
                     (server/assoc-notification "x/first" identity :legacy)
                     (server/assoc-method "x/first" identity :modern)
                     (server/assoc-notification "x/second" (record :legacy))
                     (server/assoc-method "x/second" (record :modern) :modern))
        srv (make-test-server {:dispatch (server/assoc-method dispatch "x/old" (record :old))})]
    (server/configure! srv {:dispatch dispatch})
    (.get ^CompletableFuture (lazy/start-warmup! srv) 5 TimeUnit/SECONDS)
    (is (= [:legacy :modern] @builds))))

(deftest warm-up-drains-transitive-registrations-test
  (let [srv (make-test-server)
        builds (atom [])
        register! (fn register! [step next-steps]
                    (server/add-tool
                     srv
                     (tool-spec (name step)
                                (server/lazy-handler
                                 (fn []
                                   (swap! builds conj [step (Thread/currentThread)])
                                   (when-let [[next-step & more] (seq next-steps)]
                                     (register! next-step more))
                                   (constantly step))))))]
    (register! :parent [:child :grandchild])
    (register! :sibling nil)
    (.get ^CompletableFuture (lazy/start-warmup! srv) 5 TimeUnit/SECONDS)
    (let [[[_ worker]] @builds]
      (is (= {:builds [[:parent worker] [:sibling worker] [:child worker] [:grandchild worker]]
              :remaining nil}
             {:builds @builds
              :remaining (lazy/start-warmup! srv)})))))

(deftest concurrent-warm-up-waits-for-the-active-drain-test
  (let [srv (make-test-server)
        registered (CountDownLatch. 1)
        release (CountDownLatch. 1)
        builds (atom [])]
    (server/add-tool
     srv
     (tool-spec "parent"
                (server/lazy-handler
                 (fn []
                   (swap! builds conj (Thread/currentThread))
                   (server/add-tool
                    srv
                    (tool-spec "child"
                               (server/lazy-handler
                                (fn []
                                  (swap! builds conj (Thread/currentThread))
                                  (constantly :child)))))
                   (.countDown registered)
                   (.await release 5 TimeUnit/SECONDS)
                   (constantly :parent)))))
    (let [^CompletableFuture first-run (lazy/start-warmup! srv)]
      (try
        (is (.await registered 5 TimeUnit/SECONDS))
        (let [^CompletableFuture concurrent-run (lazy/start-warmup! srv)
              worker (first @builds)]
          (.cancel first-run false)
          (.countDown release)
          (is (= [nil [worker worker]]
                 [(.get concurrent-run 5 TimeUnit/SECONDS) @builds])))
        (finally
          (.countDown release))))))

(deftest lazy-handler-warmup-and-concurrent-call-resolve-once-test
  (let [started (CountDownLatch. 1)
        release (CountDownLatch. 1)
        builds (atom 0)
        h (server/lazy-handler (fn []
                                 (.countDown started)
                                 (.await release 5 TimeUnit/SECONDS)
                                 (swap! builds inc)
                                 (fn [_ex args] (str "val:" (:v args)))))
        srv (make-test-server {:tools [(tool-spec "concurrent" h)]})
        ^CompletableFuture warm-fut (lazy/start-warmup! srv)]
    (try
      (is (.await started 5 TimeUnit/SECONDS))
      (let [caller (CompletableFuture/supplyAsync (reify java.util.function.Supplier
                                                    (get [_] (h nil {:v 99}))))]
        (.countDown release)
        (.get warm-fut 5 TimeUnit/SECONDS)
        (is (= {:result "val:99" :builds 1}
               {:result (.get caller 5 TimeUnit/SECONDS)
                :builds @builds})))
      (finally
        (.countDown release)))))

(deftest assoc-method-lazy-handler-warms-with-server-test
  (let [ran (CountDownLatch. 1)
        dispatch (server/assoc-method
                  (server/make-dispatch)
                  "x/lazy"
                  (server/lazy-handler (fn [] (.countDown ran) (fn [_ _ _] {:ok true}))))
        srv (make-test-server {:dispatch dispatch})]
    (is (= 1 (.getCount ran)))
    (http/ring-handler srv)
    (is (.await ran 5 TimeUnit/SECONDS))))

(deftest stdio-transport-drains-warm-queue-without-blocking-init-test
  (let [warm-started (CountDownLatch. 1)
        warm-release (CountDownLatch. 1)
        warm-builds (atom 0)
        cold-builds (atom 0)
        warm-fn (server/lazy-handler (fn []
                                       (.countDown warm-started)
                                       (.await warm-release 5 TimeUnit/SECONDS)
                                       (swap! warm-builds inc)
                                       (fn [_ex {:keys [msg]}] (str "warm:" msg))))
        cold-fn (server/lazy-handler (fn []
                                       (swap! cold-builds inc)
                                       (fn [_ex {:keys [msg]}] (str "cold:" msg)))
                                     {:warm? false})
        session (make-test-server {:tools [(tool-spec "warm_tool" warm-fn)
                                           (tool-spec "cold_tool" cold-fn)]})
        is-pipe (PipedInputStream.)
        os-in (PipedOutputStream. is-pipe)
        os-out (PipedOutputStream.)
        is-out (PipedInputStream. os-out)
        stdin (io/writer os-in)
        ^BufferedReader stdout (io/reader is-out)
        server-fut (future (try (server/start-server-on-streams session is-pipe os-out)
                                (finally (.close os-out))))
        srv {:server session :stdin stdin :stdout stdout}]
    (try
      ;; initialize + tools/list must respond while warm-release is still blocked
      (test-in/initialize srv)
      (test-in/print-req stdin "tools/list" {})
      (let [list-resp (json/read-json (.readLine stdout))]
        (is (.await warm-started 5 TimeUnit/SECONDS) "stdio startup triggered warmup")
        (is (= {:tools ["cold_tool" "warm_tool"]
                :cold-builds-before-call 0}
               {:tools (mapv #(get % "name") (get-in list-resp ["result" "tools"]))
                :cold-builds-before-call @cold-builds}))
        (.countDown warm-release)
        (test-in/print-req stdin "tools/call" {:name "warm_tool" :arguments {:msg "a"}})
        (test-in/print-req stdin "tools/call" {:name "cold_tool" :arguments {:msg "b"}})
        (let [r1 (json/read-json (.readLine stdout))
              r2 (json/read-json (.readLine stdout))]
          (is (match? {:warm-resp {"result" {"content" [{"text" "warm:a"}]}}
                       :cold-resp {"result" {"content" [{"text" "cold:b"}]}}
                       :counts {:warm 1 :cold 1}}
                      {:warm-resp r1
                       :cold-resp r2
                       :counts {:warm @warm-builds :cold @cold-builds}}))))
      (finally
        (.countDown warm-release)
        (.close stdin)
        (deref server-fut 5000 nil)))))

(defn- assert-warm-queue-drained [session ^CountDownLatch ran]
  (is (.await ran 5 TimeUnit/SECONDS) "the transport triggered warmup")
  ;; The handler signals before the worker finishes draining the queue.
  (when-let [^CompletableFuture warmup (lazy/start-warmup! session)]
    (.get warmup 5 TimeUnit/SECONDS))
  (is (nil? (lazy/start-warmup! session))))

(deftest other-transports-drain-warm-queue-test
  (testing "invalid http/ring-handler does not drain warm queue"
    (let [ran (CountDownLatch. 1)
          session (make-test-server {:tools [(tool-spec "t" (server/lazy-handler
                                                             (fn [] (.countDown ran) (fn [_ _] :ok))))]})]
      (is (thrown? clojure.lang.ExceptionInfo
                   (http/ring-handler session {:legacy-sessions nil})))
      (is (= 1 (.getCount ran)))
      (http/ring-handler session)
      (assert-warm-queue-drained session ran)))

  (testing "websocket.ring/ring-handler drains warm queue"
    (let [ran (CountDownLatch. 1)
          session (make-test-server {:tools [(tool-spec "t" (server/lazy-handler
                                                             (fn [] (.countDown ran) (fn [_ _] :ok))))]})]
      (ws-ring/ring-handler session {})
      (assert-warm-queue-drained session ran)))

  (testing "standalone websocket/connect drains warm queue"
    (let [ran (CountDownLatch. 1)
          session (make-test-server {:tools [(tool-spec "t" (server/lazy-handler
                                                             (fn [] (.countDown ran) (fn [_ _] :ok))))]})
          conn (ws/connect session {:send-fn (fn [_])} {})]
      (try
        (assert-warm-queue-drained session ran)
        (finally
          ((:close! conn)))))))
