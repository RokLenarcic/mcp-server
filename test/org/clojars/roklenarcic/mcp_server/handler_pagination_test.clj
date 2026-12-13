(ns org.clojars.roklenarcic.mcp-server.handler-pagination-test
  (:require [clojure.test :refer :all]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]))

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
