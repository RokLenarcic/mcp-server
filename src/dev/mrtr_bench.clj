(ns mrtr-bench
  "Warm-REPL compilation benchmark. Run (run {:sizes [1 10 50 100] :samples 5}).
   Compares core defn, MRTR, and MRTR with identity hashing bypassed. Analyzer
   expansion, analyzer and hash timings are inclusive portions of full eval time. Functions
   are compiled but never invoked. This namespace owns its benchmark vars."
  (:require [clojure.tools.analyzer.jvm :as analyzer]
            [org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
            [org.clojars.roklenarcic.mcp-server.mrtr.compiler :as compiler]))

(defn- definition [kind n core?]
  (let [await (if core? nil `(mrtr/=> {}))
        body (case kind
               :statements `(do ~@(repeat n await) :done)
               :values (vec (repeat n await))
               :branches `(let [~@(mapcat (fn [i] [(symbol (str "v" i)) `(if ~'flag ~await ~i)]) (range n))]
                            :done))]
    (list (if core? `clojure.core/defn `mrtr/defn) 'compiled-flow ['_ 'flag] body)))

(defn- sample [source mode]
  (let [hash-var (ns-resolve 'org.clojars.roklenarcic.mcp-server.mrtr.compiler 'identity-string)
        hash-fn @hash-var
        analyze-fn analyzer/analyze
        compile-fn compiler/compile-definition
        analyzer-depth (volatile! 0)
        timings (atom {:hash-ns 0 :hash-calls 0 :analyzer-ns 0 :expansion-ns 0})
        timed (fn [f key args]
                (let [start (System/nanoTime)
                      result (apply f args)]
                  (swap! timings update key + (unchecked-subtract (System/nanoTime) start))
                  result))
        start (System/nanoTime)]
    (with-redefs-fn {hash-var (fn [form]
                                (swap! timings update :hash-calls inc)
                                (if (= mode :no-hash) "benchmark" (timed hash-fn :hash-ns [form])))
                     #'compiler/compile-definition (fn [& args] (timed compile-fn :expansion-ns args))
                     #'analyzer/analyze (fn [& args]
                                          (let [outer? (zero? @analyzer-depth)]
                                            (vswap! analyzer-depth inc)
                                            (try (if outer? (timed analyze-fn :analyzer-ns args) (apply analyze-fn args))
                                                 (finally (vswap! analyzer-depth dec)))))}
      #(binding [*ns* (the-ns 'mrtr-bench)] (eval source)))
    (assoc @timings :total-ns (unchecked-subtract (System/nanoTime) start))))

(defn- median [xs]
  (nth (vec (sort xs)) (quot (count xs) 2)))

(defn run
  "Returns median milliseconds per compilation and hash call counts. Warmup
   precedes measurement; modes are interleaved to reduce ordering/JIT bias."
  [{:keys [sizes samples kinds] :or {sizes [1 10 50 100] samples 5
                                     kinds [:statements :values :branches]}}]
  (doseq [_ (range 3) kind kinds mode [:core :mrtr :no-hash]]
    (sample (definition kind 10 (= mode :core)) mode))
  (vec
   (for [kind kinds n sizes
         :let [results (reduce (fn [acc _]
                                 (reduce (fn [acc mode]
                                           (update acc mode conj (sample (definition kind n (= mode :core)) mode)))
                                         acc [:core :mrtr :no-hash]))
                               {:core [] :mrtr [] :no-hash []} (range samples))]]
     (merge {:kind kind :steps n}
            (into {} (for [mode [:core :mrtr :no-hash]]
                       [mode (into {} (for [key [:total-ns :expansion-ns :analyzer-ns :hash-ns :hash-calls]]
                                        [(if (= key :hash-calls) key (keyword (str (subs (name key) 0 (- (count (name key)) 3)) "-ms")))
                                         (let [v (median (map key (get results mode)))]
                                           (if (= key :hash-calls) v (/ (double v) 1e6)))]))]))))))
