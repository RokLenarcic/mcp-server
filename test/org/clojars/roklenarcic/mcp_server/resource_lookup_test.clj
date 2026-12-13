(ns org.clojars.roklenarcic.mcp-server.resource-lookup-test
  (:require [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.notify :as notify]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server :as server])
  (:import (java.util.concurrent CountDownLatch TimeUnit)
           (org.clojars.roklenarcic.mcp_server.resource.lookup LookupMapResources)))

(deftest lookup-map-creation-test
  (testing "Create lookup map with subscriptions enabled"
    (let [lookup-map (lookup/lookup-map true)]
      (is (instance? LookupMapResources lookup-map))
      (is (true? (res/supports-subscriptions? lookup-map)))
      (is (true? (res/supports-list-changed? lookup-map)))))

  (testing "Create lookup map with subscriptions disabled"
    (let [lookup-map (lookup/lookup-map false)]
      (is (instance? LookupMapResources lookup-map))
      (is (false? (res/supports-subscriptions? lookup-map)))
      (is (true? (res/supports-list-changed? lookup-map))))))

(deftest add-resource-test
  (testing "Add resource to session"
    (let [session (atom {::mcp/resource-list {}})
          resource {:uri "file:///test.txt" :name "Test File" :description "A test file" :mimeType "text/plain"}
          handler-fn (fn [exchange uri] "file content")]

      (lookup/add-resource session resource handler-fn)

      (let [resources-map (::mcp/resource-list @session)]
        (is (contains? resources-map "file:///test.txt"))
        (is (= resource (dissoc (get resources-map "file:///test.txt") :handler)))
        (is (fn? (:handler (get resources-map "file:///test.txt")))))))

  (testing "Add multiple resources"
    (let [session (atom {::mcp/resource-list {}})
          resource1 {:uri "file:///test1.txt" :name "Test File 1" :description "First test" :mimeType "text/plain"}
          resource2 {:uri "file:///test2.txt" :name "Test File 2" :description "Second test" :mimeType "text/plain"}
          handler1 (fn [exchange uri] "content 1")
          handler2 (fn [exchange uri] "content 2")]

      (lookup/add-resource session resource1 handler1)
      (lookup/add-resource session resource2 handler2)

      (let [resources-map (::mcp/resource-list @session)]
        (is (= 2 (count resources-map)))
        (is (contains? resources-map "file:///test1.txt"))
        (is (contains? resources-map "file:///test2.txt")))))

  (testing "Overwrite existing resource"
    (let [session (atom {::mcp/resource-list {}})
          resource1 {:uri "file:///test.txt" :name "Test File" :description "Original" :mimeType "text/plain"}
          resource2 {:uri "file:///test.txt" :name "Test File Updated" :description "Updated" :mimeType "text/plain"}
          handler1 (fn [exchange uri] "original content")
          handler2 (fn [exchange uri] "updated content")]

      (lookup/add-resource session resource1 handler1)
      (lookup/add-resource session resource2 handler2)

      (let [resources-map (::mcp/resource-list @session)
            resource-entry (get resources-map "file:///test.txt")]
        (is (= 1 (count resources-map)))
        (is (= "Test File Updated" (:name resource-entry)))
        (is (= "updated content" ((:handler resource-entry) nil "file:///test.txt"))))))

  (testing "Add resource without URI throws exception"
    (let [session (atom {::mcp/resource-list {}})
          resource {:name "No URI" :description "Missing URI"}]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Resource must have a :uri"
                            (lookup/add-resource session resource (fn [e u] "content")))))))

(deftest remove-resource-test
  (testing "Remove existing resource"
    (let [session (atom {::mcp/resource-list {}})
          resource {:uri "file:///test.txt" :name "Test File" :description "A test file" :mimeType "text/plain"}
          handler-fn (fn [exchange uri] "file content")]

      (lookup/add-resource session resource handler-fn)
      (is (= 1 (count (::mcp/resource-list @session))))

      (lookup/remove-resource session "file:///test.txt")
      (is (= 0 (count (::mcp/resource-list @session))))))

  (testing "Remove non-existent resource"
    (let [session (atom {::mcp/resource-list {}})]
      ;; Should not throw an error
      (lookup/remove-resource session "file:///nonexistent.txt")
      (is (= 0 (count (::mcp/resource-list @session)))))))

(deftest automatic-resource-list-notifications-test
  (let [uri "file:///test.txt"]
    (are [config notifications]
         (= notifications
            (let [session (atom config)
                  sent (atom [])]
              (with-redefs [notify/resources-list-changed
                            #(swap! sent conj (set (keys (::mcp/resource-list @%))))]
                (lookup/add-resource session {:uri uri} (constantly nil))
                (lookup/remove-resource session uri)
                (lookup/remove-resource session uri)
                @sent)))
      {} [#{uri} #{}]
      {::mcp/auto-notify-list-changes? false} [])))

(deftest concurrent-removals-notify-once-test
  (let [uri "file:///test.txt"
        removing (CountDownLatch. 2)
        session (atom {::mcp/resource-list {uri {:uri uri}}}
                      :validator (fn [state]
                                   (or (contains? (::mcp/resource-list state) uri)
                                       ;; Both removals read the original state before either commits.
                                       (do (.countDown removing)
                                           (.await removing 5 TimeUnit/SECONDS)))))
        sent (atom 0)]
    (with-redefs [notify/resources-list-changed (fn [_] (swap! sent inc))]
      (let [first-removal (future (lookup/remove-resource session uri))
            second-removal (future (lookup/remove-resource session uri))]
        (is (= {:returns [session session] :resources {} :notifications 1}
               {:returns (mapv #(deref % 6000 ::timeout) [first-removal second-removal])
                :resources (::mcp/resource-list @session)
                :notifications @sent}))))))

(deftest resource-protocol-implementation-test
  (testing "List resources when none exist"
    (let [lookup-impl (lookup/lookup-map false)
          exchange (legacy/exchange (atom {}))
          result (res/list-resources lookup-impl exchange nil)]
      (is (match? {:resources []}
                  result))))

  (testing "List resources with some resources"
    (let [lookup-impl (lookup/lookup-map false)
          resource1 {:uri "file:///test1.txt" :name "Test File 1" :description "First" :mimeType "text/plain" :handler (fn [e u] "content1")}
          resource2 {:uri "file:///test2.txt" :name "Test File 2" :description "Second" :mimeType "text/plain" :handler (fn [e u] "content2")}
          session (atom {::mcp/resource-list {"file:///test1.txt" resource1
                                              "file:///test2.txt" resource2}})
          exchange (legacy/exchange session)
          result (res/list-resources lookup-impl exchange nil)]
      (is (match? {:resources [{:uri "file:///test1.txt"
                                :name "Test File 1"
                                :description "First"
                                :mimeType "text/plain"}
                               {:uri "file:///test2.txt"
                                :name "Test File 2"
                                :description "Second"
                                :mimeType "text/plain"}]}
                  result))))

  (testing "Get existing resource"
    (let [lookup-impl (lookup/lookup-map false)
          resource {:uri "file:///test.txt" :name "Test" :handler (fn [e u] "content")}
          exchange (legacy/exchange (atom {::mcp/resource-list {"file:///test.txt" resource}}))
          result (res/get-resource lookup-impl exchange "file:///test.txt")]
      (is (= resource result))))

  (testing "Get non-existent resource"
    (let [lookup-impl (lookup/lookup-map false)
          exchange (legacy/exchange (atom {}))
          result (res/get-resource lookup-impl exchange "file:///nonexistent.txt")]
      (is (nil? result)))))

(deftest subscription-test
  (testing "Subscribe to resource"
    (let [lookup-impl (lookup/lookup-map true)
          session (atom {::mcp/resource-subscriptions #{}})
          exchange (legacy/exchange session)
          uri "file:///test.txt"
          subscribed (res/subscribe lookup-impl exchange uri)
          before-unsubscribe [(res/subscribed? lookup-impl exchange uri) (::mcp/resource-subscriptions @session)]
          unsubscribed (res/unsubscribe lookup-impl exchange uri)]
      (is (= {:returns-provider [true true] :subscribed [true #{uri}] :unsubscribed [false #{}]}
             {:returns-provider (mapv #(identical? lookup-impl %) [subscribed unsubscribed])
              :subscribed before-unsubscribe
              :unsubscribed [(res/subscribed? lookup-impl exchange uri) (::mcp/resource-subscriptions @session)]}))))

  (testing "Subscription management with multiple resources"
    (let [lookup-impl (lookup/lookup-map true)
          session (atom {::mcp/resource-subscriptions #{}})
          exchange (legacy/exchange session)]

      ;; Subscribe to multiple resources
      (res/subscribe lookup-impl exchange "file:///test1.txt")
      (res/subscribe lookup-impl exchange "file:///test2.txt")
      (is (= #{"file:///test1.txt" "file:///test2.txt"}
             (::mcp/resource-subscriptions @session)))

      ;; Unsubscribe from one
      (res/unsubscribe lookup-impl exchange "file:///test1.txt")
      (is (= #{"file:///test2.txt"}
             (::mcp/resource-subscriptions @session)))

      ;; Check status
      (is (false? (res/subscribed? lookup-impl exchange "file:///test1.txt")))
      (is (true? (res/subscribed? lookup-impl exchange "file:///test2.txt"))))))

(deftest resource-integration-test
  (testing "End-to-end resource workflow"
    (let [lookup-impl (lookup/lookup-map true)
          session (atom {})
          exchange (legacy/exchange session)

          ;; Add several different types of resources
          text-resource {:uri "file:///text.txt" :name "Text File" :description "Plain text" :mimeType "text/plain"}
          json-resource {:uri "file:///data.json" :name "JSON Data" :description "JSON content" :mimeType "application/json"}
          binary-resource {:uri "file:///image.png" :name "Image" :description "Binary image" :mimeType "image/png"}]

      ;; Add resources with different handlers
      (lookup/add-resource session text-resource
                           (fn [exchange uri] "This is plain text content"))

      (lookup/add-resource session json-resource
                           (fn [exchange uri] "{\"key\": \"value\", \"number\": 42}"))

      (lookup/add-resource session binary-resource
                           (fn [exchange uri] (byte-array [-119 80 78 71]))) ; PNG header

      ;; List all resources
      (let [list-result (res/list-resources lookup-impl exchange nil)]
        (is (= 3 (count (:resources list-result))))
        (is (some #(= "file:///text.txt" (:uri %)) (:resources list-result)))
        (is (some #(= "file:///data.json" (:uri %)) (:resources list-result)))
        (is (some #(= "file:///image.png" (:uri %)) (:resources list-result))))

      ;; Get each resource
      (let [text-resource (res/get-resource lookup-impl exchange "file:///text.txt")
            json-resource (res/get-resource lookup-impl exchange "file:///data.json")
            binary-resource (res/get-resource lookup-impl exchange "file:///image.png")]

        (is (= "This is plain text content" ((:handler text-resource) exchange "file:///text.txt")))
        (is (= "{\"key\": \"value\", \"number\": 42}" ((:handler json-resource) exchange "file:///data.json")))
        (is (= [-119 80 78 71] (vec ((:handler binary-resource) exchange "file:///image.png")))))

      ;; Test subscriptions
      (res/subscribe lookup-impl exchange "file:///text.txt")
      (res/subscribe lookup-impl exchange "file:///data.json")
      (is (= #{"file:///text.txt" "file:///data.json"}
             (::mcp/resource-subscriptions @session)))

      ;; Remove a resource
      (lookup/remove-resource session "file:///text.txt")

      ;; Verify it's gone
      (let [list-result-after (res/list-resources lookup-impl exchange nil)]
        (is (= 2 (count (:resources list-result-after))))
        (is (not (some #(= "file:///text.txt" (:uri %)) (:resources list-result-after)))))

      ;; Try to get removed resource
      (let [missing-resource (res/get-resource lookup-impl exchange "file:///text.txt")]
        (is (nil? missing-resource)))))

  (testing "Resource handler execution"
    (let [session (atom {::mcp/resource-list {}})
          counter (atom 0)
          resource {:uri "file:///counter.txt" :name "Counter" :description "Counting resource" :mimeType "text/plain"}
          handler-fn (fn [exchange uri]
                       (swap! counter inc)
                       (str "Count: " @counter))]

      (lookup/add-resource session resource handler-fn)

      (let [resource-obj (get-in @session [::mcp/resource-list "file:///counter.txt"])]
        ;; Call handler multiple times
        (is (= "Count: 1" ((:handler resource-obj) nil "file:///counter.txt")))
        (is (= "Count: 2" ((:handler resource-obj) nil "file:///counter.txt")))
        (is (= "Count: 3" ((:handler resource-obj) nil "file:///counter.txt")))
        (is (= 3 @counter))))))

(deftest concurrent-resource-access-test
  (testing "Concurrent resource operations"
    (let [session (atom {::mcp/resource-list {}})
          resource {:uri "file:///concurrent.txt" :name "Concurrent" :description "Concurrent access" :mimeType "text/plain"}
          counter (atom 0)
          entered (CountDownLatch. 5)
          release (promise)
          handler-fn (fn [_ _]
                       (let [n (swap! counter inc)]
                         (.countDown entered)
                         (when (deref release 5000 false)
                           (str "Access #" n))))]

      (lookup/add-resource session resource handler-fn)

      ;; Simulate concurrent access to the resource
      (let [futures (doall (for [_ (range 5)]
                             (future
                               (let [resource-obj (get-in @session [::mcp/resource-list "file:///concurrent.txt"])]
                                 ((:handler resource-obj) nil "file:///concurrent.txt")))))]
        (try
          (is (.await entered 5 TimeUnit/SECONDS) "All readers enter before any is released")
          (finally (deliver release true)))
        (is (= [(set (map #(str "Access #" %) (range 1 6))) 5]
               [(set (map #(deref % 5000 ::timeout) futures)) @counter])))))

  (testing "Concurrent add/remove operations"
    (let [session (atom {::mcp/resource-list {}})
          futures (doall (for [i (range 10)]
                           (future
                             (let [resource {:uri (str "file:///test" i ".txt")
                                             :name (str "Test " i)
                                             :description (str "Test file " i)
                                             :mimeType "text/plain"}]
                               (lookup/add-resource session resource (fn [e u] (str "content " i)))
                               (when (even? i)
                                 (lookup/remove-resource session (str "file:///test" i ".txt")))))))]

      ;; Wait for all operations to complete
      (run! deref futures)

      ;; Should have odd-numbered resources remaining
      (let [remaining-resources (::mcp/resource-list @session)]
        (is (= 5 (count remaining-resources)))))))

(deftest error-handling-test
  (testing "Resource handler that throws exception"
    (let [session (atom {::mcp/resource-list {}})
          resource {:uri "file:///error.txt" :name "Error" :description "Throws error" :mimeType "text/plain"}
          handler-fn (fn [exchange uri] (throw (RuntimeException. "Resource handler error")))]

      (lookup/add-resource session resource handler-fn)

      (let [resource-obj (get-in @session [::mcp/resource-list "file:///error.txt"])]
        (is (thrown-with-msg? RuntimeException #"Resource handler error"
                              ((:handler resource-obj) nil "file:///error.txt"))))))

  (testing "Invalid resource data"
    (let [session (atom {::mcp/resource-list {}})]
      ;; Missing URI should throw
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Resource must have a :uri"
                            (lookup/add-resource session {:name "No URI"} (fn [e u] "content"))))

      ;; Session should remain unchanged
      (is (= 0 (count (::mcp/resource-list @session)))))))

(deftest resource-description-passthrough-test
  (testing "Resource provider returns descriptions verbatim without handlers"
    (let [lookup-impl (lookup/lookup-map false)
          resource {:uri "file:///test.txt"
                    :name "Test File"
                    :description "Test description"
                    :mimeType "text/plain"
                    :handler (fn [e u] "content")}
          exchange-atom (atom {::mcp/resource-list {"file:///test.txt" resource}})
          exchange (reify c/Request
                     (context [_] exchange-atom))
          result (res/list-resources lookup-impl exchange nil)]

      (is (= {:resources [(dissoc resource :handler)]}
             result)))))
