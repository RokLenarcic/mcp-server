(ns org.clojars.roklenarcic.mcp-server.server.lazy-test
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [are deftest is testing use-fixtures]]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
            [org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io BufferedReader PipedInputStream PipedOutputStream)
           (java.util.concurrent CompletableFuture CountDownLatch TimeUnit)))

(defn- drain-and-wait! []
  (when-let [^CompletableFuture fut (server/warm-up!)]
    (.get fut 5 TimeUnit/SECONDS)))

(use-fixtures :each
  (fn [f]
    (drain-and-wait!)
    (try
      (f)
      (finally
        (drain-and-wait!)))))

(defn- unload-ns! [ns-sym]
  (remove-ns ns-sym)
  (dosync (alter @#'clojure.core/*loaded-libs* disj ns-sym)))

(deftest target-validation-test
  (testing "cold-handler and warm-handler reject invalid targets eagerly"
    (are [ctor bad-target]
         (thrown-with-msg? clojure.lang.ExceptionInfo #"qualified symbol or a 0-arg factory"
                           (ctor bad-target))
      server/cold-handler nil
      server/cold-handler 'unqualified
      server/cold-handler :keyword
      server/cold-handler "string"
      server/cold-handler 42
      server/cold-handler {}
      server/warm-handler nil
      server/warm-handler 'unqualified
      server/warm-handler :keyword
      server/warm-handler "string"
      server/warm-handler 42
      server/warm-handler {})))

(deftest cold-handler-symbol-test
  (let [ns-sym 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture]
    (unload-ns! ns-sym)
    (let [echo (server/cold-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/echo-tool)
          async-h (server/cold-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/async-echo)
          varargs (server/cold-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/varargs-fn)]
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

(deftest cold-handler-factory-test
  (let [calls (atom 0)
        h (server/cold-handler (fn []
                                 (swap! calls inc)
                                 (fn [_ex args] (str "built:" (:x args)))))]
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
                           ((server/cold-handler sym) nil {}))
      'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/does-not-exist #"Could not resolve handler var"
      'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/unbound-var #"unbound"
      'org.clojars.roklenarcic.mcp-server.server.lazy-cold-fixture/not-callable #"not callable"))

  (testing "factory returning non-callable fails without poisoning cache"
    (let [attempt (atom 0)
          h (server/cold-handler (fn []
                                   (if (= 1 (swap! attempt inc))
                                     nil
                                     (fn [_ex args] (:ok args)))))]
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
          h1 (server/warm-handler (fn []
                                    (reset! thread-info {:name (.getName (Thread/currentThread))
                                                         :daemon? (.isDaemon (Thread/currentThread))})
                                    (swap! order conj :h1)
                                    (fn [_ _] :r1)))
          h-bad (server/warm-handler (fn []
                                       (swap! order conj :bad)
                                       (throw (ex-info "boom" {}))))
          h2 (server/warm-handler 'org.clojars.roklenarcic.mcp-server.server.lazy-warm-fixture/warm-tool)
          h3 (server/warm-handler (fn []
                                    (swap! order conj :h3)
                                    (fn [_ _] :r3)))]
      (is (= {:order-before [] :ns-before nil}
             {:order-before @order :ns-before (find-ns ns-sym)}))
      (log-test/with-log
        (let [^CompletableFuture fut (server/warm-up!)]
          (is (instance? CompletableFuture fut))
          (.get fut 5 TimeUnit/SECONDS)
          (is (nil? (server/warm-up!)) "second warm-up! is a no-op once drained")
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

(deftest warm-up-drains-transitive-registrations-test
  (let [builds (atom [])
        register! (fn register! [step next-steps]
                    (server/warm-handler
                     (fn []
                       (swap! builds conj [step (Thread/currentThread)])
                       (when-let [[next-step & more] (seq next-steps)]
                         (register! next-step more))
                       (constantly step))))]
    (register! :parent [:child :grandchild])
    (register! :sibling nil)
    (.get ^CompletableFuture (server/warm-up!) 5 TimeUnit/SECONDS)
    (let [[[_ worker]] @builds]
      (is (= {:builds [[:parent worker] [:sibling worker] [:child worker] [:grandchild worker]]
              :remaining nil}
             {:builds @builds
              :remaining (server/warm-up!)})))))

(deftest concurrent-warm-up-waits-for-the-active-drain-test
  (let [registered (CountDownLatch. 1)
        release (CountDownLatch. 1)
        builds (atom [])]
    (server/warm-handler
     (fn []
       (swap! builds conj (Thread/currentThread))
       (server/warm-handler (fn []
                              (swap! builds conj (Thread/currentThread))
                              (constantly :child)))
       (.countDown registered)
       (.await release 5 TimeUnit/SECONDS)
       (constantly :parent)))
    (let [^CompletableFuture first-run (server/warm-up!)]
      (try
        (is (.await registered 5 TimeUnit/SECONDS))
        (let [^CompletableFuture concurrent-run (server/warm-up!)
              worker (first @builds)]
          (.cancel first-run false)
          (.countDown release)
          (is (= [nil [worker worker]]
                 [(.get concurrent-run 5 TimeUnit/SECONDS) @builds])))
        (finally
          (.countDown release))))))

(deftest warm-handler-concurrent-call-resolves-once-test
  (let [started (CountDownLatch. 1)
        release (CountDownLatch. 1)
        builds (atom 0)
        h (server/warm-handler (fn []
                                 (.countDown started)
                                 (.await release 5 TimeUnit/SECONDS)
                                 (swap! builds inc)
                                 (fn [_ex args] (str "val:" (:v args)))))
        ^CompletableFuture warm-fut (server/warm-up!)]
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

(deftest stdio-transport-drains-warm-queue-without-blocking-init-test
  (let [warm-started (CountDownLatch. 1)
        warm-release (CountDownLatch. 1)
        warm-builds (atom 0)
        cold-builds (atom 0)
        warm-fn (server/warm-handler (fn []
                                       (.countDown warm-started)
                                       (.await warm-release 5 TimeUnit/SECONDS)
                                       (swap! warm-builds inc)
                                       (fn [_ex {:keys [msg]}] (str "warm:" msg))))
        cold-fn (server/cold-handler (fn []
                                       (swap! cold-builds inc)
                                       (fn [_ex {:keys [msg]}] (str "cold:" msg))))
        session (-> (server/create-server (server/server-info "LazyTest" "1.0" nil)
                                          (charred/serde {})
                                          {})
                    (server/add-tool (server/tool "warm_tool" (server/obj-schema nil {} []) warm-fn :description "Warm"))
                    (server/add-tool (server/tool "cold_tool" (server/obj-schema nil {} []) cold-fn :description "Cold")))
        is-pipe (PipedInputStream.)
        os-in (PipedOutputStream. is-pipe)
        os-out (PipedOutputStream.)
        is-out (PipedInputStream. os-out)
        stdin (io/writer os-in)
        ^BufferedReader stdout (io/reader is-out)
        server-fut (future (try (server/start-server-on-streams session is-pipe os-out {})
                                (finally (.close os-out))))
        srv {:server session :stdin stdin :stdout stdout}]
    (try
      ;; initialize + tools/list must respond while warm-release is still blocked
      (test-in/initialize srv)
      (test-in/print-req stdin "tools/list" {})
      (let [list-resp (json/read-json (.readLine stdout))]
        (is (.await warm-started 5 TimeUnit/SECONDS) "stdio startup triggered warmup")
        (is (= {:tools ["cold_tool" "warm_tool"]
                :cold-builds-before-call 0
                :queue-drained? true}
               {:tools (mapv #(get % "name") (get-in list-resp ["result" "tools"]))
                :cold-builds-before-call @cold-builds
                :queue-drained? (nil? (server/warm-up!))}))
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

(deftest other-transports-drain-warm-queue-test
  (let [session (server/create-server (server/server-info "Test" "1.0" nil)
                                      (charred/serde {})
                                      {})]
    (testing "invalid http/ring-handler does not drain warm queue"
      (let [ran (CountDownLatch. 1)]
        (server/warm-handler (fn [] (.countDown ran) (fn [_ _] :ok)))
        (is (thrown? clojure.lang.ExceptionInfo
                     (http/ring-handler session {:legacy-sessions nil})))
        (is (= 1 (.getCount ran)))
        (http/ring-handler session)
        (is (.await ran 5 TimeUnit/SECONDS))
        (is (nil? (server/warm-up!)))))

    (testing "websocket.ring/ring-handler drains warm queue"
      (let [ran (CountDownLatch. 1)]
        (server/warm-handler (fn [] (.countDown ran) (fn [_ _] :ok)))
        (ws-ring/ring-handler session {})
        (is (.await ran 5 TimeUnit/SECONDS))
        (is (nil? (server/warm-up!)))))

    (testing "standalone websocket/connect drains warm queue"
      (let [ran (CountDownLatch. 1)]
        (server/warm-handler (fn [] (.countDown ran) (fn [_ _] :ok)))
        (let [conn (ws/connect session {:send-fn (fn [_])} {})]
          (try
            (is (.await ran 5 TimeUnit/SECONDS))
            (is (nil? (server/warm-up!)))
            (finally
              ((:close! conn)))))))))
