(ns org.clojars.roklenarcic.mcp-server.handler-pagination-test
  (:require [clojure.test :refer :all]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as prompts]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.handler.tools :as tools]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.schema.common :as schema-common]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def items-5
  [{:name "apple"}
   {:name "banana"}
   {:name "cherry"}
   {:name "date"}
   {:name "elderberry"}])

(deftest paginate-nil-page-size-test
  (testing "nil page-size returns all items when cursor is nil and rejects non-nil cursors"
    (is (= {:items items-5 :nextCursor nil}
           (pagination/paginate items-5 :name nil nil)))
    (is (= (c/invalid-params "Invalid cursor")
           (pagination/paginate items-5 :name "banana" nil)))))

(deftest paginate-full-traversal-test
  (testing "page-size 2 traverses all 5 items in three calls"
    (let [p1 (pagination/paginate items-5 :name nil 2)
          p2 (pagination/paginate items-5 :name (:nextCursor p1) 2)
          p3 (pagination/paginate items-5 :name (:nextCursor p2) 2)]
      (is (= {:items [{:name "apple"} {:name "banana"}] :nextCursor "banana"}   p1))
      (is (= {:items [{:name "cherry"} {:name "date"}]  :nextCursor "date"}     p2))
      (is (= {:items [{:name "elderberry"}]             :nextCursor nil}         p3)))))

(deftest paginate-edge-cases-test
  (testing "stale, unknown, and non-string cursors return Invalid Params (-32602)"
    (are [items cursor page-size]
         (= (c/invalid-params "Invalid cursor")
            (pagination/paginate items :name cursor page-size))
      items-5 "zzz-unknown" 2
      items-5 "" 2
      items-5 123 2
      items-5 {} 2
      items-5 false 2
      items-5 123 nil
      [] "x" 2
      [] "x" nil))

  (testing "empty collection with nil cursor"
    (are [page-size]
         (= {:items [] :nextCursor nil}
            (pagination/paginate [] :name nil page-size))
      2
      nil))

  (testing "page-size larger than collection returns all items, no nextCursor"
    (is (= {:items items-5 :nextCursor nil}
           (pagination/paginate items-5 :name nil 100))))

  (testing "single-item collection with page-size 1 returns item, no nextCursor"
    (is (= {:items [{:name "only"}] :nextCursor nil}
           (pagination/paginate [{:name "only"}] :name nil 1)))))

(deftest paginate-cursor-at-last-item-test
  (testing "cursor matching the last item returns an empty page, not the first page"
    (is (= {:items [] :nextCursor nil}
           (pagination/paginate items-5 :name "elderberry" 2))))

  (testing "page-size must be a positive integer or nil"
    (are [page-size] (thrown? clojure.lang.ExceptionInfo (pagination/paginate items-5 :name nil page-size))
      0
      -1
      2.0)))

(defn- unchunked-seq [coll]
  (lazy-seq
   (when-let [s (seq coll)]
     (cons (first s) (unchunked-seq (rest s))))))

(deftest paginate-vector-and-seq-parity-test
  (testing "vector and non-vector seq inputs produce identical results across edge cases"
    (let [dups [{:name "a" :id 1}
                {:name "b" :id 2}
                {:name "b" :id 3}
                {:name "c" :id 4}]]
      (are [coll cursor page-size expected]
           (= [expected expected]
              [(pagination/paginate coll :name cursor page-size)
               (pagination/paginate (unchunked-seq coll) :name cursor page-size)])
        items-5 nil nil {:items items-5 :nextCursor nil}
        items-5 nil 2 {:items [{:name "apple"} {:name "banana"}] :nextCursor "banana"}
        items-5 "banana" 2 {:items [{:name "cherry"} {:name "date"}] :nextCursor "date"}
        items-5 "date" 2 {:items [{:name "elderberry"}] :nextCursor nil}
        items-5 "elderberry" 2 {:items [] :nextCursor nil}
        items-5 "blueberry" 2 (c/invalid-params "Invalid cursor")
        items-5 "zzz" 2 (c/invalid-params "Invalid cursor")
        items-5 "" 2 (c/invalid-params "Invalid cursor")
        items-5 nil Long/MAX_VALUE {:items items-5 :nextCursor nil}
        items-5 "banana" Long/MAX_VALUE {:items [{:name "cherry"} {:name "date"} {:name "elderberry"}]
                                         :nextCursor nil}
        dups "b" 2 {:items [{:name "b" :id 3} {:name "c" :id 4}] :nextCursor nil}
        dups "b" 1 {:items [{:name "b" :id 3}] :nextCursor "b"}
        [] nil 2 {:items [] :nextCursor nil}
        [] "x" 2 (c/invalid-params "Invalid cursor")))))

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
  (testing "built-in handler lists lazily cache sorted wire vectors and invalidate on mutation"
    (let [noop (fn [_ _] "ok")
          srv (server/create-server
               {:server-info (server/server-info "S" "1")
                :serde (charred/serde {})
                :tools [(server/tool "z-tool" (server/obj-schema nil {} []) noop :description "Z")
                        (server/tool "a-tool" (server/obj-schema nil {} []) noop :description "A")]
                :prompts [(server/prompt "z-prompt" noop :description "Z")
                          (server/prompt "a-prompt" noop :description "A")]
                :resources [(server/resource-spec "file:///z" "Z" noop)
                            (server/resource-spec "file:///a" "A" noop)]
                :resource-templates [(server/resource-template "file:///{z}" "z-tmpl")
                                     (server/resource-template "file:///{a}" "a-tmpl")]})
          delays-before (update-vals (::mcp/wire-lists @srv) (comp realized? second))
          t1 (:tools (tools/tools-list srv {} {}))
          t2 (:tools (tools/tools-list srv {} {}))
          pr1 (:prompts (prompts/prompts-list srv {} {}))
          pr2 (:prompts (prompts/prompts-list srv {} {}))
          r1 (:resources (resources/resources-list srv {} {}))
          r2 (:resources (resources/resources-list srv {} {}))
          rt1 (:resourceTemplates (resources/templates-list srv {} {}))
          rt2 (:resourceTemplates (resources/templates-list srv {} {}))]
      (is (= {:delays-before {:tools false :prompts false :resources false :resource-templates false}
              :reused {:tools true :prompts true :resources true :resource-templates true}
              :order {:tools ["a-tool" "z-tool"]
                      :prompts ["a-prompt" "z-prompt"]
                      :resources ["file:///a" "file:///z"]
                      :resource-templates ["a-tmpl" "z-tmpl"]}}
             {:delays-before delays-before
              :reused {:tools (identical? t1 t2)
                       :prompts (identical? pr1 pr2)
                       :resources (identical? r1 r2)
                       :resource-templates (identical? rt1 rt2)}
              :order {:tools (mapv :name t1)
                      :prompts (mapv :name pr1)
                      :resources (mapv :uri r1)
                      :resource-templates (mapv :name rt1)}}))

      ;; Mutations via add/remove, configure!, and direct assoc-in produce fresh lists
      (server/add-tool srv (server/tool "m-tool" (server/obj-schema nil {} []) noop))
      (let [after-add (mapv :name (:tools (tools/tools-list srv {} {})))]
        (server/remove-tool srv "a-tool")
        (let [after-remove (mapv :name (:tools (tools/tools-list srv {} {})))]
          (server/configure! srv {:params-validator (schema-common/validator identity (constantly nil))})
          (let [after-config (:tools (tools/tools-list srv {} {}))
                after-config-2 (:tools (tools/tools-list srv {} {}))]
            (swap! srv assoc-in [:handlers :tools "b-direct"] {:name "b-direct" :handler noop})
            (let [after-direct (mapv :name (:tools (tools/tools-list srv {} {})))]
              (is (= {:after-add ["a-tool" "m-tool" "z-tool"]
                      :after-remove ["m-tool" "z-tool"]
                      :after-config ["m-tool" "z-tool"]
                      :after-config-reused? true
                      :after-direct ["b-direct" "m-tool" "z-tool"]}
                     {:after-add after-add
                      :after-remove after-remove
                      :after-config (mapv :name after-config)
                      :after-config-reused? (identical? after-config after-config-2)
                      :after-direct after-direct}))))))))

  (testing "cloned legacy sessions share cached wire vectors until mutated independently"
    (let [noop (fn [_ _] "ok")
          srv (server/create-server
               {:server-info (server/server-info "S" "1")
                :serde (charred/serde {})
                :tools [(server/tool "b" (server/obj-schema nil {} []) noop)
                        (server/tool "a" (server/obj-schema nil {} []) noop)]})
          srv-tools (:tools (tools/tools-list srv {} {}))
          cloned (atom (rpc/clone-session-state @srv))
          cloned-tools-before (:tools (tools/tools-list cloned {} {}))]
      (server/add-tool cloned (server/tool "c" (server/obj-schema nil {} []) noop))
      (is (= {:shared-before? true
              :srv-after ["a" "b"]
              :cloned-after ["a" "b" "c"]}
             {:shared-before? (identical? srv-tools cloned-tools-before)
              :srv-after (mapv :name (:tools (tools/tools-list srv {} {})))
              :cloned-after (mapv :name (:tools (tools/tools-list cloned {} {})))})))))
