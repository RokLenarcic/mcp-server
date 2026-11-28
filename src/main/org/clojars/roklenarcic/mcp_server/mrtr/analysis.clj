(ns org.clojars.roklenarcic.mcp-server.mrtr.analysis
  "Implementation of MRTR suspension: a continuation-passing transformation of
   mrtr/defn bodies, lexical capture analysis and continuation dispatch.

    Uses org.clojure/tools.analyzer.jvm for compile-time analysis.

   Overview of the transformation:
   - The function body is analyzed and converted to continuation-passing style.
     Every `=>` becomes a suspension whose callback is the rest of the code.
   - Code following an if/case/loop that suspends is turned into a single
     shared join step that every branch jumps to, so it is never duplicated.
   - Loops that suspend become steps that are re-entered through a trampoline
     (run-steps), so iterations do not grow the stack.
   - The transformed code is analyzed again. Every callback (suspension, join,
     loop step) is lifted into a registered implementation taking its captured
     locals as a vector. Captures are the free locals the callback references.
   - Steps are registered when the namespace loads, keyed by an id derived from
     their macroexpanded body with locals canonically renamed, capture layout
     and type hints. Nested step ids are included, so another process running
     the same code can resume them."
  (:require [clojure.tools.analyzer.ast :as ast]
            [clojure.tools.analyzer.jvm :as analyzer]
            [clojure.tools.analyzer.jvm.utils :as analyzer-utils]
            [clojure.tools.analyzer.passes.jvm.emit-form :as emit]
            [clojure.walk :as walk]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.request-state :as state])
  (:import (clojure.lang Compiler$LocalBinding IObj)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util.concurrent CompletableFuture)
           (java.util.function Function)
           (org.clojars.roklenarcic.mcp_server.modern InputRequest)))

(def ^:dynamic *compiling* false)

;; --- runtime -------------------------------------------------------------------

;; :entries maps a step id to its implementation (fn [captures values]).
;; :captures maps a portable step id to its diagnostic capture names.
;; :owners maps a function (ns/name) to its step ids, so redefining a function
;; removes the steps of its previous definition.
(defonce ^:private registry (atom {:owners {} :entries {} :captures {}}))

(defrecord Continuation [id captures input-keys])

;; A request to run the step `id` with `captures` and `values`. Returned instead
;; of calling the step directly, so that loops and joins run in constant stack.
(defrecord Jump [id captures values])

(defn register-continuations!
  ([owner entries] (register-continuations! owner entries nil))
  ([owner entries capture-names]
   (swap! registry (fn [{:keys [owners] :as r}]
                     (let [previous (get owners owner)]
                       (-> r
                           (update :entries #(merge (apply dissoc % previous) entries))
                           (update :captures #(merge (apply dissoc % previous) capture-names))
                           (assoc-in [:owners owner] (set (keys entries)))))))
   nil))

(defn registered-ids
  "Returns the step ids registered for the function `owner` (\"ns/name\")."
  [owner]
  (get-in @registry [:owners owner]))

(defn entry
  "Returns the registered implementation of step id."
  [id]
  (or (get (:entries @registry) id)
      (throw (ex-info "Unknown MRTR continuation; its defining code may have changed or is not loaded"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/unknown-continuation :continuation id}))))

(defn invoke-entry [id captures values]
  ((entry id) captures values))

(defn run-steps
  "Trampoline: runs Jump results until a value or suspension is produced."
  [result]
  (loop [result result]
    (if (instance? Jump result)
      (let [^Jump j result]
        (recur (invoke-entry (.-id j) (.-captures j) (.-values j))))
      result)))

(defn jump
  "Jump to a step reference [id captures], passing it a vector of values.
   References are plain data, as they may be captured across a suspension."
  [step values]
  (->Jump (nth step 0) (nth step 1) values))

(defn suspend [id captures requests]
  (when-not (and (map? requests) (every? #(instance? InputRequest %) (vals requests)))
    (throw (ex-info "=> expects a map of input request keys to InputRequest objects"
                    {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input})))
  (when-not (every? #(or (string? %) (keyword? %)) (keys requests))
    (throw (ex-info "=> input request keys must be strings or keywords"
                    {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input})))
  (let [wire-keys (map #(if (keyword? %) (subs (str %) 1) %) (keys requests))]
    (when-not (= (count requests) (count (set wire-keys)))
      (throw (ex-info "=> input request keys must be unique after conversion to strings"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input}))))
  (modern/input-required (not-empty requests)
                         (->Continuation id captures
                                         (mapv (fn [key] [(keyword? key) (if (keyword? key) (subs (str key) 1) key)])
                                               (keys requests)))))

(defn- portable-value! [capture path value]
  (let [visit #(portable-value! capture %1 %2)]
    (cond
      (or (nil? value) (boolean? value) (string? value) (char? value)
          (keyword? value) (symbol? value)
          (contains? #{Byte Short Integer Long Float Double java.math.BigInteger
                       java.math.BigDecimal clojure.lang.BigInt clojure.lang.Ratio} (class value))) nil
      (record? value) (throw (ex-info "Records are not portable MRTR captures"
                                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                                       :capture capture :path path :class (class value)}))
      (map? value) (doseq [[k v] value]
                     (visit (conj path [:key k]) k)
                     (visit (conj path k) v))
      ;; PersistentQueue implements IPersistentList (list? is true) but not ISeq
      ;; and does not round-trip as EDN.
      (or (vector? value) (and (list? value) (seq? value)) (set? value))
      (doseq [[i v] (map-indexed vector value)] (visit (conj path i) v))
      :else (throw (ex-info (str "Non-portable MRTR capture " capture " at " (pr-str path)
                                 "; construct it after suspension or use => with process-local storage")
                            {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                             :capture capture :path path :class (class value)})))))

(defn suspend-portable [id captures requests]
  (let [names (or (get-in @registry [:captures id])
                  (map #(symbol (str "capture-" %)) (range (count captures))))]
    (doseq [[capture value] (map vector names captures)]
      (portable-value! capture [] value)))
  (suspend id captures requests))

;; Markers produced by the transformation. They never run: each is replaced by
;; the second pass of compile-definition.
(defn- uncompiled [& _] (throw (ex-info "Uncompiled MRTR form" {})))
(def await-input uncompiled)
(def await-portable-input uncompiled)
(def suspension uncompiled)
(def portable-suspension uncompiled)
(def loop-entry uncompiled)
(def join-entry uncompiled)
(def method-recur uncompiled)

(defn expand-suspension [requests portable?]
  (when-not *compiling*
    (throw (ex-info "MRTR suspension must occur inside mrtr/defn" {})))
  (if portable? `(await-portable-input ~requests) `(await-input ~requests)))

;; --- compile helpers -------------------------------------------------------------

(defn- canonical-form
  "Fully macroexpanded form with every local renamed to its ordinal in AST
   order, keeping type hints. Alpha-equivalent code, including the names
   generated by macros such as case, doseq or destructuring, gives equal forms."
  [source]
  (let [names (volatile! {})
        rename (fn [node]
                 (if (#{:binding :local} (:op node))
                   (let [n (:name node)
                         canonical (or (get @names n)
                                       (let [s (symbol (str "local__" (count @names)))]
                                         (vswap! names assoc n s)
                                         s))]
                     (assoc node :name (with-meta canonical (select-keys (meta (:form node)) [:tag]))))
                   node))]
    (emit/emit-form (ast/prewalk (analyzer/analyze source (analyzer/empty-env)) rename) #{:hygienic})))

(defn- identity-string [source]
  (let [;; Only type hints affect identity; source locations and other metadata
        ;; can vary between loads. Encode hints as data rather than print metadata.
        source (walk/postwalk (fn [x]
                                (if (and (symbol? x) (:tag (meta x)))
                                  [::hinted-symbol (with-meta x nil) (:tag (meta x))]
                                  x))
                              (canonical-form source))
        ^String text (binding [*print-meta* false *print-length* nil *print-level* nil
                               *print-namespace-maps* false *print-readably* true *print-dup* false]
                       (pr-str source))
        bytes (.digest (MessageDigest/getInstance "SHA-256")
                       (.getBytes text StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 255 %)) bytes))))

;; Analyzed nodes are emitted without renaming locals, so generated code and code
;; kept in its original form refer to locals by the same names.
(defn- form [node] (emit/emit-form node))

(defn- raw
  "Form of a subtree without suspensions: its original form, which compiles
   exactly as written. Only subtrees containing a recur to the function are
   re-emitted, to mark that recur."
  [node]
  (if (some #(= ::method-recur (:op %)) (ast/nodes node)) (form node) (:form node)))

(defn- hinted
  "Adds node's inferred type hint to the symbol bound to its value, so interop
   on values saved across a suspension does not compile to reflection.
   Primitive, boxed primitive and Clojure collection classes are skipped:
   an initializer may compile to a primitive, and a serialized value may change
   concrete collection type."
  [sym node]
  (let [tag (:tag node)]
    (if (and (class? tag)
             (not (.isPrimitive ^Class tag))
             (not= Object tag)
             (not (.isAssignableFrom Number ^Class tag))
             (not (#{Boolean Character} tag))
             (not (.startsWith (.getName ^Class tag) "clojure.lang.")))
      (vary-meta sym assoc :tag (if (.isArray ^Class tag) (.getName ^Class tag) (symbol (.getName ^Class tag))))
      sym)))

(defn- await? [node]
  (and (= :invoke (:op node)) (#{#'await-input #'await-portable-input} (get-in node [:fn :var]))))

(defn- portable-await? [node]
  (and (await? node) (= #'await-portable-input (get-in node [:fn :var]))))

(defn- parking? [node] (boolean (some await? (ast/nodes node))))

(defn- unsupported! [node]
  (throw (ex-info (str "MRTR suspension (=>) is not supported inside " (name (:op node))
                       "; move the suspension outside of it")
                  {:type :org.clojars.roklenarcic.mcp-server.mrtr/unsupported-suspension
                   :op (:op node) :form (:form node)})))

(defn- next-id [context kind]
  (str (:owner context) "/" kind "/" (swap! (:counter context) inc)))

(defn- loop-recur? [node context]
  (and (:loop-id context)
       (some #(and (= :recur (:op %)) (= (:loop-id %) (:loop-id context))) (ast/nodes node))))

;; --- CPS transformation ------------------------------------------------------------
;;
;; cps takes an analyzed node and k, a function from the form of the node's value
;; to the form of the rest of the computation, and returns a form. k is called at
;; most once per emitted code path; where a node would call k from several
;; branches, with-join turns k into a shared step first.

(declare cps)

(defn- join-step
  "A join step running rest, a form that reads the joined value as value."
  [value rest context]
  (let [values (gensym "joined__mrtr__")]
    `(join-entry ~(next-id context "join")
                 (fn [~values] (let [~value (nth ~values 0)] ~rest)))))

(defn- with-join
  "Calls (f k') where k' may be called from several branches. Unless k is the
   identity (tail position), the rest of the computation becomes one join step
   that every branch jumps to with its value."
  [k node context f]
  (if (identical? k identity)
    (f k)
    (let [value (hinted (gensym "value__mrtr__") node)
          join (gensym "join__mrtr__")]
      `(let [~join ~(join-step value (k value) context)]
         ~(f (fn [v] `(jump ~join [~v])))))))

(defn- symbols [form]
  (into #{} (comp (filter simple-symbol?) (map #(with-meta % nil)))
        (tree-seq coll? seq form)))

(defn- with-scope
  "Calls (f k') for a node binding names around a single path to its value.
   The rest of the computation is placed inline inside that scope unless it
   mentions one of names, which the scope would shadow; then it becomes a join
   step defined outside the scope."
  [k node names context f]
  (if (identical? k identity)
    (f k)
    (let [value (hinted (gensym "value__mrtr__") node)
          rest (k value)]
      (if (some (symbols rest) (map #(with-meta % nil) names))
        (let [join (gensym "join__mrtr__")]
          `(let [~join ~(join-step value rest context)]
             ~(f (fn [v] `(jump ~join [~v])))))
        (f (fn [v] `(let [~value ~v] ~rest)))))))

(defn- deferrable?
  "Nodes re-evaluated after a suspension instead of saved: their evaluation
   has no side effects and reads no mutable state."
  [node]
  (or (#{:const :quote :local :the-var} (:op node))
      (and (= :fn (:op node)) (not (parking? node)))))

(defn- cps-values
  "Evaluates nodes in order, then calls k with a vector of forms naming their values."
  [nodes k context]
  (if-let [node (first nodes)]
    (let [later-awaits (when (= :var (:op node))
                         (filter await? (mapcat ast/nodes (next nodes))))
          portable? (some portable-await? later-awaits)]
      (when (and portable? (some #(not (portable-await? %)) later-awaits))
        (throw (ex-info "A global reference cannot span both => and =*> in one expression; split the expression with let"
                        {:type :org.clojars.roklenarcic.mcp-server.mrtr/mixed-suspension
                         :form (:form node)})))
      (if (or (deferrable? node) portable?)
        (cps-values (next nodes) #(k (into [(if portable? (form node) (raw node))] %)) context)
        (cps node (fn [value]
                    (let [saved (hinted (gensym "value__mrtr__") node)]
                      `(let [~saved ~value]
                         ~(cps-values (next nodes) #(k (into [saved] %)) context)))) context)))
    (k [])))

(defn- expression-with-values
  "Evaluates node's children in the analyzer's evaluation order, then emits node
   with its children replaced by the saved values."
  [node k context]
  (let [map? (= :map (:op node))
        children (if map? (interleave (:keys node) (:vals node)) (ast/children node))]
    (cps-values children
                (fn [values]
                  (let [remaining (atom values)
                        replace-child (fn [_]
                                        (let [v (first @remaining)]
                                          (swap! remaining next)
                                          (if (symbol? v)
                                            {:op :local :form v :name v :children []}
                                            {:op :const :form v :children []})))
                        replaced (if map?
                                   (let [pairs (mapv (fn [k v] [(replace-child k) (replace-child v)])
                                                     (:keys node) (:vals node))]
                                     (assoc node :keys (mapv first pairs) :vals (mapv second pairs)))
                                   (ast/update-children node replace-child))]
                    (k (form replaced)))) context)))

(defn- cps-bindings [bindings body k context]
  (if-let [binding (first bindings)]
    (cps (:init binding)
         (fn [value]
           `(let [~(form binding) ~value]
              ~(cps-bindings (next bindings) body k context))) context)
    (cps body k context)))

(defn- cps-loop [node k context]
  (with-join k node context
    (fn [k]
      (let [step (gensym "loop-step__mrtr__")
            values (gensym "loop-values__mrtr__")
            id (next-id context "loop")
            bindings (:bindings node)
            last-index (into {} (map-indexed (fn [i b] [(with-meta (form b) nil) i]) bindings))
            active? (fn [i b] (= i (get last-index (with-meta (form b) nil))))]
        (cps-bindings bindings
                      {:op :const :form nil :children []}
                      (fn [_]
                        `(loop-entry ~id
                                     (fn ~step [~values]
                                       (let [~@(mapcat (fn [i binding]
                                                         (when (active? i binding)
                                                           [(hinted (with-meta (form binding) nil) binding)
                                                            `(nth ~values ~i)]))
                                                       (range) bindings)]
                                         ~(cps (:body node) k (assoc context :loop-id (:loop-id node) :step step))))
                                     [~@(map-indexed (fn [i binding]
                                                       (when (active? i binding)
                                                         (with-meta (form binding) nil)))
                                                     bindings)]))
                      context)))))

(defn- strip-form-meta [node]
  (update node :form #(if (instance? IObj %) (with-meta % nil) %)))

(defn- cps [node k context]
  (cond
    (and (= :fn (:op node)) (parking? node)) (unsupported! node)

    (#{:monitor-enter :monitor-exit} (:op node)) (unsupported! node)

    (await? node)
    (cps (first (:args node))
         (fn [requests]
           (let [answer (gensym "answer__mrtr__")]
             `(~(if (portable-await? node) `portable-suspension `suspension)
               ~(next-id context "input") ~requests (fn [~answer] ~(k answer)))))
         context)

    ;; Recur of the transformed loop, even inside a subtree without suspensions.
    (and (:loop-id context) (= :recur (:op node)) (= (:loop-id node) (:loop-id context)))
    (cps-values (:exprs node) (fn [values] `(jump ~(:step context) [~@values])) context)

    (and (not (parking? node)) (not (loop-recur? node context)))
    (k (raw node))

    :else
    (case (:op node)
      ;; The rest of the expression stays inline unless these bindings would
      ;; shadow a name it references; then it becomes a join defined outside.
      :let (with-scope k node (map form (:bindings node)) context
             (fn [k] (cps-bindings (:bindings node) (:body node) k context)))
      :letfn (if (some parking? (map :init (:bindings node)))
               (unsupported! node)
               (with-scope k node (map form (:bindings node)) context
                 (fn [k] `(letfn* [~@(mapcat (fn [b] [(form b) (raw (:init b))]) (:bindings node))]
                                  ~(cps (:body node) k context)))))
      :with-meta (if (parking? (:meta node))
                   (unsupported! node)
                   (let [source-meta (select-keys (meta (:form node)) [:line :column :end-line :end-column :file])]
                     (cps-values [(strip-form-meta (:expr node)) (:meta node)]
                                 (fn [[expr meta]]
                                   (k (cond-> (hinted `(with-meta ~expr ~meta) node)
                                        (seq source-meta) (vary-meta merge source-meta))))
                                 context)))
      :do (reduce (fn [tail statement] (cps statement (fn [value] `(do ~value ~tail)) context))
                  (cps (:ret node) k context)
                  (reverse (:statements node)))
      :if (cps (:test node)
               (fn [test]
                 (with-join k node context
                   (fn [k] `(if ~test ~(cps (:then node) k context) ~(cps (:else node) k context)))))
               context)
      :case (cps (:test node)
                 (fn [test]
                   (with-join k node context
                     (fn [k]
                       (let [sym (gensym "case__mrtr__")
                             result (assoc node
                                           :test {:op :local :name sym :form sym :children []}
                                           :default {:op :const :form (cps (:default node) k context) :children []}
                                           :thens (mapv #(assoc % :then {:op :const :form (cps (:then %) k context) :children []})
                                                        (:thens node)))]
                         ;; case* hashes and collision handling stay as the analyzer chose them.
                         `(let [~sym ~test] ~(form result))))))
                 context)
      :loop (cps-loop node k context)
      ::method-recur (cps-values (:exprs node) (fn [values] `(method-recur ~@values)) context)
      (:invoke :prim-invoke :protocol-invoke :keyword-invoke :static-call
               :instance-call :instance-field :host-call :host-field :host-interop
               :instance? :new :vector :map :set :throw)
      (expression-with-values node k context)
      (unsupported! node))))

(defmethod emit/-emit-form ::method-recur
  [{:keys [exprs]} opts]
  `(method-recur ~@(mapv #(emit/emit-form % opts) exprs)))

(defn- transform-method
  "Transforms a fn method. The body runs as an inner fn so recur to the function
   keeps its meaning, and its result runs through the trampoline, so the
   function can also be called directly."
  [method context]
  (let [loop-id (:loop-id method)
        body (ast/postwalk (:body method)
                           #(if (and (= :recur (:op %)) (= loop-id (:loop-id %)))
                              (assoc % :op ::method-recur :children [:exprs])
                              %))
        params (mapv form (:params method))
        param-vec (if (:variadic? method) (conj (pop params) '& (peek params)) params)
        inner `(fn* ~param-vec ~(cps body identity context))
        call (if (:variadic? method) `(apply ~inner ~@params) `(~inner ~@params))]
    (assoc method :body {:op :const :form `(run-steps ~call) :children []})))

(defn- transform-function [tree context]
  (if (= :with-meta (:op tree))
    (update tree :expr transform-function context)
    (update tree :methods (fn [methods] (mapv #(transform-method % context) methods)))))

;; --- lifting callbacks into registered steps ------------------------------------------
;;
;; The transformed form is analyzed only to compute captures. Lifting itself
;; rewrites forms, so code without suspensions is compiled exactly as written.

(defn- marker [node]
  (when (= :invoke (:op node)) (get-in node [:fn :var])))

(def ^:private lifted #{#'suspension #'portable-suspension #'loop-entry #'join-entry})

(defn- suspension-marker? [v] (contains? #{#'suspension #'portable-suspension} v))

(defn- capture-info
  "Analyzes the transformed code and returns, for every suspension, loop and
   join id, the locals its callback captures: all free locals of the callback,
   including locals surrounding the definition, in traversal order, hinted from
   their bindings rather than call-site references.
   Visits each AST node once; nested callbacks contribute only their free locals."
  [tree]
  (let [captures (volatile! {})
        bindings (volatile! {})
        summary #(volatile! {:bound #{} :seen #{} :locals []})
        add-local! (fn [scope local]
                     (when-not ((:seen @scope) (:name local))
                       (vswap! scope (fn [s] (-> s
                                                 (update :seen conj (:name local))
                                                 (update :locals conj local))))))]
    (letfn [(visit [node scope]
              (case (:op node)
                :binding (do (vswap! scope update :bound conj (:name node))
                             (vswap! bindings assoc (:name node) node))
                :local (add-local! scope node)
                nil)
              (if (lifted (marker node))
                (let [[id-node a b] (:args node)
                      callback (if (suspension-marker? (marker node)) b a)]
                  (doseq [child (ast/children node)]
                    (if (identical? callback child)
                      (let [inner (summary)]
                        (visit child inner)
                        (let [{:keys [bound locals]} @inner
                              free (filterv #(not (bound (:name %))) locals)]
                          (vswap! captures assoc (:form id-node) free)
                          ;; Analyzer local names are unique per binding. Only
                          ;; free locals of a nested callback can escape into
                          ;; its parent; preserve their first-reference order.
                          (doseq [local free] (add-local! scope local))))
                      (visit child scope))))
                (doseq [child (ast/children node)] (visit child scope))))]
      (visit tree (summary))
      (let [binding-nodes @bindings]
        (update-vals @captures
                     (fn [free]
                       (mapv (fn [local]
                               (hinted (with-meta (:form local) nil)
                                       (or (get binding-nodes (:name local))
                                           {:tag (:o-tag local)})))
                             free)))))))

(declare rewrite)

(defn- lift
  "Rewrites a suspension, loop or join marker form into code that builds its
   continuation from the captured locals, and registers its callback as a step.
   The callback body is kept as generated, it is not re-emitted from an AST."
  [[head id a b] captures registered in-step?]
  (let [[callback value] (condp = head
                           `suspension [b a]
                           `portable-suspension [b a]
                           `loop-entry [a b]
                           `join-entry [a nil])
        [_ & more] callback
        self (when (symbol? (first more)) (first more))
        [[param] & body] (if self (rest more) more)
        locals (get captures id)
        saved (gensym "captures__mrtr__")
        arg (gensym "arg__mrtr__")
        references (mapv #(with-meta % nil) locals)
        ;; Eager: nested callbacks register while their parent is lifted.
        body (mapv #(rewrite % captures registered true) body)
        ;; Child steps have their final IDs before this body is hashed. Loop
        ;; self-reference remains symbolic here, avoiding a circular hash.
        id (str id "/" (identity-string `(fn* [~@locals ~@(when self [self]) ~param] ~@body)))]
    (swap! registered assoc-in [:entries id]
           `(fn [~saved ~arg]
              (let [~@(mapcat (fn [i local] [local `(nth ~saved ~i)]) (range) locals)
                    ~@(when self [self [id saved]])
                    ~param ~arg]
                ~@body)))
    (when (= head `portable-suspension)
      ;; Diagnostic capture names live in the registry rather than at the call
      ;; site, so raw macro gensyms never appear as quoted literals in step bodies.
      (swap! registered assoc-in [:captures id] `'~references))
    (condp = head
      `suspension `(suspend ~id ~references ~(rewrite value captures registered in-step?))
      `portable-suspension `(suspend-portable ~id ~references ~(rewrite value captures registered in-step?))
      `loop-entry `(->Jump ~id ~references ~(rewrite value captures registered in-step?))
      `join-entry [id references])))

(defn- rewrite
  "Walks the transformed form, lifting callbacks and turning method recur
   markers left in the function body back into recur. Rejects those markers
   inside lifted steps during this same walk, without rescanning callbacks."
  [form captures registered in-step?]
  (let [rw #(rewrite % captures registered in-step?)]
    (cond
      (seq? form) (let [head (first form)]
                    (cond
                      (= 'quote head) form
                      (= `method-recur head)
                      (if in-step?
                        (throw (ex-info "recur to the function after an MRTR suspension (=>) is not supported; use loop/recur"
                                        {:type :org.clojars.roklenarcic.mcp-server.mrtr/unsupported-suspension :op :recur}))
                        `(recur ~@(map rw (rest form))))
                      (#{`suspension `portable-suspension `loop-entry `join-entry} head) (lift form captures registered in-step?)
                      :else (with-meta (apply list (map rw form)) (meta form))))
      (record? form) form
      (vector? form) (with-meta (mapv rw form) (meta form))
      (map? form) (with-meta (into {} (map (fn [[k v]] [(rw k) (rw v)])) form) (meta form))
      (set? form) (with-meta (into #{} (map rw) form) (meta form))
      :else form)))

(defn- local-tag
  "Extracts the resolved Class for a surrounding &env binding, or nil if untyped,
   void, or unresolvable."
  [binding]
  (let [tag (cond
              (instance? Compiler$LocalBinding binding)
              (let [^Compiler$LocalBinding binding binding]
                (try
                  (when (.hasJavaClass binding)
                    (.getJavaClass binding))
                  (catch Exception _ nil)))

              (map? binding)
              (analyzer-utils/maybe-class (or (:tag binding) (:tag (meta (:form binding))))))]
    (when (and (class? tag) (not (#{Void Void/TYPE} tag)))
      tag)))

(defn- analysis-env
  "Builds a fresh analyzer environment with surrounding locals seeded via their
   binding atoms so tools.analyzer.jvm inherits their types while still honoring
   call-site type hints and isolating per-pass atom mutations."
  [local-tags]
  (assoc (analyzer/empty-env)
         :locals (into {}
                       (map (fn [[sym tag]]
                              [sym {:op :local
                                    :form sym
                                    :name sym
                                    :atom (atom {:tag (or tag Object)})}]))
                       local-tags)))

(defn- check-definition!
  "Rejects return type hints and suspensions in non-body positions of mrtr/defn
   (parameter destructuring and :pre/:post assertions)."
  [definition local-tags]
  (let [fn-form (last definition)
        arities (filter seq? (rest fn-form))]
    (when (or (:tag (meta (second definition)))
              (some (comp :tag meta first) arities))
      (throw (ex-info "mrtr/defn does not support return type hints; a suspension returns an input-required value"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/unsupported-return-hint})))
    (binding [*compiling* true]
      (doseq [[params & body] arities]
        (when (and (not-every? symbol? params)
                   (parking? (analyzer/analyze `(clojure.core/fn ~params nil) (analysis-env local-tags))))
          (throw (ex-info "MRTR suspension (=>) is not supported inside parameter destructuring; move the suspension into the function body"
                          {:type :org.clojars.roklenarcic.mcp-server.mrtr/unsupported-suspension
                           :op :params :form params})))
        (when (and (map? (first body)) (next body))
          (let [{:keys [pre post]} (first body)]
            (when (and (sequential? pre) (seq pre)
                       (parking? (analyzer/analyze `(clojure.core/fn ~params ~@pre) (analysis-env local-tags))))
              (throw (ex-info "MRTR suspension (=>) is not supported inside :pre; move the suspension into the function body"
                              {:type :org.clojars.roklenarcic.mcp-server.mrtr/unsupported-suspension
                               :op :pre :form pre})))
            (when (and (sequential? post) (seq post)
                       (parking? (analyzer/analyze `(clojure.core/fn ~params (clojure.core/fn [~'%] ~@post)) (analysis-env local-tags))))
              (throw (ex-info "MRTR suspension (=>) is not supported inside :post; move the suspension into the function body"
                              {:type :org.clojars.roklenarcic.mcp-server.mrtr/unsupported-suspension
                               :op :post :form post})))))))))

(defn compile-definition
  "Expands mrtr/defn. macro-env is the enclosing macro &env map."
  [name declarations macro-env]
  (let [owner (str (ns-name *ns*) "/" name)
        local-tags (into {} (map (fn [[sym binding]] [(with-meta sym nil) (local-tag binding)])) macro-env)
        definition (macroexpand-1 `(clojure.core/defn ~name ~@declarations))
        _ (check-definition! definition local-tags)
        ;; Analyze the function, not the def: registration stays load-time code.
        tree (binding [*compiling* true] (analyzer/analyze (last definition) (analysis-env local-tags)))
        context {:owner owner :counter (atom 0)}
        transformed (form (transform-function tree context))
        ;; Analyze the transformed code to find the locals each callback captures.
        captures (capture-info (analyzer/analyze transformed (analysis-env local-tags)))
        registered (atom {:entries {} :captures {}})
        function (rewrite transformed captures registered false)
        {:keys [entries] capture-names :captures} @registered]
    `(do
       ~(with-meta (apply list (concat (butlast definition) [function])) (meta definition))
       ~(if (seq capture-names)
          `(register-continuations! ~owner ~entries ~capture-names)
          `(register-continuations! ~owner ~entries))
       (var ~name))))

;; --- wrapper ---------------------------------------------------------------------

(defn- string-map [m]
  (into {} (map (fn [[k v]] [(if (keyword? k) (subs (str k) 1) k) v])) m))

(defn- field [m k] (if (contains? m k) (get m k) (get m (name k))))

(defn- valid-input-keys? [input-keys]
  (and (vector? input-keys)
       (every? (fn [entry]
                 (and (vector? entry)
                      (= 2 (count entry))
                      (boolean? (first entry))
                      (string? (second entry))))
               input-keys)
       (= (count input-keys) (count (set (map second input-keys))))))

(defn- finish
  "Runs pending steps and encodes a suspension into a provider token. A
   CompletableFuture result is finished when it completes; its value may itself
   be a pending step or another future."
  [provider binding result]
  (let [result (run-steps result)]
    (cond
      (instance? CompletableFuture result)
      (.thenCompose ^CompletableFuture result
                    (reify Function
                      (apply [_ value]
                        (let [r (finish provider binding value)]
                          (if (instance? CompletableFuture r) r (CompletableFuture/completedFuture r))))))

      (and (modern/input-required? result) (instance? Continuation (:request-state result)))
      (let [{:keys [id captures input-keys]} (:request-state result)]
        (assoc result :request-state
               (state/emit-state provider binding {:continuation id :captures captures :input-keys input-keys})))

      :else result)))

(defn wrap-handler [handler provider additional-binding]
  (fn [request & args]
    (let [operation (mcp/operation (modern/transport-meta request))
          _ (when-not (and (map? operation) (string? (:method operation)))
              (throw (ex-info "MRTR handler requires ::mcp/operation metadata with :method on the request"
                              {:type :org.clojars.roklenarcic.mcp-server.mrtr/missing-operation
                               :operation operation})))
          binding {:operation operation
                   :additional (when additional-binding (apply additional-binding request args))}
          token (modern/request-state request)
          result (if (nil? token)
                   (apply handler request args)
                   (let [descriptor (state/recall-state provider binding token)
                         _ (when-not (map? descriptor)
                             (throw (ex-info "Malformed MRTR continuation"
                                             {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-continuation})))
                         id (field descriptor :continuation)
                         captures (field descriptor :captures)
                         input-keys (field descriptor :input-keys)]
                     (when-not (and (string? id) (sequential? captures) (valid-input-keys? input-keys))
                       (throw (ex-info "Malformed MRTR continuation"
                                       {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-continuation})))
                     (let [responses (string-map (modern/input-responses request))
                           answers (into {} (map (fn [[keyword-key? key]] [(if keyword-key? (keyword key) key) (get responses key)]))
                                         input-keys)]
                       (invoke-entry id (vec captures) answers))))]
      (finish provider binding result))))
