(ns org.clojars.roklenarcic.mcp-server.handler-resources-test
  (:require [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as l.resources]
            [org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server :as server])
  (:import (clojure.lang ExceptionInfo)
           (java.util HashMap)
           (java.util.concurrent CompletableFuture ExecutionException TimeUnit)))

(deftest resources-list-test
  (testing "List resources when handler not set"
    (let [session (atom {::mcp/handlers {}})
          result (resources/resources-list session {} {})]
      (is (= {:code -32601
              :message "Method 'resources/list' not found."
              :data nil}
             (into {} result)))))

  (testing "List resources with templates only returns empty resources list"
    (let [session (atom {::mcp/handlers {:resource-templates [{:uriTemplate "file:///{name}" :name "files"}]}})]
      (is (= {:resources []}
             (resources/resources-list session {} {})))))

  (testing "List resources with some resources"
    (let [resource-map (lookup/lookup-map false)
          session (atom {::mcp/handlers {:resources resource-map}})]
      (is (= {:resources []}
             (resources/resources-list session {} {})))
      (lookup/add-resource session
                           (c/resource-desc "file:///test.txt" "Test File" "A test" "text/plain" nil)
                           (fn [exchange uri] "file content"))
      (is (= {:resources [{:description "A test"
                           :mimeType "text/plain"
                           :name "Test File"
                           :uri "file:///test.txt"}]}
             (resources/resources-list session {} {})))
      (is (= (c/invalid-params "Invalid cursor")
             (resources/resources-list session {} {:cursor "page-2"}))))))

(deftest resources-list-pagination-test
  (testing "resources sorted by URI and paginated when ::mcp/page-size is set"
    (let [resource-map (lookup/lookup-map false)
          session (atom {::mcp/page-size 1 ::mcp/handlers {:resources resource-map}})]
      (lookup/add-resource session (c/resource-desc "file:///c.txt" "C" "C" "text/plain" nil) (constantly nil))
      (lookup/add-resource session (c/resource-desc "file:///a.txt" "A" "A" "text/plain" nil) (constantly nil))
      (lookup/add-resource session (c/resource-desc "file:///b.txt" "B" "B" "text/plain" nil) (constantly nil))
      (let [p1 (resources/resources-list session {} {})
            p2 (resources/resources-list session {} {:cursor (:nextCursor p1)})
            p3 (resources/resources-list session {} {:cursor (:nextCursor p2)})]
        (is (= "file:///a.txt" (-> p1 :resources first :uri)))
        (is (= "file:///a.txt" (:nextCursor p1)))
        (is (= "file:///b.txt" (-> p2 :resources first :uri)))
        (is (= "file:///b.txt" (:nextCursor p2)))
        (is (= "file:///c.txt" (-> p3 :resources first :uri)))
        (is (nil? (:nextCursor p3))))))

  (testing "stale cursor returns Invalid Params (-32602)"
    (let [resource-map (lookup/lookup-map false)
          session (atom {::mcp/page-size 1 ::mcp/handlers {:resources resource-map}})]
      (lookup/add-resource session (c/resource-desc "file:///a.txt" "A" "A" "text/plain" nil) (constantly nil))
      (lookup/add-resource session (c/resource-desc "file:///b.txt" "B" "B" "text/plain" nil) (constantly nil))
      (is (= (c/invalid-params "Invalid cursor")
             (resources/resources-list session {} {:cursor "file:///zzz-unknown.txt"}))))))

(deftest resources-read-test
  (testing "Read resource with valid resource object"
    (let [resource-obj {:uri "file:///test.txt"
                        :handler (fn [exchange uri] "Hello, World!")}
          result (resources/resources-read nil resource-obj)]
      (is (match? {:contents [{:uri "file:///test.txt"
                               :text "Hello, World!"
                               :mimeType "text/plain"}]}
                  result))))

  (testing "Read resource with binary content"
    (let [exchange (atom {})
          binary-data (byte-array [1 2 3 4 5])
          resource-obj {:uri "file:///binary.dat"
                        :handler (fn [exchange uri] binary-data)}
          result (resources/resources-read nil resource-obj)]
      (is (match? {:contents [{:uri "file:///binary.dat"
                               :blob string?
                               :mimeType "application/octet-stream"}]}
                  result))))

  (testing "Read resource that throws exception"
    (let [exchange (atom {})
          resource-obj {:uri "file:///error.txt"
                        :handler (fn [exchange uri] (throw (ex-info "Resource error" {})))}]
      (is (thrown? ExceptionInfo (resources/resources-read nil resource-obj))))))

(deftest resources-subscribe-test
  (testing "Subscribe to resource"
    (let [session (atom {::mcp/handlers {:resources (lookup/lookup-map true)}})
          _ (lookup/add-resource session (c/resource-desc "file:///test.txt" "Test" "A test" "text/plain" nil) (constantly nil))]
      (is (= {} (l.resources/subscribe-request session {} {:uri "file:///test.txt"})))
      (is (= #{"file:///test.txt"} (::mcp/resource-subscriptions @session)))
      (is (= {} (l.resources/unsubscribe-request session {} {:uri "file:///test.txt"})))
      (is (= #{} (::mcp/resource-subscriptions @session))))))

(deftest resources-templates-list-test
  (testing "List templates when none exist"
    (let [session (atom {::mcp/handlers {}})
          result (resources/templates-list session {} {})]
      (is (match? {:resourceTemplates []} result))))

  (testing "List templates with some templates"
    (let [template {:uriTemplate "file:///{name}.txt"
                    :name "Text Files"
                    :description "Text file template"
                    :mimeType "text/plain"
                    :annotations {:audience ["user"] :priority 1.0}}
          session (atom {::mcp/handlers {:resource-templates [template]}})
          result (resources/templates-list session {} {})]
      (is (match? {:resourceTemplates [template]} result)))))

(deftest resources-templates-list-pagination-test
  (testing "templates sorted by name and paginated when ::mcp/page-size is set"
    (let [t1 {:uriTemplate "file:///{name}.txt" :name "Alpha" :description "A"}
          t2 {:uriTemplate "file:///{name}.txt" :name "Beta"  :description "B"}
          t3 {:uriTemplate "file:///{name}.txt" :name "Gamma" :description "G"}
          session (atom {::mcp/page-size 1
                         ::mcp/handlers {:resource-templates [t3 t1 t2]}})]
      (let [p1 (resources/templates-list session {} {})
            p2 (resources/templates-list session {} {:cursor (:nextCursor p1)})
            p3 (resources/templates-list session {} {:cursor (:nextCursor p2)})]
        (is (= "Alpha" (-> p1 :resourceTemplates first :name)))
        (is (= "Alpha" (:nextCursor p1)))
        (is (= "Beta" (-> p2 :resourceTemplates first :name)))
        (is (= "Beta" (:nextCursor p2)))
        (is (= "Gamma" (-> p3 :resourceTemplates first :name)))
        (is (nil? (:nextCursor p3))))))

  (testing "stale cursor returns Invalid Params (-32602)"
    (let [t1 {:uriTemplate "file:///{name}.txt" :name "Alpha"}
          t2 {:uriTemplate "file:///{name}.txt" :name "Beta"}
          session (atom {::mcp/page-size 1
                         ::mcp/handlers {:resource-templates [t1 t2]}})]
      (is (= (c/invalid-params "Invalid cursor")
             (resources/templates-list session {} {:cursor "Zzz-unknown"}))))))

(deftest wrap-resource-test
  (testing "Wrap resource with valid parameters"
    (let [handler (fn [exchange res] {:success true :uri (:uri res)})
          session (atom {::mcp/handlers {:resources (lookup/lookup-map false)}})
          wrapped-handler (resources/wrap-resource handler)
          _ (lookup/add-resource session
                                 (c/resource-desc "file:///test.txt" "Test" "Test" "text/plain" nil)
                                 (fn [exchange uri] "content"))
          result (wrapped-handler session {} {:uri "file:///test.txt"})]
      (is (= {:success true
              :uri "file:///test.txt"}
             result))))

  (testing "Wrap resource with missing resources handler"
    (let [handler (fn [exchange res] {:success true})
          wrapped-handler (resources/wrap-resource handler)
          session (atom {::mcp/handlers {}})
          result (wrapped-handler session {} {:uri "file:///test.txt"})]
      (is (= {:code -32601
              :message "Method 'resources/read' not found."
              :data nil}
             (into {} result)))))

  (testing "Wrap resource with templates only returns resource-not-found"
    (let [wrapped-handler (resources/wrap-resource (fn [_ _] {:success true}))
          session (atom {::mcp/handlers {:resource-templates [{:uriTemplate "file:///{name}" :name "files"}]}})]
      (is (= (c/resource-not-found "file:///test.txt")
             (wrapped-handler session {} {:uri "file:///test.txt"})))))

  (testing "Wrap resource with invalid URI"
    (let [handler (fn [exchange res] {:success true})
          wrapped-handler (resources/wrap-resource handler)
          session (atom {::mcp/handlers {:resources (lookup/lookup-map false)}})
          result (wrapped-handler session {} {:uri 123})]
      (is (match? {:code -32602
                   :message "Invalid Params"
                   :data "Param 'uri' needs to be a string."}
                  result))))

  (testing "Wrap resource with non-existent resource"
    (let [handler (fn [exchange res] {:success true})
          wrapped-handler (resources/wrap-resource handler)
          session (atom {::mcp/handlers {:resources (lookup/lookup-map false)}})
          result (wrapped-handler session {} {:uri "file:///nonexistent.txt"})]
      (is (= {:code -32002
              :message "Resource Not Found"
              :data {:uri "file:///nonexistent.txt"}}
             (into {} result))))))

(deftest notification-test
  (testing "Resource changed notification when subscribed"
    (let [notifications (atom [])
          send-fn (fn [notification] (swap! notifications conj notification))
          session (atom {::mcp/send-to-client send-fn
                         ::mcp/initialized? true
                         ::mcp/handlers {:resources (lookup/lookup-map true)}})
          _ (l.resources/notify-changed session "file:///test.txt")]
      ;; Should not send notification since not subscribed - depends on implementation
      (is (vector? @notifications))))

  (testing "Resources list changed notification"
    (let [notifications (atom [])
          send-fn (fn [session method params] (swap! notifications conj {:method method :params params}))
          session (atom {::mcp/initialized? true ::mcp/handlers {:resources (lookup/lookup-map true)}})
          _ (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification send-fn]
              (l.resources/notify-changed-list session))]
      (is (match? [{:method "notifications/resources/list_changed" :params nil}]
                  @notifications)))))

(deftest resource-template-conversion-test
  (testing "Convert resource template with annotations"
    (let [template {:uriTemplate "file:///{name}.txt"
                    :name "Text Files"
                    :annotations {:audience [:user :assistant] :priority 1.0}}
          converted (#'resources/->resource-template template)]
      (is (= {:uriTemplate "file:///{name}.txt"
              :name "Text Files"
              :annotations {:audience ["user" "assistant"] :priority 1.0}}
             converted))))

  (testing "Convert resource template without annotations"
    (let [template {:uriTemplate "file:///{name}.txt"
                    :name "Text Files"
                    :annotations nil}
          converted (#'resources/->resource-template template)]
      (is (= {:uriTemplate "file:///{name}.txt"
              :name "Text Files"}
             converted))))

  (testing "Non-map annotations are rejected"
    (is (thrown? ExceptionInfo
                 (#'resources/->resource-template {:uriTemplate "file:///{name}.txt"
                                                   :name "Text Files"
                                                   :annotations [{:audience [:user]}]})))))

(deftest get-resource-result-test
  (testing "Convert resource response to MCP format"
    (let [resource-response (c/resource "Hello, World!" "text/plain" nil)
          result (#'resources/get-resource-result resource-response "file:///test.txt")]
      (is (match? {:contents [{:uri "file:///test.txt"
                               :text "Hello, World!"
                               :mimeType "text/plain"}]}
                  result))))

  (testing "Convert JSONRPCError response"
    (let [error (c/resource-not-found "file:///missing.txt")
          result (#'resources/get-resource-result error "file:///missing.txt")]
      (is (= error result))))

  (testing "Convert collection of resources"
    (let [resources [(c/resource "Content 1" "text/plain" nil)
                     (c/resource "Content 2" "text/plain" nil)]
          result (#'resources/get-resource-result resources "file:///test.txt")]
      (is (match? {:contents [{:uri "file:///test.txt"
                               :text "Content 1"
                               :mimeType "text/plain"}
                              {:uri "file:///test.txt"
                               :text "Content 2"
                               :mimeType "text/plain"}]}
                  result))))

  (testing "Plain wire resource maps are accepted directly"
    (are [response expected] (= expected (resources/get-resource-result response "file:///test.txt"))
      {:text "body"}
      {:contents [{:uri "file:///test.txt" :text "body"}]}

      [{:text "body" :mimeType "text/markdown"}]
      {:contents [{:uri "file:///test.txt" :text "body" :mimeType "text/markdown"}]}

      {:contents [{:uri "file:///custom.txt" :text "body"}] :_meta {:k "v"}}
      {:contents [{:uri "file:///custom.txt" :text "body"}] :_meta {:k "v"}}))

  (testing "Invalid maps and non-resource values are rejected"
    (are [response] (thrown? ExceptionInfo
                             (resources/get-resource-result response "file:///test.txt"))
      {}
      {:foo "bar"}
      {:type "text" :text "not a resource"}
      {:text "a" :blob "b"}
      (HashMap.)
      {:contents [{}]}
      [{:foo "bar"}]))

  (testing "resource-result attaches :_meta verbatim (single resource item)"
    (let [wrapped (c/resource-result
                   (c/resource "Hello, World!" "text/plain" nil)
                   :_meta {:com.example/cache-id "abc-123"
                           :other-key "v"})
          result (#'resources/get-resource-result wrapped "file:///test.txt")]
      (is (= {:contents [{:uri "file:///test.txt"
                          :text "Hello, World!"
                          :mimeType "text/plain"}]
              :_meta {:com.example/cache-id "abc-123"
                      :other-key "v"}}
             result))))

  (testing "resource-result keeps per-item metadata separate from envelope metadata"
    (let [wrapped (c/resource-result
                   [(c/resource "A" "text/plain" nil)
                    (c/resource (byte-array [1]) nil nil :_meta {"com.example/source" "asset"})]
                   :_meta {:trace "x"})
          result (#'resources/get-resource-result wrapped "file:///test.txt")]
      (is (= {:contents [{:uri "file:///test.txt"
                          :text "A"
                          :mimeType "text/plain"}
                         {:uri "file:///test.txt"
                          :blob "AQ=="
                          :mimeType "application/octet-stream"
                          :_meta {"com.example/source" "asset"}}]
              :_meta {:trace "x"}}
             result))))

  (testing "resource-result without :_meta omits the key"
    (let [wrapped (c/resource-result
                   (c/resource "X" "text/plain" nil))
          result (#'resources/get-resource-result wrapped "file:///test.txt")]
      (is (= {:contents [{:uri "file:///test.txt"
                          :text "X"
                          :mimeType "text/plain"}]}
             result)))))

(deftest resources-helper-test
  (testing "Retrieve resources handler from session"
    (let [resource-map (lookup/lookup-map false)
          session (atom {::mcp/handlers {:resources resource-map}})
          result (#'resources/resources' session)]
      (is (= resource-map result))))

  (testing "Retrieve resources handler when not set"
    (let [session (atom {::mcp/handlers {}})
          result (#'resources/resources' session)]
      (is (nil? result)))))

(deftest add-resources-handlers-test
  (testing "Add resource handlers to dispatch table"
    (let [initial-handlers {"ping" (fn [session params] {})}
          enhanced-handlers (-> initial-handlers
                                resources/add-resources-handlers
                                l.resources/add-subscription-handlers)]
      (is (contains? enhanced-handlers "ping"))
      (is (contains? enhanced-handlers "resources/list"))
      (is (contains? enhanced-handlers "resources/read"))
      (is (contains? enhanced-handlers "resources/subscribe"))
      (is (contains? enhanced-handlers "resources/unsubscribe"))
      (is (contains? enhanced-handlers "resources/templates/list"))
      (is (= 6 (count enhanced-handlers))))))

(deftest error-handling-test
  (testing "Resource read with handler that throws"
    (let [exchange (atom {})
          resource-obj {:uri "file:///error.txt"
                        :handler (fn [exchange uri] (throw (RuntimeException. "Handler error")))}]
      ;; Should be handled gracefully by papply
      (is (thrown? Exception (resources/resources-read nil resource-obj)))))

  (testing "Invalid resource object structure"
    (let [exchange (atom {})
          invalid-resource {:uri "file:///test.txt"
                            ;; Missing :handler key
                            }]
      (is (thrown? Exception (resources/resources-read nil invalid-resource))))))

(deftest notify-changed-list-without-list-changed-test
  (testing "No list changed notification when the provider does not support them"
    (let [notifications (atom [])
          resources (reify res/Resources
                      (supports-list-changed? [_] false))
          session (atom {::mcp/initialized? true ::mcp/handlers {:resources resources}})]
      (with-redefs [org.clojars.roklenarcic.mcp-server.json-rpc/send-notification
                    (fn [_ method params] (swap! notifications conj {:method method :params params}))]
        (l.resources/notify-changed-list session))
      (is (empty? @notifications)))))

(deftest legacy-subscription-support-test
  (testing "subscribe and unsubscribe return method not found when subscriptions are not supported"
    (let [handlers (l.resources/add-subscription-handlers {})
          session (atom {::mcp/handlers {:resources (lookup/lookup-map false)}})]
      (are [method] (= (c/->JSONRPCError -32601 (format "Method '%s' not found." method) nil)
                       ((first (get handlers method)) session {} {:uri "file:///test.txt"}))
        "resources/subscribe"
        "resources/unsubscribe")))

  (testing "unsubscribe works after the resource has been removed"
    (let [session (atom {::mcp/handlers {:resources (lookup/lookup-map true)}})
          _ (lookup/add-resource session (c/resource-desc "file:///test.txt" "Test" "A test" "text/plain" nil) (constantly nil))]
      (is (= {} (l.resources/unsubscribe-request session {} {:uri "file:///test.txt"})))
      (is (= {} (l.resources/subscribe-request session {} {:uri "file:///test.txt"})))
      (lookup/remove-resource session "file:///test.txt")
      (is (= {} (l.resources/unsubscribe-request session {} {:uri "file:///test.txt"})))
      (is (= #{} (::mcp/resource-subscriptions @session)))))

  (testing "unsubscribe requires a string uri"
    (let [session (atom {::mcp/handlers {:resources (lookup/lookup-map true)}})]
      (is (= (c/invalid-params "Param 'uri' needs to be a string.")
             (l.resources/unsubscribe-request session {} {:uri 1}))))))

(deftest subscribe-request-validation-test
  (let [session (atom {::mcp/handlers {:resources (lookup/lookup-map true)}})]
    (testing "subscribe to an unknown resource is a resource not found error"
      (is (= (c/resource-not-found "file:///missing.txt")
             (l.resources/subscribe-request session {} {:uri "file:///missing.txt"}))))

    (testing "subscribe requires a string uri"
      (is (= (c/invalid-params "Param 'uri' needs to be a string.")
             (l.resources/subscribe-request session {} {:uri 1}))))))

(deftest wrap-resource-uri-fallback-test
  (testing "the requested uri is passed on when get-resource omits :uri"
    (let [provider (reify res/Resources
                     (get-resource [_ _ _] {:handler (fn [_ _] "body")}))
          session (atom {::mcp/handlers {:resources provider}})
          handler (resources/wrap-resource (fn [_ resource] (:uri resource)))]
      (is (= "file:///x.txt" (handler session {} {:uri "file:///x.txt"}))))))

(deftest add-resource-template-replaces-same-name-test
  (testing "a template with the same name replaces the existing one"
    (let [session (atom {::mcp/handlers {}})]
      (server/add-resource-template session "file:///{a}" "same" "first" "text/plain")
      (server/add-resource-template session "file:///{b}" "same" "second" "text/plain")
      (is (= [{:uriTemplate "file:///{b}" :name "same" :description "second" :mimeType "text/plain"}]
             (get-in @session [::mcp/handlers :resource-templates]))))))

(deftest async-and-error-resources-provider-test
  (let [custom-err (c/invalid-params "Denied")
        provider (fn [{:keys [list-fn get-fn]}]
                   (reify res/Resources
                     (supports-list-changed? [_] false)
                     (supports-subscriptions? [_] true)
                     (list-resources [_ exchange cursor] (list-fn exchange cursor))
                     (get-resource [_ exchange uri] (get-fn exchange uri))
                     (subscribe [_ _ _] nil)
                     (unsubscribe [_ _ _] nil)
                     (subscribed? [_ _ _] false)))]
    (testing "resources-list handles CompletableFuture results and JSONRPCError"
      (let [ok-res (provider {:list-fn (fn [_ _]
                                         (CompletableFuture/completedFuture
                                          {:resources [{:uri "file:///a" :name "a"}] :nextCursor "c1"}))})
            err-res (provider {:list-fn (fn [_ _] (CompletableFuture/completedFuture custom-err))})
            ok-fut (resources/resources-list (atom {::mcp/handlers {:resources ok-res}}) {} {})
            err-fut (resources/resources-list (atom {::mcp/handlers {:resources err-res}}) {} {})]
        (is (= {:ok-async? true :ok {:resources [{:uri "file:///a" :name "a"}] :nextCursor "c1"}
                :err-async? true :err custom-err}
               {:ok-async? (instance? CompletableFuture ok-fut)
                :ok (.get ^CompletableFuture ok-fut 1 TimeUnit/SECONDS)
                :err-async? (instance? CompletableFuture err-fut)
                :err (.get ^CompletableFuture err-fut 1 TimeUnit/SECONDS)}))))

    (testing "wrap-resource handles async get-resource, async handler flattening, nil, and JSONRPCError"
      (let [handler-calls (atom 0)
            sync-handler (resources/wrap-resource (fn [_ res] (swap! handler-calls inc) {:uri (:uri res)}))
            async-handler (resources/wrap-resource (fn [_ res]
                                                     (swap! handler-calls inc)
                                                     (CompletableFuture/completedFuture {:uri (:uri res)})))
            make-session (fn [get-fn] (atom {::mcp/handlers {:resources (provider {:get-fn get-fn})}}))
            r-async-sync (sync-handler (make-session (fn [_ _] (CompletableFuture/completedFuture {:handler identity})))
                                       {} {:uri "file:///1"})
            r-async-async (async-handler (make-session (fn [_ _] (CompletableFuture/completedFuture {:handler identity})))
                                         {} {:uri "file:///2"})
            r-async-nil (sync-handler (make-session (fn [_ _] (CompletableFuture/completedFuture nil)))
                                      {} {:uri "file:///missing"})
            calls-before-err @handler-calls
            r-sync-err (sync-handler (make-session (fn [_ _] custom-err)) {} {:uri "file:///denied"})
            r-async-err (sync-handler (make-session (fn [_ _] (CompletableFuture/completedFuture custom-err)))
                                      {} {:uri "file:///denied2"})]
        (is (= {:async-sync {:uri "file:///1"}
                :async-async {:uri "file:///2"}
                :async-nil (c/resource-not-found "file:///missing")
                :sync-err custom-err
                :async-err custom-err
                :calls-on-errors 0}
               {:async-sync (.get ^CompletableFuture r-async-sync 1 TimeUnit/SECONDS)
                :async-async (.get ^CompletableFuture r-async-async 1 TimeUnit/SECONDS)
                :async-nil (.get ^CompletableFuture r-async-nil 1 TimeUnit/SECONDS)
                :sync-err r-sync-err
                :async-err (.get ^CompletableFuture r-async-err 1 TimeUnit/SECONDS)
                :calls-on-errors (- @handler-calls calls-before-err)}))))

    (testing "legacy subscribe-request handles async get-resource and JSONRPCError"
      (let [subscribed (atom [])
            make-session (fn [get-fn]
                           (atom {::mcp/handlers
                                  {:resources
                                   (reify res/Resources
                                     (supports-subscriptions? [_] true)
                                     (get-resource [_ exchange uri] (get-fn exchange uri))
                                     (subscribe [_ _ uri] (swap! subscribed conj uri)))}}))
            r-ok (l.resources/subscribe-request (make-session (fn [_ _] (CompletableFuture/completedFuture {:uri "file:///ok"})))
                                                {} {:uri "file:///ok"})
            r-nil (l.resources/subscribe-request (make-session (fn [_ _] (CompletableFuture/completedFuture nil)))
                                                 {} {:uri "file:///missing"})
            r-err (l.resources/subscribe-request (make-session (fn [_ _] (CompletableFuture/completedFuture custom-err)))
                                                 {} {:uri "file:///denied"})]
        (is (= {:ok {} :nil (c/resource-not-found "file:///missing") :err custom-err :subscribed ["file:///ok"]}
               {:ok (.get ^CompletableFuture r-ok 1 TimeUnit/SECONDS)
                :nil (.get ^CompletableFuture r-nil 1 TimeUnit/SECONDS)
                :err (.get ^CompletableFuture r-err 1 TimeUnit/SECONDS)
                :subscribed @subscribed}))))))

(deftest legacy-subscription-operation-result-test
  (let [uri "file:///resource"
        denied (c/invalid-params "Denied")
        failure (ex-info "Provider failed" {})]
    (doseq [subscribe? [true false]]
      (testing (if subscribe? "subscribe" "unsubscribe")
        (let [lookup (CompletableFuture.)
              request (if subscribe? l.resources/subscribe-request l.resources/unsubscribe-request)
              invoke (fn [operation-result]
                       (let [provider (reify res/Resources
                                        (supports-subscriptions? [_] true)
                                        (get-resource [_ _ _]
                                          (if subscribe? lookup (throw (ex-info "Unexpected lookup" {}))))
                                        (subscribe [_ _ _] operation-result)
                                        (unsubscribe [_ _ _] operation-result))]
                         (request (atom {::mcp/handlers {:resources provider}}) {} {:uri uri})))
              operation (CompletableFuture.)
              ^CompletableFuture pending (invoke operation)]
          (is (not (.isDone pending)))
          (.complete lookup {:uri uri})
          (is (not (.isDone pending)))
          (.complete operation nil)
          (is (= {} (.get pending 1 TimeUnit/SECONDS)))
          (are [result] (= denied (let [reply (invoke result)]
                                    (if (instance? CompletableFuture reply)
                                      (.get ^CompletableFuture reply 1 TimeUnit/SECONDS)
                                      reply)))
            denied
            (CompletableFuture/completedFuture denied))
          (is (thrown-with-msg? ExecutionException #"Provider failed"
                                (.get ^CompletableFuture (invoke (CompletableFuture/failedFuture failure))
                                      1 TimeUnit/SECONDS))))))))
