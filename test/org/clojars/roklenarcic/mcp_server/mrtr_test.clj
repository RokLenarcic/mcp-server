(ns org.clojars.roklenarcic.mcp-server.mrtr-test
  "Black-box tests for mrtr/defn and mrtr/=>. Functions are driven through
   mrtr/handler round by round, as a client would, with several state providers."
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.analyzer.ast :as ast]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.test :as log-test]
            [clojure.walk :as walk]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
            [org.clojars.roklenarcic.mcp-server.mrtr.analysis :as analysis]
            [org.clojars.roklenarcic.mcp-server.mrtr.compiler :as compiler]
            [org.clojars.roklenarcic.mcp-server.request-state :as state]
            [org.clojars.roklenarcic.mcp-server.request-state-test :refer [flip-char]]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization.fast-edn :as fast-edn]
            [org.clojars.roklenarcic.mcp-server.serialization.nippy :as nippy]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server-modern-test :as stream-test]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (clojure.lang Compiler$CompilerException)
           (java.io StringWriter)
           (java.util.concurrent CompletableFuture TimeUnit)
           (java.util.function Supplier)))

;; --- harness ---------------------------------------------------------------------

(def schema {:type "object"})
(defn input
  ([] (input "Answer?"))
  ([message] (c/elicitation-input message schema)))

(def default-operation {:method "tools/call" :name "test"})
(def invalid-state-error (c/invalid-params "Invalid request state"))

(defn request
  ([] (request nil nil {::mcp/operation default-operation}))
  ([token responses] (request token responses {::mcp/operation default-operation}))
  ([token responses metadata]
   (common/exchange {:server (atom {}) :transport-meta metadata}
                    {:_meta (stream-test/meta* {:elicitation {}})
                     :requestState token :inputResponses responses})))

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

(def test-ns 'org.clojars.roklenarcic.mcp-server.mrtr-test)

(defn owner-id [sym] (str test-ns "/" (name sym)))

(defn eval-in-ns [form]
  (binding [*ns* (the-ns test-ns)]
    (eval form)))

(defn eval-checked
  "Evaluates form in test-ns with *warn-on-reflection* enabled, capturing *err* and *out*."
  [form]
  (let [err (StringWriter.)
        out (StringWriter.)
        val (binding [*ns* (the-ns test-ns) *warn-on-reflection* true *err* err *out* out]
              (eval form))]
    {:val val :err (str err) :out (str out)}))

(defn run-sym
  ([sym args answers] (run-sym sym args answers (kv-provider)))
  ([sym args answers provider]
   (drive (mrtr/handler @(ns-resolve test-ns sym) {:provider provider}) args answers)))

(defn error-type
  "Evaluates form in this namespace, returning the :type of the first ex-data
   in the exception's cause chain, or ::no-error."
  [form]
  (try (eval-in-ns form) ::no-error
       (catch Throwable e
         (loop [e e]
           (cond (nil? e) ::no-type
                 (:type (ex-data e)) (:type (ex-data e))
                 :else (recur (ex-cause e)))))))

(defn ex-type
  "Calls f and returns (:type (ex-data e)) on ExceptionInfo, or ::no-error."
  [f]
  (try (f) ::no-error
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn edn-resumer []
  (mrtr/handler (fn [& _] (throw (Exception. "must not restart"))) {:provider (edn-provider)}))

(defn resume-rounds [handler first-round answers]
  (loop [r first-round remaining (seq answers)]
    (if (and (c/input-required? r) remaining)
      (recur (handler (request (:request-state r) (first remaining)) ::retry)
             (next remaining))
      r)))

(defn reload-and-resume
  "Defines sym via define!, runs the first round with arg, reloads via reload!
   (defaults to define!), then resumes through answers with a fresh edn-resumer."
  ([sym define! arg answers] (reload-and-resume sym define! define! arg answers))
  ([sym define! reload! arg answers]
   (let [owner (owner-id sym)
         _ (define!)
         before (analysis/registered-ids owner)
         first-round ((mrtr/handler @(ns-resolve test-ns sym) {:provider (edn-provider)}) (request) arg)
         _ (reload!)
         after (analysis/registered-ids owner)]
     {:same-ids? (= before after)
      :before before
      :after after
      :token (:request-state first-round)
      :result (resume-rounds (edn-resumer) first-round answers)})))

(def events (atom []))
(defn event! [x] (swap! events conj x) x)

;; --- captured values and serialization --------------------------------------------

(mrtr/defn portable-call [_ _]
  (str "answer: " (:x (mrtr/=> {:x (input)}))))

(mrtr/defn portable-higher-order [_ _]
  (mapv inc (:xs (mrtr/=> {:xs (input)}))))

(mrtr/defn portable-class-receiver [_ _]
  (.isInstance String (:x (mrtr/=> {:x (input)}))))

(mrtr/defn portable-order [_ _]
  (str (event! "before-") (:x (mrtr/=> {:x (input)})) (event! "-after")))

(mrtr/defn portable-capture [_ value]
  (let [answer (mrtr/=> {:x (input)})]
    [value answer]))

(mrtr/defn portable-computed-callee [_ f]
  ((do (event! :selected) f) (mrtr/=> {})))

(mrtr/defn portable-loop [_ n]
  (loop [i 0 acc []]
    (if (< i n)
      (recur (inc i) (conj acc (:x (mrtr/=> {:x (input)}))))
      (str "answers: " acc))))

(mrtr/defn portable-join [_ flag]
  (str "answer: " (if flag (:x (mrtr/=> {:x (input)})) "skipped")))

(def portable-global :before)
(def portable-transform inc)
(def current-callee (fn [answer] [:before answer]))

(mrtr/defn portable-global-reads [_ _]
  [portable-global (mapv portable-transform (:xs (mrtr/=> {:xs (input)}))) portable-global])

(mrtr/defn portable-snapshot [_ _]
  (let [snapshot portable-global]
    [snapshot portable-global (mrtr/=> {})]))

(mrtr/defn callee-before-suspension [_ _]
  (let [f current-callee]
    (f (mrtr/=> {}))))

(mrtr/defn chained-suspensions [_ _]
  (let [a (:a (mrtr/=> {:a (input)}))]
    (str a (:b (mrtr/=> {:b (input)})))))

(deftest portable-expressions-test
  (let [providers (assoc portable :json json-provider)]
    (check providers portable-call nil [{:x "yes"}]
           {:rounds [#{:x}] :result "answer: yes"})
    (check providers portable-higher-order nil [{:xs [1 2 3]}]
           {:rounds [#{:xs}] :result [2 3 4]})
    (check (assoc providers :fast-edn #(state/hmac-provider hmac-key {:serializer (fast-edn/serde)}))
           portable-class-receiver nil [{:x "yes"}] {:rounds [#{:x}] :result true})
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
  (testing "direct globals in callee, argument, and value positions before/after => are late-bound"
    (doseq [[_ make] portable]
      (let [wrapped (mrtr/handler portable-global-reads {:provider (make)})
            token (with-redefs [portable-global :before portable-transform inc]
                    (:request-state (wrapped (request) nil)))]
        (is (= [:after [0 1] :after]
               (with-redefs [portable-global :after portable-transform dec]
                 (wrapped (request token {:xs [1 2]}) nil)))))))
  (testing "explicit locals keep their snapshotted values and callables"
    (let [snap-h (mrtr/handler portable-snapshot {:provider (edn-provider)})
          snap-t (with-redefs [portable-global :before] (:request-state (snap-h (request) nil)))
          callee-h (mrtr/handler callee-before-suspension {:provider (kv-provider)})
          callee-t (with-redefs [current-callee (fn [answer] [:before answer])]
                     (:request-state (callee-h (request) nil)))]
      (is (= {:snapshot [:before :after {}]
              :callee [:before {}]}
             {:snapshot (with-redefs [portable-global :after] (snap-h (request snap-t {}) nil))
              :callee (with-redefs [current-callee (fn [answer] [:after answer])]
                        (callee-h (request callee-t {}) nil))})))))

(deftest capture-storage-test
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
  (testing "EDN serializes nested lazy sequences and lazy tails"
    (check {:edn edn-provider} portable-capture
           {:items (map inc [1 2]) :more (cons 1 (map inc [1 2]))} [{}]
           {:rounds [#{:x}] :result [{:items '(2 3) :more '(1 2 3)} {:x nil}]}))
  (testing "the default memory store preserves captures without realizing them"
    (let [h (mrtr/handler portable-capture)
          tail (map inc [1 2])
          value (cons 1 tail)
          [resumed _] (:result (drive h value [{}]))]
      (is (= {:meta-store nil :same? true :realized? false}
             {:meta-store (::mrtr/store (meta h))
              :same? (identical? value resumed)
              :realized? (realized? tail)}))))
  (testing "computed callables are evaluated once and retained in memory"
    (reset! events [])
    (let [result (drive (mrtr/handler portable-computed-callee) identity [{}])]
      (is (= [{:rounds [#{}] :result {}} [:selected]] [result @events]))))
  (testing "Nippy preserves queues"
    (let [q (conj clojure.lang.PersistentQueue/EMPTY 1)]
      (check {:nippy-aes aes-provider} portable-capture q [{}]
             {:rounds [#{:x}] :result [q {:x nil}]}))))

(deftest handler-options-test
  (are [f] (thrown-with-msg? clojure.lang.ExceptionInfo #":handler must be callable" (mrtr/handler f))
    nil false 42)
  (are [opts] (thrown? clojure.lang.ExceptionInfo (mrtr/handler portable-capture opts))
    :not-a-map
    {:unknown true}
    {:provider :not-a-provider}
    {:additional-binding 123}))

(deftest portable-reload-test
  (let [define! #(eval-in-ns '(mrtr/defn portable-reload [_ prefix]
                                (str prefix (:x (mrtr/=> {:x (input)})))))]
    (is (= {:same-ids? true :result "prefix-answer"}
           (select-keys (reload-and-resume 'portable-reload define! "prefix-" [{:x "answer"}])
                        [:same-ids? :result])))))

;; --- answers ---------------------------------------------------------------------

(mrtr/defn mixed-keys [_ _]
  (mrtr/=> {:kw (input) "str" (input) :ns/kw (input)}))

(mrtr/defn empty-request [_ _]
  [:before (mrtr/=> {}) :after])

(deftest answer-map-test
  (are [answers expected]
       (every? (fn [[_ make]]
                 (= {:rounds [#{:kw "str" :ns/kw}] :result expected}
                    (drive (mrtr/handler mixed-keys {:provider (make)}) nil [answers])))
               portable)
    {:kw 1 "str" 2 :ns/kw 3} {:kw 1 "str" 2 :ns/kw 3}
    {"kw" 1 :str 2 "ns/kw" 3} {:kw 1 "str" 2 :ns/kw 3}
    {:other 1} {:kw nil "str" nil :ns/kw nil}
    nil {:kw nil "str" nil :ns/kw nil}
    {:kw {:action "decline"} "str" {:action "cancel"}} {:kw {:action "decline"} "str" {:action "cancel"} :ns/kw nil})
  (testing "an empty request still suspends once, carrying only requestState"
    (check empty-request nil [{:x 1}] {:rounds [#{}] :result [:before {} :after]})))

;; --- evaluation order and side effects -----------------------------------------------

(mrtr/defn side-effects [_ {:keys [n]}]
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
      (is (= {:flow {:rounds [#{:a} #{:b}] :result [5 1 2]}
              :events [[:start 5] [:middle 1] [:end 2]]}
             {:flow (drive (mrtr/handler side-effects {:provider (make)}) {:n 5} [{:a 1} {:b 2}])
              :events @events})))))

(mrtr/defn sibling-order [_ _]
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

(mrtr/defn in-call [_ _] (+ 1 (:x (mrtr/=> {:x (input)})) 10))
(mrtr/defn in-nested-call [_ _] (inc (* 2 (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-vector [_ _] [1 (:x (mrtr/=> {:x (input)})) 3])
(mrtr/defn in-map [_ _] {:k (:x (mrtr/=> {:x (input)})) :static 1})
(mrtr/defn in-map-key [_ _] {(:x (mrtr/=> {:x (input)})) :v})
(mrtr/defn in-set [_ _] #{0 (:x (mrtr/=> {:x (input)}))})
(mrtr/defn in-keyword-invoke [_ _] (:y (:x (mrtr/=> {:x (input)}))))
(mrtr/defn in-static-call [_ _] (Math/max 1 (long (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-instance-call [_ _] (.concat "pre-" (str (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-instance-target [_ _] (.toUpperCase (str (:x (mrtr/=> {:x (input)})))))
(mrtr/defn in-new [_ _] (str (StringBuilder. (str (:x (mrtr/=> {:x (input)}))))))
(mrtr/defn in-instance? [_ _] (instance? Long (:x (mrtr/=> {:x (input)}))))
(mrtr/defn in-with-meta [_ _] (meta ^{:m 1} [(:x (mrtr/=> {:x (input)}))]))
(mrtr/defn in-threading [_ _] (-> (:x (mrtr/=> {:x (input)})) inc (* 3) str))
(mrtr/defn in-apply [_ _] (apply + 1 [(:x (mrtr/=> {:x (input)})) 2]))
(mrtr/defn in-higher-order [_ _] (mapv inc [(:x (mrtr/=> {:x (input)})) 2]))
(mrtr/defn in-request-map [_ _]
  (let [first-answer (:first (mrtr/=> {:first (input)}))]
    (mrtr/=> {:second (input (str "first was " first-answer))})))
(mrtr/defn two-in-one-call [_ _]
  (+ (:a (mrtr/=> {:a (input)})) (:b (mrtr/=> {:b (input)}))))
(mrtr/defn in-do [_ _] (do (event! :do) (:x (mrtr/=> {:x (input)}))))
(mrtr/defn in-str [_ _] (str "a" (:x (mrtr/=> {:x (input)})) "c"))

(mrtr/defn unhinted-instance-call [_ target]
  (.concat target (:x (mrtr/=> {:x (input)}))))

(mrtr/defn unhinted-zero-arg-call [_ _]
  (.toUpperCase (:x (mrtr/=> {:x (input)}))))

(mrtr/defn unhinted-field [_ _]
  (.-x (:x (mrtr/=> {:x (input)}))))

(mrtr/defn unhinted-member [_ _]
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

(mrtr/defn in-with-meta-vector [_ _]
  (let [v ^{:m (event! :meta)} [(event! :before) (:x (mrtr/=> {:x (input)})) (event! :after)]]
    [v (meta v)]))

(mrtr/defn in-with-meta-map [_ _]
  (let [m ^{:m (event! :meta)} {:k (:x (mrtr/=> {:x (input)}))}]
    [m (meta m)]))

(mrtr/defn in-with-meta-set [_ _]
  (let [s ^{:m (event! :meta)} #{(:x (mrtr/=> {:x (input)}))}]
    [s (meta s)]))

(mrtr/defn in-nested-with-meta [_ _]
  (let [v ^{:outer (event! :outer)} [^{:inner (event! :inner)} [(:x (mrtr/=> {:x (input)}))]]]
    [v (meta v) (meta (first v))]))

(mrtr/defn in-with-meta-call [_ _]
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
    (binding [*ns* (the-ns test-ns)]
      (let [loc {:line 42 :column 3 :end-line 42 :end-column 35}
            form `(mrtr/defn ~'with-source-meta [~'_ ~'_]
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
               (let [run (run-sym 'with-source-meta nil [{:x 2}])]
                 {:call-loc (select-keys (meta with-meta-call) (keys loc))
                  :inner-vec-meta (meta inner-vec)
                  :run run
                  :result-meta (meta (:result run))})))))))

(mrtr/defn throws-after [_ _]
  (throw (ex-info (str "boom " (:x (mrtr/=> {:x (input)}))) {:type ::state/invalid-state})))

(mrtr/defn throws-before [_ _]
  (when true (throw (ex-info "early" {})))
  (mrtr/=> {:x (input)}))

(deftest exceptions-test
  (testing "even an invalid-state exception from resumed application code propagates"
    (let [wrapped (mrtr/handler throws-after {:provider (kv-provider)})
          token (:request-state (wrapped (request) nil))]
      (is (= ["boom 1" {:type ::state/invalid-state}]
             (try (wrapped (request token {:x 1}) nil)
                  (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)]))))))
  (testing "exceptions before the first suspension propagate"
    (is (= "early" (try ((mrtr/handler throws-before {:provider (edn-provider)}) (request) nil)
                        (catch clojure.lang.ExceptionInfo e (ex-message e)))))))

;; --- locals and destructuring --------------------------------------------------------

(mrtr/defn destructuring [_ {:keys [a] [b c] :pair :or {a 100}}]
  (let [{:keys [x y] :as all} (mrtr/=> {:x (input) :y (input)})
        [first-x & more] [x y b]]
    {:a a :b b :c c :x x :y y :all all :first-x first-x :more more}))

(mrtr/defn shadowing [_ value]
  (let [value (inc value)
        value (* value (:x (mrtr/=> {:x (input)})))]
    (let [value (str value)
          answer (mrtr/=> {:x (input)})]
      [value answer (let [value :inner] value) ((fn [value] value) :param)])))

(mrtr/defn falsey-captures [_ _]
  (let [n nil f false e [] m {}]
    [n f e m (mrtr/=> {:x (input)})]))

(mrtr/defn many-locals [_ [a b c d e f g h i j k l m]]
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

(mrtr/defn shadow-before-sibling [_ _]
  (let [x :outer]
    [(let [x :inner] (mrtr/=> {}) x) x]))

(mrtr/defn shadow-after-sibling [_ _]
  (let [x :outer]
    [x (let [x :inner] (mrtr/=> {}) x)]))

(mrtr/defn shadow-in-loop-initializer [_ _]
  (let [x :outer]
    [(loop [x (do (mrtr/=> {}) :inner)] x) x]))

(deftest sibling-lexical-scope-test
  (doseq [f [shadow-before-sibling shadow-after-sibling shadow-in-loop-initializer]]
    (check f nil [{}] {:rounds [#{}]
                       :result (if (= f shadow-after-sibling) [:outer :inner] [:inner :outer])})))

;; --- branches ------------------------------------------------------------------------

(mrtr/defn branch-in-test [_ _]
  (if (:x (mrtr/=> {:x (input)})) :yes :no))

(mrtr/defn branch-bodies [_ flag]
  (if flag
    [:then (:a (mrtr/=> {:a (input)}))]
    [:else (:b (mrtr/=> {:b (input)}))]))

(mrtr/defn code-after-branch [_ flag]
  (let [v (if flag (:a (mrtr/=> {:a (input)})) :default)]
    [v (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn nested-branches [_ [x y]]
  (let [v (if x
            (if y (:a (mrtr/=> {:a (input)})) :x-only)
            (if y :y-only (:b (mrtr/=> {:b (input)}))))]
    [v (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn conditionals [_ n]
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

(mrtr/defn case-flow [_ _]
  (case (:x (mrtr/=> {:x (input)}))
    "Aa" (:a (mrtr/=> {:a (input)}))
    "BB" :hash-collision
    (1 2 3) :small
    [:v] :vector
    nil :nil
    :default))

(mrtr/defn case-in-branch [_ x]
  (let [v (case x
            :ask (:a (mrtr/=> {:a (input)}))
            :skip :skipped)]
    [v (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn large-compact-case [_ x]
  (let [prefix (:p (mrtr/=> {:p (input)}))]
    [prefix
     (case x
       0 :c0 1 :c1 2 :c2 3 :c3 4 :c4 5 :c5
       6 :c6 7 :c7 8 :c8 9 :c9 10 :c10
       11 (:v (mrtr/=> {:v (input)}))
       :default)]))

(mrtr/defn large-sparse-case [_ x]
  (case x
    100 :s100 200 :s200 300 :s300 400 :s400 500 :s500 600 :s600
    700 :s700 800 :s800 900 :s900 1000 :s1000 1100 :s1100
    1200 (:v (mrtr/=> {:v (input)}))
    :default))

(mrtr/defn large-keyword-and-string-case [_ x]
  (case x
    :k0 :v0 :k1 :v1 :k2 :v2 :k3 :v3 :k4 :v4 :k5 :v5
    "s6" :v6 "s7" :v7 "s8" :v8 "s9" :v9 "s10" :v10
    "s11" (:v (mrtr/=> {:v (input)}))
    :default))

(mrtr/defn large-case-with-recur [req x]
  (case x
    0 :r0 1 :r1 2 :r2 3 :r3 4 :r4 5 :r5
    6 :r6 7 :r7 8 :r8 9 :r9
    10 (recur req 2)
    11 (recur req 9)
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
    (are [f inputs answer-fn expected]
         (let [af answer-fn]
           (= expected
              (mapv (fn [x]
                      (if af
                        (:result (drive (mrtr/handler f {:provider (edn-provider)}) x (af x)))
                        (f (request) x)))
                    inputs)))
      large-compact-case (conj (vec (range 12)) 99) #(if (= % 11) [{:p :p} {:v :ans}] [{:p :p}])
      (conj (mapv #(vector :p (keyword (str "c" %))) (range 11)) [:p :ans] [:p :default])

      large-sparse-case [100 200 300 400 500 600 700 800 900 1000 1100 1200 9999] #(if (= % 1200) [{:v :ans}] [])
      (conj (mapv #(keyword (str "s" (* 100 %))) (range 1 12)) :ans :default)

      large-keyword-and-string-case [:k0 :k1 :k2 :k3 :k4 :k5 "s6" "s7" "s8" "s9" "s10" "s11" :other] #(if (= % "s11") [{:v :ans}] [])
      [:v0 :v1 :v2 :v3 :v4 :v5 :v6 :v7 :v8 :v9 :v10 :ans :default]

      large-case-with-recur (conj (vec (range 12)) 99) nil
      [:r0 :r1 :r2 :r3 :r4 :r5 :r6 :r7 :r8 :r9 :r2 :r9 :default])))

(mrtr/defn three-branches [_ [x y z]]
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
    (is (= 7 (count (analysis/registered-ids (owner-id 'three-branches)))))))

(deftest generated-code-grows-linearly-test
  (binding [*ns* (the-ns test-ns)]
    (let [size (fn [n]
                 (let [bindings (mapcat (fn [i] [(symbol (str "v" i)) `(if ~'flag (:a (mrtr/=> {:a (input)})) ~i)]) (range n))]
                   (count (str (macroexpand-1 `(mrtr/defn ~'linear [~'_ ~'flag] (let [~@bindings] (mrtr/=> {:z (input)}))))))))]
      ;; Doubling the number of branches must not grow the code exponentially.
      (is (< (size 12) (* 3 (size 6)))))))

;; --- loops ---------------------------------------------------------------------------

(mrtr/defn collect [_ n]
  (loop [i 0 acc []]
    (if (< i n)
      (let [answer (:x (mrtr/=> {:x (input (str "item " i))}))]
        (recur (inc i) (conj acc answer)))
      acc)))

(mrtr/defn collect-until-stop [_ _]
  (loop [acc []]
    (let [{:keys [x]} (mrtr/=> {:x (input)})]
      (if (= "stop" x) acc (recur (conj acc x))))))

(mrtr/defn suspension-in-loop-test [_ _]
  (loop [i 0]
    (if (:more (mrtr/=> {:more (input)}))
      (recur (inc i))
      i)))

(mrtr/defn loop-then-more [_ n]
  (let [xs (loop [i 0 acc []]
             (if (< i n)
               (let [answer (:x (mrtr/=> {:x (input)}))]
                 (recur (inc i) (conj acc answer)))
               acc))
        total (reduce + xs)]
    [xs total (:z (mrtr/=> {:z (input)}))]))

(mrtr/defn nested-loops [_ [outer inner]]
  (loop [i 0 rows []]
    (if (< i outer)
      (let [row (loop [j 0 row []]
                  (if (< j inner)
                    (let [answer (:x (mrtr/=> {:x (input)}))]
                      (recur (inc j) (conj row [i j answer])))
                    row))]
        (recur (inc i) (conj rows row)))
      rows)))

(mrtr/defn branch-inside-loop [_ xs]
  (loop [[x & more] xs acc []]
    (if (nil? x)
      acc
      (let [v (if (odd? x) (:x (mrtr/=> {:x (input)})) x)]
        (recur more (conj acc v))))))

(mrtr/defn loop-inside-branch [_ n]
  (if (pos? n)
    (loop [i 0 acc []]
      (if (< i n)
        (let [answer (:x (mrtr/=> {:x (input)}))]
          (recur (inc i) (conj acc answer)))
        acc))
    :none))

(mrtr/defn dependent-loop-bindings [_ _]
  (loop [a 2 b (+ a 3) c (* b (:x (mrtr/=> {:x (input)})))]
    [a b c]))

(mrtr/defn loop-recur-in-raw-subtree [_ n]
  (loop [i 0 acc []]
    (cond
      (>= i n) acc
      (even? i) (recur (inc i) (conj acc :even))
      :else (let [answer (:x (mrtr/=> {:x (input)}))]
              (recur (inc i) (conj acc answer))))))

(mrtr/defn raw-loop-after-suspension [_ _]
  (let [a (:x (mrtr/=> {:x (input)}))]
    (loop [i 0] (if (< i 3) (recur (inc i)) [i a]))))

(mrtr/defn dotimes-flow [_ n]
  (let [answers (volatile! [])]
    (dotimes [i n] (vswap! answers conj [i (:x (mrtr/=> {:x (input)}))]))
    @answers))

(mrtr/defn doseq-flow [_ xs]
  (let [answers (volatile! [])]
    (doseq [x xs] (vswap! answers conj [x (:y (mrtr/=> {:y (input)}))]))
    @answers))

(mrtr/defn duplicate-loop-bindings [_ _]
  (loop [^String x "ab"
         x (.length x)]
    (if (pos? x)
      (do (mrtr/=> {}) (recur (event! :ignored) (dec x)))
      x)))

(mrtr/defn duplicate-loop-bindings-portable [_ _]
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

(mrtr/defn long-loop [_ n]
  (loop [i 0]
    (if (< i n) (recur (inc i)) [i (:x (mrtr/=> {:x (input)}))])))

(mrtr/defn long-loop-per-iteration [_ n]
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

(mrtr/defn countdown [req n]
  (if (pos? n) (recur req (dec n)) (mrtr/=> {:x (input)})))

(mrtr/defn variadic [_ & xs]
  (let [answer (:x (mrtr/=> {:x (input)}))]
    (into [answer] xs)))

(mrtr/defn variadic-recur [req & xs]
  (if (seq xs) (recur req (next xs)) (mrtr/=> {:x (input)})))

(mrtr/defn arities
  "Docstring" {:custom true}
  ([req] (arities req 1))
  ([_ n] (loop [i n] (if (pos? i) (recur (dec i)) [n (:x (mrtr/=> {:x (input)}))]))))

(mrtr/defn primitive-params [_ ^long n]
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

(mrtr/defn statements [_ _]
  (do (mrtr/=> {:ignored (input)})
      (event! :between)
      (mrtr/=> {:also-ignored (input)})
      :done))

(mrtr/defn macro-mix [_ m]
  (let [answer (:x (mrtr/=> {:x (input)}))]
    [(cond-> m answer (assoc :answer answer))
     (some-> answer inc)
     (map #(* % answer) [1 2])
     (when answer (event! :when) (* 2 answer))
     (case (mod answer 3) 0 :zero 1 :one :two)
     (for [i (range 2)] (+ i answer))]))

(mrtr/defn letfn-and-recur [req n]
  (if (pos? n)
    (letfn [(g [x] x)] (recur req (g (dec n))))
    (mrtr/=> {:x (input)})))

(mrtr/defn primitive-loop [_ n]
  (loop [i (long 0) total (long 0)]
    (if (< i n)
      (recur (inc i) (+ total (long (:x (mrtr/=> {:x (input)})))))
      [i total])))

(mrtr/defn if-without-else [_ flag]
  [(if flag (:x (mrtr/=> {:x (input)}))) :after])

(mrtr/defn suspension-as-test-and-value [_ _]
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
  (testing "each arity starts with a request symbol"
    (are [source] (= ::mrtr/invalid-request-parameter (error-type source))
      '(mrtr/defn bad [] nil)
      '(mrtr/defn bad [& xs] xs)
      '(mrtr/defn bad [{:keys [x]}] x)
      '(mrtr/defn bad ([req] req) ([[req] x] x))))
  (testing "suspension crossing a boundary or recur to fn after suspension fails compilation"
    (are [form] (= ::mrtr/unsupported-suspension (error-type form))
      '(mrtr/defn bad [_] (fn [] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (map (fn [x] (mrtr/=> {:a (input)})) [1]))
      '(mrtr/defn bad [_] (for [x [1]] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (try (mrtr/=> {:a (input)}) (finally nil)))
      '(mrtr/defn bad [_] (try (mrtr/=> {:a (input)}) (catch Exception _ nil)))
      '(mrtr/defn bad [_] (with-open [r (java.io.StringReader. "")] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (binding [*print-length* 1] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (with-redefs [event! identity] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (locking events (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (letfn [(f [] (mrtr/=> {:a (input)}))] (f)))
      '(mrtr/defn bad [_] (future (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (delay (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (lazy-seq [(mrtr/=> {:a (input)})]))
      '(mrtr/defn bad [_] (reify Object (toString [_] (str (mrtr/=> {:a (input)})))))
      '(mrtr/defn bad [_] ^{:m (mrtr/=> {:a (input)})} [1 2])
      '(mrtr/defn bad [_] ^{:m (mrtr/=> {:a (input)})} {:k 1})
      '(mrtr/defn bad [_] ^{:m (mrtr/=> {:a (input)})} #{1})
      '(mrtr/defn bad [_] ^{:m (mrtr/=> {:a (input)})} (fn [x] x))
      '(mrtr/defn bad [_] ^{:m {:nested (mrtr/=> {:a (input)})}} [1])
      '(mrtr/defn bad [_] ^{:m (mrtr/=> {:b (input)})} [(mrtr/=> {:a (input)})])
      '(mrtr/defn bad [_] ^{:m 1} (fn [] (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] ^{:m 1} (reify Object (toString [_] (str (mrtr/=> {:a (input)})))))
      '(mrtr/defn bad [_ lock] (monitor-enter lock) (mrtr/=> {:a (input)}) (monitor-exit lock))
      '(mrtr/defn bad [_ lock] (when true (monitor-enter lock)) (mrtr/=> {}) (when true (monitor-exit lock)))
      '(mrtr/defn bad [_ lock] (mrtr/=> {}) (when true (monitor-exit lock)))
      '(mrtr/defn bad [_ lock] (locking events (monitor-enter lock)) (mrtr/=> {}))
      '(mrtr/defn bad [_ lock] (do (monitor-enter lock) (try :ok (finally (monitor-exit events)))) (mrtr/=> {}))
      '(mrtr/defn bad [_ lock] (mrtr/=> {:a (input)}) (monitor-exit lock))
      '(mrtr/defn bad [_] (monitor-enter (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_] (monitor-exit (mrtr/=> {:a (input)})))
      '(mrtr/defn bad [_ {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x)
      '(mrtr/defn bad [_ [{:keys [x] :or {x (mrtr/=> {:a (input)})}}]] x)
      '(mrtr/defn bad [_ {x (mrtr/=> {:a (input)})}] x)
      '(mrtr/defn bad [_ & {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x)
      '(mrtr/defn bad ([_] nil) ([_ {:keys [x] :or {x (mrtr/=> {:a (input)})}}] x))
      '(mrtr/defn bad [_ x] {:pre [(mrtr/=> {:a (input)})]} x)
      '(mrtr/defn bad [_ x] {:post [(mrtr/=> {:a (input)})]} x)
      '(mrtr/defn bad ([_] nil) ([_ {:keys [x]}] {:pre [(mrtr/=> {:a (input)})]} x))
      '(mrtr/defn bad ([_] nil) ([_ x] {:post [(and % (mrtr/=> {:a (input)}))]} x))
      ;; recur to the function after a suspension
      '(mrtr/defn bad [r n] (do (mrtr/=> {:a (input)}) (recur r (dec n))))
      '(mrtr/defn bad [r n] (let [a (mrtr/=> {:a (input)})] (if a (recur r (dec n)) n)))
      '(mrtr/defn bad [r n] (if (:a (mrtr/=> {:a (input)})) (recur r (dec n)) n))))
  (testing "=> outside mrtr/defn or in var metadata"
    (are [form] (not= ::no-error (error-type form))
      '(mrtr/=> {:a (input)})
      '(defn bad [] (mrtr/=> {:a (input)}))
      '(mrtr/defn bad {:custom (mrtr/=> {:a (input)})} [_] :ok)
      '(mrtr/defn bad ([_] :ok) {:custom (mrtr/=> {:a (input)})}))))

(deftest definition-expansion-preserves-namespace-test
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
              expected [before (metadata) :original]]
          (doseq [name names]
            (testing (str name)
              (macroexpand-1 `(mrtr/defn ~(with-meta name {:doc "Replacement doc"}) [_#] :ok))
              (is (thrown? Compiler$CompilerException
                           (macroexpand-1 `(mrtr/defn ~(with-meta name {:doc "Replacement doc"})
                                             [r# n#] (mrtr/=> {}) (recur r# (dec n#))))))))
          (is (= expected [(mappings) (metadata) ((get (mappings) 'existing))])))
        (let [expanded (macroexpand-1 `(mrtr/defn ~'fresh [r# n#]
                                         (if (pos? n#)
                                           (do (mrtr/=> {}) (~'fresh r# (dec n#)))
                                           :done)))]
          (is (= [nil {:rounds [#{} #{}] :result :done}]
                 [(ns-resolve test-ns 'fresh)
                  (drive (mrtr/handler (eval expanded)) 2 [{} {}])]))))
      (finally (remove-ns (ns-name test-ns))))))

(mrtr/defn supported-boundaries [_ x]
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

(mrtr/defn locking-with-suspending-target [_ _]
  (locking (:lock (mrtr/=> {:lock (input)}))
    :locked-target))

(mrtr/defn prepost-with-suspending-body [_ x]
  {:pre [(pos? x)]
   :post [(string? %)]}
  (:a (mrtr/=> {:a (input)})))

(mrtr/defn map-returning-pre-key [_ _]
  {:pre (:a (mrtr/=> {:a (input)}))})

(mrtr/defn closure-before-suspension [_ x]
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
  (testing "a captured closure resumes from memory but cannot be read back from EDN"
    (check {:kv kv-provider} closure-before-suspension 5 [{:a 2}] {:rounds [#{:a}] :result 7})
    (check {:edn edn-provider} closure-before-suspension 5 [{:a 2}]
           {:rounds [#{:a}] :result invalid-state-error})))

;; --- invalid input -----------------------------------------------------------------

(mrtr/defn invalid-value [_ _] (mrtr/=> {:a 42}))
(mrtr/defn invalid-key [_ _] (mrtr/=> {1 (input)}))
(mrtr/defn non-map [_ _] (mrtr/=> [(input)]))
(mrtr/defn colliding-keys [_ requests] (mrtr/=> requests))

(deftest invalid-input-test
  (are [f arg] (= ::mrtr/invalid-input (ex-type #((mrtr/handler f) (request) arg)))
    invalid-value nil
    invalid-key nil
    non-map nil
    colliding-keys {:x (input) "x" (input)}
    colliding-keys {:ns/x (input) "ns/x" (input)})
  (check colliding-keys {:x (input) "y" (input) :ns/x (input)}
         [{"x" 1 "y" 2 "ns/x" 3}]
         {:rounds [#{:x "y" :ns/x}] :result {:x 1 "y" 2 :ns/x 3}}))

;; --- direct calls and composition --------------------------------------------------------

(mrtr/defn pure-with-control-flow [_ n]
  (let [v (if (pos? n) (loop [i 0 acc 0] (if (< i n) (recur (inc i) (+ acc i)) acc)) :none)]
    (if (= v 3) (mrtr/=> {:x (input)}) [:value v])))

(mrtr/defn factorial [req n]
  (if (zero? n) 1 (* n (factorial req (dec n)))))

(mrtr/defn helper [_ x]
  (let [answer (:h (mrtr/=> {:h (input)}))]
    [:helper x answer]))

(mrtr/defn caller [req x]
  (let [prepared (inc (factorial req 3))]
    (if (pos? x) (helper req (+ x prepared)) :none)))

(deftest direct-calls-and-composition-test
  (testing "mrtr/defn functions can be called directly"
    (is (= [[:value 6] [:value :none] true 120]
           [(pure-with-control-flow (request) 4) (pure-with-control-flow (request) 0)
            (c/input-required? (pure-with-control-flow (request) 3)) (factorial (request) 5)])))
  (testing "a helper's suspension can be returned from the caller's tail"
    (check caller 1 [{:h :answer}] {:rounds [#{:h}] :result [:helper 8 :answer]})
    (check caller 0 [] {:rounds [] :result :none})))

;; --- async ---------------------------------------------------------------------------

(mrtr/defn async-start [_ x]
  (CompletableFuture/completedFuture [x (:a (mrtr/=> {:a (input)}))]))

(mrtr/defn async-each-step [_ x]
  (let [a (:a (mrtr/=> {:a (input)}))]
    (CompletableFuture/completedFuture [x a])))

(defn supply-async [f]
  (CompletableFuture/supplyAsync (reify Supplier (get [_] (f)))))

(mrtr/defn async-helper-result [req x]
  (supply-async #(helper req x)))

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
  (let [{:keys [err out]}
        (eval-checked
         '(mrtr/defn array-captures [_ ^ints xs]
            (let [^"[Ljava.lang.String;" strings (into-array String ["abc"])]
              (mrtr/=> {})
              [(aget xs 0) (.length ^String (aget strings 0))
               (alength (if true xs (do (mrtr/=> {}) xs)))])))]
    (is (= {:err "" :out "" :run {:rounds [#{}] :result [7 3 2]}}
           {:err err :out out :run (run-sym 'array-captures (int-array [7 8]) [{}])}))))

(deftest no-reflection-test
  (let [{:keys [err out]}
        (eval-checked
         '(mrtr/defn hinted-flow [_ ^String s]
            (let [answer (mrtr/=> {:a (input)})
                  upper (.toUpperCase s)]
              [(.length upper)
               (.indexOf (.toUpperCase s) ^String (:x (:a (mrtr/=> {:a (input)}))))
               (loop [^String acc s i 0]
                 (if (< i 2) (recur (.concat acc (str (:y (mrtr/=> {:y (input)})))) (inc i)) (.length acc)))
               (:a answer)])))]
    (is (= {:err "" :out "" :run {:rounds [#{:a} #{:a} #{:y} #{:y}] :result [3 1 5 1]}}
           {:err err :out out :run (run-sym 'hinted-flow "abc" [{:a 1} {:a {:x "B"}} {:y "d"} {:y "e"}])}))))

(deftest branch-local-type-hints-test
  (testing "branch-local and method-arg hints do not poison unhinted or broader bindings"
    (let [{:keys [err out]}
          (eval-checked
           '(do
              (mrtr/defn branch-hint-param [_ [flag x]]
                (let [y (if flag x (identity x))]
                  (mrtr/=> {})
                  (if flag
                    [(.length ^String x) (.length ^String y)]
                    [(.toString x) (str (.append (StringBuilder.) y))])))
              (mrtr/defn branch-narrow-charseq [_ [flag ^CharSequence cs]]
                (mrtr/=> {})
                (if flag
                  (.toUpperCase ^String cs)
                  (.length cs)))
              (mrtr/defn branch-method-arg-tag [_ [flag x]]
                (mrtr/=> {})
                (if flag
                  (.concat "pre-" x)
                  (.toString x)))
              (mrtr/defn branch-nested-and-join [_ [flag x]]
                (let [v (if flag
                          [(mrtr/=> {:a (input)}) (.length ^String x)]
                          [(mrtr/=> {:b (input)}) (.toString x)])]
                  (if flag
                    [v (.toUpperCase ^String x)]
                    [v (.toString x)])))
              (mrtr/defn branch-loop-and-shadow [_ [flag x]]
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
      (is (= ["" ""] [err out]))
      (are [sym args answers expected] (= expected (run-sym sym args answers))
        'branch-hint-param [true "abc"] [{}] {:rounds [#{}] :result [3 3]}
        'branch-hint-param [false 41] [{}] {:rounds [#{}] :result ["41" "41"]}
        'branch-narrow-charseq [true "abc"] [{}] {:rounds [#{}] :result "ABC"}
        'branch-narrow-charseq [false (StringBuilder. "abc")] [{}] {:rounds [#{}] :result 3}
        'branch-method-arg-tag [true "abc"] [{}] {:rounds [#{}] :result "pre-abc"}
        'branch-method-arg-tag [false 41] [{}] {:rounds [#{}] :result "41"}
        'branch-nested-and-join [true "abc"] [{:a 1}] {:rounds [#{:a}] :result [[{:a 1} 3] "ABC"]}
        'branch-nested-and-join [false 41] [{:b 2}] {:rounds [#{:b}] :result [[{:b 2} "41"] "41"]}
        'branch-loop-and-shadow [true "abc"] [{} {}] {:rounds [#{} #{}] :result [3 3]}
        'branch-loop-and-shadow [false 41] [{} {} {} {}] {:rounds [#{} #{} #{} #{}] :result [[2 "41"] [2 "41"]]})))
  (testing "surrounding &env locals keep their binding hints across branch-local casts"
    (let [{:keys [err out]}
          (eval-checked
           '(let [u (identity 41)
                  ^CharSequence cs (identity (StringBuilder. "abc"))]
              (mrtr/defn branch-hint-env [_ flag]
                (mrtr/=> {})
                (if flag
                  [(.length ^String u) (.toUpperCase ^String cs)]
                  [(.toString u) (.length cs)]))))]
      (is (= {:err "" :out "" :run {:rounds [#{}] :result ["41" 3]}}
             {:err err :out out :run (run-sym 'branch-hint-env false [{}])}))))
  (testing "widening first references do not drop binding hints"
    (let [{:keys [err out]}
          (eval-checked
           '(let [^String env-s (identity "env")]
              (mrtr/defn callsite-widened-hints [_ ^String s ^String/1 xs]
                (mrtr/=> {})
                [(.getClass s) (.length s)
                 (alength xs) (String/join "," xs)
                 ^Object env-s (.length env-s)])))]
      (is (= {:err "" :out "" :run {:rounds [#{}] :result [String 3 2 "a,b" "env" 3]}}
             {:err err :out out
              :run (drive (mrtr/handler (fn [req [s xs]] (@(ns-resolve test-ns 'callsite-widened-hints) req s xs))
                                        {:provider (kv-provider)})
                          ["abc" (into-array String ["a" "b"])]
                          [{}])})))))

;; --- surrounding locals ---------------------------------------------------------------------

(deftest surrounding-locals-test
  (eval-in-ns '(let [unserializable (Object.) prefix "p-"]
                 (mrtr/defn with-env [_ x]
                   (let [answer (:a (mrtr/=> {:a (input)}))]
                     [(str prefix x answer) (some? unserializable)]))))
  (testing "a surrounding Object resumes from memory but cannot be read back from EDN"
    (are [provider expected]
         (= {:rounds [#{:a}] :result expected}
            (run-sym 'with-env "x" [{:a "y"}] provider))
      (kv-provider) ["p-xy" true]
      (edn-provider) invalid-state-error)))

(deftest surrounding-locals-survive-redefinition-test
  (let [define (eval-in-ns
                '(fn [prefix object]
                   (mrtr/defn repeatable-env [_ x]
                     (loop [i 0 answers []]
                       (if (< i 2)
                         (let [answer (:a (mrtr/=> {:a (input)}))]
                           (recur (inc i) (conj answers [prefix x answer])))
                         [object answers])))))
        owner (owner-id 'repeatable-env)]
    (doseq [[provider-name make] (assoc portable :json json-provider)]
      (testing (name provider-name)
        (let [original (if (= :kv provider-name) (Object.) "original")
              _ (define "first" original)
              ids (analysis/registered-ids owner)
              wrapped (mrtr/handler @(ns-resolve test-ns 'repeatable-env) {:provider (make)})
              token (:request-state (wrapped (request) "x"))
              _ (define "second" "replacement")
              next-round (wrapped (request token {:a 1}) nil)
              [object answers] (wrapped (request (:request-state next-round) {:a 2}) nil)]
          (is (= {:ids ids :original? true :answers [["first" "x" 1] ["first" "x" 2]]}
                 {:ids (analysis/registered-ids owner)
                  :original? (if (= :kv provider-name) (identical? original object) (= original object))
                  :answers answers})))))))

(deftest surrounding-local-type-hints-test
  (testing "explicitly hinted and compiler-inferred surrounding let locals avoid reflection"
    (let [{:keys [err out]}
          (eval-checked
           '(let [^CharSequence cs (identity "abc")
                  lit "hi"
                  sb (StringBuilder. "yo")
                  inferred-arr (int-array [7 8])
                  ^ints hinted-arr (identity (int-array [9 10 11]))
                  ^"[Ljava.lang.String;" str-arr (into-array String ["abcd"])
                  ^String/1 str-arr12 (into-array String ["xyz"])]
              (mrtr/defn surrounding-hinted-let [_ _]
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
      (is (= {:err "" :out "" :run {:rounds [#{}] :result [3 3 "ABC" 2 2 2 11 4 3]}}
             {:err err :out out :run (run-sym 'surrounding-hinted-let nil [{}])}))))
  (testing "hinted outer fn parameters, primitive params, and catch bindings"
    (let [{:keys [val err out]}
          (eval-checked
           '(fn [^String s ^ints xs ^long n]
              (try
                (throw (IllegalArgumentException. "boom"))
                (catch IllegalArgumentException e
                  (mrtr/defn surrounding-hinted-fn [_ _]
                    (mrtr/=> {})
                    [(.length s) (aget xs 0) (+ n 1) (.getMessage e)])))))]
      (val "hello" (int-array [42]) 5)
      (is (= {:err "" :out "" :run {:rounds [#{}] :result [5 42 6 "boom"]}}
             {:err err :out out :run (run-sym 'surrounding-hinted-fn nil [{}])}))))
  (testing "edge cases: primitive, nil/void, case test, shadowed, and unused bad-tag surrounding locals"
    (let [{:keys [err out]}
          (eval-checked
           '(let [n 42
                  nil-val nil
                  void-val (.setLength (StringBuilder. "x") 0)
                  ^String tag-in-case (identity "a")
                  ^String shadowed (identity "outer")
                  ^NonExistentClass unused (identity 1)]
              (mrtr/defn surrounding-edge-cases [_ ^StringBuilder shadowed]
                (case tag-in-case
                  "a" (do (mrtr/=> {})
                          [(+ n 1) nil-val void-val (.length tag-in-case) (.length shadowed)])
                  :other))))]
      (is (= {:err "" :out "" :run {:rounds [#{}] :result [43 nil nil 1 4]}}
             {:err err :out out :run (run-sym 'surrounding-edge-cases (StringBuilder. "four") [{}])})))))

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

(deftest continuation-capture-count-test
  (let [p (kv-provider)
        wrapped (mrtr/handler collect {:provider p})
        binding {:operation default-operation :additional nil}
        token (:request-state (wrapped (request) 1))
        {:keys [captures] :as descriptor} (state/recall-state p binding token)
        resume (fn [xs]
                 (let [token (state/emit-state p binding (assoc descriptor :captures xs))]
                   (wrapped (request token {:x :answer}) nil)))]
    (are [xs expected] (= expected (resume xs))
      (pop captures) invalid-state-error
      (conj captures :extra) invalid-state-error
      (apply list captures) [:answer])))

(deftest invalid-tokens-test
  (let [p (edn-provider)
        wrapped (mrtr/handler collect {:provider p})
        binding {:operation default-operation :additional nil}]
    (are [token] (= invalid-state-error (wrapped (request token nil) nil))
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys []})
      (state/emit-state p binding {:continuation 5})
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys "bad"})
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys [[true nil]]})
      (state/emit-state p binding {:continuation "absent" :captures [] :input-keys [[false "x"] [true "x"]]})
      (state/emit-state p binding "garbage")
      "garbage"))
  (testing "expired tokens never restart the chain"
    (let [wrapped (mrtr/handler collect {:provider (state/kv-provider (state/memory-store))})
          token (:request-state (wrapped (request) 2))]
      (is (= invalid-state-error
             (with-redefs [state/now #(+ (System/currentTimeMillis) (* 2 1000 state/default-ttl))]
               (wrapped (request token {:x 1}) nil)))))))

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
            denied (mapv #(wrapped (request (:request-state r) {} %) 999)
                         [(assoc metadata :principal "bob")
                          (assoc metadata ::mcp/operation {:method "tools/call" :name "b"})])
            missing (fn [token]
                      (mapv #(ex-type (fn [] (wrapped (request token nil %) 10)))
                            [(dissoc metadata ::mcp/operation)
                             (assoc metadata ::mcp/operation nil)
                             (assoc metadata ::mcp/operation {})]))]
        (is (= {:denied [invalid-state-error invalid-state-error]
                :missing-retry [::mrtr/missing-operation ::mrtr/missing-operation ::mrtr/missing-operation]
                :missing-initial [::mrtr/missing-operation ::mrtr/missing-operation ::mrtr/missing-operation]
                :result [10 true]
                :calls 4}
               {:denied denied
                :missing-retry (missing (:request-state r))
                :missing-initial (missing nil)
                :result (resolved (wrapped (request (:request-state r) {:a true} metadata) 999))
                :calls @calls}))))))

(deftest operation-metadata-test
  (are [method params expected]
       (let [seen (atom nil)]
         (test-in/dispatch (atom {}) {method [(fn [{:keys [transport-meta]} _] (reset! seen (::mcp/operation transport-meta)) {}) :request]}
                           {:id 1 :method method :params params :item-type :request}
                           {:transport-meta {::mcp/operation {:method "forged"}}})
         (= expected @seen))
    "tools/call" {:name "tool"} {:method "tools/call" :name "tool"}
    "prompts/get" {:name "prompt"} {:method "prompts/get" :name "prompt"}
    "resources/read" {:uri "test://r"} {:method "resources/read" :uri "test://r"}
    "tools/list" {} {:method "tools/list"}))

;; --- loading -------------------------------------------------------------------------------

(deftest logging-after-suspension-test
  (let [define! #(eval-in-ns '(mrtr/defn logging-flow [_ x]
                                (mrtr/=> {})
                                (log/info "resumed")
                                (log/infof "value: %s" x)
                                (loop [i 0]
                                  (mrtr/=> {})
                                  (log/debug "round" i)
                                  (when (zero? i) (recur (inc i))))
                                :done))]
    (log-test/with-log
      (let [resumed (reload-and-resume 'logging-flow define! 42 [{} {} {}])]
        (is (= {:same-ids? true :result :done
                :messages [[:info "resumed"] [:info "value: 42"] [:debug "round 0"] [:debug "round 1"]]}
               (assoc (select-keys resumed [:same-ids? :result])
                      :messages (mapv (juxt :level :message)
                                      (log-test/matches test-ns #{:info :debug} #".*")))))))))

(deftest logger-namespace-affects-continuation-identity-test
  ;; Keep the owner and log call identical; only the embedded namespace changes.
  (let [define! (fn [logger-ns]
                  (eval-in-ns `(mrtr/defn ~'logger-flow [~'_ ~'_]
                                 (mrtr/=> {})
                                 (log/log ~(the-ns logger-ns) :info nil "resumed")
                                 :done)))]
    (is (= {:same-ids? false :result invalid-state-error}
           (select-keys (reload-and-resume 'logger-flow
                                           #(define! test-ns)
                                           #(define! 'clojure.core)
                                           nil [{}])
                        [:same-ids? :result])))))

(deftest literal-symbols-affect-continuation-identity-test
  (let [owner (owner-id 'literal-symbol)
        define (fn [value]
                 (eval-in-ns `(mrtr/defn ~'literal-symbol [~'_ ~'_]
                                (mrtr/=> {})
                                '~value))
                 (analysis/registered-ids owner))]
    (doseq [[before after] [['x__1__auto__ 'y__2__auto__]
                            ['x__mrtr__1 'x__mrtr__2]
                            ['(analysis/suspend-portable "id" [] '[x__1__auto__] {})
                             '(analysis/suspend-portable "id" [] '[y__2__auto__] {})]]]
      (let [ids (define before)
            wrapped (mrtr/handler @(ns-resolve test-ns 'literal-symbol))
            token (:request-state (wrapped (request) nil))]
        (is (= {:changed? true :old-token invalid-state-error}
               {:changed? (not= ids (define after))
                :old-token (wrapped (request token {}) nil)}))))))

(deftest portable-generated-capture-names-keep-ids-stable-test
  (let [define! #(eval-in-ns '(mrtr/defn portable-generated [_ _]
                                [(inc 1) (mrtr/=> {}) (mrtr/=> {})]))]
    (is (= {:same-ids? true :result [2 {} {}]}
           (select-keys (reload-and-resume 'portable-generated define! nil [{} {}])
                        [:same-ids? :result])))))

(deftest continuation-var-identity-test
  (binding [*ns* (the-ns test-ns)]
    (let [svc (gensym "svc")
          renamed (gensym "renamed")
          define! (fn [a target]
                    (ns-unalias *ns* a)
                    (alias a target)
                    (eval-in-ns `(mrtr/defn ~'alias-flow [~'_ ~'_]
                                   (mrtr/=> {})
                                   (~(symbol (name a) "reverse") "abc"))))
          resume (fn [a target]
                   (select-keys (reload-and-resume 'alias-flow
                                                   #(define! svc 'clojure.string)
                                                   #(define! a target)
                                                   nil [{}])
                                [:same-ids? :result]))]
      (try
        (are [a target expected] (= expected (resume a target))
          renamed 'clojure.string {:same-ids? true :result "cba"}
          svc 'clojure.core {:same-ids? false :result invalid-state-error})
        (finally
          (ns-unalias *ns* svc)
          (ns-unalias *ns* renamed))))))

(deftest capture-traversal-preserves-layout-test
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
         (eval-in-ns source)))))

(defmacro ordered-events [a b]
  (array-map a `(event! ~a) b `(event! ~b)))

(deftest continuation-map-order-test
  (let [define! (fn [a b]
                  (eval-in-ns `(mrtr/defn ~'ordered-flow [~'_ ~'_]
                                 (mrtr/=> {})
                                 (ordered-events ~a ~b))))
        resume (fn [a b]
                 (reset! events [])
                 (let [r (reload-and-resume 'ordered-flow #(define! :a :b) #(define! a b) nil [{}])]
                   [(:result r) @events]))]
    (is (= [[{:a :a :b :b} [:a :b]]
            [invalid-state-error []]]
           [(resume :a :b) (resume :b :a)]))))

(deftest continuation-form-identity-test
  (let [define! #(eval-in-ns `(mrtr/defn ~'form-identity [~'_ ~'x] (mrtr/=> {}) ~%))]
    (are [before after]
         (= invalid-state-error
            (:result (reload-and-resume 'form-identity #(define! before) #(define! after) "abc" [{}])))
      '(identity x) '[identity x]
      ''(a b) ''[a b]
      '{:k (identity x)} '[:k (identity x)]
      '#{(identity x)} '[(identity x)]
      '^{:key (identity x)} {:k (identity x)} '^{:key (identity x)} [:k (identity x)]
      1 1N
      '(String/valueOf ^Object (identity (char-array x)))
      '(String/valueOf ^chars (identity (char-array x))))))

(deftest continuation-printer-bindings-test
  (let [source "(mrtr/defn printer-stable [_ xs]
                  (let [ys (mapv #(+ % 1) xs)]
                    (loop [i 0]
                      (if (< i 2)
                        (do (mrtr/=> {:example/key (input)}) (recur (inc i)))
                        [ys {:example/key \"text\"}]))))"
        define! #(eval-in-ns (read-string source))
        reload! #(binding [*print-meta* true *print-namespace-maps* true
                           *print-readably* false *print-dup* true
                           *print-length* 1 *print-level* 1]
                   (define!))]
    (is (= {:same-ids? true :result [[2 3] {:example/key "text"}]}
           (select-keys (reload-and-resume 'printer-stable define! reload! [1 2]
                                           [{:example/key :first} {:example/key :second}])
                        [:same-ids? :result])))))

(def ^:dynamic *capture-layout* ['left 'right])

(defmacro layout-dependent-flow []
  `(let [~@(mapcat (fn [local] [local "value"]) *capture-layout*)
         ~'answer (mrtr/=> {})]
     [~@*capture-layout* ~'answer]))

(deftest macro-capture-layout-invalidates-tokens-test
  (let [source '(mrtr/defn layout-dependent [_ _] (layout-dependent-flow))
        owner (owner-id 'layout-dependent)]
    (doseq [[before after] [[['left] ['left 'right]]
                            [[(with-meta 'left {:tag 'String})]
                             [(with-meta 'left {:tag 'CharSequence})]]]]
      (binding [*capture-layout* before] (eval-in-ns source))
      (let [ids (analysis/registered-ids owner)
            wrapped (mrtr/handler @(ns-resolve test-ns 'layout-dependent) {:provider (edn-provider)})
            token (:request-state (wrapped (request) nil))]
        (binding [*capture-layout* after] (eval-in-ns source))
        (is (= {:changed? true :old-token invalid-state-error
                :new-flow {:rounds [#{}] :result (conj (vec (repeat (count after) "value")) {})}}
               {:changed? (not= ids (analysis/registered-ids owner))
                :old-token (wrapped (request token {}) nil)
                :new-flow (run-sym 'layout-dependent nil [{}] (edn-provider))}))))))

(deftest downstream-step-invalidates-parent-test
  (let [source '(mrtr/defn downstream-dependent [_ _]
                  (mrtr/=> {:first (input)})
                  (layout-dependent-flow))
        owner (owner-id 'downstream-dependent)
        _ (binding [*capture-layout* ['left]] (eval-in-ns source))
        ids (analysis/registered-ids owner)
        wrapped (mrtr/handler @(ns-resolve test-ns 'downstream-dependent) {:provider (edn-provider)})
        token (:request-state (wrapped (request) nil))]
    (binding [*capture-layout* ['left 'right]] (eval-in-ns source))
    (is (= {:shared-ids #{} :old-token invalid-state-error}
           {:shared-ids (set (filter ids (analysis/registered-ids owner)))
            :old-token (wrapped (request token {}) nil)}))))

(deftest continuation-graph-reload-test
  (let [resume (fn [body answers]
                 (let [define! #(eval-in-ns `(mrtr/defn ~'graph-reload [~'_ ~'flag] ~%))
                       _ (define! body)
                       handler (mrtr/handler @(ns-resolve test-ns 'graph-reload) {:provider (edn-provider)})
                       pending (resume-rounds handler (handler (request) true) answers)]
                   (define! (walk/postwalk-replace {:old :new} body))
                   (reset! events [])
                   [(resume-rounds (edn-resumer) pending [{}]) @events]))]
    (testing "a changed step invalidates the token before resumed side effects"
      (are [body answers] (= [invalid-state-error []] (resume body answers))
        '(let [v (if flag (do (mrtr/=> {}) (event! :resumed)) :skip)]
           [:old v]) []
        '(loop [i 0]
           (if (zero? i)
             (do (mrtr/=> {}) (event! :resumed) (recur (inc i)))
             :old)) []
        '(do (mrtr/=> {}) (event! :old) (mrtr/=> {}) (event! :resumed)) [{}]))
    (testing "changes outside the continuation graph leave tokens valid"
      (is (= [:resumed [:resumed]]
             (resume '(do (event! :old) (mrtr/=> {}) (event! :resumed)) []))))))

(deftest reload-test
  (let [source "(mrtr/defn reloadable [_ xs]
                  (let [ys (mapv #(+ % 1) xs)]
                    (if (seq xs) [ys (mrtr/=> {:a (input)})] :empty)))"
        define! #(eval-in-ns (read-string source))
        {:keys [same-ids? token result]}
        (reload-and-resume 'reloadable define! #(dotimes [_ 3] (define!)) [1 2] [{:a 3}])]
    (is (= {:same-ids? true :result [[2 3] {:a 3}]}
           {:same-ids? same-ids? :result result}))
    (testing "changing the source removes the old steps"
      (eval-in-ns '(mrtr/defn reloadable [_ xs] xs))
      (is (= [invalid-state-error #{}]
             [((edn-resumer) (request token {:a 3}) nil)
              (analysis/registered-ids (owner-id 'reloadable))])))))

(defmacro with-custom-gensym [v & body]
  (let [s (gensym "customTemp")]
    `(let [~s ~v] ~@body ~s)))

(deftest macro-generated-locals-keep-ids-stable-test
  (let [owner (owner-id 'generated-locals)
        ids (fn [body]
              (eval-in-ns `(mrtr/defn ~'generated-locals [~'_ ~'x] ~body))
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
      (are [body init-arg answers expected]
           (do (reset! events [])
               (let [r (reload-and-resume 'generated-locals
                                          #(eval-in-ns `(mrtr/defn ~'generated-locals [~'_ ~'x] ~body))
                                          init-arg answers)]
                 (= expected {:same-ids? (:same-ids? r) :result (:result r) :events @events})))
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
        {:same-ids? true :result [:first :second] :events []}))
    (testing "renaming locals keeps ids and in-flight tokens"
      (let [define-with #(binding [*capture-layout* %]
                           (eval-in-ns '(mrtr/defn layout-dependent [_ _] (layout-dependent-flow))))]
        (is (= {:same-ids? true :result ["value" "value" {}]}
               (select-keys (reload-and-resume 'layout-dependent
                                               #(define-with ['left 'right])
                                               #(define-with ['right 'other])
                                               nil [{}])
                            [:same-ids? :result])))))
    (testing "renaming locals across nested => keeps ids and resumes tokens"
      (let [define-with (fn [local]
                          (eval-in-ns `(mrtr/defn ~'portable-rename [~'_ ~local]
                                         (mrtr/=> {:first (input)})
                                         (mrtr/=> {:second (input)})
                                         ~local)))]
        (is (= {:same-ids? true :result "kept"}
               (select-keys (reload-and-resume 'portable-rename
                                               #(define-with 'original-name)
                                               #(define-with 'renamed-local)
                                               "kept" [{:first 1} {:second 2}])
                            [:same-ids? :result])))))))

(def portable-factor 10)

(mrtr/defn portable-closures [_ k]
  [(mapv (fn [x] (* x k portable-factor)) (:xs (mrtr/=> {:xs (input)})))
   (#'portable-transform (:y (mrtr/=> {:y (input)})))])

(deftest portable-closures-are-deferred-test
  (check (assoc portable :json json-provider) portable-closures 2 [{:xs [1 2]} {:y 5}]
         {:rounds [#{:xs} #{:y}] :result [[20 40] 6]}))

(mrtr/defn inline-let [_ x]
  ["a" (let [y (:a (mrtr/=> {:a (input)}))] y) x])

(mrtr/defn shadowing-let [_ x]
  [x (let [x (:a (mrtr/=> {:a (input)}))] x) x])

(mrtr/defn shadowing-global [_ _]
  (identity (let [identity (:a (mrtr/=> {:a (input)}))] identity)))

(defmacro read-outer-x [] 'x)

(mrtr/defn shadowing-macro [_ x]
  [(let [x :inner] (mrtr/=> {}) x) (identity (read-outer-x))])

(mrtr/defn shadowing-deferred-fn [_ x]
  ((fn [v] [v (read-outer-x)]) (letfn [(x [] :inner)] (mrtr/=> {}) (x))))

(defmacro read-portable-factor [] 'portable-factor)

(mrtr/defn shadowing-macro-global [_ _]
  (let [a (let [portable-factor 1] (mrtr/=> {}) portable-factor)]
    [a (read-portable-factor)]))

(mrtr/defn shadowing-macro-global-letfn [_ _]
  ((fn [a] [a (read-portable-factor)])
   (letfn [(portable-factor [] 1)] (mrtr/=> {}) (portable-factor))))

(def ^:const outer-constant 42)
(defmacro read-outer-constant [] 'outer-constant)

(mrtr/defn shadowing-folded-global [_ _]
  [(let [outer-constant 1] (mrtr/=> {}) outer-constant)
   [(read-outer-constant)]])

(mrtr/defn letfn-body [_ x]
  (str (letfn [(g [v] (str "g" v x))] (g (:a (mrtr/=> {:a (input)})))) "!"))

(mrtr/defn letfn-rounds [req prefix]
  (letfn [(left [n] (if (zero? n) (str prefix "L") (right (dec n))))
          (right [n] (if (zero? n) (str prefix "R") (left (dec n))))
          (unused [] req)]
    (let [prefix "inner"
          right "shadow"
          a (left (:a (mrtr/=> {:a (input)})))
          b (if (= a "xL") (:b (mrtr/=> {:b (input)})) 0)]
      [prefix right a (left b)])))

(mrtr/defn letfn-loop [_ x]
  (letfn [(add [n] (+ x n))]
    (loop [acc []]
      (if (< (count acc) 2)
        (recur (conj acc (add (:n (mrtr/=> {:n (input)})))))
        (add (reduce + acc))))))

(deftest portable-letfn-test
  (let [providers (assoc portable :json json-provider)]
    (check providers letfn-body "x" [{:a 1}] {:rounds [#{:a}] :result "g1x!"})
    (testing "mutual recursion, shadowed locals and a join; the unused request stays out of state"
      (check providers letfn-rounds "x" [{:a 2} {:b 3}]
             {:rounds [#{:a} #{:b}] :result ["inner" "shadow" "xL" "xR"]}))
    (testing "the loop step and its suspension both use the helper"
      (check providers letfn-loop 10 [{:n 1} {:n 2}] {:rounds [#{:n} #{:n}] :result 33})))
  (testing "helper definitions participate in step identity up to local renaming"
    (let [define! #(eval-in-ns '(mrtr/defn reload-helper [_ x]
                                  (letfn [(f [v] (+ v x))] (f (:a (mrtr/=> {:a (input)}))))))
          resume #(select-keys (reload-and-resume 'reload-helper define! % 2 [{:a 3}])
                               [:same-ids? :result])]
      (is (= [{:same-ids? true :result 5} {:same-ids? false :result invalid-state-error}]
             [(resume #(eval-in-ns '(mrtr/defn reload-helper [_ y]
                                      (letfn [(g [n] (+ n y))] (g (:a (mrtr/=> {:a (input)})))))))
              (resume #(eval-in-ns '(mrtr/defn reload-helper [_ x]
                                      (letfn [(f [v] (- v x))] (f (:a (mrtr/=> {:a (input)})))))))])))))

(mrtr/defn shadow-let-in-meta [_ _]
  (let [x :outer]
    (let [v [(let [x :inner] (mrtr/=> {:a (input)}) x)
             ^{:k x} [1]
             ^{:nested ^{:deep x} [2]} [3]]]
      [(nth v 0)
       (meta (nth v 1))
       (meta (:nested (meta (nth v 2))))])))

(mrtr/defn shadow-letfn-in-meta [_ _]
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
  (check shadowing-global nil [{:a "i"}] {:rounds [#{:a}] :result "i"})
  (testing "a macro can reference an outer local without naming it in the source"
    (doseq [f [shadowing-macro shadowing-deferred-fn]]
      (check f :outer [{}] {:rounds [#{}] :result [:inner :outer]})))
  (testing "a macro can reference a global hidden by a let or letfn binding"
    (doseq [f [shadowing-macro-global shadowing-macro-global-letfn]]
      (check f nil [{}] {:rounds [#{}] :result [1 10]})))
  (testing "the analyzer can fold away the entire collection containing the reference"
    (check shadowing-folded-global nil [{}] {:rounds [#{}] :result [1 [42]]}))
  (check shadow-let-in-meta nil [{:a 1}]
         {:rounds [#{:a}] :result [:inner {:k :outer} {:deep :outer}]})
  (check shadow-letfn-in-meta nil [{:a 1}]
         {:rounds [#{:a}] :result [:inner {:k :outer} {:k :outer} :ok]})
  (testing "a non-tail let joins only when its bindings shadow the rest"
    (is (= [1 2 1]
           (mapv #(count (analysis/registered-ids (owner-id %)))
                 ['inline-let 'shadowing-let 'shadowing-global])))))

;; --- request parameter ------------------------------------------------------------------

(mrtr/defn round-flow [req label]
  (let [r1-round (:round (c/transport-meta req))
        {:keys [a]} (mrtr/=> {:a (input)})
        r2-round (:round (c/transport-meta req))
        {:keys [b]} (mrtr/=> {:b (input)})]
    (-> (supply-async (fn [] (:round (c/transport-meta req))))
        (.thenApplyAsync (fn [round] [label [r1-round r2-round round] [a b] req])))))

(mrtr/defn async-jump-helper [req]
  (mrtr/=> {:a (input)})
  [(:round (c/transport-meta req)) *print-length*])

(mrtr/defn round-loop [request]
  (let [rounds (loop [acc []]
                 (let [round (:round (c/transport-meta request))
                       more? (if (< round 3) (:more (mrtr/=> {:more (input)})) false)
                       acc (conj acc [round (:round (c/transport-meta request))])]
                   (if more? (recur acc) acc)))]
    [rounds (:round (c/transport-meta request))]))

(mrtr/defn shadow-request [request value]
  [(let [request value] (mrtr/=> {}) request)
   (:round (c/transport-meta request))])

(mrtr/defn letfn-request [req _]
  (letfn [(original [] (:round (c/transport-meta req)))]
    (mrtr/=> {})
    [(original) (:round (c/transport-meta req))]))

(defn- round-request [token responses round]
  (request token responses {::mcp/operation default-operation :round round}))

(deftest request-parameter-test
  (testing "a reconstructed letfn still closes over the original request"
    (let [h (mrtr/handler letfn-request {:provider (kv-provider)})
          r (h (round-request nil nil 1) nil)]
      (is (= [1 2] (h (round-request (:request-state r) {} 2) nil)))))
  (testing "a renamed request resumes the same step, but a saved local does not"
    (let [define! (fn [source]
                    (eval-in-ns source)
                    (analysis/registered-ids (owner-id 'request-layout)))
          ids (define! '(mrtr/defn request-layout [req x] (mrtr/=> {}) req))
          renamed (define! '(mrtr/defn request-layout [r x] (mrtr/=> {}) r))
          captured (define! '(mrtr/defn request-layout [r x] (mrtr/=> {}) x))]
      (is (= [true false] [(= ids renamed) (= ids captured)]))))
  (testing "plain Java workers and callbacks close over the active request on retry"
    (doseq [[provider-name make] (assoc portable :json json-provider)]
      (testing (name provider-name)
        (let [h (mrtr/handler round-flow {:provider (make)})
              r1 (h (round-request nil nil 1) "go")
              r2 (h (round-request (:request-state r1) {:a "first"} 2) ::retry)
              req (round-request (:request-state r2) {:b "second"} 3)]
          (is (= ["go" [1 2 3] ["first" "second"] req] (resolved (h req ::retry))))))))
  (testing "loop and join steps receive the new round's request; shadowed locals are ordinary captures"
    (let [h (mrtr/handler round-loop {:provider (edn-provider)})
          r1 (h (round-request nil nil 1))
          r2 (h (round-request (:request-state r1) {:more true} 2))
          shadow (mrtr/handler shadow-request {:provider (edn-provider)})
          r (shadow (round-request nil nil 1) "local")]
      (is (= [[[[1 2] [2 3] [3 3]] 3] ["local" 2]]
             [(h (round-request (:request-state r2) {:more true} 3))
              (shadow (round-request (:request-state r) {} 2) nil)]))))
  (testing "async Jumps preserve the active request and application bindings"
    (let [pending (CompletableFuture.)
          h (mrtr/handler (fn [_ _] pending) {:provider (edn-provider)})
          req (request nil nil {::mcp/operation default-operation :round :round-jump})
          result (binding [*print-length* 42] (h req {}))
          step (first (analysis/registered-ids (owner-id 'async-jump-helper)))]
      (.complete pending (analysis/->Jump step [] {:a :ignored}))
      (is (= [:round-jump 42] (resolved result))))))

;; --- integration -------------------------------------------------------------------------

(mrtr/defn tool-flow [_ {:keys [amount]}]
  (let [{:keys [answer]} (mrtr/=> {:answer (input)})]
    (if (= "accept" (:action answer)) amount "Declined")))

(mrtr/defn unwrapped-tool [request _]
  (let [secret (c/context request)]
    (mrtr/=> {})
    secret))

(deftest unwrapped-handler-registration-test
  (let [{:keys [session]} (stream-test/make-stream-fixture)
        before @session
        tool (server/tool "test" schema unwrapped-tool)]
    (are [registration]
         (thrown-with-msg? clojure.lang.ExceptionInfo #"unwrapped-tool.*mrtr/handler" registration)
      (stream-test/make-stream-fixture {:tools [tool]})
      (server/add-tool session tool)
      (server/add-prompt session (server/prompt "test" #'unwrapped-tool))
      (server/add-resource session (server/resource-spec "test://resource" "test" unwrapped-tool))
      (server/assoc-method (server/make-dispatch) "x/method" unwrapped-tool)
      (server/assoc-notification (server/make-dispatch) "x/updated" #'unwrapped-tool :legacy))
    (are [registration]
         (thrown-with-msg? clojure.lang.ExceptionInfo #"unwrapped-tool.*completion/complete does not support" registration)
      (server/add-completion session (server/completion :prompt "test" unwrapped-tool))
      (server/set-completion-handler session #'unwrapped-tool))
    (is (identical? before @session))))

(deftest inverted-lazy-handler-test
  (let [factory #(throw (AssertionError. "Construction must not force a lazy handler"))]
    (with-local-vars [wrapped (server/lazy-handler factory)]
      (are [f]
           (thrown-with-msg? clojure.lang.ExceptionInfo #"mrtr/handler inside the lazy-handler" (mrtr/handler f))
        (server/lazy-handler factory {:warm? false})
        (server/lazy-handler factory)
        wrapped))))

(deftest lazy-unwrapped-handler-test
  (testing "warmup rejects a symbol resolving to an unwrapped Var"
    (let [handler (server/lazy-handler `unwrapped-tool)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unwrapped-tool.*mrtr/handler"
                            ((:resolve! (lazy/warm-entry handler)))))))
  (testing "an unwrapped factory result is rejected before caching"
    (let [attempts (atom 0)
          handler (server/lazy-handler #(if (= 1 (swap! attempts inc)) unwrapped-tool identity)
                                       {:warm? false})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unwrapped-tool.*mrtr/handler"
                            (handler :first)))
      (is (= :second (handler :second))))))

(deftest lazy-unwrapped-completion-test
  (let [warm (server/lazy-handler `unwrapped-tool)
        cold (server/lazy-handler (constantly unwrapped-tool) {:warm? false})
        {:keys [session]} (stream-test/make-stream-fixture
                           {:completions [(server/completion :prompt "test" warm)]
                            :default-completion-handler cold})
        specific (get-in @session [:handlers :completions ["ref/prompt" "test"]])
        default (get-in @session [:handlers :def-completion])]
    (are [resolve-handler]
         (thrown-with-msg? clojure.lang.ExceptionInfo #"unwrapped-tool.*completion/complete does not support" resolve-handler)
      ((:resolve! (lazy/warm-entry specific)))
      (specific nil {})
      (default nil {}))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unwrapped-tool.*mrtr/handler"
                          (warm nil {})))))

(deftest lazy-handler-cold-retry-test
  (let [builds (atom 0)
        factory (fn []
                  (swap! builds inc)
                  (mrtr/handler #'tool-flow {:provider (edn-provider)}))
        initial (server/lazy-handler factory {:warm? false})
        retry (server/lazy-handler factory {:warm? false})
        token (:request-state (initial (request) {:amount 17}))]
    (is (= [1 17 2]
           [@builds (retry (request token {:answer {:action "accept"}}) nil) @builds]))))

(deftest non-string-request-state-test
  (let [call (fn [handler]
               (let [session (stream-test/make-stream-fixture
                              {:context "server-only" :tools [(server/tool "test" schema handler)]})]
                 (stream-test/call session {:id 1 :method "tools/call"
                                            :params {:name "test" :_meta (stream-test/meta*)}})))]
    (are [handler]
         (= {:jsonrpc "2.0" :id 1
             :error {:code -32603 :message "requestState must be a string; wrap mrtr/defn handlers with mrtr/handler"}}
            (call handler))
      (fn [request args] (unwrapped-tool request args))
      (fn [_ _] (c/input-required nil {:secret "server-only"}))
      (fn [_ _] (c/input-required nil 42))
      (fn [_ _] (c/input-required nil false)))))

(deftest rejected-suspensions-preserve-store-capacity-test
  (let [provider (state/kv-provider (state/memory-store {:max-entries 1}))
        wrapped (mrtr/handler tool-flow {:provider provider})
        bad-meta (mrtr/handler (fn [req args] (assoc (tool-flow req args) :_meta "bad")) {:provider provider})
        session (stream-test/make-stream-fixture {:tools [(server/tool "confirm" schema wrapped)]})
        call #(stream-test/call session {:id %1 :method "tools/call"
                                         :params (cond-> {:name "confirm"} %2 (assoc :_meta (stream-test/meta* %2)))})]
    (stream-test/call session {:id 1 :method "initialize"
                               :params {:protocolVersion "2025-11-25" :capabilities {:elicitation {}}
                                        :clientInfo {:name "legacy" :version "1"}}})
    (stream-test/call session {:method "notifications/initialized"})
    (is (= (c/internal-error "InputRequired result :_meta must be a map")
           (bad-meta (request) {})))
    (is (= ["input-required is only supported under MCP 2026-07-28" -32021 "input_required"]
           [(get-in (call 2 nil) [:error :message])
            (get-in (call 3 {}) [:error :code])
            (get-in (call 4 {:elicitation {}}) [:result :resultType])]))))

(deftest stream-round-trip-test
  (let [session (server/create-server {:server-info (server/server-info "MRTR" "1")
                                       :expose-error-messages? true
                                       :serde (charred/serde {})})
        provider (json-provider)
        wrapped (mrtr/handler tool-flow {:provider provider})]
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
          accept {:answer {:action "accept"}}
          obsolete (state/emit-state provider {:operation {:method "tools/call" :name "first"} :additional nil}
                                     {:continuation "absent" :captures [] :input-keys []})]
      (is (= ["input_required" "100" "Declined"]
             [(get-in r1 [:result :resultType])
              (get-in (call "first" token accept) [:result :content 0 :text])
              (get-in (call "first" token nil) [:result :content 0 :text])]))
      (are [tool state]
           (= {:jsonrpc "2.0" :id 2 :error {:code -32602 :message "Invalid request state"}}
              (call tool state accept))
        "other" token
        "first" (flip-char token)
        "first" obsolete
        "first" {}
        "first" false)
      (are [state responses]
           (= {:jsonrpc "2.0" :id 2
               :error {:code -32602 :message "inputResponses must be an object or null"}}
              (call "first" state responses))
        nil []
        token [[:answer {:action "accept"}]]
        token false
        token "invalid"
        token 1))))
