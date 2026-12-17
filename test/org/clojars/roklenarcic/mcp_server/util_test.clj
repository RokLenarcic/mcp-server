(ns org.clojars.roklenarcic.mcp-server.util-test
  (:require [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util.concurrent CompletableFuture CountDownLatch ExecutionException)))

(deftest get-key-test
  (testing "the exact key is tried first, then the alternate form"
    (are [m k expected] (= expected (util/get-key m k))
      {"city" "Paris"} "city" "Paris"
      {:city "Paris"} "city" "Paris"
      {"city" "Paris"} :city "Paris"
      {:city "Paris"} :city "Paris"
      {"city" "Rome" :city "Paris"} "city" "Rome"
      {"city" "Rome" :city "Paris"} :city "Paris"))

  (testing "the alternate form retains the namespace"
    (are [m k] (= "2026-07-28" (util/get-key m k))
      {:io.modelcontextprotocol/protocolVersion "2026-07-28"} "io.modelcontextprotocol/protocolVersion"
      {"io.modelcontextprotocol/protocolVersion" "2026-07-28"} :io.modelcontextprotocol/protocolVersion))

  (testing "present false and nil values are returned"
    (are [m k expected] (= expected (util/get-key m k))
      {:dryRun false} "dryRun" false
      {"dryRun" false} :dryRun false
      {"x" false :x "fallback"} "x" false
      {"x" "fallback" :x false} :x false
      {"x" nil :x "fallback"} "x" nil
      {"x" "fallback" :x nil} :x nil))

  (testing "non-maps have no keys"
    (are [m] (nil? (util/get-key m "city"))
      nil
      ["Paris"]
      "Paris")))

(defn- failed-future [msg]
  (doto (CompletableFuture.) (.completeExceptionally (RuntimeException. msg))))

(deftest future-callback-bindings-test
  (let [pending (CompletableFuture.)
        result (binding [*print-length* 10]
                 (util/papply pending (fn [_] (throw (ex-info "failed" {:length *print-length*})))))
        recovered (binding [*print-length* 20]
                    (util/pcatch result (fn [e] [(:length (ex-data (ex-cause e))) *print-length*])))]
    (binding [*print-length* 30]
      (.complete pending nil)
      (is (= [[10 20] 30] [@recovered *print-length*])))))

(deftest papply-pcatch-errors-and-edge-cases-test
  (testing "sync/async edge cases and type preservation"
    (let [async-nil (util/papply (CompletableFuture/completedFuture nil) identity)
          async-catch (util/pcatch (CompletableFuture/completedFuture "no error") (fn [_] "caught"))]
      (is (= {:papply-nil nil
              :papply-async-nil [true nil]
              :pcatch-nil nil
              :pcatch-nil-handler "value"
              :pcatch-ok-fut [true "no error"]
              :sync-not-fut [false false]}
             {:papply-nil (util/papply nil identity)
              :papply-async-nil [(instance? CompletableFuture async-nil) @async-nil]
              :pcatch-nil (util/pcatch nil (fn [_] "caught"))
              :pcatch-nil-handler (util/pcatch "value" nil)
              :pcatch-ok-fut [(instance? CompletableFuture async-catch) @async-catch]
              :sync-not-fut [(instance? CompletableFuture (util/papply "immediate" identity))
                             (instance? CompletableFuture (util/pcatch "immediate" (fn [_] "err")))]}))))

  (testing "sync exceptions propagate directly"
    (are [f] (thrown? RuntimeException (f))
      #(util/papply 5 (fn [_] (throw (RuntimeException. "Function error"))))
      #(util/papply "value" nil)
      #(util/pcatch (throw (RuntimeException. "Test error")) (fn [_] "caught"))))

  (testing "async failures produce failed CompletableFutures"
    (are [res] (and (instance? CompletableFuture res)
                    (try @res false (catch ExecutionException _ true)))
      (util/papply (failed-future "Test error") identity)
      (util/papply (CompletableFuture/completedFuture 10) (fn [_] (throw (RuntimeException. "Transform error"))))
      (util/pcatch (failed-future "Original error") (fn [_] (throw (RuntimeException. "Handler error")))))))

(deftest future-composition-test
  (let [happy (-> (CompletableFuture/completedFuture 5)
                  (util/papply #(* % 2))
                  (util/papply #(+ % 3))
                  (util/pcatch (constantly "error")))
        recovered (-> (CompletableFuture/completedFuture 5)
                      (util/papply #(* % 2))
                      (util/papply (fn [_] (throw (RuntimeException. "Chain error"))))
                      (util/papply #(+ % 3))
                      (util/pcatch (constantly "recovered")))
        multi-catch (-> (CompletableFuture/completedFuture 10)
                        (util/pcatch (constantly "first catch"))
                        (util/papply #(if (string? %) (throw (RuntimeException. %)) (* % 2)))
                        (util/pcatch (constantly "second catch")))
        complex (-> (CompletableFuture/completedFuture {:items []})
                    (util/papply #(assoc % :items [1 2 3]))
                    (util/papply #(update % :items (partial mapv (partial * 2))))
                    (util/papply #(assoc % :sum (reduce + (:items %)))))]
    (is (= {:happy [true 13]
            :recovered [true "recovered"]
            :multi-catch [true 20]
            :complex [true {:items [2 4 6] :sum 12}]
            :sync-complex {:numbers [2 3 4] :text "hello"}}
           {:happy [(instance? CompletableFuture happy) @happy]
            :recovered [(instance? CompletableFuture recovered) @recovered]
            :multi-catch [(instance? CompletableFuture multi-catch) @multi-catch]
            :complex [(instance? CompletableFuture complex) @complex]
            :sync-complex (util/papply {:numbers [1 2 3] :text "hello"}
                                       #(update % :numbers (partial mapv inc)))}))))

(deftest long-composition-test
  (let [steps (range 1000)
        apply-steps (fn [initial] (reduce (fn [acc _] (util/papply acc inc)) initial steps))
        async-result (apply-steps (CompletableFuture/completedFuture 0))
        uncaught (reduce (fn [acc _] (util/pcatch acc (constantly 0))) 42 steps)]
    (is (= [1000 true 1000 42]
           [(apply-steps 0) (instance? CompletableFuture async-result) @async-result uncaught]))))

(deftest concurrent-operations-test
  (let [sync-futs (mapv (fn [i] (future (util/papply i #(* % %)))) (range 10))
        mixed-futs (mapv (fn [i]
                           (future
                             (-> (CompletableFuture/completedFuture i)
                                 (util/papply #(* % 2))
                                 (util/pcatch (constantly -1))
                                 (util/papply #(+ % 10)))))
                         (range 5))]
    (is (= {:sync [0 1 4 9 16 25 36 49 64 81]
            :mixed [10 12 14 16 18]}
           {:sync (mapv deref sync-futs)
            :mixed (mapv #(deref (deref %)) mixed-futs)}))))

(deftest papply-pcatch-arities-test
  (let [collect (fn [& xs] (vec xs))
        catch-collect (fn [^Throwable ex & xs]
                        (into [(.getMessage ex)] xs))]
    (testing "papply fixed and variadic arities"
      (are [extra expected]
           (let [sync-res (apply util/papply :v collect extra)
                 async-res (apply util/papply (CompletableFuture/completedFuture :v) collect extra)]
             (= {:sync expected :async-fut? true :async expected}
                {:sync sync-res :async-fut? (instance? CompletableFuture async-res) :async @async-res}))
        []            [:v]
        [1]           [:v 1]
        [1 2]         [:v 1 2]
        [1 2 3]       [:v 1 2 3]
        [1 2 3 4]     [:v 1 2 3 4]
        [1 2 3 4 5]   [:v 1 2 3 4 5]))

    (testing "pcatch fixed and variadic arities"
      (are [extra expected]
           (let [failed (doto (CompletableFuture.) (.completeExceptionally (RuntimeException. "boom")))
                 sync-res (apply util/pcatch :ok catch-collect extra)
                 ok-fut (apply util/pcatch (CompletableFuture/completedFuture :ok) catch-collect extra)
                 err-fut (apply util/pcatch failed catch-collect extra)]
             (= {:sync :ok :ok-fut :ok :err-fut? true :err expected}
                {:sync sync-res
                 :ok-fut @ok-fut
                 :err-fut? (instance? CompletableFuture err-fut)
                 :err @err-fut}))
        []            ["boom"]
        [1]           ["boom" 1]
        [1 2]         ["boom" 1 2]
        [1 2 3]       ["boom" 1 2 3]
        [1 2 3 4]     ["boom" 1 2 3 4]
        [1 2 3 4 5]   ["boom" 1 2 3 4 5]))))

(deftest once-fn-and-fn-once-test
  (testing "runs at most once across arities and returns nil thereafter"
    (are [args expected]
         (let [calls (atom 0)
               f (util/once-fn (fn [& xs] (swap! calls inc) (vec xs)))]
           (= {:first expected :second nil :calls 1}
              {:first (apply f args)
               :second (apply f args)
               :calls @calls}))
      [] []
      [1] [1]
      [1 2] [1 2]
      [1 2 3] [1 2 3]
      [1 2 3 4 5] [1 2 3 4 5]))

  (testing "fn-once supports multi-arity, recur, and consumes on throw"
    (let [calls (atom 0)
          multi (util/fn-once
                 ([] (swap! calls inc) :zero)
                 ([n]
                  (swap! calls inc)
                  (if (pos? n)
                    (recur (dec n))
                    :done)))
          boom (util/fn-once [] (throw (ex-info "boom" {})))]
      (is (= {:multi-first :done
              :multi-second nil
              :recur-calls 3
              :boom-first :threw
              :boom-second nil}
             {:multi-first (multi 2)
              :multi-second (multi)
              :recur-calls @calls
              :boom-first (try (boom) (catch clojure.lang.ExceptionInfo _ :threw))
              :boom-second (boom)}))))

  (testing "concurrent invocations execute body exactly once"
    (let [calls (atom 0)
          start (CountDownLatch. 1)
          f (util/fn-once [i] (swap! calls inc) i)
          futs (mapv (fn [i] (future (.await start) (f i))) (range 16))]
      (.countDown start)
      (let [results (mapv deref futs)]
        (is (= {:calls 1 :non-nil-results 1}
               {:calls @calls :non-nil-results (count (filter some? results))}))))))
