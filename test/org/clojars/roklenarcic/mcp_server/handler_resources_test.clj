(ns org.clojars.roklenarcic.mcp-server.handler-resources-test
  (:require [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as l.resources]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (clojure.lang ExceptionInfo)
           (java.util HashMap)
           (java.util.concurrent CompletableFuture CountDownLatch ExecutionException TimeUnit)))

(deftest static-resources-registration-and-list-test
  (testing "List resources before any registration returns method-not-found"
    (let [ctx (atom {:handlers {}})]
      (is (= {:code -32601 :message "Method 'resources/list' not found." :data nil}
             (into {} (resources/resources-list (request/create ctx) {}))))))

  (testing "List resources with templates only returns empty resources list"
    (let [ctx (test-in/test-server)]
      (server/add-resource-template ctx (server/resource-template "file:///{name}" "files"))
      (is (= {:resources []} (resources/resources-list (request/create ctx) {})))))

  (testing "Static resources work out of the box via server/add-resource and remove-resource"
    (let [ctx (test-in/test-server)]
      (server/add-resource ctx (server/resource-spec "file:///test.txt" "Test File"
                                                     (fn [_ {:keys [uri]}] (str "content:" uri))
                                                     :description "A test"
                                                     :mime-type "text/plain"))
      (is (= {:list {:resources [{:description "A test"
                                  :mimeType "text/plain"
                                  :name "Test File"
                                  :uri "file:///test.txt"}]}
              :templates {:resourceTemplates []}
              :bad-cursor (c/invalid-params "Invalid cursor")
              :read {:contents [{:uri "file:///test.txt"
                                 :text "content:file:///test.txt"
                                 :mimeType "text/plain"}]}}
             {:list (resources/resources-list (request/create ctx) {})
              :templates (resources/templates-list (request/create ctx) {})
              :bad-cursor (resources/resources-list (request/create ctx) {:cursor "page-2"})
              :read (resources/resources-read (request/create ctx) {:uri "file:///test.txt"})}))
      (server/remove-resource ctx "file:///test.txt")
      (let [req (request/create ctx)]
        (is (= {:list {:resources []}
                :templates {:resourceTemplates []}
                :read (c/resource-not-found "file:///test.txt")
                :capability {:subscribe false :listChanged true}}
               {:list (resources/resources-list req {})
                :templates (resources/templates-list req {})
                :read (resources/resources-read req {:uri "file:///test.txt"})
                :capability (get-in (discover/discover req {}) [:capabilities :resources])})))))

  (testing "Static resource spec validation"
    (let [ctx (test-in/test-server)]
      (are [spec pattern] (thrown-with-msg? ExceptionInfo pattern (server/add-resource ctx spec))
        {:name "No URI" :handler (constantly "x")} #"non-blank string :uri"
        {:uri "" :name "Empty URI" :handler (constantly "x")} #"non-blank string :uri"
        {:uri "  " :name "Blank URI" :handler (constantly "x")} #"non-blank string :uri"
        {:uri "file:///a" :name "No handler"} #"callable :handler"
        {:uri "file:///a" :name "A" :handler identity :annotations false} #":annotations must be a map")
      (is (empty? (get-in @ctx [:handlers :resources]))))))

(deftest explicit-list-change-after-last-template-removal-test
  (let [ctx (test-in/test-server {:auto-notify-list-changes? false})
        session (runtime/new-session ctx {::mcp/initialized? true})
        sent (atom [])]
    (with-redefs [rpc/send-notification (fn [_ method params] (swap! sent conj [method params]))]
      (l.resources/notify-changed-list session)
      (server/add-resource-template ctx (server/resource-template "file:///{name}" "files"))
      (server/remove-resource-template ctx "files")
      (l.resources/notify-changed-list session))
    (is (= [[["notifications/resources/list_changed" nil]] {:resourceTemplates []} {:resources []}]
           [@sent (resources/templates-list (request/create ctx) {}) (resources/resources-list (request/create ctx) {})]))))

(deftest static-resource-annotations-test
  (let [ctx (test-in/test-server)
        spec {:uri "file:///a" :name "A" :handler (constantly "A")}]
    (server/add-resource ctx (assoc spec :annotations {:audience [:user "assistant"] :priority 0.5}))
    (server/add-resource ctx (assoc spec :uri "file:///b" :name "B" :annotations nil))
    (is (= {:resources [{:uri "file:///a" :name "A" :annotations {:audience ["user" "assistant"] :priority 0.5}}
                        {:uri "file:///b" :name "B"}]}
           (resources/resources-list (request/create ctx) {})))))

(deftest static-resources-pagination-test
  (testing "Static resources sorted by URI and paginated when :page-size is set"
    (let [ctx (test-in/test-server {:page-size 1})]
      (doseq [[uri n] [["file:///c.txt" "C"] ["file:///a.txt" "A"] ["file:///b.txt" "B"]]]
        (server/add-resource ctx (server/resource-spec uri n (constantly "x") :description n :mime-type "text/plain")))
      (let [p1 (resources/resources-list (request/create ctx) {})
            p2 (resources/resources-list (request/create ctx) {:cursor (:nextCursor p1)})
            p3 (resources/resources-list (request/create ctx) {:cursor (:nextCursor p2)})]
        (is (= [["file:///a.txt" "file:///a.txt"]
                ["file:///b.txt" "file:///b.txt"]
                ["file:///c.txt" nil]
                (c/invalid-params "Invalid cursor")]
               [[(-> p1 :resources first :uri) (:nextCursor p1)]
                [(-> p2 :resources first :uri) (:nextCursor p2)]
                [(-> p3 :resources first :uri) (:nextCursor p3)]
                (resources/resources-list (request/create ctx) {:cursor "file:///zzz-unknown.txt"})]))))))

(deftest static-resources-read-and-errors-test
  (testing "Read resource with binary content"
    (let [ctx (test-in/test-server)]
      (server/add-resource ctx (server/resource-spec "file:///binary.dat" "bin"
                                                     (fn [_ _] (byte-array [1 2 3 4 5]))))
      (is (match? {:contents [{:uri "file:///binary.dat"
                               :blob string?
                               :mimeType "application/octet-stream"}]}
                  (resources/resources-read (request/create ctx) {:uri "file:///binary.dat"})))))

  (testing "Read errors: unsupported, invalid uri, missing resource, throwing handler"
    (let [empty-ctx (atom {})
          tmpl-ctx (doto (test-in/test-server) (server/add-resource-template (server/resource-template "file:///{n}" "t")))
          res-ctx (doto (test-in/test-server)
                    (server/add-resource (server/resource-spec "file:///err.txt" "err"
                                                               (fn [_ _] (throw (ex-info "Resource error" {}))))))]
      (is (= {:unsupported {:code -32601 :message "Method 'resources/read' not found." :data nil}
              :templates-only (c/resource-not-found "file:///test.txt")
              :bad-uri (c/invalid-params "Param 'uri' needs to be a string.")
              :blank-uri (c/invalid-params "Param 'uri' must not be blank.")
              :missing (c/resource-not-found "file:///nonexistent.txt")}
             {:unsupported (into {} (resources/resources-read (request/create empty-ctx) {:uri "file:///test.txt"}))
              :templates-only (resources/resources-read (request/create tmpl-ctx) {:uri "file:///test.txt"})
              :bad-uri (resources/resources-read (request/create res-ctx) {:uri 123})
              :blank-uri (resources/resources-read (request/create res-ctx) {:uri " \t"})
              :missing (resources/resources-read (request/create res-ctx) {:uri "file:///nonexistent.txt"})}))
      (is (thrown? ExceptionInfo (resources/resources-read (request/create res-ctx) {:uri "file:///err.txt"}))))))

(deftest static-resources-concurrency-and-auto-notifications-test
  (testing "Automatic list-changed notifications respect :auto-notify-list-changes?"
    (let [uri "file:///test.txt"]
      (are [config expected]
           (= expected
              (let [sent (atom [])
                    srv (server/create-server (merge {:server-info (server/server-info "S" "1")
                                                      :serde (charred/serde {})}
                                                     config))]
                (with-redefs [subscriptions/notify-list-changed
                              (fn [_ kind _] (swap! sent conj [kind (set (keys (get-in @srv [:handlers :resources])))]))]
                  (server/add-resource srv (server/resource-spec uri "t" (constantly "x")))
                  (server/remove-resource srv uri)
                  (server/remove-resource srv uri)
                  @sent)))
        {} [[:resources #{uri}] [:resources #{}]]
        {:auto-notify-list-changes? false} [])))

  (testing "Concurrent removals notify at most once"
    (let [uri "file:///test.txt"
          removing (CountDownLatch. 2)
          srv (server/create-server {:server-info (server/server-info "S" "1")
                                     :serde (charred/serde {})})
          sent (atom 0)]
      (server/add-resource srv (server/resource-spec uri "t" (constantly "x")))
      (set-validator! (:definition srv) (fn [state]
                                          (or (contains? (get-in state [:handlers :resources]) uri)
                                              (do (.countDown removing)
                                                  (.await removing 5 TimeUnit/SECONDS)))))
      (with-redefs [subscriptions/notify-list-changed (fn [_ _ _] (swap! sent inc))]
        (let [r1 (future (server/remove-resource srv uri))
              r2 (future (server/remove-resource srv uri))]
          (is (= {:returns [srv srv] :resources {} :notifications 1}
                 {:returns (mapv #(deref % 6000 ::timeout) [r1 r2])
                  :resources (get-in @srv [:handlers :resources])
                  :notifications @sent}))))))

  (testing "Concurrent add/remove operations leave expected static resources"
    (let [ctx (test-in/test-server)
          futs (doall (for [i (range 10)]
                        (future
                          (let [uri (str "file:///test" i ".txt")]
                            (server/add-resource ctx (server/resource-spec uri (str "Test " i) (constantly (str i))))
                            (when (even? i)
                              (server/remove-resource ctx uri))))))]
      (run! deref futs)
      (is (= 5 (count (get-in @ctx [:handlers :resources])))))))

(deftest mutual-exclusion-static-and-provider-test
  (let [provider (reify res/Resources
                   (read-resource [_ _ _] "dynamic"))]
    (testing "Cannot set custom provider while static resources exist"
      (let [ctx (doto (test-in/test-server)
                  (server/add-resource (server/resource-spec "file:///a" "a" (constantly "x"))))]
        (is (thrown-with-msg? ExceptionInfo #"while static resources are registered"
                              (server/set-resources-provider ctx provider)))
        (server/remove-resource ctx "file:///a")
        (server/set-resources-provider ctx provider)
        (is (identical? provider (get-in @ctx [:handlers :resources-provider])))))

    (testing "Cannot add static resources while custom provider is set"
      (let [ctx (doto (test-in/test-server)
                  (server/set-resources-provider provider))]
        (is (thrown-with-msg? ExceptionInfo #"while a custom resources provider is configured"
                              (server/add-resource ctx (server/resource-spec "file:///a" "a" (constantly "x")))))
        (server/set-resources-provider ctx nil)
        (server/add-resource ctx (server/resource-spec "file:///a" "a" (constantly "x")))
        (is (contains? (get-in @ctx [:handlers :resources]) "file:///a"))))

    (testing "Provider must satisfy resources/Resources"
      (is (thrown-with-msg? ExceptionInfo #"satisfy resources/Resources"
                            (server/set-resources-provider (test-in/test-server) {:not :a-provider}))))))

(deftest composable-provider-protocols-test
  (testing "Minimal Resources-only provider serves read-resource and empty list without listing/sub capabilities"
    (let [read-only (reify res/Resources
                      (read-resource [_ _ uri]
                        (when (= uri "db://item/1") (str "row:" uri))))
          ctx (test-in/test-server {:resources-provider read-only})]
      (is (= {:modern-caps {:resources {:subscribe false :listChanged false}}
              :legacy-caps {:resources {:subscribe false :listChanged false}}
              :list {:resources []}
              :templates {:resourceTemplates []}
              :read-hit {:contents [{:uri "db://item/1" :text "row:db://item/1" :mimeType "text/plain"}]}
              :read-miss (c/resource-not-found "db://item/2")}
             {:modern-caps (discover/->capabilities {} (:handlers @ctx) true true)
              :legacy-caps (discover/->capabilities {} (:handlers @ctx) false true)
              :list (resources/resources-list (request/create ctx) {})
              :templates (resources/templates-list (request/create ctx) {})
              :read-hit (resources/resources-read (request/create ctx) {:uri "db://item/1"})
              :read-miss (resources/resources-read (request/create ctx) {:uri "db://item/2"})}))))

  (testing "Provider composing ResourceListing controls list-resources and :listChanged"
    (doseq [lc? [false true]]
      (let [provider (reify
                       res/Resources
                       (read-resource [_ _ _] "body")
                       res/ResourceListing
                       (list-resources [_ _ _] {:resources [{:uri "file:///x" :name "x"}]})
                       (supports-list-changed? [_] lc?))
            ctx (test-in/test-server {:resources-provider provider})
            session (runtime/new-session ctx {::mcp/initialized? true})
            notifications (atom [])]
        (with-redefs [rpc/send-notification
                      (fn [_ method params] (swap! notifications conj {:method method :params params}))]
          (l.resources/notify-changed-list session))
        (is (= {:caps {:resources {:subscribe false :listChanged lc?}}
                :list {:resources [{:uri "file:///x" :name "x"}]}
                :notified (if lc? [{:method "notifications/resources/list_changed" :params nil}] [])}
               {:caps (discover/->capabilities {} (:handlers @ctx) true true)
                :list (resources/resources-list (request/create ctx) {})
                :notified @notifications})))))

  (testing "Provider composing ResourceSubscriptions filters modern subscriptions/listen URIs"
    (let [provider (reify
                     res/Resources
                     (read-resource [_ _ _] "body")
                     res/ResourceSubscriptions
                     (supports-subscriptions? [_] true)
                     (filter-subscriptions [_ req uris]
                       (if (= :banned (:user (c/transport-meta req)))
                         (c/->JSONRPCError -32001 "Denied" nil)
                         (filterv #(= "file:///public" %) uris))))
          srv (server/create-server {:server-info (server/server-info "S" "1")
                                     :serde (charred/serde {})
                                     :resources-provider provider})
          sent (atom [])
          mb (mailbox/create {:write-fn #(swap! sent conj %)})
          listen (fn [user uris]
                   (subscriptions/listen {:server srv :id 1
                                          ::mcp/outbound-mailbox mb
                                          :transport-meta {:user user}}
                                         {:notifications {:resourceSubscriptions uris}}))
          banned-res (listen :banned ["file:///public"])
          ok-fut (listen :alice ["file:///public" "file:///secret"])]
      (server/stop-subscriptions srv)
      (is (= {:modern-caps {:resources {:subscribe true :listChanged false}}
              :legacy-caps {:resources {:subscribe false :listChanged false}}
              :banned (c/->JSONRPCError -32001 "Denied" nil)
              :ok-async? true
              :acked-uris ["file:///public"]}
             {:modern-caps (discover/->capabilities {} (:handlers @srv) true true)
              :legacy-caps (discover/->capabilities {} (:handlers @srv) false true)
              :banned banned-res
              :ok-async? (instance? CompletableFuture ok-fut)
              :acked-uris (get-in (ser/deserialize
                                   (:serde @srv) (first @sent))
                                  [:params :notifications :resourceSubscriptions])})))))

(deftest static-legacy-subscriptions-test
  (testing "Static resources support legacy subscribe/unsubscribe and unsubscribe after removal"
    (let [srv (test-in/test-server)
          session (runtime/new-session srv {})]
      (server/add-resource srv (server/resource-spec "file:///test.txt" "Test" (constantly "x")))
      (are [handler uri] (= (c/invalid-params "Param 'uri' must not be blank.")
                            (handler (request/create session) {:uri uri}))
        l.resources/subscribe-request ""
        l.resources/unsubscribe-request " \t")
      (is (= {:sub {}
              :missing (c/resource-not-found "file:///missing.txt")
              :bad-uri (c/invalid-params "Param 'uri' needs to be a string.")
              :tracked #{"file:///test.txt"}}
             {:sub (l.resources/subscribe-request (request/create session) {:uri "file:///test.txt"})
              :missing (l.resources/subscribe-request (request/create session) {:uri "file:///missing.txt"})
              :bad-uri (l.resources/subscribe-request (request/create session) {:uri 1})
              :tracked (::mcp/resource-subscriptions @session)}))
      (server/remove-resource srv "file:///test.txt")
      (is (= {:unsub {} :remaining #{} :again (c/method-not-found "resources/unsubscribe")}
             {:unsub (l.resources/unsubscribe-request (request/create session) {:uri "file:///test.txt"})
              :remaining (::mcp/resource-subscriptions @session)
              :again (l.resources/unsubscribe-request (request/create session) {:uri "file:///test.txt"})}))))

  (testing "Static resource legacy notify-changed delivers only when subscribed"
    (let [sent (atom [])
          srv (test-in/test-server)
          session (runtime/new-session srv {::mcp/initialized? true
                                            ::mcp/send-to-client #(swap! sent conj %)})]
      (server/add-resource srv (server/resource-spec "file:///test.txt" "Test" (constantly "x")))
      (l.resources/notify-changed session "file:///test.txt")
      (is (empty? @sent))
      (l.resources/subscribe-request (request/create session) {:uri "file:///test.txt"})
      (l.resources/notify-changed session "file:///test.txt")
      (is (= 1 (count @sent))))))

(deftest resource-templates-test
  (testing "Registering a template enables template listing"
    (let [ctx (test-in/test-server)]
      (is (= (c/method-not-found "resources/templates/list") (resources/templates-list (request/create ctx) {})))
      (let [tmpl (server/resource-template "file:///{name}.txt" "Text Files"
                                           :description "Text file template"
                                           :mime-type "text/plain"
                                           :annotations {:audience [:user] :priority 1.0})]
        (server/add-resource-template ctx tmpl)
        (is (= {:resourceTemplates [{:uriTemplate "file:///{name}.txt"
                                     :name "Text Files"
                                     :description "Text file template"
                                     :mimeType "text/plain"
                                     :annotations {:audience ["user"] :priority 1.0}}]}
               (resources/templates-list (request/create ctx) {}))))))

  (testing "Templates are stored as a map keyed by :name and replace same-name entries"
    (let [ctx (test-in/test-server)]
      (server/add-resource-template ctx (server/resource-template "file:///{a}" "same" :description "first" :mime-type "text/plain"))
      (server/add-resource-template ctx (server/resource-template "file:///{b}" "same" :description "second" :mime-type "text/plain"))
      (is (= {"same" {:uriTemplate "file:///{b}" :name "same" :description "second" :mimeType "text/plain"}}
             (get-in @ctx [:handlers :resource-templates])))))

  (testing "Templates sorted by name and paginated when :page-size is set"
    (let [ctx (test-in/test-server {:page-size 1})]
      (doseq [n ["Gamma" "Alpha" "Beta"]]
        (server/add-resource-template ctx (server/resource-template "file:///{name}.txt" n :description n)))
      (let [p1 (resources/templates-list (request/create ctx) {})
            p2 (resources/templates-list (request/create ctx) {:cursor (:nextCursor p1)})
            p3 (resources/templates-list (request/create ctx) {:cursor (:nextCursor p2)})]
        (is (= [["Alpha" "Alpha"] ["Beta" "Beta"] ["Gamma" nil] (c/invalid-params "Invalid cursor")]
               [[(-> p1 :resourceTemplates first :name) (:nextCursor p1)]
                [(-> p2 :resourceTemplates first :name) (:nextCursor p2)]
                [(-> p3 :resourceTemplates first :name) (:nextCursor p3)]
                (resources/templates-list (request/create ctx) {:cursor "Zzz-unknown"})])))))

  (testing "Template annotation normalization and rejection"
    (is (= {:uriTemplate "file:///{name}.txt"
            :name "Text Files"
            :annotations {:audience ["user" "assistant"] :priority 1.0}}
           (server/resource-template "file:///{name}.txt" "Text Files"
                                     :annotations {:audience [:user :assistant] :priority 1.0})))
    (is (thrown? ExceptionInfo
                 (server/resource-template "file:///{name}.txt" "Text Files"
                                           :annotations [{:audience [:user]}])))))

(deftest get-resource-result-test
  (testing "Convert resource response to MCP format"
    (are [response expected] (= expected (resources/get-resource-result response "file:///test.txt"))
      (c/resource "Hello, World!" "text/plain" nil)
      {:contents [{:uri "file:///test.txt" :text "Hello, World!" :mimeType "text/plain"}]}

      (c/resource-not-found "file:///missing.txt")
      (c/resource-not-found "file:///missing.txt")

      [(c/resource "Content 1" "text/plain" nil)
       (c/resource "Content 2" "text/plain" nil)]
      {:contents [{:uri "file:///test.txt" :text "Content 1" :mimeType "text/plain"}
                  {:uri "file:///test.txt" :text "Content 2" :mimeType "text/plain"}]}

      {:text "body"}
      {:contents [{:uri "file:///test.txt" :text "body"}]}

      {:uri nil :text "body"}
      {:contents [{:uri "file:///test.txt" :text "body"}]}

      [{:text "body" :mimeType "text/markdown"}]
      {:contents [{:uri "file:///test.txt" :text "body" :mimeType "text/markdown"}]}

      {:contents [{:uri "file:///custom.txt" :text "body"}] :_meta {:k "v"}}
      {:contents [{:uri "file:///custom.txt" :text "body"}] :_meta {:k "v"}}

      {:contents ["doc"] :ttlMs nil :cacheScope nil}
      {:contents [{:uri "file:///test.txt" :text "doc" :mimeType "text/plain"}]}

      (c/resource-result (c/resource "Hello, World!" "text/plain" nil)
                         :_meta {:com.example/cache-id "abc-123" :other-key "v"})
      {:contents [{:uri "file:///test.txt" :text "Hello, World!" :mimeType "text/plain"}]
       :_meta {:com.example/cache-id "abc-123" :other-key "v"}}

      (c/resource-result [(c/resource "A" "text/plain" nil)
                          (c/resource (byte-array [1]) nil nil :_meta {"com.example/source" "asset"})]
                         :_meta {:trace "x"})
      {:contents [{:uri "file:///test.txt" :text "A" :mimeType "text/plain"}
                  {:uri "file:///test.txt" :blob "AQ==" :mimeType "application/octet-stream"
                   :_meta {"com.example/source" "asset"}}]
       :_meta {:trace "x"}}

      (c/resource-result (c/resource "X" "text/plain" nil))
      {:contents [{:uri "file:///test.txt" :text "X" :mimeType "text/plain"}]}))

  (testing "Invalid maps and non-resource values are rejected"
    (are [response] (thrown? ExceptionInfo
                             (resources/get-resource-result response "file:///test.txt"))
      {}
      {:foo "bar"}
      {:type "text" :text "not a resource"}
      {:text "a" :blob "b"}
      {:uri " \t" :text "body"}
      {:uri false :text "body"}
      (HashMap.)
      {:contents [{}]}
      [{:foo "bar"}])))

(deftest resource-dispatch-test
  (let [{:keys [legacy modern]} (server/make-dispatch)
        shared #{"resources/list" "resources/read" "resources/templates/list"}
        methods (fn [table] (set (filter #(.startsWith (str %) "resources/") (keys table))))]
    (is (= [shared (conj shared "resources/subscribe" "resources/unsubscribe")]
           [(methods modern) (methods legacy)]))))

(deftest resource-listing-provider-validation-test
  (let [list-with (fn [f cursor]
                    (let [provider (reify
                                     res/Resources
                                     (read-resource [_ _ _] nil)
                                     res/ResourceListing
                                     (list-resources [_ _ cursor] (f cursor))
                                     (supports-list-changed? [_] false))
                          ctx (test-in/test-server {:resources-provider provider})]
                      (resources/resources-list (request/create ctx) {:cursor cursor})))]
    (testing "Only nil and opaque string cursors reach the provider"
      (let [seen (atom [])
            list-page (fn [cursor]
                        (swap! seen conj cursor)
                        {:resources []})
            cursors [false 1 {} [] nil "opaque-page-token"]
            invalid (c/invalid-params "Invalid cursor")]
        (is (= {:pages [invalid invalid invalid invalid {:resources []} {:resources []}]
                :seen [nil "opaque-page-token"]}
               {:pages (mapv #(list-with list-page %) cursors)
                :seen @seen}))))

    (testing "Synchronous and asynchronous results must have a valid page shape"
      (let [invalid (c/internal-error "Resource listing provider returned an invalid result")
            page {:resources (list {:uri "file:///a" :name "a" :vendor/id 42})
                  :nextCursor "next" :vendor/page nil}]
        (doseq [async? [false true]]
          (are [result expected]
               (= expected
                  (let [response (list-with (constantly (if async?
                                                          (CompletableFuture/completedFuture result)
                                                          result))
                                            nil)]
                    (if async? (.get ^CompletableFuture response 1 TimeUnit/SECONDS) response)))
            nil invalid
            [] invalid
            (list :resources []) invalid
            (list {:resources []}) invalid
            (list :resources [] :nextCursor) invalid
            {:nextCursor "next"} invalid
            {:resources nil} invalid
            {:resources {}} invalid
            {:resources [nil]} invalid
            {:resources [{:uri "file:///a"}]} invalid
            {:resources [{:uri " " :name "a"}]} invalid
            {:resources [{:uri "file:///a" :name "a" :size -1}]} invalid
            {:resources [{:uri "file:///a" :name "a" :mimeType nil :_meta {:custom nil}}]}
            {:resources [{:uri "file:///a" :name "a" :_meta {:custom nil}}]}
            {:resources [{:uri "file:///a" :name "a" :annotations {:audience :user :priority nil}}]}
            {:resources [{:uri "file:///a" :name "a" :annotations {:audience ["user"]}}]}
            {:resources [] :nextCursor false} invalid
            {:resources [] :_meta false} invalid
            {:resources [] :ttlMs -1} invalid
            {:resources [] :ttlMs 1.5} invalid
            {:resources [] :cacheScope "shared"} invalid
            {:resources [] :nextCursor nil :_meta nil :ttlMs nil :cacheScope nil} {:resources []}
            {:resources [] :_meta {:custom nil} :ttlMs 100 :cacheScope "public"}
            {:resources [] :_meta {:custom nil} :ttlMs 100 :cacheScope "public"}
            page page))))))

(deftest async-mrtr-and-error-resources-provider-test
  (let [custom-err (c/invalid-params "Denied")
        input-req (c/input-required {"k" (c/elicitation-input "msg" {:type "object"})})]
    (testing "resources-list handles CompletableFuture results and JSONRPCError"
      (let [mk (fn [f] (doto (test-in/test-server)
                         (server/set-resources-provider
                          (reify
                            res/Resources
                            (read-resource [_ _ _] nil)
                            res/ResourceListing
                            (list-resources [_ req cursor] (f req cursor))
                            (supports-list-changed? [_] false)))))
            ok-fut (resources/resources-list (request/create (mk (fn [_ _]
                                                                   (CompletableFuture/completedFuture
                                                                    {:resources [{:uri "file:///a" :name "a"}] :nextCursor "c1"})))) {})
            err-fut (resources/resources-list (request/create (mk (fn [_ _] (CompletableFuture/completedFuture custom-err)))) {})]
        (is (= {:ok-async? true :ok {:resources [{:uri "file:///a" :name "a"}] :nextCursor "c1"}
                :err-async? true :err custom-err}
               {:ok-async? (instance? CompletableFuture ok-fut)
                :ok (.get ^CompletableFuture ok-fut 1 TimeUnit/SECONDS)
                :err-async? (instance? CompletableFuture err-fut)
                :err (.get ^CompletableFuture err-fut 1 TimeUnit/SECONDS)}))))

    (testing "resources-read handles async read-resource, nil, JSONRPCError, and MRTR input-required"
      (let [mk (fn [f] (doto (test-in/test-server)
                         (server/set-resources-provider
                          (reify res/Resources
                            (read-resource [_ req uri] (f req uri))))))
            r-async (resources/resources-read (request/create (mk (fn [_ uri] (CompletableFuture/completedFuture (str "v:" uri))))) {:uri "file:///1"})
            r-nil (resources/resources-read (request/create (mk (fn [_ _] (CompletableFuture/completedFuture nil)))) {:uri "file:///missing"})
            r-err (resources/resources-read (request/create (mk (fn [_ _] (CompletableFuture/completedFuture custom-err)))) {:uri "file:///denied"})
            ask-server (mk (fn [_ _] input-req))
            r-mrtr-modern (resources/resources-read (request/create ask-server) {:uri "file:///ask"})
            r-mrtr-legacy (resources/resources-read (request/create (runtime/new-session ask-server {})) {:uri "file:///ask"})]
        (is (= {:async {:contents [{:uri "file:///1" :text "v:file:///1" :mimeType "text/plain"}]}
                :nil (c/resource-not-found "file:///missing")
                :err custom-err
                :mrtr-modern input-req
                :mrtr-legacy (c/internal-error "input-required is only supported under MCP 2026-07-28")}
               {:async (.get ^CompletableFuture r-async 1 TimeUnit/SECONDS)
                :nil (.get ^CompletableFuture r-nil 1 TimeUnit/SECONDS)
                :err (.get ^CompletableFuture r-err 1 TimeUnit/SECONDS)
                :mrtr-modern r-mrtr-modern
                :mrtr-legacy r-mrtr-legacy}))))))

(defn- legacy-provider [subscribe-result unsubscribe-result]
  (reify
    res/Resources
    (read-resource [_ _ _] "x")
    legacy/LegacyResourceSubscriptions
    (subscribe [_ _ _] subscribe-result)
    (unsubscribe [_ _ _] unsubscribe-result)))

(deftest legacy-subscription-uri-limit-test
  (let [srv (test-in/test-server {:max-subscription-uris 1
                                  :resources-provider (legacy-provider nil nil)})
        session (runtime/new-session srv {})
        req (request/create session)
        subscribe #(l.resources/subscribe-request req {:uri %})
        unsubscribe #(l.resources/unsubscribe-request req {:uri %})
        full (c/->JSONRPCError -32000 "Subscription URI capacity reached" {:limit 1})
        a "file:///a"
        b "file:///b"]
    (testing "distinct URI membership is bounded independently per session"
      (is (= [{} {} full #{a} {}]
             [(subscribe a) (subscribe a) (subscribe b) (::mcp/resource-subscriptions @session)
              (l.resources/subscribe-request (request/create (runtime/new-session srv {})) {:uri b})])))
    (testing "only removing an existing subscription frees a slot"
      (is (= [{} full {} {} #{b}]
             [(unsubscribe b) (subscribe b) (unsubscribe a) (subscribe b) (::mcp/resource-subscriptions @session)])))
    (testing "nil removes the cap and lowering it does not evict subscriptions"
      (server/configure! srv {:max-subscription-uris nil})
      (is (= {} (subscribe a)))
      (server/configure! srv {:max-subscription-uris 1})
      (is (= [{} full #{a b}]
             [(subscribe a) (subscribe "file:///c") (::mcp/resource-subscriptions @session)])))))

(deftest legacy-subscription-pending-admission-test
  (let [a "file:///a"
        b "file:///b"
        first-hook (CompletableFuture.)
        second-hook (CompletableFuture.)
        provider (reify
                   res/Resources
                   (read-resource [_ _ _] "x")
                   legacy/LegacyResourceSubscriptions
                   (subscribe [_ _ uri] (if (= a uri) first-hook second-hook))
                   (unsubscribe [_ _ _] nil))
        srv (test-in/test-server {:max-subscription-uris 1 :resources-provider provider})
        session (runtime/new-session srv {})
        subscribe #(l.resources/subscribe-request (request/create session) {:uri %})
        first-reply (subscribe a)
        second-reply (subscribe b)]
    ;; Both hooks started with an empty set and a limit of one. The second finishes first.
    (server/configure! srv {:max-subscription-uris nil})
    (.complete second-hook nil)
    (.complete first-hook nil)
    (is (= [(c/->JSONRPCError -32000 "Subscription URI capacity reached" {:limit 1}) {} #{b}]
           [(deref first-reply 1000 ::timeout) (deref second-reply 1000 ::timeout)
            (::mcp/resource-subscriptions @session)]))
    (is (= [{} #{a b}] [(deref (subscribe a) 1000 ::timeout) (::mcp/resource-subscriptions @session)]))))

(deftest legacy-subscriptions-across-provider-changes-test
  (let [uri "file:///resource"
        params {:uri uri}
        spec (server/resource-spec uri "resource" (constantly "x"))
        provider (legacy-provider nil nil)]
    (doseq [start-with-provider? [false true]]
      (testing (if start-with-provider? "unsubscribe via registry" "unsubscribe via custom provider")
        (let [srv (test-in/test-server {:auto-notify-list-changes? false})
              sent (atom [])
              session (runtime/new-session srv {::mcp/initialized? false
                                                ::mcp/send-to-client #(swap! sent conj (ser/deserialize (:serde @srv) %))})
              switch! (fn [custom?]
                        (if custom?
                          (doto srv (server/remove-resource uri) (server/set-resources-provider provider))
                          (doto srv (server/set-resources-provider nil) (server/add-resource spec))))]
          (runtime/initialized! session)
          (switch! start-with-provider?)
          (is (= {} (l.resources/subscribe-request (request/create session) params)))
          (switch! (not start-with-provider?))
          (server/notify-resource-changed srv uri)
          (is (= [{:jsonrpc "2.0" :method "notifications/resources/updated" :params params}] @sent))
          (reset! sent [])
          (is (= {} (l.resources/unsubscribe-request (request/create session) params)))
          (switch! start-with-provider?)
          (server/notify-resource-changed srv uri)
          (is (empty? @sent)))))))

(deftest legacy-provider-subscriptions-test
  (let [uri "file:///resource"
        denied (c/invalid-params "Denied")
        input-required (c/input-required nil "state")
        unsupported (c/internal-error "input-required is only supported under MCP 2026-07-28")
        failure (ex-info "Provider failed" {})]
    (testing "provider without LegacyResourceSubscriptions returns method not found"
      (let [ctx (doto (test-in/test-server)
                  (server/set-resources-provider (reify res/Resources (read-resource [_ _ _] "x"))))
            session (runtime/new-session ctx {})]
        (are [method handler] (= (c/->JSONRPCError -32601 (format "Method '%s' not found." method) nil)
                                 (handler (request/create session) {:uri uri}))
          "resources/subscribe" l.resources/subscribe-request
          "resources/unsubscribe" l.resources/unsubscribe-request)))

    (testing "provider implementing both ResourceSubscriptions(false) and LegacyResourceSubscriptions disables both"
      (let [provider (reify
                       res/Resources
                       (read-resource [_ _ _] "x")
                       res/ResourceSubscriptions
                       (supports-subscriptions? [_] false)
                       (filter-subscriptions [_ _ uris] uris)
                       legacy/LegacyResourceSubscriptions
                       (subscribe [this _ _] this)
                       (unsubscribe [this _ _] this))
            ctx (test-in/test-server {:resources-provider provider})]
        (is (= {:modern-sub false
                :legacy-sub false
                :sub-err (c/->JSONRPCError -32601 "Method 'resources/subscribe' not found." nil)}
               {:modern-sub (get-in (discover/->capabilities {} (:handlers @ctx) true true) [:resources :subscribe])
                :legacy-sub (get-in (discover/->capabilities {} (:handlers @ctx) false true) [:resources :subscribe])
                :sub-err (l.resources/subscribe-request (request/create (runtime/new-session ctx {})) {:uri uri})}))))

    (doseq [subscribe? [true false]]
      (testing (if subscribe? "async/error legacy subscribe" "async/error legacy unsubscribe")
        (let [srv (test-in/test-server)
              session (runtime/new-session srv {})
              other "file:///other"
              before (if subscribe? #{other} #{other uri})
              after (if subscribe? #{other uri} #{other})
              request (if subscribe? l.resources/subscribe-request l.resources/unsubscribe-request)
              invoke (fn [result]
                       (server/set-resources-provider srv (legacy-provider result result))
                       (request (request/create session) {:uri uri}))
              tracked #(::mcp/resource-subscriptions @session)]
          (doseq [u before]
            (server/add-resource srv (server/resource-spec u "Test" (constantly "x")))
            (l.resources/subscribe-request (request/create session) {:uri u})
            (server/remove-resource srv u))
          (are [result expected] (= [expected before]
                                    (let [reply (invoke result)]
                                      [(if (instance? CompletableFuture reply)
                                         (.get ^CompletableFuture reply 1 TimeUnit/SECONDS)
                                         reply)
                                       (tracked)]))
            denied denied
            (CompletableFuture/completedFuture denied) denied
            input-required unsupported
            (CompletableFuture/completedFuture input-required) unsupported)
          (is (thrown-with-msg? ExecutionException #"Provider failed"
                                (.get ^CompletableFuture (invoke (CompletableFuture/failedFuture failure))
                                      1 TimeUnit/SECONDS)))
          (is (= before (tracked)))
          (let [operation (CompletableFuture.)
                ^CompletableFuture pending (invoke operation)]
            (is (= [false before] [(.isDone pending) (tracked)]))
            (.complete operation nil)
            (is (= [{} after] [(.get pending 1 TimeUnit/SECONDS) (tracked)]))))))))

(deftest cancelled-legacy-subscription-test
  (doseq [method ["resources/subscribe" "resources/unsubscribe"]]
    (testing method
      (let [uri "file:///resource"
            params {:uri uri}
            subscribed? (= method "resources/unsubscribe")
            operation (CompletableFuture.)
            cancellation (cancel/lifecycle)
            provider (legacy-provider (when-not subscribed? operation) operation)
            srv (test-in/test-server {:resources-provider provider})
            sent (atom [])
            session (runtime/new-session srv {::mcp/initialized? false
                                              ::mcp/send-to-client #(swap! sent conj (ser/deserialize (:serde @srv) %))})]
        (runtime/initialized! session)
        (when subscribed?
          (l.resources/subscribe-request (request/create session) params))
        (let [pending (test-in/dispatch session (rpc/dispatch-for (:dispatch @srv) false)
                                        {:item-type :request :id 1 :method method :params params} {:lifecycle cancellation})]
          ;; Provider completion races POST-SSE cleanup, before signal delivery.
          (cancel/on-cancel! cancellation #(.complete operation nil))
          (cancel/cancel! cancellation "Cancelled")
          (let [reply (deref pending 1000 ::timeout)]
            (server/notify-resource-changed srv uri)
            (is (= [nil subscribed? (if subscribed?
                                      [{:jsonrpc "2.0" :method "notifications/resources/updated" :params params}]
                                      [])]
                   [reply (contains? (::mcp/resource-subscriptions @session) uri) @sent]))))))))
