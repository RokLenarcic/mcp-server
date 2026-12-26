(ns org.clojars.roklenarcic.mcp-server.handler-pagination-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as prompts]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.handler.tools :as tools]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.schema.common :as schema-common]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]))

(def items-5
  [{:name "apple"}
   {:name "banana"}
   {:name "cherry"}
   {:name "date"}
   {:name "elderberry"}])

(defn- unchunked-seq [coll]
  (lazy-seq
   (when-let [s (seq coll)]
     (cons (first s) (unchunked-seq (rest s))))))

(deftest paginate-vector-and-seq-parity-test
  (testing "vector and non-vector seq inputs produce identical results across traversal and edge cases"
    (let [dups [{:name "a" :id 1}
                {:name "b" :id 2}
                {:name "b" :id 3}
                {:name "c" :id 4}]
          inv (c/invalid-params "Invalid cursor")]
      (are [coll cursor page-size expected]
           (= [expected expected]
              [(pagination/paginate coll :name cursor page-size)
               (pagination/paginate (unchunked-seq coll) :name cursor page-size)])
        items-5 nil nil {:items items-5 :nextCursor nil}
        items-5 "banana" nil inv
        items-5 123 nil inv
        items-5 nil 2 {:items [{:name "apple"} {:name "banana"}] :nextCursor "banana"}
        items-5 "banana" 2 {:items [{:name "cherry"} {:name "date"}] :nextCursor "date"}
        items-5 "date" 2 {:items [{:name "elderberry"}] :nextCursor nil}
        items-5 "elderberry" 2 {:items [] :nextCursor nil}
        items-5 nil 100 {:items items-5 :nextCursor nil}
        items-5 nil Long/MAX_VALUE {:items items-5 :nextCursor nil}
        items-5 "banana" Long/MAX_VALUE {:items [{:name "cherry"} {:name "date"} {:name "elderberry"}]
                                         :nextCursor nil}
        items-5 "blueberry" 2 inv
        items-5 "zzz-unknown" 2 inv
        items-5 "" 2 inv
        items-5 123 2 inv
        items-5 {} 2 inv
        items-5 false 2 inv
        [{:name "only"}] nil 1 {:items [{:name "only"}] :nextCursor nil}
        dups "b" 2 {:items [{:name "b" :id 3} {:name "c" :id 4}] :nextCursor nil}
        dups "b" 1 {:items [{:name "b" :id 3}] :nextCursor "b"}
        [] nil 2 {:items [] :nextCursor nil}
        [] nil nil {:items [] :nextCursor nil}
        [] "x" 2 inv
        [] "x" nil inv)))

  (testing "page-size must be a positive integer or nil"
    (are [page-size] (thrown? clojure.lang.ExceptionInfo (pagination/paginate items-5 :name nil page-size))
      0
      -1
      2.0)))

(deftest paginate-seq-single-pass-test
  (testing "non-vector lazy seq is traversed once and stops at page-size + 1"
    (let [counting-seq (fn [counter]
                         (letfn [(step [i]
                                   (lazy-seq
                                    (when (< i 20)
                                      (swap! counter inc)
                                      (cons {:name (format "item-%02d" i)} (step (inc i))))))]
                           (step 1)))
          c1 (atom 0)
          p1 (pagination/paginate (counting-seq c1) :name nil 2)
          c2 (atom 0)
          p2 (pagination/paginate (counting-seq c2) :name "item-02" 2)]
      (is (= {:p1 {:items [{:name "item-01"} {:name "item-02"}] :nextCursor "item-02"}
              :p1-visited 3
              :p2 {:items [{:name "item-03"} {:name "item-04"}] :nextCursor "item-04"}
              :p2-visited 5}
             {:p1 p1
              :p1-visited @c1
              :p2 p2
              :p2-visited @c2})))))

(deftest cached-handler-wire-lists-test
  (let [noop (fn [_ _] "ok")
        make-tool (fn [name & opts]
                    (apply server/tool name (server/obj-schema nil {} []) noop opts))
        tool-names #(mapv :name (:tools (tools/tools-list (request/create %) {})))]
    (testing "built-in handler lists lazily cache sorted wire vectors and invalidate on mutation"
      (let [srv (server/create-server
                 {:server-info (server/server-info "S" "1")
                  :serde (charred/serde {})
                  :tools [(make-tool "z-tool" :description "Z")
                          (make-tool "a-tool" :description "A")]
                  :prompts [(server/prompt "z-prompt" noop :description "Z")
                            (server/prompt "a-prompt" noop :description "A")]
                  :resources [(server/resource-spec "file:///z" "Z" noop)
                              (server/resource-spec "file:///a" "A" noop)]
                  :resource-templates [(server/resource-template "file:///{z}" "z-tmpl")
                                       (server/resource-template "file:///{a}" "a-tmpl")]})
            delays-before (update-vals (::mcp/wire-lists @srv) (comp realized? second))
            specs [[:tools tools/tools-list :tools :name]
                   [:prompts prompts/prompts-list :prompts :name]
                   [:resources resources/resources-list :resources :uri]
                   [:resource-templates resources/templates-list :resourceTemplates :name]]
            checked (into {}
                          (map (fn [[k f res-key id-key]]
                                 (let [v1 (res-key (f (request/create srv) {}))
                                       v2 (res-key (f (request/create srv) {}))]
                                   [k {:reused? (identical? v1 v2)
                                       :order (mapv id-key v1)}])))
                          specs)]
        (is (= {:delays-before {:tools false :prompts false :resources false :resource-templates false}
                :checked {:tools {:reused? true :order ["a-tool" "z-tool"]}
                          :prompts {:reused? true :order ["a-prompt" "z-prompt"]}
                          :resources {:reused? true :order ["file:///a" "file:///z"]}
                          :resource-templates {:reused? true :order ["a-tmpl" "z-tmpl"]}}}
               {:delays-before delays-before
                :checked checked}))

        ;; Mutations via add/remove, configure!, and direct assoc-in produce fresh lists
        (let [_ (server/add-tool srv (make-tool "m-tool"))
              after-add (tool-names srv)
              _ (server/remove-tool srv "a-tool")
              after-remove (tool-names srv)
              _ (server/configure! srv {:params-validator (schema-common/validator identity (constantly nil))})
              after-config (:tools (tools/tools-list (request/create srv) {}))
              after-config-2 (:tools (tools/tools-list (request/create srv) {}))
              _ (swap! (:definition srv) assoc-in [:handlers :tools "b-direct"] {:name "b-direct" :handler noop})
              after-direct (tool-names srv)]
          (is (= {:after-add ["a-tool" "m-tool" "z-tool"]
                  :after-remove ["m-tool" "z-tool"]
                  :after-config ["m-tool" "z-tool"]
                  :after-config-reused? true
                  :after-direct ["b-direct" "m-tool" "z-tool"]}
                 {:after-add after-add
                  :after-remove after-remove
                  :after-config (mapv :name after-config)
                  :after-config-reused? (identical? after-config after-config-2)
                  :after-direct after-direct})))))

    (testing "legacy sessions see the current cached wire vector, even after registration"
      (let [srv (server/create-server
                 {:server-info (server/server-info "S" "1")
                  :serde (charred/serde {})
                  :tools [(make-tool "b") (make-tool "a")]})
            srv-tools (:tools (tools/tools-list (request/create srv) {}))
            session (runtime/new-session srv {})
            session-tools-before (:tools (tools/tools-list (request/create session) {}))]
        (server/add-tool srv (make-tool "c"))
        (is (= {:shared-before? true
                :shared-after? true
                :session-after ["a" "b" "c"]}
               {:shared-before? (identical? srv-tools session-tools-before)
                :shared-after? (identical? (:tools (tools/tools-list (request/create srv) {}))
                                           (:tools (tools/tools-list (request/create session) {})))
                :session-after (tool-names session)}))))))
