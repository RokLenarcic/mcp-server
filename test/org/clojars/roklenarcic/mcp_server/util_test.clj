(ns org.clojars.roklenarcic.mcp-server.util-test
  (:require [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util.concurrent CompletableFuture CountDownLatch ExecutionException)))

(deftest map-of-test
  (let [id 42
        name "weather"
        m {:x 10}]
    (is (= {:empty {}
            :plain {:id 42 :name "weather"}
            :exprs {:id 43 :x 10}
            :literal-expansion '{:id id :name name}}
           {:empty (util/map-of)
            :plain (util/map-of id name)
            :exprs (util/map-of (inc id) (:x m))
            :literal-expansion (macroexpand-1 '(org.clojars.roklenarcic.mcp-server.util/map-of id name))}))))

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

(deftest papply-test
  (testing "papply with immediate value"
    (let [result (util/papply "immediate value" identity)]
      (is (= "immediate value" result))))

  (testing "papply with CompletableFuture"
    (let [future (CompletableFuture/completedFuture "future value")
          result (util/papply future identity)]
      (is (instance? CompletableFuture result))
      (is (= "future value" @result))))

  (testing "papply with function transformation"
    (let [result (util/papply 5 (fn [x] (* x 2)))]
      (is (= 10 result))))

  (testing "papply with CompletableFuture and transformation"
    (let [future (CompletableFuture/completedFuture 10)
          result (util/papply future (fn [x] (+ x 5)))]
      (is (instance? CompletableFuture result))
      (is (= 15 @result))))

  (testing "papply with failed CompletableFuture"
    (let [failed-future (CompletableFuture.)
          _ (.completeExceptionally failed-future (RuntimeException. "Test error"))
          result (util/papply failed-future identity)]
      (is (instance? CompletableFuture result))
      (is (thrown? ExecutionException @result))))

  (testing "papply with function that throws"
    (is (thrown? RuntimeException (util/papply 5 (fn [x] (throw (RuntimeException. "Function error")))))))

  (testing "papply with CompletableFuture and function that throws"
    (let [future (CompletableFuture/completedFuture 10)
          result (util/papply future (fn [x] (throw (RuntimeException. "Transform error"))))]
      (is (instance? CompletableFuture result))
      (is (thrown? ExecutionException @result)))))

(deftest pcatch-test
  (testing "pcatch with immediate value (no exception)"
    (let [result (util/pcatch "no error" (fn [ex] "caught"))]
      (is (= "no error" result))))

  (testing "pcatch with CompletableFuture (no exception)"
    (let [future (CompletableFuture/completedFuture "no error")
          result (util/pcatch future (fn [ex] "caught"))]
      (is (instance? CompletableFuture result))
      (is (= "no error" @result))))

  (testing "pcatch with immediate exception"
    (let [ex (RuntimeException. "Test error")]
      (is (thrown? RuntimeException (util/pcatch (throw ex) (fn [caught-ex] (str "Caught: " (.getMessage caught-ex))))))))

  (testing "pcatch with failed CompletableFuture"
    (let [failed-future (CompletableFuture.)
          _ (.completeExceptionally failed-future (RuntimeException. "Future error"))
          result (util/pcatch failed-future (fn [ex] (str "Caught: " (.getMessage ex))))]
      (is (instance? CompletableFuture result))
      (is (= "Caught: Future error" @result))))

  (testing "pcatch with exception handler that throws"
    (let [failed-future (CompletableFuture.)
          _ (.completeExceptionally failed-future (RuntimeException. "Original error"))
          result (util/pcatch failed-future (fn [ex] (throw (RuntimeException. "Handler error"))))]
      (is (instance? CompletableFuture result))
      (is (thrown? ExecutionException @result)))))

(deftest future-composition-test
  (testing "papply and pcatch composition"
    (let [future (CompletableFuture/completedFuture 5)
          result (-> future
                     (util/papply (fn [x] (* x 2)))
                     (util/papply (fn [x] (+ x 3)))
                     (util/pcatch (fn [ex] "error")))]
      (is (instance? CompletableFuture result))
      (is (= 13 @result))))

  (testing "papply and pcatch with error in chain"
    (let [future (CompletableFuture/completedFuture 5)
          result (-> future
                     (util/papply (fn [x] (* x 2)))
                     (util/papply (fn [x] (throw (RuntimeException. "Chain error"))))
                     (util/papply (fn [x] (+ x 3)))
                     (util/pcatch (fn [ex] "recovered")))]
      (is (instance? CompletableFuture result))
      (is (= "recovered" @result))))

  (testing "Multiple error handling"
    (let [future (CompletableFuture/completedFuture 10)
          result (-> future
                     (util/pcatch (fn [ex] "first catch"))
                     (util/papply (fn [x] (if (string? x) (throw (RuntimeException. x)) (* x 2))))
                     (util/pcatch (fn [ex] "second catch")))]
      (is (instance? CompletableFuture result))
      (is (= 20 @result)))))

(deftest long-composition-test
  (let [steps (range 1000)
        apply-steps (fn [initial] (reduce (fn [acc _] (util/papply acc inc)) initial steps))
        async-result (apply-steps (CompletableFuture/completedFuture 0))
        uncaught (reduce (fn [acc _] (util/pcatch acc (constantly 0))) 42 steps)]
    (is (= [1000 true 1000 42]
           [(apply-steps 0) (instance? CompletableFuture async-result) @async-result uncaught]))))

(deftest edge-cases-test
  (testing "papply with nil value"
    (let [result (util/papply nil identity)]
      (is (nil? result))))

  (testing "papply with nil function"
    (is (thrown? Exception (util/papply "value" nil))))

  (testing "pcatch with nil value"
    (let [result (util/pcatch nil (fn [ex] "caught"))]
      (is (nil? result))))

  (testing "pcatch with nil handler"
    (is (= "value" (util/pcatch "value" nil))))

  (testing "papply with complex data structures"
    (let [data {:numbers [1 2 3] :text "hello"}
          result (util/papply data (fn [d] (update d :numbers #(map inc %))))]
      (is (= {:numbers [2 3 4] :text "hello"} result))))

  (testing "CompletableFuture with complex transformations"
    (let [future (CompletableFuture/completedFuture {:items []})
          result (-> future
                     (util/papply (fn [data] (assoc data :items [1 2 3])))
                     (util/papply (fn [data] (update data :items #(map (partial * 2) %))))
                     (util/papply (fn [data] (assoc data :sum (reduce + (:items data))))))]
      (is (instance? CompletableFuture result))
      (is (= {:items [2 4 6] :sum 12} @result)))))

(deftest concurrent-operations-test
  (testing "Concurrent papply operations"
    (let [futures (for [i (range 10)]
                    (future (util/papply i (fn [x] (* x x)))))
          results (map deref futures)]
      (is (= [0 1 4 9 16 25 36 49 64 81] results))))

  (testing "Mixed concurrent operations"
    (let [futures (for [i (range 5)]
                    (future
                      (-> (CompletableFuture/completedFuture i)
                          (util/papply (fn [x] (* x 2)))
                          (util/pcatch (fn [ex] -1))
                          (util/papply (fn [x] (+ x 10))))))
          results (map #(deref (deref %)) futures)]
      (is (= [10 12 14 16 18] results)))))

(deftest type-preservation-test
  (testing "papply preserves CompletableFuture type"
    (let [future (CompletableFuture/completedFuture "test")
          result (util/papply future identity)]
      (is (instance? CompletableFuture result))
      (is (= CompletableFuture (class result)))))

  (testing "pcatch preserves CompletableFuture type"
    (let [future (CompletableFuture/completedFuture "test")
          result (util/pcatch future (fn [ex] "error"))]
      (is (instance? CompletableFuture result))
      (is (= CompletableFuture (class result)))))

  (testing "papply with immediate value returns immediate result"
    (let [result (util/papply "immediate" identity)]
      (is (= "immediate" result))
      (is (not (instance? CompletableFuture result)))))

  (testing "pcatch with immediate value returns immediate result"
    (let [result (util/pcatch "immediate" (fn [ex] "error"))]
      (is (= "immediate" result))
      (is (not (instance? CompletableFuture result))))))

(deftest papply-pcompose-pcatch-arities-test
  (let [collect (fn [& xs] (vec xs))
        collect-async (fn [& xs] (CompletableFuture/completedFuture (vec xs)))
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

    (testing "pcompose fixed and variadic arities"
      (are [extra expected]
           (let [sync-res (apply util/pcompose :v collect extra)
                 plain-fut (apply util/pcompose (CompletableFuture/completedFuture :v) collect extra)
                 nested-fut (apply util/pcompose (CompletableFuture/completedFuture :v) collect-async extra)]
             (= {:sync expected :plain-fut? true :plain expected :nested-fut? true :nested expected}
                {:sync sync-res
                 :plain-fut? (instance? CompletableFuture plain-fut)
                 :plain @plain-fut
                 :nested-fut? (instance? CompletableFuture nested-fut)
                 :nested @nested-fut}))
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
