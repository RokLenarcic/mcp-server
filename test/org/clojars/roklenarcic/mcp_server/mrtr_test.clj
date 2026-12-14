(ns org.clojars.roklenarcic.mcp-server.mrtr-test
  "Black-box tests for mrtr/defn and mrtr/=>. Functions are driven through
   mrtr/handler round by round, as a client would, with several state providers."
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.analyzer.ast :as ast]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as handler]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
            [org.clojars.roklenarcic.mcp-server.mrtr.analysis :as analysis]
            [org.clojars.roklenarcic.mcp-server.mrtr.compiler :as compiler]
            [org.clojars.roklenarcic.mcp-server.request-state :as state]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization.nippy :as nippy]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server-modern-test :as stream-test])
  (:import (clojure.lang Compiler$CompilerException)
           (java.io StringWriter)
           (java.util.concurrent CompletableFuture Executors TimeUnit)
           (java.util.function Supplier)))

;; --- harness ---------------------------------------------------------------------

(def schema {:type "object"})
(defn input
  ([] (input "Answer?"))
  ([message] (c/elicitation-input message schema)))

(def default-operation {:method "tools/call" :name "test"})

(defn request
  ([] (request nil nil {::mcp/operation default-operation}))
  ([token responses] (request token responses {::mcp/operation default-operation}))
  ([token responses metadata]
   (handler/create-exchange (atom {}) metadata {:requestState token :inputResponses responses})))

(def hmac-key (state/hmac-key "0123456789abcdef0123456789abcdef"))
(defn edn-provider [] (state/hmac-provider hmac-key {:serializer (edn/serde)}))
(defn json-provider [] (state/hmac-provider hmac-key {:serializer (charred/serde {})}))
(defn aes-provider [] (state/aes-gcm-provider (state/generate-aes-key) {:serializer (nippy/serde)}))
(defn kv-provider [] (state/kv-provider (state/memory-store)))

(def portable
  "Providers for flows whose captures are EDN data."
  {:edn edn-provider :nippy-aes aes-provider :kv kv-provider})

(defn resolved [r] (if (instance? CompletableFuture r) (.get ^CompletableFuture r 5 TimeUnit/SECONDS) r))

(defn drive
  "Calls handler with args, then answers each input-required round with the
   next answer map. Retries pass ::retry-args, which a correct continuation
   never looks at. Returns the input request keys of each round and the result."
  [handler args answers]
  (loop [r (resolved (handler (request) args)) answers (seq answers) rounds []]
    (cond
      (not (c/input-required? r)) {:rounds rounds :result r}
      (> (count rounds) 1000) {:rounds rounds :result ::too-many-rounds}
      (nil? answers) {:rounds (conj rounds (set (keys (:input-requests r)))) :result ::pending}
      :else (recur (resolved (handler (request (:request-state r) (first answers)) ::retry-args))
                   (next answers)
                   (conj rounds (set (keys (:input-requests r))))))))

(defn check
  "Drives f with every provider in providers, expecting the same rounds/result."
  ([f args answers expected] (check portable f args answers expected))
  ([providers f args answers expected]
   (doseq [[provider-name make] providers]
     (testing (name provider-name)
       (is (= expected (drive (mrtr/handler f {:provider (make)}) args answers)))))))

(defn error-type
  "Evaluates form in this namespace, returning the :type of the first ex-data
   in the exception's cause chain, or ::no-error."
  [form]
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (try (eval form) ::no-error
         (catch Throwable e
           (loop [e e]
             (cond (nil? e) ::no-type
                   (:type (ex-data e)) (:type (ex-data e))
                   :else (recur (ex-cause e))))))))

(def events (atom []))
(defn event! [x] (swap! events conj x) x)

;; --- checked data-only suspension -------------------------------------------------

(mrtr/defn portable-call [_]
  (str "answer: " (:x (mrtr/=> {:x (input)}))))

(mrtr/defn portable-higher-order [_]
  (mapv inc (:xs (mrtr/=> {:xs (input)}))))

(mrtr/defn portable-order [_]
  (str (event! "before-") (:x (mrtr/=> {:x (input)})) (event! "-after")))

(mrtr/defn portable-capture [value]
  (let [answer (mrtr/=> {:x (input)})]
    [value answer]))

(mrtr/defn portable-computed-callee [f]
  ((do (event! :selected) f) (mrtr/=> {})))

(mrtr/defn portable-loop [n]
  (loop [i 0 acc []]
    (if (< i n)
      (recur (inc i) (conj acc (:x (mrtr/=> {:x (input)}))))
      (str "answers: " acc))))

(mrtr/defn portable-join [flag]
  (str "answer: " (if flag (:x (mrtr/=> {:x (input)})) "skipped")))

(def portable-global :before)
(def portable-transform inc)

(mrtr/defn portable-global-reads [_]
  [portable-global (mapv portable-transform (:xs (mrtr/=> {:xs (input)})))])

(mrtr/defn portable-snapshot [_]
  (let [snapshot portable-global]
    [snapshot portable-global (mrtr/=> {})]))

(mrtr/defn chained-suspensions [_]
  (let [a (:a (mrtr/=> {:a (input)}))]
    (str a (:b (mrtr/=> {:b (input)})))))

(deftest portable-expressions-test
  (let [providers (assoc portable :json json-provider)]
    (check providers portable-call nil [{:x "yes"}]
           {:rounds [#{:x}] :result "answer: yes"})
    (check providers portable-higher-order nil [{:xs [1 2 3]}]
           {:rounds [#{:xs}] :result [2 3 4]})
    (check providers portable-loop 2 [{:x 3} {:x 4}]
           {:rounds [#{:x} #{:x}] :result "answers: [3 4]"})
    (check providers portable-join true [{:x "yes"}]
           {:rounds [#{:x}] :result "answer: yes"})
    (check providers portable-join false [] {:rounds [] :result "answer: skipped"})
    (check providers chained-suspensions nil [{:a "a"} {:b "b"}]
           {:rounds [#{:a} #{:b}] :result "ab"}))
  (testing "earlier side effects are evaluated once, before suspension"
    (reset! events [])
    (let [wrapped (mrtr/handler portable-order {:provider (edn-provider)})
          token (:request-state (wrapped (request) nil))
          before @events]
      (is (= {:before ["before-"] :result "before-answer-after" :events ["before-" "-after"]}
             {:before before :result (wrapped (request token {:x "answer"}) nil) :events @events})))))

(deftest portable-global-binding-test
  (testing "direct globals in callee, argument and value positions are late-bound"
    (doseq [[_ make] portable]
      (let [wrapped (mrtr/handler portable-global-reads {:provider (make)})
            token (with-redefs [portable-global :before portable-transform inc]
                    (:request-state (wrapped (request) nil)))]
        (is (= [:after [0 1]]
               (with-redefs [portable-global :after portable-transform dec]
                 (wrapped (request token {:xs [1 2]}) nil)))))))
  (testing "explicit locals keep their original values"
    (let [wrapped (mrtr/handler portable-snapshot {:provider (edn-provider)})
          token (with-redefs [portable-global :before] (:request-state (wrapped (request) nil)))]
      (is (= [:before :after {}]
             (with-redefs [portable-global :after] (wrapped (request token {}) nil)))))))

(defrecord NonPortableRec [x])

(deftest portable-capture-validation-test
  (testing "plain data captures round-trip through EDN"
    (let [value {:data [nil true false "text" \a :kw 'sym
                        (byte 1) (short 2) (int 3) 4 (float 1.5) 2.5
                        (biginteger 5) 1N 1/2 1M
                        '() '(1 2) #{:a :b} {:nested []}
                        (cons 1 '(2))
                        (clojure.lang.ArraySeq/create (object-array [1 2]))
                        (seq [3 4])]}]
      (check {:edn edn-provider} portable-capture value [{}]
             {:rounds [#{:x}] :result [value {:x nil}]})))
  (testing "capture errors identify nested values with serialized providers and when :check-portable? is enabled"
    (let [q (conj clojure.lang.PersistentQueue/EMPTY 1)
          rec (->NonPortableRec 1)]
      (doseq [opts [{:provider (edn-provider)} {:check-portable? true}]]
        (are [v path]
             (= {:type ::mrtr/non-portable-capture :capture 'value :path path}
                (try ((mrtr/handler portable-capture opts) (request) v)
                     (catch clojure.lang.ExceptionInfo e
                       (select-keys (ex-data e) [:type :capture :path]))))
          inc []
          #'inc []
          (Object.) []
          rec []
          {:nested [inc]} [:nested 0]
          {inc :v} [[:key inc]]
          {:nested #{inc}} [:nested 0]
          {:nested (list 1 inc)} [:nested 1]
          {:nested (cons 1 (list inc))} [:nested 1]
          {:nested (clojure.lang.ArraySeq/create (object-array [1 inc]))} [:nested 1]
          {:nested (seq [1 inc])} [:nested 1]
          {:nested rec} [:nested]
          (map identity [1 2]) []
          (input) []
          clojure.lang.PersistentQueue/EMPTY []
          q []
          {:nested [q]} [:nested 0]))))
  (testing "process-local storage allows arbitrary captures by default and does not expose ::mrtr/store metadata"
    (let [h (mrtr/handler portable-capture)
          obj (Object.)]
      (is (= {:meta-store nil :result [obj {:x nil}]}
             {:meta-store (::mrtr/store (meta h))
              :result (:result (drive h obj [{}]))}))))
  (testing "computed callables are evaluated once and rejected as captures when checking portability"
    (reset! events [])
    (is (= {:events [:selected] :type ::mrtr/non-portable-capture}
           {:type (try ((mrtr/handler portable-computed-callee {:check-portable? true}) (request) identity)
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
            :events @events})))
  (testing ":check-portable? false opts out even on a serialized provider"
    (let [h (mrtr/handler portable-capture {:provider (aes-provider) :check-portable? false})
          q (conj clojure.lang.PersistentQueue/EMPTY 1)]
      (is (= [q {:x nil}] (:result (drive h q [{}]))))))
  (testing "handler validates options map"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (mrtr/handler portable-capture opts))
      :not-a-map
      {:unknown true}
      {:provider :not-a-provider}
      {:additional-binding 123}
      {:check-portable? "yes"})))

(deftest portable-reload-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source '(mrtr/defn portable-reload [prefix]
                    (str prefix (:x (mrtr/=> {:x (input)}))))
          _ (eval source)
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/portable-reload"
          ids (analysis/registered-ids owner)
          token (:request-state ((mrtr/handler (deref (resolve 'portable-reload)) {:provider (edn-provider)})
                                 (request) "prefix-"))]
      (eval source)
      (is (= {:ids ids :result "prefix-answer"}
             {:ids (analysis/registered-ids owner)
              :result ((mrtr/handler (fn [& _] (throw (Exception. "must not restart"))) {:provider (edn-provider)})
                       (request token {:x "answer"}) nil)})))))

;; --- answers ---------------------------------------------------------------------

(mrtr/defn mixed-keys [_]
  (mrtr/=> {:kw (input) "str" (input) :ns/kw (input)}))

(mrtr/defn empty-request [_]
  [:before (mrtr/=> {}) :after])

(deftest answer-map-test
  (testing "the answer map keeps the request keys and their types"
    (check mixed-keys nil [{:kw 1 "str" 2 :ns/kw 3}]
           {:rounds [#{:kw "str" :ns/kw}] :result {:kw 1 "str" 2 :ns/kw 3}}))
  (testing "string response keys match keyword requests (JSON clients)"
    (check mixed-keys nil [{"kw" 1 :str 2 "ns/kw" 3}]
           {:rounds [#{:kw "str" :ns/kw}] :result {:kw 1 "str" 2 :ns/kw 3}}))
  (testing "missing answers are nil, unexpected keys are ignored"
    (check mixed-keys nil [{:other 1}]
           {:rounds [#{:kw "str" :ns/kw}] :result {:kw nil "str" nil :ns/kw nil}}))
  (testing "nil inputResponses"
    (check mixed-keys nil [nil]
           {:rounds [#{:kw "str" :ns/kw}] :result {:kw nil "str" nil :ns/kw nil}}))
  (testing "decline and cancel are ordinary answers"
    (check mixed-keys nil [{:kw {:action "decline"} "str" {:action "cancel"}}]
           {:rounds [#{:kw "str" :ns/kw}]
            :result {:kw {:action "decline"} "str" {:action "cancel"} :ns/kw nil}}))
  (testing "an empty request still suspends once, carrying only requestState"
    (check empty-request nil [{:x 1}] {:rounds [#{}] :result [:before {} :after]})))

;; --- evaluation order and side effects -----------------------------------------------

(mrtr/defn side-effects [{:keys [n]}]
  (event! [:start n])
  (let [a (:a (mrtr/=> {:a (input)}))]
    (event! [:middle a])
    (let [b (:b (mrtr/=> {:b (input)}))]
      (event! [:end b])
      [n a b])))

(deftest side-effects-run-once-test
  (doseq [[provider-name make] portable]
    (testing (name provider-name)
      (reset! events [])
      (is (= {:rounds [#{:a} #{:b}] :result [5 1 2]}
             (drive (mrtr/handler side-effects {:provider (make)}) {:n 5} [{:a 1} {:b 2}])))
      (is (= [[:start 5] [:middle 1] [:end 2]] @events)))))

(mrtr/defn sibling-order [_]
  [(event! :first)
   (:a (mrtr/=> {:a (input)}))
   (event! :third)
   (:b (mrtr/=> {:b (input)}))
   (event! :fifth)])

(deftest argument-evaluation-order-test
  (reset! events [])
  (let [wrapped (mrtr/handler sibling-order {:provider (edn-provider)})
        r1 (wrapped (request) nil)
        after-first @events
        r2 (wrapped (request (:request-state r1) {:a :second}) nil)
        after-second @events
        result (wrapped (request (:request-state r2) {:b :fourth}) nil)]
    (is (= {:after-first [:first]
            :after-second [:first :third]
            :result [:first :second :third :fourth :fifth]
            :events [:first :third :fifth]}
           {:after-first after-first :after-second after-second :result result :events @events}))))

;; --- expression positions ------------------------------------------------------------

(mrtr/defn in-call [_] (+ 1 (:x (mrtr/=> {:x (input)})) 10))
(mrtr/defn in-nested-call [_] (inc (* 2 (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-vector [_] [1 (:x (mrtr/=> {:x (input)})) 3])
(mrtr/defn in-map [_] {:k (:x (mrtr/=> {:x (input)})) :static 1})
(mrtr/defn in-map-key [_] {(:x (mrtr/=> {:x (input)})) :v})
(mrtr/defn in-set [_] #{0 (:x (mrtr/=> {:x (input)}))})
(mrtr/defn in-keyword-invoke [_] (:y (:x (mrtr/=> {:x (input)}))))
(mrtr/defn in-static-call [_] (Math/max 1 (long (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-instance-call [_] (.concat "pre-" (str (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-instance-target [_] (.toUpperCase (str (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-new [_] (str (StringBuilder. (str (:x (mrtr/=> {:x (input)}))))))
(mrtr/defn in-instance? [_] (instance? Long (:x (mrtr/=> {:x (input)}))))
(mrtr/defn in-with-meta [_] (meta ^{:m 1} [(:x (mrtr/=> {:x (input)}))]))
(mrtr/defn in-threading [_] (-> (:x (mrtr/=> {:x (input)})) inc (* 3) str))
(mrtr/defn in-apply [_] (apply + 1 [(:x (mrtr/=> {:x (input)})) 2]))
(mrtr/defn in-higher-order [_] (mapv inc [(:x (mrtr/=> {:x (input)})) 2]))
(mrtr/defn in-request-map [_]
  (let [first-answer (:first (mrtr/=> {:first (input)}))]
    (mrtr/=> {:second (input (str "first was " first-answer))})))
(mrtr/defn two-in-one-call [_]
  (+ (:a (mrtr/=> {:a (input)})) (:b (mrtr/=> {:b (input)}))))
(mrtr/defn in-do [_] (do (event! :do) (:x (mrtr/=> {:x (input)}))))
(mrtr/defn in-str [_] (str "a" (:x (mrtr/=> {:x (input)})) "c"))

(mrtr/defn unhinted-instance-call [target]
  (.concat target (:x (mrtr/=> {:x (input)}))))

(mrtr/defn unhinted-zero-arg-call [_]
  (.toUpperCase (:x (mrtr/=> {:x (input)}))))

(mrtr/defn unhinted-field [_]
  (.-x (:x (mrtr/=> {:x (input)}))))

(mrtr/defn unhinted-member [_]
  (. (:x (mrtr/=> {:x (input)})) x))

(deftest unresolved-interop-test
  (check unhinted-instance-call "pre-" [{:x "answer"}]
         {:rounds [#{:x}] :result "pre-answer"})
  (check unhinted-zero-arg-call nil [{:x "answer"}]
         {:rounds [#{:x}] :result "ANSWER"})
  (doseq [f [unhinted-field unhinted-member]]
    (check {:kv kv-provider} f nil [{:x (java.awt.Point. 7 8)}]
           {:rounds [#{:x}] :result 7})))

(deftest expression-positions-test
  (are [f answer expected]
       (= {:rounds [#{:x}] :result expected} (drive (mrtr/handler f {:provider (kv-provider)}) nil [{:x answer}]))
    in-call 5 16
    in-nested-call 5 11
    in-vector 2 [1 2 3]
    in-map 2 {:k 2 :static 1}
    in-map-key :key {:key :v}
    in-set 1 #{0 1}
    in-keyword-invoke {:y 7} 7
    in-static-call 9 9
    in-instance-call "x" "pre-x"
    in-instance-target "abc" "ABC"
    in-new "sb" "sb"
    in-instance? 1 true
    in-with-meta 1 {:m 1}
    in-threading 1 "6"
    in-apply 3 6
    in-higher-order 1 [2 3]
    in-do 4 4
    in-str "b" "abc")
  (testing "a suspension computes the request of another"
    (let [wrapped (mrtr/handler in-request-map {:provider (edn-provider)})
          r1 (wrapped (request) nil)
          r2 (wrapped (request (:request-state r1) {:first "one"}) nil)]
      (is (= {:message "first was one" :result {:second 2}}
             {:message (get-in r2 [:input-requests :second :params :message])
              :result (wrapped (request (:request-state r2) {:second 2}) nil)}))))
  (testing "two suspensions in one call"
    (check two-in-one-call nil [{:a 1} {:b 2}] {:rounds [#{:a} #{:b}] :result 3})))

(mrtr/defn in-with-meta-vector [_]
  (let [v ^{:m (event! :meta)} [(event! :before) (:x (mrtr/=> {:x (input)})) (event! :after)]]
    [v (meta v)]))

(mrtr/defn in-with-meta-map [_]
  (let [m ^{:m (event! :meta)} {:k (:x (mrtr/=> {:x (input)}))}]
    [m (meta m)]))

(mrtr/defn in-with-meta-set [_]
  (let [s ^{:m (event! :meta)} #{(:x (mrtr/=> {:x (input)}))}]
    [s (meta s)]))

(mrtr/defn in-nested-with-meta [_]
  (let [v ^{:outer (event! :outer)} [^{:inner (event! :inner)} [(:x (mrtr/=> {:x (input)}))]]]
    [v (meta v) (meta (first v))]))

(mrtr/defn in-with-meta-call [_]
  (let [v (with-meta [1 2] {:m (:x (mrtr/=> {:x (input)}))})]
    [v (meta v)]))

(deftest with-meta-test
  (testing "reader metadata on suspending collections runs once, after expr"
    (are [f answer expected events-expected]
         (every? (fn [[_ make]]
                   (reset! events [])
                   (= {:flow {:rounds [#{:x}] :result expected}
                       :events events-expected}
                      {:flow (drive (mrtr/handler f {:provider (make)}) nil [{:x answer}])
                       :events @events}))
                 portable)
      in-with-meta-vector :ans [[:before :ans :after] {:m :meta}] [:before :after :meta]
      in-with-meta-map :ans [{:k :ans} {:m :meta}] [:meta]
      in-with-meta-set :ans [#{:ans} {:m :meta}] [:meta]
      in-nested-with-meta :ans [[[:ans]] {:outer :outer} {:inner :inner}] [:inner :outer]))
  (testing "with-meta function call supports suspensions in metadata"
    (check in-with-meta-call nil [{:x 7}] {:rounds [#{:x}] :result [[1 2] {:m 7}]}))
  (testing "source-location metadata on suspending collections (e.g. tools.reader / Cloverage)"
    (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
      (let [loc {:line 42 :column 3 :end-line 42 :end-column 35}
            form `(mrtr/defn ~'with-source-meta [~'_]
                    ~(with-meta '[1 (:x (mrtr/=> {:x (input)})) 3] loc))
            expanded (macroexpand-1 form)
            forms (tree-seq coll? seq expanded)
            with-meta-call (first (filter #(and (seq? %) (= `with-meta (first %))) forms))
            inner-vec (first (filter #(and (vector? %) (= 3 (count %)) (= 1 (first %)) (= 3 (peek %))) forms))]
        (eval form)
        (is (= {:call-loc loc
                :inner-vec-meta nil
                :run {:rounds [#{:x}] :result [1 2 3]}
                :result-meta loc}
               (let [run (drive (mrtr/handler (deref (resolve 'with-source-meta)) {:provider (kv-provider)}) nil [{:x 2}])]
                 {:call-loc (select-keys (meta with-meta-call) (keys loc))
                  :inner-vec-meta (meta inner-vec)
                  :run run
                  :result-meta (meta (:result run))})))))))

(mrtr/defn throws-after [_]
  (throw (ex-info (str "boom " (:x (mrtr/=> {:x (input)}))) {:k :v})))

(mrtr/defn throws-before [_]
  (when true (throw (ex-info "early" {})))
  (mrtr/=> {:x (input)}))

(deftest exceptions-test
  (testing "exceptions thrown after a resume propagate to the caller"
    (let [wrapped (mrtr/handler throws-after {:provider (kv-provider)})
          token (:request-state (wrapped (request) nil))]
      (is (= ["boom 1" {:k :v}]
             (try (wrapped (request token {:x 1}) nil)
                  (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)]))))))
  (testing "exceptions before the first suspension propagate"
    (is (= "early" (try ((mrtr/handler throws-before {:provider (edn-provider)}) (request) nil)
                        (catch clojure.lang.ExceptionInfo e (ex-message e)))))))

;; --- locals and destructuring --------------------------------------------------------

(mrtr/defn destructuring [{:keys [a] [b c] :pair :or {a 100}}]
  (let [{:keys [x y] :as all} (mrtr/=> {:x (input) :y (input)})
        [first-x & more] [x y b]]
    {:a a :b b :c c :x x :y y :all all :first-x first-x :more more}))

(mrtr/defn shadowing [value]
  (let [value (inc value)
        value (* value (:x (mrtr/=> {:x (input)})))]
    (let [value (str value)
          answer (mrtr/=> {:x (input)})]
      [value answer (let [value :inner] value) ((fn [value] value) :param)])))

(mrtr/defn falsey-captures [_]
  (let [n nil f false e [] m {}]
    [n f e m (mrtr/=> {:x (input)})]))

(mrtr/defn many-locals [[a b c d e f g h i j k l m]]
  (let [answer (mrtr/=> {:x (input)})]
    [a b c d e f g h i j k l m (:x answer)]))

(deftest locals-test
  (check destructuring {:pair [2 3]} [{:x 4 :y 5}]
         {:rounds [#{:x :y}]
          :result {:a 100 :b 2 :c 3 :x 4 :y 5 :all {:x 4 :y 5} :first-x 4 :more [5 2]}})
  (check shadowing 1 [{:x 3} {:x 4}]
         {:rounds [#{:x} #{:x}] :result ["6" {:x 4} :inner :param]})
  (check falsey-captures nil [{}] {:rounds [#{:x}] :result [nil false [] {} {:x nil}]})
  (check many-locals (vec (range 13)) [{:x 13}] {:rounds [#{:x}] :result (vec (range 14))}))

(mrtr/defn shadow-before-sibling [_]
  (let [x :outer]
    [(let [x :inner] (mrtr/=> {}) x) x]))

(mrtr/defn shadow-after-sibling [_]
  (let [x :outer]
    [x (let [x :inner] (mrtr/=> {}) x)]))

(mrtr/defn shadow-in-loop-initializer [_]
  (let [x :outer]
    [(loop [x (do (mrtr/=> {}) :inner)] x) x]))

(deftest sibling-lexical-scope-test
  (doseq [f [shadow-before-sibling shadow-after-sibling shadow-in-loop-initializer]]
    (check f nil [{}] {:rounds [#{}]
                       :result (if (= f shadow-after-sibling) [:outer :inner] [:inner :outer])})))

(def current-value :before)
(def current-callee (fn [answer] [:before answer]))

(mrtr/defn var-before-suspension [_]
  [current-value (mrtr/=> {}) current-value])

(mrtr/defn callee-before-suspension [_]
  (let [f current-callee]
    (f (mrtr/=> {}))))

(deftest vars-are-evaluated-in-order-test
  (testing "direct globals across => are late-bound on resume"
    (doseq [[_ make] portable]
      (let [wrapped (mrtr/handler var-before-suspension {:provider (make)})
            token (with-redefs [current-value :before]
                    (:request-state (wrapped (request) nil)))]
        (is (= [:after {} :after]
               (with-redefs [current-value :after]
                 (wrapped (request token {}) nil)))))))
  (testing "a callable snapshotted in a local survives redefinition with process-local storage"
    (let [wrapped (mrtr/handler callee-before-suspension {:provider (kv-provider)})
          token (with-redefs [current-callee (fn [answer] [:before answer])]
                  (:request-state (wrapped (request) nil)))]
      (is (= [:before {}]
             (with-redefs [current-callee (fn [answer] [:after answer])]
               (wrapped (request token {}) nil)))))))

;; --- branches ------------------------------------------------------------------------

(mrtr/defn branch-in-test [_]
  (if (:x (mrtr/=> {:x (input)})) :yes :no))

(mrtr/defn branch-bodies [flag]
  (if flag
    [:then (:a (mrtr/=> {:a (input)}))]
    [:else (:b (mrtr/=> {:b (input)}))]))

(mrtr/defn code-after-branch [flag]
  (let [v (if flag (:a (mrtr/=> {:a (input)})) :default)]
    [v (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn nested-branches [[x y]]
  (let [v (if x
            (if y (:a (mrtr/=> {:a (input)})) :x-only)
            (if y :y-only (:b (mrtr/=> {:b (input)}))))]
    [v (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn conditionals [n]
  [(when (pos? n) (:a (mrtr/=> {:a (input)})))
   (when-not (pos? n) :not-pos)
   (cond (= n 1) (:b (mrtr/=> {:b (input)}))
         (= n 2) :two
         :else (:c (mrtr/=> {:c (input)})))
   (and (pos? n) (:d (mrtr/=> {:d (input)})))
   (or (pos? n) (:e (mrtr/=> {:e (input)})))
   (if-let [x (:f (mrtr/=> {:f (input)}))] [:some x] :none)
   (when-some [x (and (= n 1) :one)] x)
   (condp = n 1 :c-one 2 (:g (mrtr/=> {:g (input)})) :c-other)])

(deftest branches-test
  (check branch-in-test nil [{:x true}] {:rounds [#{:x}] :result :yes})
  (check branch-in-test nil [{:x false}] {:rounds [#{:x}] :result :no})
  (check branch-bodies true [{:a 1}] {:rounds [#{:a}] :result [:then 1]})
  (check branch-bodies false [{:b 2}] {:rounds [#{:b}] :result [:else 2]})
  (check code-after-branch true [{:a 1} {:z 2}] {:rounds [#{:a} #{:z}] :result [1 2]})
  (check code-after-branch false [{:z 2}] {:rounds [#{:z}] :result [:default 2]})
  (are [args answers expected]
       (= expected (drive (mrtr/handler nested-branches {:provider (edn-provider)}) args answers))
    [true true] [{:a 1} {:z 2}] {:rounds [#{:a} #{:z}] :result [1 2]}
    [true false] [{:z 2}] {:rounds [#{:z}] :result [:x-only 2]}
    [false true] [{:z 2}] {:rounds [#{:z}] :result [:y-only 2]}
    [false false] [{:b 1} {:z 2}] {:rounds [#{:b} #{:z}] :result [1 2]})
  (are [n answers expected]
       (= expected (drive (mrtr/handler conditionals {:provider (edn-provider)}) n answers))
    1 [{:a :a} {:b :b} {:d :d} {:f :f}]
    {:rounds [#{:a} #{:b} #{:d} #{:f}] :result [:a nil :b :d true [:some :f] :one :c-one]}
    2 [{:a :a} {:d :d} {:f nil} {:g :g}]
    {:rounds [#{:a} #{:d} #{:f} #{:g}] :result [:a nil :two :d true :none false :g]}
    0 [{:c :c} {:e :e} {:f :f}]
    {:rounds [#{:c} #{:e} #{:f}] :result [nil :not-pos :c false :e [:some :f] false :c-other]}))

(mrtr/defn case-flow [_]
  (case (:x (mrtr/=> {:x (input)}))
    "Aa" (:a (mrtr/=> {:a (input)}))
    "BB" :hash-collision
    (1 2 3) :small
    [:v] :vector
    nil :nil
    :default))

(mrtr/defn case-in-branch [x]
  (let [v (case x
            :ask (:a (mrtr/=> {:a (input)}))
            :skip :skipped)]
    [v (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn large-compact-case [x]
  (let [prefix (:p (mrtr/=> {:p (input)}))]
    [prefix
     (case x
       0 :c0 1 :c1 2 :c2 3 :c3 4 :c4 5 :c5
       6 :c6 7 :c7 8 :c8 9 :c9 10 :c10
       11 (:v (mrtr/=> {:v (input)}))
       :default)]))

(mrtr/defn large-sparse-case [x]
  (case x
    100 :s100 200 :s200 300 :s300 400 :s400 500 :s500 600 :s600
    700 :s700 800 :s800 900 :s900 1000 :s1000 1100 :s1100
    1200 (:v (mrtr/=> {:v (input)}))
    :default))

(mrtr/defn large-keyword-and-string-case [x]
  (case x
    :k0 :v0 :k1 :v1 :k2 :v2 :k3 :v3 :k4 :v4 :k5 :v5
    "s6" :v6 "s7" :v7 "s8" :v8 "s9" :v9 "s10" :v10
    "s11" (:v (mrtr/=> {:v (input)}))
    :default))

(mrtr/defn large-case-with-recur [x]
  (case x
    0 :r0 1 :r1 2 :r2 3 :r3 4 :r4 5 :r5
    6 :r6 7 :r7 8 :r8 9 :r9
    10 (recur 2)
    11 (recur 9)
    :default))

(deftest case-test
  (are [x more expected]
       (= expected (drive (mrtr/handler case-flow {:provider (edn-provider)}) nil (cons {:x x} more)))
    "Aa" [{:a :a}] {:rounds [#{:x} #{:a}] :result :a}
    "BB" [] {:rounds [#{:x}] :result :hash-collision}
    2 [] {:rounds [#{:x}] :result :small}
    [:v] [] {:rounds [#{:x}] :result :vector}
    nil [] {:rounds [#{:x}] :result :nil}
    "other" [] {:rounds [#{:x}] :result :default})
  (check case-in-branch :ask [{:a 1} {:z 2}] {:rounds [#{:a} #{:z}] :result [1 2]})
  (check case-in-branch :skip [{:z 2}] {:rounds [#{:z}] :result [:skipped 2]})
  (testing "case with more than 8 branches preserves sorted dispatch maps"
    (is (= (conj (mapv #(vector :p (keyword (str "c" %))) (range 11))
                 [:p :ans]
                 [:p :default])
           (mapv (fn [x]
                   (:result (drive (mrtr/handler large-compact-case {:provider (edn-provider)})
                                   x (if (= x 11) [{:p :p} {:v :ans}] [{:p :p}]))))
                 (conj (vec (range 12)) 99))))
    (is (= (conj (mapv #(keyword (str "s" (* 100 %))) (range 1 12))
                 :ans
                 :default)
           (mapv (fn [x]
                   (:result (drive (mrtr/handler large-sparse-case {:provider (edn-provider)})
                                   x (if (= x 1200) [{:v :ans}] []))))
                 [100 200 300 400 500 600 700 800 900 1000 1100 1200 9999])))
    (is (= [:v0 :v1 :v2 :v3 :v4 :v5 :v6 :v7 :v8 :v9 :v10 :ans :default]
           (mapv (fn [x]
                   (:result (drive (mrtr/handler large-keyword-and-string-case {:provider (edn-provider)})
                                   x (if (= x "s11") [{:v :ans}] []))))
                 [:k0 :k1 :k2 :k3 :k4 :k5 "s6" "s7" "s8" "s9" "s10" "s11" :other])))
    (is (= [:r0 :r1 :r2 :r3 :r4 :r5 :r6 :r7 :r8 :r9 :r2 :r9 :default]
           (mapv large-case-with-recur (conj (vec (range 12)) 99))))))

(mrtr/defn three-branches [[x y z]]
  (let [a (if x (:a (mrtr/=> {:a (input)})) 1)
        b (if y (:b (mrtr/=> {:b (input)})) 2)
        c (if z (:c (mrtr/=> {:c (input)})) 3)]
    [a b c (:d (mrtr/=> {:d (input)}))]))

(deftest sequential-branches-share-continuations-test
  (testing "every combination of branches"
    (doseq [x [true false] y [true false] z [true false]]
      (is (= {:rounds (conj (vec (keep identity [(when x #{:a}) (when y #{:b}) (when z #{:c})])) #{:d})
              :result [(if x 10 1) (if y 20 2) (if z 30 3) 40]}
             (drive (mrtr/handler three-branches {:provider (edn-provider)}) [x y z]
                    (repeat {:a 10 :b 20 :c 30 :d 40}))))))
  (testing "code after a branch is one shared step, not copied into each branch"
    ;; 3 suspensions in branches + 3 joins + the final suspension
    (is (= 7 (count (analysis/registered-ids "org.clojars.roklenarcic.mcp-server.mrtr-test/three-branches"))))))

(deftest generated-code-grows-linearly-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [size (fn [n]
                 (let [bindings (mapcat (fn [i] [(symbol (str "v" i)) `(if ~'flag (:a (mrtr/=> {:a (input)})) ~i)]) (range n))]
                   (count (str (macroexpand-1 `(mrtr/defn ~'linear [~'_ ~'flag] (let [~@bindings] (mrtr/=> {:z (input)}))))))))]
      ;; Doubling the number of branches must not grow the code exponentially.
      (is (< (size 12) (* 3 (size 6)))))))

;; --- loops ---------------------------------------------------------------------------

(mrtr/defn collect [n]
  (loop [i 0 acc []]
    (if (< i n)
      (let [answer (:x (mrtr/=> {:x (input (str "item " i))}))]
        (recur (inc i) (conj acc answer)))
      acc)))

(mrtr/defn collect-until-stop [_]
  (loop [acc []]
    (let [{:keys [x]} (mrtr/=> {:x (input)})]
      (if (= "stop" x) acc (recur (conj acc x))))))

(mrtr/defn suspension-in-loop-test [_]
  (loop [i 0]
    (if (:more (mrtr/=> {:more (input)}))
      (recur (inc i))
      i)))

(mrtr/defn loop-then-more [n]
  (let [xs (loop [i 0 acc []]
             (if (< i n)
               (let [answer (:x (mrtr/=> {:x (input)}))]
                 (recur (inc i) (conj acc answer)))
               acc))
        total (reduce + xs)]
    [xs total (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn nested-loops [[outer inner]]
  (loop [i 0 rows []]
    (if (< i outer)
      (let [row (loop [j 0 row []]
                  (if (< j inner)
                    (let [answer (:x (mrtr/=> {:x (input)}))]
                      (recur (inc j) (conj row [i j answer])))
                    row))]
        (recur (inc i) (conj rows row)))
      rows)))

(mrtr/defn branch-inside-loop [xs]
  (loop [[x & more] xs acc []]
    (if (nil? x)
      acc
      (let [v (if (odd? x) (:x (mrtr/=> {:x (input)})) x)]
        (recur more (conj acc v))))))

(mrtr/defn loop-inside-branch [n]
  (if (pos? n)
    (loop [i 0 acc []]
      (if (< i n)
        (let [answer (:x (mrtr/=> {:x (input)}))]
          (recur (inc i) (conj acc answer)))
        acc))
    :none))

(mrtr/defn dependent-loop-bindings [_]
  (loop [a 2 b (+ a 3) c (* b (:x (mrtr/=> {:x (input)})))]
    [a b c]))

(mrtr/defn loop-recur-in-raw-subtree [n]
  (loop [i 0 acc []]
    (cond
      (>= i n) acc
      (even? i) (recur (inc i) (conj acc :even))
      :else (let [answer (:x (mrtr/=> {:x (input)}))]
              (recur (inc i) (conj acc answer))))))

(mrtr/defn raw-loop-after-suspension [_]
  (let [a (:x (mrtr/=> {:x (input)}))]
    (loop [i 0] (if (< i 3) (recur (inc i)) [i a]))))

(mrtr/defn dotimes-flow [n]
  (let [answers (volatile! [])]
    (dotimes [i n] (vswap! answers conj [i (:x (mrtr/=> {:x (input)}))]))
    @answers))

(mrtr/defn doseq-flow [xs]
  (let [answers (volatile! [])]
    (doseq [x xs] (vswap! answers conj [x (:y (mrtr/=> {:y (input)}))]))
    @answers))

(mrtr/defn duplicate-loop-bindings [_]
  (loop [^String x "ab"
         x (.length x)]
    (if (pos? x)
      (do (mrtr/=> {}) (recur (event! :ignored) (dec x)))
      x)))

(mrtr/defn duplicate-loop-bindings-portable [_]
  (loop [x 1
         y (+ x 10)
         x 2]
    (if (pos? x)
      (do (mrtr/=> {}) (recur 99 (inc y) (dec x)))
      [x y])))

(deftest loops-test
  (check collect 3 [{:x :a} {:x :b} {:x :c}] {:rounds [#{:x} #{:x} #{:x}] :result [:a :b :c]})
  (check collect 0 [] {:rounds [] :result []})
  (check collect-until-stop nil [{:x 1} {:x 2} {:x "stop"}] {:rounds [#{:x} #{:x} #{:x}] :result [1 2]})
  (check suspension-in-loop-test nil [{:more true} {:more true} {}] {:rounds [#{:more} #{:more} #{:more}] :result 2})
  (check loop-then-more 2 [{:x 1} {:x 2} {:z :z}] {:rounds [#{:x} #{:x} #{:z}] :result [[1 2] 3 :z]})
  (check nested-loops [2 2] (map #(hash-map :x %) (range 4))
         {:rounds (repeat 4 #{:x}) :result [[[0 0 0] [0 1 1]] [[1 0 2] [1 1 3]]]})
  (check branch-inside-loop [1 2 3 4] [{:x :one} {:x :three}]
         {:rounds [#{:x} #{:x}] :result [:one 2 :three 4]})
  (check loop-inside-branch 2 [{:x 1} {:x 2}] {:rounds [#{:x} #{:x}] :result [1 2]})
  (check loop-inside-branch 0 [] {:rounds [] :result :none})
  (check dependent-loop-bindings nil [{:x 2}] {:rounds [#{:x}] :result [2 5 10]})
  (check loop-recur-in-raw-subtree 4 [{:x :one} {:x :three}]
         {:rounds [#{:x} #{:x}] :result [:even :one :even :three]})
  (check raw-loop-after-suspension nil [{:x :a}] {:rounds [#{:x}] :result [3 :a]})
  (testing "duplicate loop bindings keep shadowing, primitive types and recur evaluation"
    (reset! events [])
    (is (= {:flow {:rounds [#{} #{}] :result 0}
            :events [:ignored :ignored]}
           {:flow (drive (mrtr/handler duplicate-loop-bindings {:provider (edn-provider)}) nil [{} {}])
            :events @events}))
    (check (assoc portable :json json-provider) duplicate-loop-bindings-portable nil [{} {}]
           {:rounds [#{} #{}] :result [0 13]}))
  (testing "loop locals that are mutable or not serializable work in process"
    (check {:kv kv-provider} dotimes-flow 2 [{:x :a} {:x :b}] {:rounds [#{:x} #{:x}] :result [[0 :a] [1 :b]]})
    (check {:kv kv-provider} doseq-flow [:p :q] [{:y 1} {:y 2}] {:rounds [#{:y} #{:y}] :result [[:p 1] [:q 2]]})))

(mrtr/defn long-loop [n]
  (loop [i 0]
    (if (< i n) (recur (inc i)) [i (:x (mrtr/=> {:x (input)}))])))

(mrtr/defn long-loop-per-iteration [n]
  (loop [i 0 acc 0]
    (cond
      (= i n) acc
      (= i 50000) (recur (inc i) (+ acc (:x (mrtr/=> {:x (input)}))))
      :else (recur (inc i) (inc acc)))))

(deftest loops-run-in-constant-stack-test
  (check long-loop 200000 [{:x :done}] {:rounds [#{:x}] :result [200000 :done]})
  (check long-loop-per-iteration 100000 [{:x 1000}] {:rounds [#{:x}] :result 100999})
  (testing "a resumed loop continues iterating without growing the stack"
    (is (= 100999 (:result (drive (mrtr/handler long-loop-per-iteration {:provider (json-provider)}) 100000 [{:x 1000}]))))))

;; --- recur and multiple arities ---------------------------------------------------------

(mrtr/defn countdown [n]
  (if (pos? n) (recur (dec n)) (mrtr/=> {:x (input)})))

(mrtr/defn variadic [& xs]
  (let [answer (:x (mrtr/=> {:x (input)}))]
    (into [answer] xs)))

(mrtr/defn variadic-recur [& xs]
  (if (seq xs) (recur (next xs)) (mrtr/=> {:x (input)})))

(mrtr/defn arities
  "Docstring" {:custom true}
  ([] (arities 1))
  ([n] (loop [i n] (if (pos? i) (recur (dec i)) [n (:x (mrtr/=> {:x (input)}))]))))

(mrtr/defn primitive-params [^long n]
  (let [answer (:x (mrtr/=> {:x (input)}))]
    (+ n (long answer))))

(deftest recur-and-arity-test
  (check countdown 100000 [{:x 1}] {:rounds [#{:x}] :result {:x 1}})
  (doseq [[provider-name make] portable]
    (testing (name provider-name)
      (let [wrapped (mrtr/handler variadic {:provider (make)})
            token (:request-state (wrapped (request) 1 2 3))]
        (is (= [:a 1 2 3] (wrapped (request token {:x :a}) ::retry))))
      (let [wrapped (mrtr/handler variadic-recur {:provider (make)})]
        (is (c/input-required? (wrapped (request) 1 2 3))))
      (let [wrapped (mrtr/handler arities {:provider (make)})
            r1 (wrapped (request))
            r2 (wrapped (request) 5)]
        (is (= [[1 :a] [5 :b]]
               [(wrapped (request (:request-state r1) {:x :a})) (wrapped (request (:request-state r2) {:x :b}))])))))
  (is (= {:custom true :doc "Docstring"} (select-keys (meta #'arities) [:custom :doc])))
  (check primitive-params 5 [{:x 2}] {:rounds [#{:x}] :result 7})
  (testing "handler fixed and variadic arities pass arguments to additional-binding and validate responses"
    (let [seen (atom [])
          wrapped (mrtr/handler variadic
                                {:provider (edn-provider)
                                 :additional-binding (fn [_ & args]
                                                       (swap! seen conj (vec args))
                                                       (count args))})
          r0 (wrapped (request))
          r1 (wrapped (request) :a)
          r2 (wrapped (request) :a :b)
          r3 (wrapped (request) :a :b :c)]
      (is (= {:results [[:x0] [:x1 :a] [:x2 :a :b] [:x3 :a :b :c]]
              :invalid [-32602 -32602 -32602]
              :seen [[] [:a] [:a :b] [:a :b :c] [] [:retry] [:r1 :r2] [:r1 :r2 :r3]]}
             {:results [(wrapped (request (:request-state r0) {:x :x0}))
                        (wrapped (request (:request-state r1) {:x :x1}) :retry)
                        (wrapped (request (:request-state r2) {:x :x2}) :r1 :r2)
                        (wrapped (request (:request-state r3) {:x :x3}) :r1 :r2 :r3)]
              :invalid [(:code (wrapped (request nil [])))
                        (:code (wrapped (request nil []) :a))
                        (:code (wrapped (request nil []) :a :b))]
              :seen @seen})))))

;; --- macros, statements and mixed control flow -------------------------------------------

(mrtr/defn statements [_]
  (do (mrtr/=> {:ignored (input)})
      (event! :between)
      (mrtr/=> {:also-ignored (input)})
      :done))

(mrtr/defn macro-mix [m]
  (let [answer (:x (mrtr/=> {:x (input)}))]
    [(cond-> m answer (assoc :answer answer))
     (some-> answer inc)
     (map #(* % answer) [1 2])
     (when answer (event! :when) (* 2 answer))
     (case (mod answer 3) 0 :zero 1 :one :two)
     (for [i (range 2)] (+ i answer))]))

(mrtr/defn letfn-and-recur [n]
  (if (pos? n)
    (letfn [(g [x] x)] (recur (g (dec n))))
    (mrtr/=> {:x (input)})))

(mrtr/defn primitive-loop [n]
  (loop [i (long 0) total (long 0)]
    (if (< i n)
      (recur (inc i) (+ total (long (:x (mrtr/=> {:x (input)})))))
      [i total])))

(mrtr/defn if-without-else [flag]
  [(if flag (:x (mrtr/=> {:x (input)}))) :after])

(mrtr/defn suspension-as-test-and-value [_]
  (let [a (mrtr/=> {:a (input)})]
    (if (:a a)
      (let [b (mrtr/=> {:b (input)})]
        (if (:b b) [:both a b] [:only-a a]))
      :neither)))

(deftest mixed-control-flow-test
  (reset! events [])
  (check {:edn edn-provider} statements nil [{} {}] {:rounds [#{:ignored} #{:also-ignored}] :result :done})
  (is (= [:between] @events))
  (check macro-mix {:m 1} [{:x 4}]
         {:rounds [#{:x}] :result [{:m 1 :answer 4} 5 [4 8] 8 :one [4 5]]})
  (check letfn-and-recur 3 [{:x 1}] {:rounds [#{:x}] :result {:x 1}})
  (check primitive-loop 3 [{:x 1} {:x 2} {:x 3}] {:rounds [#{:x} #{:x} #{:x}] :result [3 6]})
  (check if-without-else true [{:x 1}] {:rounds [#{:x}] :result [1 :after]})
  (check if-without-else false [] {:rounds [] :result [nil :after]})
  (are [answers expected]
       (= expected (drive (mrtr/handler suspension-as-test-and-value {:provider (edn-provider)}) nil answers))
    [{:a 1} {:b 2}] {:rounds [#{:a} #{:b}] :result [:both {:a 1} {:b 2}]}
    [{:a 1} {}] {:rounds [#{:a} #{:b}] :result [:only-a {:a 1}]}
    [{}] {:rounds [#{:a}] :result :neither}))

;; --- unsupported and supported boundaries ----------------------------------------------------

(deftest unsupported-suspension-test
  (testing "suspension crossing a boundary fails compilation with a clear type"
    (are [form] (= ::mrtr/unsupported-suspension (error-type form))
      '(mrtr/defn bad [] (fn [] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (map (fn [x] (mrtr/=> {:a (input)})) [1]))
      '(mrtr/defn bad [] (for [x [1]] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (try (mrtr/=> {:a (input)}) (finally nil)))
      '(mrtr/defn bad [] (try (mrtr/=> {:a (input)}) (catch Exception _ nil)))
      '(mrtr/defn bad [] (with-open [r (java.io.StringReader. "")] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (binding [*print-length* 1] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (with-redefs [event! identity] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (locking events (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (letfn [(f [] (mrtr/=> {:a (input)}))] (f)))
      '(mrtr/defn bad [] (future (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (delay (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (lazy-seq [(mrtr/=> {:a (input)})]))
      '(mrtr/defn bad [] (reify Object (toString [_] (str (mrtr/=> {:a (input)})))))
      '(mrtr/defn bad [] ^{:m (mrtr/=> {:a (input)})} [1 2])
      '(mrtr/defn bad [] ^{:m (mrtr/=> {:a (input)})} [1 2])
      '(mrtr/defn bad [] ^{:m (mrtr/=> {:a (input)})} {:k 1})
      '(mrtr/defn bad [] ^{:m (mrtr/=> {:a (input)})} #{1})
      '(mrtr/defn bad [] ^{:m (mrtr/=> {:a (input)})} (fn [x] x))
      '(mrtr/defn bad [] ^{:m {:nested (mrtr/=> {:a (input)})}} [1])
      '(mrtr/defn bad [] ^{:m (mrtr/=> {:b (input)})} [(mrtr/=> {:a (input)})])
      '(mrtr/defn bad [] ^{:m 1} (fn [] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] ^{:m 1} (reify Object (toString [_] (str (mrtr/=> {:a (input)})))))
      '(mrtr/defn bad [lock] (monitor-enter lock) (mrtr/=> {:a (input)}) (monitor-exit lock))
      '(mrtr/defn bad [lock] (mrtr/=> {:a (input)}) (monitor-exit lock))
      '(mrtr/defn bad [] (monitor-enter (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [] (monitor-exit (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_ {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x)
      '(mrtr/defn bad [_ {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x)
      '(mrtr/defn bad [_ [{:keys [x] :or {x (mrtr/=> {:a (input)})}}]] x)
      '(mrtr/defn bad [_ {x (mrtr/=> {:a (input)})}] x)
      '(mrtr/defn bad [_ & {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x)
      '(mrtr/defn bad ([_] nil) ([_ {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x))
      '(mrtr/defn bad [_ x] {:pre [(mrtr/=> {:a (input)})]} x)
      '(mrtr/defn bad [_ x] {:pre [(mrtr/=> {:a (input)})]} x)
      '(mrtr/defn bad [_ x] {:post [(mrtr/=> {:a (input)})]} x)
      '(mrtr/defn bad [_ x] {:post [(mrtr/=> {:a (input)})]} x)
      '(mrtr/defn bad ([_] nil) ([_ {:keys [x]}] {:pre [(mrtr/=> {:a (input)})]} x))
      '(mrtr/defn bad ([_] nil) ([_ x] {:post [(and % (mrtr/=> {:a (input)}))]} x))))
  (testing "recur to the function after a suspension"
    (are [form] (= ::mrtr/unsupported-suspension (error-type form))
      '(mrtr/defn bad [n] (do (mrtr/=> {:a (input)}) (recur (dec n))))
      '(mrtr/defn bad [n] (let [a (mrtr/=> {:a (input)})] (if a (recur (dec n)) n)))
      '(mrtr/defn bad [n] (if (:a (mrtr/=> {:a (input)})) (recur (dec n)) n))))
  (testing "=> outside mrtr/defn or in var metadata"
    (are [form] (not= ::no-error (error-type form))
      '(mrtr/=> {:a (input)})
      '(defn bad [] (mrtr/=> {:a (input)}))
      '(mrtr/defn bad {:custom (mrtr/=> {:a (input)})} [_] :ok)
      '(mrtr/defn bad ([_] :ok) {:custom (mrtr/=> {:a (input)})}))))

(deftest failed-definition-preserves-namespace-test
  (let [test-ns (create-ns (gensym "mrtr-compile-test-"))]
    (try
      (binding [*ns* test-ns *err* (StringWriter.)]
        (refer 'clojure.core :only '[identity])
        (intern test-ns (with-meta 'existing {:doc "Original doc" :private true}) (constantly :original))
        (intern test-ns (with-meta 'declared {:declared true}))
        (let [names '[fresh existing declared identity String]
              mappings #(select-keys (ns-map test-ns) names)
              before (mappings)
              metadata #(mapv (comp meta (mappings)) '[existing declared])
              before-meta (metadata)]
          (doseq [name names]
            (testing (str name)
              (is (thrown? Compiler$CompilerException
                           (macroexpand-1 `(mrtr/defn ~(with-meta name {:doc "Replacement doc"})
                                             [n#] (mrtr/=> {}) (recur (dec n#))))))))
          (is (= [before before-meta :original]
                 [(mappings) (metadata) ((get (mappings) 'existing))])))
        (let [f (eval `(mrtr/defn ~'fresh [n#] (if (pos? n#) (~'fresh (dec n#)) :done)))]
          (is (= :done (f 2)))))
      (finally (remove-ns (ns-name test-ns))))))

(mrtr/defn supported-boundaries [x]
  (let [before (try (inc x) (finally (event! :finally)))
        read (with-open [r (java.io.StringReader. "text")] (slurp r))
        bound (binding [*print-length* 3] *print-length*)
        locked (locking events :locked)
        answer (:a (mrtr/=> {:a (input)}))
        after (try (str answer) (catch Exception _ :never))
        locked-after (locking events [:locked-after answer])
        f (fn [y] [y answer before])
        lazy (doall (for [i (range 2)] [i answer]))]
    [before read bound locked after locked-after (f :y) lazy (letfn [(g [] answer)] (g))]))

(mrtr/defn locking-with-suspending-target [_]
  (locking (:lock (mrtr/=> {:lock (input)}))
    :locked-target))

(mrtr/defn prepost-with-suspending-body [x]
  {:pre [(pos? x)]
   :post [(string? %)]}
  (:a (mrtr/=> {:a (input)})))

(mrtr/defn map-returning-pre-key [_]
  {:pre (:a (mrtr/=> {:a (input)}))})

(mrtr/defn closure-before-suspension [x]
  (let [f (fn [y] (+ x y))]
    (f (:a (mrtr/=> {:a (input)})))))

(deftest supported-boundaries-test
  (reset! events [])
  (check supported-boundaries 1 [{:a :ans}]
         {:rounds [#{:a}]
          :result [2 "text" 3 :locked ":ans" [:locked-after :ans] [:y :ans 2] [[0 :ans] [1 :ans]] :ans]})
  (is (= (repeat 3 :finally) @events) "finally runs once per provider, before the suspension")
  (testing "locking works when the lock expression itself suspends"
    (check {:kv kv-provider} locking-with-suspending-target nil [{:lock (Object.)}]
           {:rounds [#{:lock}] :result :locked-target}))
  (testing ":pre/:post assertions around a suspending body and map-returning bodies work"
    (check prepost-with-suspending-body 1 [{:a "ok"}] {:rounds [#{:a}] :result "ok"})
    (is (thrown? AssertionError (drive (mrtr/handler prepost-with-suspending-body {:provider (edn-provider)}) 0 [{:a "ok"}])))
    (is (thrown? AssertionError (drive (mrtr/handler prepost-with-suspending-body {:provider (edn-provider)}) 1 [{:a 123}])))
    (check map-returning-pre-key nil [{:a 42}] {:rounds [#{:a}] :result {:pre 42}}))
  (testing "a closure captured across a suspension needs process-local storage"
    (check {:kv kv-provider} closure-before-suspension 5 [{:a 2}] {:rounds [#{:a}] :result 7})
    (is (thrown? Exception (drive (mrtr/handler closure-before-suspension {:provider (edn-provider)}) 5 [{:a 2}])))))

;; --- invalid input -----------------------------------------------------------------

(mrtr/defn invalid-value [_] (mrtr/=> {:a 42}))
(mrtr/defn invalid-key [_] (mrtr/=> {1 (input)}))
(mrtr/defn non-map [_] (mrtr/=> [(input)]))
(mrtr/defn colliding-keys [requests] (mrtr/=> requests))

(deftest invalid-input-test
  (are [f] (= ::mrtr/invalid-input
              (try ((mrtr/handler f) (request) nil)
                   (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
    invalid-value invalid-key non-map))

(deftest input-key-collisions-test
  (doseq [requests [{:x (input) "x" (input)}
                    {:ns/x (input) "ns/x" (input)}]]
    (is (= ::mrtr/invalid-input
           (try ((mrtr/handler colliding-keys) (request) requests)
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
  (check colliding-keys {:x (input) "y" (input) :ns/x (input)}
         [{"x" 1 "y" 2 "ns/x" 3}]
         {:rounds [#{:x "y" :ns/x}] :result {:x 1 "y" 2 :ns/x 3}}))

;; --- direct calls and composition --------------------------------------------------------

(mrtr/defn pure-with-control-flow [n]
  (let [v (if (pos? n) (loop [i 0 acc 0] (if (< i n) (recur (inc i) (+ acc i)) acc)) :none)]
    (if (= v 3) (mrtr/=> {:x (input)}) [:value v])))

(mrtr/defn factorial [n]
  (if (zero? n) 1 (* n (factorial (dec n)))))

(mrtr/defn helper [x]
  (let [answer (:h (mrtr/=> {:h (input)}))]
    [:helper x answer]))

(mrtr/defn caller [x]
  (let [prepared (inc (factorial 3))]
    (if (pos? x) (helper (+ x prepared)) :none)))

(deftest direct-calls-and-composition-test
  (testing "mrtr/defn functions can be called directly"
    (is (= [[:value 6] [:value :none] true 120]
           [(pure-with-control-flow 4) (pure-with-control-flow 0)
            (c/input-required? (pure-with-control-flow 3)) (factorial 5)])))
  (testing "a helper's suspension can be returned from the caller's tail"
    (check caller 1 [{:h :answer}] {:rounds [#{:h}] :result [:helper 8 :answer]})
    (check caller 0 [] {:rounds [] :result :none})))

;; --- async ---------------------------------------------------------------------------

(mrtr/defn async-start [x]
  (CompletableFuture/completedFuture [x (:a (mrtr/=> {:a (input)}))]))

(mrtr/defn async-each-step [x]
  (let [a (:a (mrtr/=> {:a (input)}))]
    (CompletableFuture/completedFuture [x a])))

(def executor (Executors/newFixedThreadPool 4))

(mrtr/defn async-helper-result [x]
  (CompletableFuture/supplyAsync (reify Supplier (get [_] (helper x))) executor))

(deftest async-test
  (check async-start 1 [{:a 2}] {:rounds [#{:a}] :result [1 2]})
  (check async-each-step 1 [{:a 2}] {:rounds [#{:a}] :result [1 2]})
  (testing "a suspension returned inside a future is encoded when it completes"
    (check async-helper-result 3 [{:h :h}] {:rounds [#{:h}] :result [:helper 3 :h]})))

;; --- type hints ------------------------------------------------------------------------

(deftest return-hints-test
  (are [source] (= ::mrtr/unsupported-return-hint (error-type source))
    '(mrtr/defn bad-return ^long [_ x] (mrtr/=> {}) (long x))
    '(mrtr/defn ^double bad-return [_ x] (mrtr/=> {}) (double x))
    '(mrtr/defn bad-return ^"long" [_ x] (mrtr/=> {}) (long x))
    '(mrtr/defn ^String bad-return [_ x] (mrtr/=> {}) (str x))
    '(mrtr/defn bad-return ^String [_ x] (mrtr/=> {}) (str x))
    '(mrtr/defn bad-return {:tag String} [_ x] (mrtr/=> {}) (str x))
    '(mrtr/defn bad-return ([_ x] (mrtr/=> {}) (str x)) {:tag String})
    '(mrtr/defn bad-return ([_] nil) (^long [_ x] (mrtr/=> {}) (long x)))
    '(mrtr/defn bad-return ([_] nil) (^"long" [_ x] (mrtr/=> {}) (long x)))
    '(mrtr/defn bad-return ([_] nil) (^String [_ x] (mrtr/=> {}) (str x)))))

(deftest array-capture-hints-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [err (java.io.StringWriter.)]
      (binding [*warn-on-reflection* true *err* err]
        (eval '(mrtr/defn array-captures [^ints xs]
                 (let [^"[Ljava.lang.String;" strings (into-array String ["abc"])]
                   (mrtr/=> {})
                   [(aget xs 0) (.length ^String (aget strings 0))
                    (alength (if true xs (do (mrtr/=> {}) xs)))]))))
      (is (= "" (str err)))
      (check {:kv kv-provider} (deref (resolve 'array-captures)) (int-array [7 8]) [{}]
             {:rounds [#{}] :result [7 3 2]}))))

(deftest no-reflection-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [err (java.io.StringWriter.)]
      (binding [*warn-on-reflection* true *err* err]
        (eval '(mrtr/defn hinted-flow [^String s]
                 (let [answer (mrtr/=> {:a (input)})
                       upper (.toUpperCase s)]
                   [(.length upper)
                    (.indexOf (.toUpperCase s) ^String (:x (:a (mrtr/=> {:a (input)}))))
                    (loop [^String acc s i 0]
                      (if (< i 2) (recur (.concat acc (str (:y (mrtr/=> {:y (input)})))) (inc i)) (.length acc)))
                    (:a answer)]))))
      (is (= "" (str err)))
      (check {:kv kv-provider} (deref (resolve 'hinted-flow)) "abc" [{:a 1} {:a {:x "B"}} {:y "d"} {:y "e"}]
             {:rounds [#{:a} #{:a} #{:y} #{:y}] :result [3 1 5 1]}))))

(deftest branch-local-type-hints-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [eval-checked (fn [form]
                         (let [err (StringWriter.)
                               out (StringWriter.)
                               val (binding [*warn-on-reflection* true *err* err *out* out]
                                     (eval form))]
                           {:val val :err (str err) :out (str out)}))
          run (fn [sym args answers]
                (drive (mrtr/handler (deref (resolve sym)) {:provider (kv-provider)}) args answers))]
      (testing "branch-local and method-arg hints do not poison unhinted or broader bindings"
        (let [{:keys [err out]}
              (eval-checked
               '(do
                  (mrtr/defn branch-hint-param [[flag x]]
                    (let [y (if flag x (identity x))]
                      (mrtr/=> {})
                      (if flag
                        [(.length ^String x) (.length ^String y)]
                        [(.toString x) (str (.append (StringBuilder.) y))])))
                  (mrtr/defn branch-narrow-charseq [[flag ^CharSequence cs]]
                    (mrtr/=> {})
                    (if flag
                      (.toUpperCase ^String cs)
                      (.length cs)))
                  (mrtr/defn branch-method-arg-tag [[flag x]]
                    (mrtr/=> {})
                    (if flag
                      (.concat "pre-" x)
                      (.toString x)))
                  (mrtr/defn branch-nested-and-join [[flag x]]
                    (let [v (if flag
                              [(mrtr/=> {:a (input)}) (.length ^String x)]
                              [(mrtr/=> {:b (input)}) (.toString x)])]
                      (if flag
                        [v (.toUpperCase ^String x)]
                        [v (.toString x)])))
                  (mrtr/defn branch-loop-and-shadow [[flag x]]
                    (loop [acc [] i 0]
                      (if (< i 2)
                        (do (mrtr/=> {})
                            (let [item (if flag
                                         (.length ^String x)
                                         [(let [^String x (str x)]
                                            (mrtr/=> {})
                                            (.length x))
                                          (.toString x)])]
                              (recur (conj acc item) (inc i))))
                        acc)))))]
          (is (= {:err "" :out ""
                  :param-str {:rounds [#{}] :result [3 3]}
                  :param-long {:rounds [#{}] :result ["41" "41"]}
                  :charseq-str {:rounds [#{}] :result "ABC"}
                  :charseq-sb {:rounds [#{}] :result 3}
                  :method-str {:rounds [#{}] :result "pre-abc"}
                  :method-long {:rounds [#{}] :result "41"}
                  :nested-str {:rounds [#{:a}] :result [[{:a 1} 3] "ABC"]}
                  :nested-long {:rounds [#{:b}] :result [[{:b 2} "41"] "41"]}
                  :loop-str {:rounds [#{} #{}] :result [3 3]}
                  :loop-long {:rounds [#{} #{} #{} #{}] :result [[2 "41"] [2 "41"]]}}
                 {:err err :out out
                  :param-str (run 'branch-hint-param [true "abc"] [{}])
                  :param-long (run 'branch-hint-param [false 41] [{}])
                  :charseq-str (run 'branch-narrow-charseq [true "abc"] [{}])
                  :charseq-sb (run 'branch-narrow-charseq [false (StringBuilder. "abc")] [{}])
                  :method-str (run 'branch-method-arg-tag [true "abc"] [{}])
                  :method-long (run 'branch-method-arg-tag [false 41] [{}])
                  :nested-str (run 'branch-nested-and-join [true "abc"] [{:a 1}])
                  :nested-long (run 'branch-nested-and-join [false 41] [{:b 2}])
                  :loop-str (run 'branch-loop-and-shadow [true "abc"] [{} {}])
                  :loop-long (run 'branch-loop-and-shadow [false 41] [{} {} {} {}])}))))
      (testing "surrounding &env locals keep their binding hints across branch-local casts"
        (let [{:keys [err out]}
              (eval-checked
               '(let [u (identity 41)
                      ^CharSequence cs (identity (StringBuilder. "abc"))]
                  (mrtr/defn branch-hint-env [flag]
                    (mrtr/=> {})
                    (if flag
                      [(.length ^String u) (.toUpperCase ^String cs)]
                      [(.toString u) (.length cs)]))))]
          (is (= {:err "" :out ""
                  :run {:rounds [#{}] :result ["41" 3]}}
                 {:err err :out out
                  :run (run 'branch-hint-env false [{}])}))))
      (testing "widening first references do not drop binding hints"
        (let [{:keys [err out]}
              (eval-checked
               '(let [^String env-s (identity "env")]
                  (mrtr/defn callsite-widened-hints [^String s ^String/1 xs]
                    (mrtr/=> {})
                    [(.getClass s) (.length s)
                     (alength xs) (String/join "," xs)
                     ^Object env-s (.length env-s)])))]
          (is (= {:err "" :out ""
                  :run {:rounds [#{}] :result [String 3 2 "a,b" "env" 3]}}
                 {:err err :out out
                  :run (drive (mrtr/handler (fn [[s xs]] ((deref (resolve 'callsite-widened-hints)) s xs))
                                            {:provider (kv-provider)})
                              ["abc" (into-array String ["a" "b"])]
                              [{}])})))))))

;; --- surrounding locals ---------------------------------------------------------------------

(deftest surrounding-locals-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (eval '(let [unserializable (Object.) prefix "p-"]
             (mrtr/defn with-env [x]
               (let [answer (:a (mrtr/=> {:a (input)}))]
                 [(str prefix x answer) (some? unserializable)]))))
    (testing "unserializable surrounding locals work with process-local storage"
      (check {:kv kv-provider} (deref (resolve 'with-env)) "x" [{:a "y"}]
             {:rounds [#{:a}] :result ["p-xy" true]})
      (is (thrown? Exception
                   (drive (mrtr/handler (deref (resolve 'with-env)) {:provider (edn-provider)}) "x" [{:a "y"}]))))))

(deftest surrounding-locals-survive-redefinition-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source '(fn [prefix object]
                    (mrtr/defn repeatable-env [x]
                      (loop [i 0 answers []]
                        (if (< i 2)
                          (let [answer (:a (mrtr/=> {:a (input)}))]
                            (recur (inc i) (conj answers [prefix x answer])))
                          [object answers]))))
          define (eval source)
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/repeatable-env"]
      (doseq [[provider-name make] (assoc portable :json json-provider)]
        (testing (name provider-name)
          (let [original (if (= :kv provider-name) (Object.) "original")
                _ (define "first" original)
                ids (analysis/registered-ids owner)
                wrapped (mrtr/handler (deref (resolve 'repeatable-env)) {:provider (make)})
                token (:request-state (wrapped (request) "x"))
                _ (define "second" "replacement")
                next-round (wrapped (request token {:a 1}) nil)
                [object answers] (wrapped (request (:request-state next-round) {:a 2}) nil)]
            (is (= {:ids ids :original? true :answers [["first" "x" 1] ["first" "x" 2]]}
                   {:ids (analysis/registered-ids owner)
                    :original? (if (= :kv provider-name) (identical? original object) (= original object))
                    :answers answers}))))))))

(deftest surrounding-local-type-hints-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [eval-no-reflection (fn [form]
                               (let [err (java.io.StringWriter.)
                                     out (java.io.StringWriter.)
                                     val (binding [*warn-on-reflection* true *err* err *out* out]
                                           (eval form))]
                                 {:val val :err (str err) :out (str out)}))]
      (testing "explicitly hinted and compiler-inferred surrounding let locals avoid reflection"
        (let [{:keys [err out]}
              (eval-no-reflection
               '(let [^CharSequence cs (identity "abc")
                      lit "hi"
                      sb (StringBuilder. "yo")
                      inferred-arr (int-array [7 8])
                      ^ints hinted-arr (identity (int-array [9 10 11]))
                      ^"[Ljava.lang.String;" str-arr (into-array String ["abcd"])
                      ^String/1 str-arr12 (into-array String ["xyz"])]
                  (mrtr/defn surrounding-hinted-let [_]
                    (let [before (.length cs)
                          derived (.toUpperCase lit)]
                      (mrtr/=> {})
                      [before
                       (.length cs)
                       (.toUpperCase ^String cs)
                       (.length derived)
                       (.length sb)
                       (alength inferred-arr)
                       (aget hinted-arr 2)
                       (.length ^String (aget str-arr 0))
                       (.length ^String (aget str-arr12 0))]))))]
          (is (= {:err "" :out ""
                  :run {:rounds [#{}] :result [3 3 "ABC" 2 2 2 11 4 3]}}
                 {:err err :out out
                  :run (drive (mrtr/handler (deref (resolve 'surrounding-hinted-let)) {:provider (kv-provider)}) nil [{}])}))))
      (testing "hinted outer fn parameters, primitive params, and catch bindings"
        (let [{:keys [val err out]}
              (eval-no-reflection
               '(fn [^String s ^ints xs ^long n]
                  (try
                    (throw (IllegalArgumentException. "boom"))
                    (catch IllegalArgumentException e
                      (mrtr/defn surrounding-hinted-fn [_]
                        (mrtr/=> {})
                        [(.length s) (aget xs 0) (+ n 1) (.getMessage e)])))))]
          (val "hello" (int-array [42]) 5)
          (is (= {:err "" :out ""
                  :run {:rounds [#{}] :result [5 42 6 "boom"]}}
                 {:err err :out out
                  :run (drive (mrtr/handler (deref (resolve 'surrounding-hinted-fn)) {:provider (kv-provider)}) nil [{}])}))))
      (testing "edge cases: primitive, nil/void, case test, shadowed, and unused bad-tag surrounding locals"
        (let [{:keys [err out]}
              (eval-no-reflection
               '(let [n 42
                      nil-val nil
                      void-val (.setLength (StringBuilder. "x") 0)
                      ^String tag-in-case (identity "a")
                      ^String shadowed (identity "outer")
                      ^NonExistentClass unused (identity 1)]
                  (mrtr/defn surrounding-edge-cases [^StringBuilder shadowed]
                    (case tag-in-case
                      "a" (do (mrtr/=> {})
                              [(+ n 1) nil-val void-val (.length tag-in-case) (.length shadowed)])
                      :other))))]
          (is (= {:err "" :out ""
                  :run {:rounds [#{}] :result [43 nil nil 1 4]}}
                 {:err err :out out
                  :run (drive (mrtr/handler (deref (resolve 'surrounding-edge-cases)) {:provider (kv-provider)})
                              (StringBuilder. "four") [{}])})))))))

;; --- serialization -------------------------------------------------------------------------

(deftest json-provider-test
  (testing "loops, joins and expressions survive a JSON round trip"
    (are [f args answers expected]
         (= expected (drive (mrtr/handler f {:provider (json-provider)}) args answers))
      collect 2 [{:x 1} {:x 2}] {:rounds [#{:x} #{:x}] :result [1 2]}
      nested-loops [1 2] [{:x 10} {:x 11}] {:rounds [#{:x} #{:x}] :result [[[0 0 10] [0 1 11]]]}
      three-branches [true false true] (repeat {:a 1 :b 2 :c 3 :d 4})
      {:rounds [#{:a} #{:c} #{:d}] :result [1 2 3 4]}
      many-locals (vec (range 13)) [{:x 13}] {:rounds [#{:x}] :result (vec (range 14))}
      mixed-keys nil [{:kw 1 "str" 2 :ns/kw 3}] {:rounds [#{:kw "str" :ns/kw}] :result {:kw 1 "str" 2 :ns/kw 3}})))

;; --- tokens --------------------------------------------------------------------------------

(deftest tokens-are-reusable-test
  (doseq [[provider-name make] portable]
    (testing (name provider-name)
      (let [wrapped (mrtr/handler code-after-branch {:provider (make)})
            token (:request-state (wrapped (request) true))
            r1 (wrapped (request token {:a 1}) nil)
            r2 (wrapped (request token {:a 2}) nil)]
        (is (= [[1 :z] [2 :z]]
               [(wrapped (request (:request-state r1) {:z :z}) nil)
                (wrapped (request (:request-state r2) {:z :z}) nil)]))))))

(deftest concurrent-chains-test
  (let [wrapped (mrtr/handler collect)
        results (->> (range 50)
                     (map (fn [i] (future (:result (drive wrapped 3 (map #(hash-map :x [i %]) (range 3)))))))
                     doall
                     (mapv deref))]
    (is (= (mapv (fn [i] (mapv #(vector i %) (range 3))) (range 50)) results))))

(deftest invalid-tokens-test
  (let [p (edn-provider)
        wrapped (mrtr/handler collect {:provider p})
        binding {:operation default-operation :additional nil}]
    (are [token expected]
         (= expected (try (wrapped (request token nil) nil)
                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys []}) ::mrtr/unknown-continuation
      (state/emit-state p binding {:continuation 5}) ::mrtr/invalid-continuation
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys "bad"}) ::mrtr/invalid-continuation
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys [[true nil]]}) ::mrtr/invalid-continuation
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys [[false "x"] [true "x"]]}) ::mrtr/invalid-continuation
      (state/emit-state p binding "garbage") ::mrtr/invalid-continuation
      "garbage" ::state/invalid-state))
  (testing "expired tokens never restart the chain"
    (let [wrapped (mrtr/handler collect {:provider (state/kv-provider (state/memory-store))})
          token (:request-state (wrapped (request) 2))]
      (is (= ::state/invalid-state
             (try (with-redefs [state/now #(+ (System/currentTimeMillis) (* 2 state/default-ttl-ms))]
                    (wrapped (request token {:x 1}) nil))
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))

(deftest ordinary-results-pass-through-test
  (are [result] (= result ((mrtr/handler (fn [& _] result)) (request) nil))
    nil false {:done true} (c/input-required nil "application state"))
  (let [failure (ex-info "failure" {})]
    (is (identical? failure
                    (try @((mrtr/handler (fn [& _] (CompletableFuture/failedFuture failure))) (request) nil)
                         (catch java.util.concurrent.ExecutionException e (.getCause e)))))))

;; --- bindings ------------------------------------------------------------------------------

(deftest operation-and-additional-binding-test
  (doseq [[provider-name make] portable]
    (testing (name provider-name)
      (let [calls (atom 0)
            wrapped (mrtr/handler async-start
                                  {:provider (make)
                                   :additional-binding (fn [r _] (swap! calls inc) {:principal (:principal (c/transport-meta r))})})
            metadata {::mcp/operation {:method "tools/call" :name "a"} :principal "alice"}
            r (resolved (wrapped (request nil nil metadata) 10))
            denied (mapv (fn [m] (try (wrapped (request (:request-state r) {} m) 999)
                                      (catch clojure.lang.ExceptionInfo e
                                        (select-keys (ex-data e) [:type :reason]))))
                         [(assoc metadata :principal "bob")
                          (assoc metadata ::mcp/operation {:method "tools/call" :name "b"})
                          (dissoc metadata ::mcp/operation)
                          (assoc metadata ::mcp/operation nil)
                          (assoc metadata ::mcp/operation {})])
            missing-initial (mapv (fn [m] (try (wrapped (request nil nil m) 10)
                                               (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
                                  [(dissoc metadata ::mcp/operation)
                                   (assoc metadata ::mcp/operation nil)
                                   (assoc metadata ::mcp/operation {})])]
        (is (= {:denied [{:type ::state/invalid-state :reason :binding-mismatch}
                         {:type ::state/invalid-state :reason :binding-mismatch}
                         {:type ::mrtr/missing-operation}
                         {:type ::mrtr/missing-operation}
                         {:type ::mrtr/missing-operation}]
                :missing-initial [::mrtr/missing-operation ::mrtr/missing-operation ::mrtr/missing-operation]
                :result [10 true]
                :calls 4}
               {:denied denied
                :missing-initial missing-initial
                :result (resolved (wrapped (request (:request-state r) {:a true} metadata) 999))
                :calls @calls}))))))

(deftest operation-metadata-test
  (doseq [[method params expected] [["tools/call" {:name "tool"} {:method "tools/call" :name "tool"}]
                                    ["prompts/get" {:name "prompt"} {:method "prompts/get" :name "prompt"}]
                                    ["resources/read" {:uri "test://r"} {:method "resources/read" :uri "test://r"}]
                                    ["tools/list" {} {:method "tools/list"}]]]
    (let [seen (atom nil)]
      (rpc/handle-parsed {:id 1 :method method :params params :item-type :request}
                         {method [(fn [_ metadata _] (reset! seen (::mcp/operation metadata)) {}) :request]}
                         (atom {}) {::mcp/operation {:method "forged"}})
      (is (= expected @seen)))))

;; --- loading -------------------------------------------------------------------------------

(deftest literal-symbols-affect-continuation-identity-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [owner "org.clojars.roklenarcic.mcp-server.mrtr-test/literal-symbol"
          define (fn [value]
                   (eval `(mrtr/defn ~'literal-symbol [~'_]
                            (mrtr/=> {})
                            '~value))
                   (analysis/registered-ids owner))]
      (doseq [[before after] [['x__1__auto__ 'y__2__auto__]
                              ['x__mrtr__1 'x__mrtr__2]
                              ['(analysis/suspend-portable "id" [] '[x__1__auto__] {})
                               '(analysis/suspend-portable "id" [] '[y__2__auto__] {})]]]
        (let [ids (define before)
              wrapped (mrtr/handler (deref (resolve 'literal-symbol)))
              token (:request-state (wrapped (request) nil))]
          (is (= {:changed? true :old-token ::mrtr/unknown-continuation}
                 {:changed? (not= ids (define after))
                  :old-token (try (wrapped (request token {}) nil)
                                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))})))))))

(deftest portable-generated-capture-names-keep-ids-stable-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source '(mrtr/defn portable-generated [_]
                    [(inc 1) (mrtr/=> {}) (mrtr/=> {})])
          _ (eval source)
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/portable-generated"
          ids (analysis/registered-ids owner)
          wrapped (mrtr/handler (deref (resolve 'portable-generated)) {:provider (edn-provider)})
          token (:request-state (wrapped (request) nil))]
      (eval source)
      (let [next-round (wrapped (request token {}) nil)]
        (is (= {:ids ids :result [2 {} {}]}
               {:ids (analysis/registered-ids owner)
                :result (wrapped (request (:request-state next-round) {}) nil)}))))))

(deftest capture-traversal-preserves-layout-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [capture-var (ns-resolve 'org.clojars.roklenarcic.mcp-server.mrtr.compiler 'capture-info)
          capture-fn @capture-var
          hint-fn (deref (ns-resolve 'org.clojars.roklenarcic.mcp-server.mrtr.compiler 'hinted))
          reference (fn [tree]
                      (let [binding-nodes (into {} (for [n (ast/nodes tree)
                                                         :when (= :binding (:op n))]
                                                     [(:name n) n]))]
                        (into {}
                              (for [node (ast/nodes tree)
                                    :when (and (= :invoke (:op node))
                                               (#{#'compiler/suspension #'compiler/loop-entry #'compiler/join-entry}
                                                (get-in node [:fn :var])))
                                    :let [[id a b] (:args node)
                                          callback (if (= #'compiler/suspension (get-in node [:fn :var])) b a)
                                          nodes (ast/nodes callback)
                                          bound (set (map :name (filter #(= :binding (:op %)) nodes)))]]
                                [(:form id) (->> nodes
                                                 (filter #(and (= :local (:op %)) (not (bound (:name %)))))
                                                 (reduce (fn [[seen locals] local]
                                                           (if (seen (:name local)) [seen locals]
                                                               [(conj seen (:name local)) (conj locals local)]))
                                                         [#{} []])
                                                 second
                                                 (mapv #(let [s (hint-fn (with-meta (:form %) nil)
                                                                         (or (get binding-nodes (:name %))
                                                                             {:tag (:o-tag %)}))]
                                                          [s (:tag (meta s))])))]))))
          layouts #(into {} (map (fn [[id locals]] [id (mapv (fn [s] [s (:tag (meta s))]) locals)])) %)]
      (with-redefs-fn {capture-var (fn [tree]
                                     (let [result (capture-fn tree)]
                                       (is (= (reference tree) (layouts result)))
                                       result))}
        #(doseq [source ['(mrtr/defn capture-order [_ ^String x y]
                            (mrtr/=> {})
                            [y (let [x :inner] (mrtr/=> {}) x) (.length x)])
                         '(mrtr/defn capture-order [_ x]
                            (loop [i 0 acc []]
                              (if (< i 2)
                                (let [answer (mrtr/=> {})]
                                  (recur (inc i) (conj acc [x answer])))
                                acc)))
                         '(mrtr/defn capture-order [_ x y]
                            (mrtr/=> {})
                            [(fn [y] [x y]) (letfn [(f [x] [x y])] (f :inner)) (mrtr/=> {})])
                         '(let [outer :value]
                            (mrtr/defn capture-order [_ flag]
                              (let [x (if flag (mrtr/=> {}) outer)]
                                [outer x (mrtr/=> {})])))
                         '(let [env-u (identity 1)
                                ^CharSequence env-cs (identity (StringBuilder. "a"))]
                            (mrtr/defn capture-order [_ flag x ^String s]
                              (mrtr/=> {})
                              (if flag
                                [(.length ^String x) (.getClass s) (.length ^String env-u) (.toUpperCase ^String env-cs)]
                                [(.toString x) (.length s) (.toString env-u) (.length env-cs)])))]]
           (eval source))))))

(deftest continuation-printer-bindings-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source "(mrtr/defn printer-stable [xs]
                    (let [ys (mapv #(+ % 1) xs)]
                      (loop [i 0]
                        (if (< i 2)
                          (do (mrtr/=> {:example/key (input)}) (recur (inc i)))
                          [ys {:example/key \"text\"}]))))"
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/printer-stable"
          _ (eval (read-string source))
          ids (analysis/registered-ids owner)
          wrapped (mrtr/handler (deref (resolve 'printer-stable)) {:provider (edn-provider)})
          token (:request-state (wrapped (request) [1 2]))]
      (binding [*print-meta* true *print-namespace-maps* true
                *print-readably* false *print-dup* true
                *print-length* 1 *print-level* 1]
        (eval (read-string source)))
      (let [next-round (wrapped (request token {:example/key :first}) nil)]
        (is (= {:ids ids :result [[2 3] {:example/key "text"}]}
               {:ids (analysis/registered-ids owner)
                :result (wrapped (request (:request-state next-round) {:example/key :second}) nil)}))))))

(def ^:dynamic *capture-layout* ['left 'right])

(defmacro layout-dependent-flow []
  `(let [~@(mapcat (fn [local] [local "value"]) *capture-layout*)
         ~'answer (mrtr/=> {})]
     [~@*capture-layout* ~'answer]))

(deftest macro-capture-layout-invalidates-tokens-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source '(mrtr/defn layout-dependent [_] (layout-dependent-flow))
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/layout-dependent"]
      (doseq [[before after] [[['left] ['left 'right]]
                              [[(with-meta 'left {:tag 'String})]
                               [(with-meta 'left {:tag 'CharSequence})]]]]
        (binding [*capture-layout* before] (eval source))
        (let [ids (analysis/registered-ids owner)
              wrapped (mrtr/handler (deref (resolve 'layout-dependent)) {:provider (edn-provider)})
              token (:request-state (wrapped (request) nil))]
          (binding [*capture-layout* after] (eval source))
          (is (= {:changed? true :old-token ::mrtr/unknown-continuation
                  :new-flow {:rounds [#{}] :result (conj (vec (repeat (count after) "value")) {})}}
                 {:changed? (not= ids (analysis/registered-ids owner))
                  :old-token (try (wrapped (request token {}) nil)
                                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
                  :new-flow (drive (mrtr/handler (deref (resolve 'layout-dependent)) {:provider (edn-provider)}) nil [{}])})))))))

(deftest downstream-step-invalidates-parent-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source '(mrtr/defn downstream-dependent [_]
                    (mrtr/=> {:first (input)})
                    (layout-dependent-flow))
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/downstream-dependent"
          _ (binding [*capture-layout* ['left]] (eval source))
          ids (analysis/registered-ids owner)
          wrapped (mrtr/handler (deref (resolve 'downstream-dependent)) {:provider (edn-provider)})
          token (:request-state (wrapped (request) nil))]
      (binding [*capture-layout* ['left 'right]] (eval source))
      (is (= {:shared-ids #{} :old-token ::mrtr/unknown-continuation}
             {:shared-ids (set (filter ids (analysis/registered-ids owner)))
              :old-token (try (wrapped (request token {}) nil)
                              (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))})))))

(deftest reload-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [source "(mrtr/defn reloadable [xs]
                    (let [ys (mapv #(+ % 1) xs)]
                      (if (seq xs) [ys (mrtr/=> {:a (input)})] :empty)))"
          owner "org.clojars.roklenarcic.mcp-server.mrtr-test/reloadable"
          _ (eval (read-string source))
          ids (analysis/registered-ids owner)
          token (:request-state ((mrtr/handler (deref (resolve 'reloadable)) {:provider (edn-provider)}) (request) [1 2]))
          ;; Another process (a fresh wrapper and reloaded code) can resume.
          resume #((mrtr/handler (fn [& _] (throw (Exception. "must not restart"))) {:provider (edn-provider)})
                   (request token {:a 3}) nil)]
      (dotimes [_ 3] (eval (read-string source)))
      (is (= [[[2 3] {:a 3}] ids] [(resume) (analysis/registered-ids owner)]))
      (testing "changing the source removes the old steps"
        (eval '(mrtr/defn reloadable [xs] xs))
        (is (= [::mrtr/unknown-continuation #{}]
               [(try (resume) (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))
                (analysis/registered-ids owner)]))))))

(defmacro with-custom-gensym [v & body]
  (let [s (gensym "customTemp")]
    `(let [~s ~v] ~@body ~s)))

(deftest macro-generated-locals-keep-ids-stable-test
  (binding [*ns* (the-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)]
    (let [owner "org.clojars.roklenarcic.mcp-server.mrtr-test/generated-locals"
          ids (fn [body]
                (eval `(mrtr/defn ~'generated-locals [~'_ ~'x] ~body))
                (analysis/registered-ids owner))]
      (testing "gensyms from case, doseq, cond->, for and destructuring do not affect ids"
        (are [body] (let [before (ids body)] (= before (ids body) (ids body)))
          '(let [[p q] x r (mrtr/=> {:a (input)})] [p q r])
          '(let [r (mrtr/=> {:a (input)})] (case x 1 r 2))
          '(let [r (mrtr/=> {:a (input)})] (doseq [i [r]] (event! i)))
          '(let [r (mrtr/=> {:a (input)})] (cond-> r x vector))
          '(let [r (mrtr/=> {:a (input)})] (for [i [r] :let [{:keys [k]} i]] k))
          '(let [{:keys [a]} (mrtr/=> {:a (input)})] (if-let [b a] (mrtr/=> {:b (input)}) a))))
      (testing "macro-generated locals captured across nested => keep ids stable"
        (are [body] (let [before (ids body)] (= before (ids body) (ids body)))
          '(doseq [i x] (mrtr/=> {:a (input)}))
          '(doseq [i x] (mrtr/=> {:a (input)}) (mrtr/=> {:b (input)}))
          '(do (mrtr/=> {}) (let [{:keys [a b] :or {a (mrtr/=> {:a (input)})}} x] [a b]))
          '(let [{:keys [a b] :or {a (mrtr/=> {:a (input)}) b (mrtr/=> {:b (input)})}} x] [a b])
          '(do (mrtr/=> {}) (let [[a {:keys [b] :or {b (mrtr/=> {:b (input)})}}] x] [a b]))
          '(let [r (mrtr/=> {:r (input)})] (case x "Aa" [r (mrtr/=> {:a (input)})] "BB" [r (mrtr/=> {:b (input)})] :other))
          '(do (mrtr/=> {}) (cond-> x true (vector (mrtr/=> {:a (input)})) true (vector (mrtr/=> {:b (input)}))))
          '(do (mrtr/=> {}) (cond->> x true (conj [(mrtr/=> {:a (input)})]) true (conj [(mrtr/=> {:b (input)})])))
          '(do (mrtr/=> {}) (some-> x (vector (mrtr/=> {:a (input)})) (vector (mrtr/=> {:b (input)}))))
          '(do (mrtr/=> {}) (some->> x (conj [(mrtr/=> {:a (input)})]) (conj [(mrtr/=> {:b (input)})])))
          '(do (mrtr/=> {}) (condp = x (mrtr/=> {:a (input)}) :hit :miss))
          '(with-custom-gensym x (mrtr/=> {:a (input)}) (mrtr/=> {:b (input)}))))
      (testing "portable nested => flows resume across reloads"
        (let [resume-after-reload
              (fn [body init-arg answers]
                (reset! events [])
                (let [source `(mrtr/defn ~'generated-locals [~'x] ~body)
                      _ (eval source)
                      before (analysis/registered-ids owner)
                      wrapped (mrtr/handler (deref (resolve 'generated-locals)) {:provider (edn-provider)})
                      resumer (mrtr/handler (fn [& _] (throw (Exception. "must not restart"))) {:provider (edn-provider)})
                      first-round (wrapped (request) init-arg)]
                  (eval source)
                  (let [after (analysis/registered-ids owner)
                        result (loop [r first-round remaining (seq answers)]
                                 (if (and (c/input-required? r) remaining)
                                   (recur (resumer (request (:request-state r) (first remaining)) ::retry)
                                          (next remaining))
                                   r))]
                    {:same-ids? (= before after) :result result :events @events})))]
          (are [body init-arg answers expected] (= expected (resume-after-reload body init-arg answers))
            '(doseq [i x] (event! [i (:y (mrtr/=> {:y (input)}))]))
            '(:p :q)
            [{:y 1} {:y 2}]
            {:same-ids? true :result nil :events [[:p 1] [:q 2]]}

            '(do (mrtr/=> {:first (input)})
                 (let [{:keys [a b] :or {a (:a (mrtr/=> {:a (input)}))}} x]
                   [a b]))
            {:b 2}
            [{:first :ok} {:a 10}]
            {:same-ids? true :result [10 2] :events []}

            '(do (mrtr/=> {:first (input)})
                 (cond-> x
                   true (vector (:a (mrtr/=> {:a (input)})))
                   true (vector (:b (mrtr/=> {:b (input)})))))
            1
            [{:first :ok} {:a :a} {:b :b}]
            {:same-ids? true :result [[1 :a] :b] :events []}

            '(let [r (:r (mrtr/=> {:r (input)}))]
               (case x
                 "Aa" [r (:a (mrtr/=> {:a (input)}))]
                 "BB" :bb
                 :other))
            "Aa"
            [{:r :first} {:a :second}]
            {:same-ids? true :result [:first :second] :events []})))
      (testing "renaming locals keeps ids and in-flight tokens"
        (binding [*capture-layout* ['left 'right]]
          (eval '(mrtr/defn layout-dependent [_] (layout-dependent-flow))))
        (let [owner "org.clojars.roklenarcic.mcp-server.mrtr-test/layout-dependent"
              before (analysis/registered-ids owner)
              token (:request-state ((mrtr/handler (deref (resolve 'layout-dependent)) {:provider (edn-provider)}) (request) nil))]
          (binding [*capture-layout* ['right 'other]]
            (eval '(mrtr/defn layout-dependent [_] (layout-dependent-flow))))
          (is (= [before ["value" "value" {}]]
                 [(analysis/registered-ids owner)
                  ((mrtr/handler (fn [& _] (throw (Exception. "must not restart"))) {:provider (edn-provider)})
                   (request token {}) nil)]))))
      (testing "renaming locals across nested => keeps ids, resumes tokens, and reports current capture name"
        (let [owner "org.clojars.roklenarcic.mcp-server.mrtr-test/portable-rename"
              _ (eval '(mrtr/defn portable-rename [original-name]
                         (mrtr/=> {:first (input)})
                         (mrtr/=> {:second (input)})
                         original-name))
              old-fn (deref (resolve 'portable-rename))
              before (analysis/registered-ids owner)
              token (:request-state ((mrtr/handler old-fn {:provider (edn-provider)}) (request) "kept"))
              _ (eval '(mrtr/defn portable-rename [renamed-local]
                         (mrtr/=> {:first (input)})
                         (mrtr/=> {:second (input)})
                         renamed-local))
              after (analysis/registered-ids owner)
              resumer (mrtr/handler (fn [& _] (throw (Exception. "must not restart"))) {:provider (edn-provider)})
              second-round (resumer (request token {:first 1}) ::retry)
              resumed (resumer (request (:request-state second-round) {:second 2}) ::retry)
              new-err (try ((mrtr/handler (deref (resolve 'portable-rename)) {:check-portable? true}) (request) (Object.))
                           (catch clojure.lang.ExceptionInfo e
                             (select-keys (ex-data e) [:type :capture])))
              _ (eval '(mrtr/defn portable-rename [x] x))
              stale-err (try ((mrtr/handler old-fn {:check-portable? true}) (request) (Object.))
                             (catch clojure.lang.ExceptionInfo e
                               (:type (ex-data e))))]
          (is (= {:same-ids? true
                  :resumed "kept"
                  :new-err {:type ::mrtr/non-portable-capture :capture 'renamed-local}
                  :stale-err ::mrtr/non-portable-capture}
                 {:same-ids? (= before after)
                  :resumed resumed
                  :new-err new-err
                  :stale-err stale-err})))))))

(def portable-factor 10)

(mrtr/defn portable-closures [k]
  [(mapv (fn [x] (* x k portable-factor)) (:xs (mrtr/=> {:xs (input)})))
   (#'portable-transform (:y (mrtr/=> {:y (input)})))])

(deftest portable-closures-are-deferred-test
  (check (assoc portable :json json-provider) portable-closures 2 [{:xs [1 2]} {:y 5}]
         {:rounds [#{:xs} #{:y}] :result [[20 40] 6]}))

(mrtr/defn inline-let [x]
  ["a" (let [y (:a (mrtr/=> {:a (input)}))] y) x])

(mrtr/defn shadowing-let [x]
  [x (let [x (:a (mrtr/=> {:a (input)}))] x) x])

(mrtr/defn letfn-body [x]
  (str (letfn [(g [v] (str "g" v x))] (g (:a (mrtr/=> {:a (input)})))) "!"))

(mrtr/defn shadow-let-in-meta [_]
  (let [x :outer]
    (let [v [(let [x :inner] (mrtr/=> {:a (input)}) x)
             ^{:k x} [1]
             ^{:nested ^{:deep x} [2]} [3]]]
      [(nth v 0)
       (meta (nth v 1))
       (meta (:nested (meta (nth v 2))))])))

(mrtr/defn shadow-letfn-in-meta [_]
  (let [g :outer]
    (let [v [(letfn [(g [] :inner)] (mrtr/=> {:a (input)}) (g))
             ^{:k g} [1]
             ^{:k g} (fn [] :ok)]]
      [(nth v 0)
       (meta (nth v 1))
       (meta (nth v 2))
       ((nth v 2))])))

(deftest let-scopes-test
  (check inline-let "z" [{:a "y"}] {:rounds [#{:a}] :result ["a" "y" "z"]})
  (check shadowing-let "o" [{:a "i"}] {:rounds [#{:a}] :result ["o" "i" "o"]})
  (check {:kv kv-provider} letfn-body "x" [{:a 1}] {:rounds [#{:a}] :result "g1x!"})
  (check shadow-let-in-meta nil [{:a 1}]
         {:rounds [#{:a}] :result [:inner {:k :outer} {:deep :outer}]})
  (check {:kv kv-provider} shadow-letfn-in-meta nil [{:a 1}]
         {:rounds [#{:a}] :result [:inner {:k :outer} {:k :outer} :ok]})
  (testing "a non-tail let joins only when its bindings shadow the rest"
    (is (= [1 2]
           (mapv #(count (analysis/registered-ids (str "org.clojars.roklenarcic.mcp-server.mrtr-test/" %)))
                 ["inline-let" "shadowing-let"])))))

;; --- current-request --------------------------------------------------------------------

(mrtr/defn current-request-flow [label]
  (let [r1-round (:round (c/transport-meta (mrtr/current-request)))
        {:keys [a]} (mrtr/=> {:a (input)})
        r2-round (:round (c/transport-meta (mrtr/current-request)))
        {:keys [b]} (mrtr/=> {:b (input)})
        r3-round (:round (c/transport-meta (mrtr/current-request)))]
    [label [r1-round r2-round r3-round] [a b]]))

(mrtr/defn async-jump-current-request-helper []
  (mrtr/=> {:a (input)})
  (:round (c/transport-meta (mrtr/current-request))))

(mrtr/defn async-current-request-flow [mode]
  (case mode
    :jump
    (CompletableFuture/supplyAsync
     (reify Supplier
       (get [_]
         ;; Returns a Jump to the continuation step after future completion on a worker thread.
         (analysis/->Jump
          (first (analysis/registered-ids "org.clojars.roklenarcic.mcp-server.mrtr-test/async-jump-current-request-helper"))
          []
          {:a :ignored})))
     executor)

    :unbound-worker
    (CompletableFuture/supplyAsync
     (reify Supplier
       (get [_]
         (try (mrtr/current-request)
              (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))))
     executor)

    :bound-fn
    (let [f (bound-fn [] (:round (c/transport-meta (mrtr/current-request))))]
      (CompletableFuture/supplyAsync (reify Supplier (get [_] (f))) executor))

    :with-request
    (let [req (mrtr/current-request)]
      (CompletableFuture/supplyAsync
       (reify Supplier
         (get [_]
           (mrtr/with-request req
             (:round (c/transport-meta (mrtr/current-request))))))
       executor))))

(deftest current-request-test
  (testing "current-request throws outside an active MRTR handler"
    (is (= ::mrtr/no-current-request
           (try (mrtr/current-request)
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
  (testing "with-request binds current-request for direct calls and restores on exit"
    (let [req (request nil nil {::mcp/operation default-operation :round :direct})]
      (is (= [req ::mrtr/no-current-request]
             [(mrtr/with-request req (mrtr/current-request))
              (try (mrtr/current-request)
                   (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]))))
  (testing "current-request reflects each round's active request across =>"
    (doseq [[provider-name make] (assoc portable :json json-provider)]
      (testing (name provider-name)
        (let [h (mrtr/handler current-request-flow {:provider (make)})
              req-for (fn [token responses round]
                        (request token responses {::mcp/operation default-operation :round round}))
              r1 (h (req-for nil nil 1) "go")
              r2 (h (req-for (:request-state r1) {:a "first"} 2) ::retry)
              r3 (h (req-for (:request-state r2) {:b "second"} 3) ::retry)]
          (is (= ["go" [1 2 3] ["first" "second"]] r3))))))
  (testing "async CompletableFuture steps preserve current-request across Jumps and require conveyance on user threads"
    (let [h (mrtr/handler async-current-request-flow {:provider (edn-provider)})
          req-for (fn [round] (request nil nil {::mcp/operation default-operation :round round}))]
      (is (= {:jump :round-jump
              :unbound ::mrtr/no-current-request
              :bound-fn :round-bound
              :with-request :round-with}
             {:jump (resolved (h (req-for :round-jump) :jump))
              :unbound (resolved (h (req-for :round-unbound) :unbound-worker))
              :bound-fn (resolved (h (req-for :round-bound) :bound-fn))
              :with-request (resolved (h (req-for :round-with) :with-request))})))))

;; --- integration -------------------------------------------------------------------------

(mrtr/defn tool-flow [{:keys [amount]}]
  (let [{:keys [answer]} (mrtr/=> {:answer (input)})]
    (if (= "accept" (:action answer)) amount "Declined")))

(deftest stream-round-trip-test
  (let [session (server/create-server {:server-info (server/server-info "MRTR" "1")
                                       :serde (charred/serde {})})
        wrapped (mrtr/handler tool-flow {:provider (json-provider)})]
    (doseq [name ["first" "other"]]
      (server/add-tool session (server/tool name {:type "object"} wrapped :description "Test")))
    (let [r1 (stream-test/call {:session session}
                               {:id 1 :method "tools/call" :params {:_meta (stream-test/meta* {:elicitation {}})
                                                                    :name "first" :arguments {:amount 100}}})
          token (get-in r1 [:result :requestState])
          call (fn [name token responses]
                 (stream-test/call {:session session}
                                   {:id 2 :method "tools/call"
                                    :params {:_meta (stream-test/meta* {:elicitation {}})
                                             :name name :arguments {:amount 999}
                                             :requestState token :inputResponses responses}}))
          accept {:answer {:action "accept"}}]
      (is (= ["input_required" "100" "Declined"
              {:jsonrpc "2.0" :id 2 :error {:code -32603 :message "Internal server error"}}]
             [(get-in r1 [:result :resultType])
              (get-in (call "first" token accept) [:result :content 0 :text])
              (get-in (call "first" token nil) [:result :content 0 :text])
              (call "other" token accept)]))
      (are [state responses]
           (= {:jsonrpc "2.0" :id 2
               :error {:code -32602 :message "inputResponses must be an object or null"}}
              (call "first" state responses))
        nil []
        token [[:answer {:action "accept"}]]
        token false
        token "invalid"
        token 1))))
