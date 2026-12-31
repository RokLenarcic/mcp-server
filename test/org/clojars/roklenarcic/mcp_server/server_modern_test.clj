(ns org.clojars.roklenarcic.mcp-server.server-modern-test
  "Tests for MCP 2026-07-28 (modern, stateless) request handling over the
   stream transport, and era coexistence."
  (:require [charred.api :as json]
            [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [clojure.tools.logging.impl :as impl]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.input-required :as input-required]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io ByteArrayInputStream)
           (java.util.concurrent CompletableFuture)))

(def version "2026-07-28")

(def meta* test-in/modern-meta)

(def server-info-meta {(keyword "io.modelcontextprotocol" "serverInfo") {:name "Modern" :version "1.0"}})

(defn ask-tool
  "A tool that asks for the user's name via elicitation (MRTR)."
  []
  (server/tool "ask" (server/obj-schema nil {} [])
               (fn [ex _]
                 (if-let [r (c/input-responses ex)]
                   (str "hello " (get-in r [:name :content :name]) " " (c/request-state ex))
                   (c/input-required {"name" (c/elicitation-input "Name?" {:type "object"
                                                                           :properties {:name {:type "string"}}})}
                                     "state-1")))
               :description "Asks for a name"))

(defn make-stream-fixture
  ([] (make-stream-fixture {}))
  ([ctx]
   (let [sent (atom [])
         session (server/create-server
                  (merge {:executor nil
                          :server-info (server/server-info "Modern" "1.0"
                                                           :instructions "Use it well"
                                                           :logging :debug)
                          :serde (charred/serde {})}
                         ctx))]
     (server/add-tool session (ask-tool))
     (server/add-tool session (server/tool "echo" (server/obj-schema nil {:text (server/str-schema "t" nil)} [])
                                           (fn [ex {:keys [text]}]
                                             (c/log-msg ex :info "echo" "debugging" nil)
                                             (c/log-msg ex :debug "echo" "verbose" nil)
                                             (c/report-progress ex {:progress 1 :total 2})
                                             text)
                                           :description "Echo"))
     {:session session :sent sent :tracker (cancel/make-tracker)
      :conn (streams/connection session #(swap! sent conj (json/read-json % :key-fn keyword)) {})})))

(defn call
  "Processes a request map and returns the parsed response (keyword keys)."
  [{:keys [session conn tracker]} msg]
  (let [r (streams/process (or conn (streams/connection session)) (json/write-json-str (assoc msg :jsonrpc "2.0")) tracker)
        r (if (instance? CompletableFuture r) (.get ^CompletableFuture r) r)]
    (when r (json/read-json (json/write-json-str r) :key-fn keyword))))

(defn- initialized-stream-fixture []
  (let [s (make-stream-fixture)]
    (call s {:id 1 :method "initialize"
             :params {:protocolVersion "2025-11-25" :capabilities {}
                      :clientInfo {:name "legacy" :version "1"}}})
    (call s {:method "notifications/initialized"})
    s))

(defn- call-tool
  ([s name args] (call-tool s name args (meta*) nil))
  ([s name args meta-map] (call-tool s name args meta-map nil))
  ([s name args meta-map extra]
   (call s {:id 1 :method "tools/call"
            :params (merge {:_meta meta-map :name name :arguments args} extra)})))

(defn- listing-provider [list-fn list-changed?]
  (reify
    resources/Resources
    (read-resource [_ _ _] nil)
    resources/ResourceListing
    (list-resources [_ _ _] (list-fn))
    (supports-list-changed? [_] list-changed?)))

(deftest discover-test
  (testing "serverInfo preserves extensions but omits server configuration"
    (let [info (server/server-info "Modern" "1.0" :logging :debug :instructions "Help" :extensions {"vendor" {}})
          s (make-stream-fixture {:server-info (assoc info :vendor/build 2)})
          response (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}})]
      (is (= {:name "Modern" :version "1.0" :vendor/build 2}
             (get-in response [:result :_meta :io.modelcontextprotocol/serverInfo])))))
  (let [s (make-stream-fixture)]
    (is (match? {:id 1
                 :result {:resultType "complete"
                          :supportedVersions ["2026-07-28" "2025-11-25" "2025-06-18"]
                          :capabilities {:tools {:listChanged true} :logging {}}
                          :instructions "Use it well"
                          :ttlMs 0
                          :cacheScope "private"
                          :_meta server-info-meta}}
                (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}})))
    (testing "discover validates standard request metadata"
      (are [metadata code]
           (= code (get-in (call s {:id 2 :method "server/discover" :params {:_meta metadata}}) [:error :code]))
        nil -32602
        {"io.modelcontextprotocol/protocolVersion" version} -32602
        (meta* {} {"io.modelcontextprotocol/protocolVersion" "2099-01-01"}) -32022
        (meta* {} {"io.modelcontextprotocol/logLevel" "invalid"}) -32602))))

(deftest request-meta-validation-test
  (let [s (make-stream-fixture)]
    (are [_meta expected] (match? {:id 1 :error expected}
                                  (call s {:id 1 :method "tools/list"
                                           :params {:_meta _meta :x 1}}))
      (meta* {} {"io.modelcontextprotocol/protocolVersion" "2099-01-01"})
      {:code -32022 :data {:supported ["2026-07-28" "2025-11-25" "2025-06-18"] :requested "2099-01-01"}}

      ;; legacy version in modern _meta
      (meta* {} {"io.modelcontextprotocol/protocolVersion" "2025-11-25"})
      {:code -32022}

      (meta* {} {"io.modelcontextprotocol/protocolVersion" nil})
      {:code -32602 :data {:invalidMeta ["io.modelcontextprotocol/protocolVersion"]}}

      (dissoc (meta*) "io.modelcontextprotocol/clientCapabilities")
      {:code -32602 :data {:missingMeta ["io.modelcontextprotocol/clientCapabilities"]}}

      (meta* nil)
      {:code -32602 :data {:invalidMeta ["io.modelcontextprotocol/clientCapabilities"]}}

      (meta* false)
      {:code -32602 :data {:invalidMeta ["io.modelcontextprotocol/clientCapabilities"]}}

      (meta* {} {"io.modelcontextprotocol/logLevel" "loud"})
      {:code -32602})))

(deftest non-string-protocol-version-test
  (let [s (make-stream-fixture)
        field "io.modelcontextprotocol/protocolVersion"
        expected {:code -32602 :data {:invalidMeta [field]}}]
    (are [value]
         (let [metadata (meta* {} {field value})
               response (call s {:id 1 :method "tools/list" :params {:_meta metadata}})]
           (= expected
              (select-keys (:error response) [:code :data])
              (select-keys (h.modern/validate-meta metadata) [:code :data])))
      false 123 [] {})))

(deftest optional-client-info-test
  (let [key "io.modelcontextprotocol/clientInfo"
        validate #(h.modern/validate-meta (meta* {} %))]
    (are [info] (= {:code -32602 :data {:invalidMeta [key]}}
                   (select-keys (validate {key info}) [:code :data]))
      nil false [] {:name "client"} {:name 1 :version "1"} {:name "client" :version 1})
    (is (= [nil nil]
           [(validate {}) (validate {(keyword key) {"name" "client" :version "1"}})]))))

(deftest progress-token-validation-test
  (let [{:keys [session sent] :as s} (initialized-stream-fixture)
        calls (atom [])
        handler (fn [req _]
                  (swap! calls conj (c/report-progress req {:progress 1}))
                  "ok")]
    (server/add-tool session (server/tool "progress" (server/obj-schema nil {} []) handler))
    (doseq [metadata [{} (meta*)]]
      (let [invoke #(call-tool s "progress" {} (assoc metadata :progressToken %))]
        (reset! calls [])
        (reset! sent [])
        (are [token] (= {:code -32602 :data {:invalidMeta ["progressToken"]}}
                        (select-keys (:error (invoke token)) [:code :data]))
          false true nil 1.5 [] {})
        (is (= [[] []] [@calls @sent]))
        (run! invoke [0 "token"])
        (is (= [[true true] [0 "token"]]
               [@calls (mapv #(get-in % [:params :progressToken]) @sent)]))))))

(deftest progress-lifetime-test
  (let [{:keys [session conn sent]} (make-stream-fixture)
        report #(c/report-progress %1 {:progress %2})]
    (doseq [request [{:server session ::mcp/stream-connection conn}
                     {:server session :session conn}]]
      (let [view #(common/exchange (assoc request :lifecycle %) {:_meta {:progressToken "reused"}})
            a (cancel/lifecycle)
            b (cancel/lifecycle)
            cancelled (view a)
            finished (cancel/run-cancellable b #(view b))
            active (cancel/lifecycle)]
        (cancel/cancel! a)
        (reset! sent [])
        (testing "late reports cannot use a later request's token on the same connection"
          (is (= [false false true true
                  [{:progressToken "reused" :progress 3} {:progressToken "reused" :progress 4}]]
                 [(report cancelled 1)
                  (report finished 2)
                  (cancel/run-cancellable active #(report (view active) 3))
                  (report (view nil) 4)
                  (mapv :params @sent)])))))))

(deftest modern-retry-params-validation-test
  (let [ctx (test-in/test-server)
        metadata (meta*)]
    (doseq [dispatch-request [{} {::mcp/validated-meta metadata}]]
      (let [calls (atom [])
            handler (h.modern/wrap-modern-request
                     (fn [_ params]
                       (swap! calls conj (dissoc params :_meta))
                       {}))
            invoke #(handler (assoc dispatch-request :server ctx) (assoc % :_meta metadata))]
        (are [params] (= -32602 (:code (invoke params)))
          {:inputResponses false}
          {:inputResponses []}
          {:requestState false}
          {:requestState {}})
        (let [valid [{} {:inputResponses nil :requestState nil}
                     {:inputResponses {:answer {}} :requestState "state"}]]
          (run! invoke valid)
          (is (= valid @calls)))))))

(deftest configured-versions-on-stdio-test
  (let [older "2025-06-18"
        newer "2025-11-25"
        context #(hash-map :session (server/create-server
                                     {:server-info (server/server-info "Versions" "1")
                                      :serde (charred/serde {})
                                      :supported-versions %}))
        initialize #(call %1 {:id 1 :method "initialize"
                              :params {:protocolVersion %2
                                       :capabilities {}
                                       :clientInfo {:name "c" :version "1"}}})
        discover #(call % {:id 2 :method "server/discover" :params {:_meta (meta*)}})]
    (let [mixed (context [older version older])]
      (is (= {:advertised [version older] :negotiated older :initialized older}
             {:advertised (get-in (discover mixed) [:result :supportedVersions])
              :negotiated (get-in (initialize (context [older version older]) newer) [:result :protocolVersion])
              :initialized (get-in (initialize mixed older) [:result :protocolVersion])})))
    (is (match? {:error {:code -32022 :data {:supported [older] :requested version}}}
                (discover (context #{older}))))
    (is (match? {:error {:code -32600 :message "Modern protocol versions are disabled"
                         :data {:supported [older]}}}
                (call (context [older]) {:id 2 :method "server/discover"})))
    (let [modern (context #{version})]
      (is (= [-32600 -32600]
             (mapv #(get-in % [:error :code])
                   [(initialize modern older) (call modern {:id 3 :method "ping"})]))))
    (are [versions] (thrown? clojure.lang.ExceptionInfo (context versions))
      [] nil ["2099-01-01"] version)))

(deftest versionless-notifications-on-stdio-test
  (let [calls (atom [])
        handler (fn [_ params] (swap! calls conj params))
        dispatch (server/assoc-notification (server/make-dispatch) "x/updated" handler :modern)
        s (make-stream-fixture {:supported-versions ["2025-11-25"] :dispatch dispatch})
        notify #(call s {:method "x/updated" :params {:value %}})]
    (is (nil? (notify 1)))
    (server/configure! (:session s) {:supported-versions [version]})
    (is (nil? (notify 2)))
    (is (= [{:value 2}] @calls))))

(deftest exchange-in-modern-dispatch-test
  (let [calls (atom [])
        observe (fn [source request params]
                  (let [request (common/exchange request params)]
                    (swap! calls conj
                           {:source source
                            :legacy? (legacy/legacy-exchange? request)
                            :protocol-version (c/protocol-version request)
                            :notification-sender? (some? (c/notification-sender request))})))
        middleware (fn [handler]
                     (fn [request params]
                       (observe :middleware request params)
                       (handler request params)))
        dispatch (-> (server/make-dispatch [middleware])
                     (server/assoc-notification "x/updated" (partial observe :handler) :modern))
        s (make-stream-fixture {:dispatch dispatch})]
    (is (= "complete" (get-in (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}})
                              [:result :resultType])))
    (is (nil? (call s {:method "x/updated" :params {:value 1}})))
    (is (= [{:source :middleware :legacy? false :protocol-version version :notification-sender? true}
            {:source :middleware :legacy? false :protocol-version nil :notification-sender? true}
            {:source :handler :legacy? false :protocol-version nil :notification-sender? true}]
           @calls))))

(deftest legacy-only-methods-test
  (let [s (make-stream-fixture)]
    (are [method] (match? {:error {:code -32601}}
                          (call s {:id 1 :method method :params {:_meta (meta*) :uri "x" :level "info"}}))
      "ping"
      "logging/setLevel"
      "resources/subscribe"
      "resources/unsubscribe")))

(deftest initialize-with-modern-version-test
  (is (match? {:error {:code -32600 :data {:supported vector? :requested version}}}
              (call (make-stream-fixture) {:id 1 :method "initialize"
                                           :params {:protocolVersion version :capabilities {}
                                                    :clientInfo {:name "c" :version "1"}}}))))

(deftest result-decoration-test
  (let [s (make-stream-fixture)]
    (is (match? {:result {:tools [{:name "ask"} {:name "echo"}]
                          :resultType "complete"
                          :ttlMs 0
                          :cacheScope "private"
                          :_meta server-info-meta}}
                (call s {:id 1 :method "tools/list" :params {:_meta (meta*)}})))
    (testing "non-cacheable results have resultType and serverInfo but no cache fields"
      (is (match? {:result {:content [{:type "text" :text "hi"}]
                            :resultType "complete"
                            :ttlMs m/absent
                            :_meta server-info-meta}}
                  (call-tool s "echo" {:text "hi"}))))))

(deftest cache-by-method-test
  (let [dispatch (server/make-dispatch
                  [] {:cache-by-method {"server/discover" {:ttl-ms 60000 :scope "public"}
                                        "tools/list" {:ttl-ms 5000}
                                        "resources/read" {:ttl-ms 1000 :scope "private"}}})
        s (make-stream-fixture {:dispatch dispatch})
        hints (fn [method params]
                (let [response (call s {:id 1 :method method :params (assoc params :_meta (meta*))})]
                  (select-keys (:result response) [:ttlMs :cacheScope])))]
    (server/add-resource (:session s)
                         (server/resource-spec "test://doc" "doc"
                                               (fn [_ _] {:contents ["doc"] :cacheScope "public"})))
    (server/add-resource (:session s)
                         (server/resource-spec "test://live" "live"
                                               (fn [_ _] (CompletableFuture/completedFuture
                                                          {:contents ["live"] :ttlMs 0 :cacheScope nil}))))
    (server/add-resource (:session s)
                         (server/resource-spec "test://default" "default"
                                               (constantly {:contents ["default"] :ttlMs nil :cacheScope nil})))
    (are [method params expected] (= expected (hints method params))
      "server/discover" {} {:ttlMs 60000 :cacheScope "public"}
      "tools/list" {} {:ttlMs 5000 :cacheScope "private"}
      "resources/list" {} {:ttlMs 0 :cacheScope "private"}
      "resources/read" {:uri "test://doc"} {:ttlMs 1000 :cacheScope "public"}
      "resources/read" {:uri "test://live"} {:ttlMs 0 :cacheScope "private"}
      "resources/read" {:uri "test://default"} {:ttlMs 1000 :cacheScope "private"})))

(deftest resources-list-result-decoration-test
  (let [dispatch (server/make-dispatch [] {:cache-by-method {"resources/list" {:ttl-ms 60000 :scope "public"}}})
        {:keys [session] :as s} (make-stream-fixture {:dispatch dispatch})
        call-list (fn [result async?]
                    (server/set-resources-provider
                     session (listing-provider #(if async? (CompletableFuture/completedFuture result) result) false))
                    (call s {:id 1 :method "resources/list" :params {:_meta (meta*)}}))
        result {:resources [] :nextCursor "next"
                :_meta {:example/trace "listed"}
                :ttlMs 0 :cacheScope "private"}
        input-required (c/input-required nil "state")]
    (doseq [async? [false true]]
      (is (= {:ok {:result (-> result (assoc :resultType "complete") (update :_meta merge server-info-meta))}
              :mrtr {:error {:code -32603 :message "resources/list does not support input-required"}}}
             {:ok (select-keys (call-list result async?) [:result :error])
              :mrtr (select-keys (call-list input-required async?) [:result :error])})))))

(deftest invalid-result-metadata-test
  (doseq [async? [false true]]
    (let [{:keys [session] :as s} (initialized-stream-fixture)
          streams (atom [])
          handler (fn [field metadata]
                    (fn [_ _]
                      (let [in (proxy [ByteArrayInputStream] [(byte-array [1])]
                                 (close [] (swap! streams conj (.available this))))
                            item (if (= field :contents) {:blob in} (c/image-content in "image/png"))
                            result {field [item] :_meta metadata}]
                        (if async? (CompletableFuture/completedFuture result) result))))]
      (server/add-tool session (server/tool "t" (server/obj-schema nil {} []) (handler :content "bad")))
      (server/add-prompt session (server/prompt "p" (handler :messages false)))
      (server/add-resource session (server/resource-spec "test://r" "r" (handler :contents [])))
      (doseq [metadata [{} (meta*)]
              [method params] [["tools/call" {:name "t"}]
                               ["prompts/get" {:name "p"}]
                               ["resources/read" {:uri "test://r"}]]]
        (testing (str [method metadata async?])
          (reset! streams [])
          (is (= [{:jsonrpc "2.0" :id 2 :error {:code -32603 :message "Internal server error"}} [1]]
                 [(call s {:id 2 :method method :params (assoc params :_meta metadata)}) @streams])))))))

(deftest invalid-resource-read-cache-hints-test
  (let [{:keys [session] :as s} (make-stream-fixture)
        uri "test://doc"]
    (doseq [async? [false true]
            hints [{:ttlMs -1} {:ttlMs 1.5} {:cacheScope "shared"}]]
      (let [remaining-at-close (atom nil)
            in (proxy [ByteArrayInputStream] [(byte-array [1])]
                 (close [] (reset! remaining-at-close (.available this))))
            result (assoc hints :contents [{:blob in}])
            response (if async? (CompletableFuture/completedFuture result) result)]
        (server/add-resource session (server/resource-spec uri "doc" (constantly response)))
        (is (= [{:code -32603 :message "Internal server error"} 1]
               [(:error (call s {:id 1 :method "resources/read" :params {:uri uri :_meta (meta*)}}))
                @remaining-at-close]))))))

(deftest invalid-resource-list-page-test
  (let [{:keys [session] :as s} (initialized-stream-fixture)
        error {:code -32603 :message "Resource listing provider returned an invalid result"}]
    (doseq [async? [false true]
            page [{:resources [] :_meta "bad"} {:resources [] :ttlMs -1}]]
      (server/set-resources-provider
       session (listing-provider #(if async? (CompletableFuture/completedFuture page) page) false))
      (is (= [{:error error} {:error error}]
             (mapv #(select-keys (call s %) [:error :result])
                   [{:id 2 :method "resources/list"}
                    {:id 3 :method "resources/list" :params {:_meta (meta*)}}]))))))

(deftest legacy-resource-cache-fields-test
  (doseq [async? [false true]]
    (let [s (make-stream-fixture)
          respond #(if async? (CompletableFuture/completedFuture %) %)
          provider (reify
                     resources/Resources
                     (read-resource [_ _ _] (respond {:contents ["doc"] :ttlMs 100 :cacheScope "public"
                                                      :_meta {:trace "read"}}))
                     resources/ResourceListing
                     (list-resources [_ _ _] (respond {:resources [] :ttlMs 0 :cacheScope "private"
                                                       :nextCursor "next" :_meta {:trace "list"}}))
                     (supports-list-changed? [_] false))]
      (server/set-resources-provider (:session s) provider)
      (call s {:id 1 :method "initialize"
               :params {:protocolVersion "2025-11-25" :capabilities {}
                        :clientInfo {:name "legacy" :version "1"}}})
      (call s {:method "notifications/initialized"})
      (is (= [{:resources [] :nextCursor "next" :_meta {:trace "list"}}
              {:contents [{:uri "test://doc" :text "doc" :mimeType "text/plain"}] :_meta {:trace "read"}}]
             (mapv #(-> (call s %) :result)
                   [{:id 2 :method "resources/list"}
                    {:id 3 :method "resources/read" :params {:uri "test://doc"}}]))))))

(deftest mrtr-modern-test
  (let [s (make-stream-fixture)]
    (testing "round 1: input required"
      (is (match? {:result {:resultType "input_required"
                            :inputRequests {:name {:method "elicitation/create"
                                                   :params {:mode "form" :message "Name?"}}}
                            :requestState "state-1"
                            :_meta server-info-meta}}
                  (call-tool s "ask" {} (meta* {:elicitation {}})))))
    (testing "round 2: retry with input responses completes"
      (is (match? {:result {:resultType "complete" :content [{:text "hello Bob state-1"}]}}
                  (call-tool s "ask" {} (meta* {:elicitation {}})
                             {:inputResponses {:name {:action "accept" :content {:name "Bob"}}}
                              :requestState "state-1"}))))
    (testing "elicitation mode capability negotiation"
      (are [caps allowed?]
           (= allowed? (= "input_required" (get-in (call-tool s "ask" {} (meta* caps)) [:result :resultType])))
        {:elicitation {}} true
        {:elicitation {:form {}}} true
        {:elicitation {:form {} :url {}}} true
        {:elicitation {:url {}}} false
        {} false)
      (are [caps] (match? {:error {:code -32021 :data {:requiredCapabilities {:elicitation {:form {}}}}}}
                          (call-tool s "ask" {} (meta* caps)))
        {}
        {:elicitation {:url {}}}))))

(deftest extension-input-request-method-test
  (let [s (make-stream-fixture)
        custom (assoc (c/elicitation-input "Pick one" {}) :method "vendor/form" :vendor/optional false)]
    (server/add-tool (:session s)
                     (server/tool "extension" (server/obj-schema nil {} [])
                                  (fn [_ {:keys [mixed method]}]
                                    (let [inputs (cond-> {"input" custom}
                                                   method (assoc-in ["input" :method] method)
                                                   mixed (assoc "other" (c/elicitation-input "Name?" {})))]
                                      (assoc (c/input-required inputs) :vendor/display "dialog" :_meta {:vendor/id 42})))))
    (is (= {:inputRequests {:input (into {} custom)}
            :vendor/display "dialog" :resultType "input_required" :_meta (assoc server-info-meta :vendor/id 42)}
           (:result (call-tool s "extension" {}))))
    (is (= -32603 (get-in (call-tool s "extension" {:method " "}) [:error :code])))
    (is (match? {:error {:code -32021 :data {:requiredCapabilities {:elicitation {:form {}}}}}}
                (call-tool s "extension" {:mixed true})))))

(deftest input-required-validation-test
  (are [req] (= (c/internal-error "Invalid input request")
                (input-required/input-required->result {} (c/input-required {"x" req})))
    42
    (list :method "vendor/x")
    (list {:method "vendor/x"})
    (list :method "vendor/x" :extra)
    {:method "vendor/x" :params []}
    {:method "vendor/x" :params false})
  (are [k value] (= (c/internal-error "InputRequired result :_meta must be a map")
                    (input-required/input-required->result {} (assoc (c/input-required nil "state") k value)))
    :_meta "bad"
    :_meta false
    "_meta" [])
  (testing "URL mode requires explicit URL support, including when written as a keyword"
    (doseq [params [{"mode" "url" "url" "https://example.com"}
                    {:mode :url :url "https://example.com"}
                    (sorted-map "mode" :url "url" "https://example.com")
                    {:mode 'url :url "https://example.com"}]]
      (let [req {:method "elicitation/create" :params params}
            result (c/input-required {"x" req})
            missing (c/missing-client-capability {:elicitation {:url {}}})]
        (are [caps expected] (= expected (input-required/input-required->result caps result))
          {:elicitation {}} missing
          {:elicitation {:form {}}} missing
          {:elicitation {:url {}}} {:resultType "input_required" :inputRequests {"x" req}})))))

(deftest sampling-input-capabilities-test
  (let [sample (fn [params] {:method "sampling/createMessage" :params params})
        basic (sample {:messages [{:role "user" :content [(c/text-content "Hello")]}]})
        tools (sample {:tools []})
        missing (c/missing-client-capability {:sampling {:tools {}}})
        check (fn [caps requests]
                (input-required/input-required->result caps (c/input-required requests)))]
    (are [requests] (= missing (check {:sampling {}} requests))
      {"s" tools}
      {"s" (sample {"toolChoice" {:mode "auto"}})}
      {"s" (sample {"messages" [{"role" "assistant" "content" [{"type" "tool_use"}]}]})}
      {"s" (sample {:messages [{:role "user" :content {:type "tool_result"}}]})})
    (is (= missing (check {:sampling {:tools true}} {"s" tools})))
    (testing "raw MRTR histories check both capability and balance for Java arrays and lists"
      (doseq [array [vec #(java.util.ArrayList. %) object-array]]
        (let [call {"type" "tool_use" "name" "lookup" "input" {} "id" "a"}
              result {"type" "tool_result" "toolUseId" "a" "content" []}
              assistant {"role" "assistant" "content" (array [call])}
              user {"role" "user" "content" (array [result])}
              request #(hash-map "s" (sample {"messages" (array %)}))
              balanced (request [assistant user])
              caps {:sampling {:tools {}}}]
          (is (= [missing -32603 {:resultType "input_required" :inputRequests balanced}]
                 [(check {:sampling {}} balanced)
                  (:code (check caps (request [assistant])))
                  (check caps balanced)])))))
    (testing "a basic request cannot overwrite the more specific missing capability"
      (is (= missing (check {} (array-map "a" tools "b" basic)))))
    (are [caps req] (= {:resultType "input_required" :inputRequests {"s" req}}
                       (check caps {"s" req}))
      {:sampling {}} basic
      {"sampling" {"tools" {}}} tools)))

(deftest raw-sampling-wire-forms-test
  (let [request (fn [messages]
                  {"s" {:method "sampling/createMessage"
                        :params (sorted-map "messages" messages "maxTokens" 10)}})
        check (fn [sampling messages]
                (input-required/input-required->result {:sampling sampling}
                                                       (c/input-required (request messages))))
        tools {:tools {}}
        call {:type "tool_use" :name "lookup" :input {} :id "a"}
        result {:type "tool_result" :toolUseId "a" :content []}
        java-map #(java.util.HashMap. (update-keys % name))]
    (doseq [[message block] [[identity #(update % :type keyword)]
                             [identity java-map]
                             [java-map java-map]
                             [#(into (sorted-map) %) #(into (sorted-map) %)]]]
      (let [assistant (message {:role "assistant" :content (block call)})
            user (message {:role "user" :content [(block result)]})
            balanced [assistant user]]
        (is (= [(c/missing-client-capability {:sampling tools}) -32603 -32603
                {:resultType "input_required" :inputRequests (request balanced)}]
               [(check {} balanced)
                (:code (check tools [assistant]))
                (:code (check tools [user]))
                (check tools balanced)]))))
    (are [content] (= -32603 (:code (check tools [{:role "user" :content content}])))
      {:type :resource}
      [{"type" "resource_link"}]
      {:type ""}
      {:type "   "}
      (sorted-map "type" " ")
      {:type (keyword "")}
      #{call})
    (testing "a matching result does not make a missing tool name valid"
      (is (= -32603 (:code (check tools [{:role :assistant :content (dissoc call :name)}
                                         {:role :user :content result}])))))))

(deftest sampling-history-exception-test
  (let [{:keys [session] :as s} (make-stream-fixture)
        caps (meta* {:sampling {:tools {}}})
        sample (fn [expose?]
                 (server/configure! session {:expose-error-messages? expose?})
                 (:error (call-tool s "history" {} caps)))]
    (server/add-tool session
                     (server/tool "history" {}
                                  (fn [_ _]
                                    ;; :tools determines the capability before normalization realizes the history.
                                    (c/input-required
                                     {"q" {:method "sampling/createMessage"
                                           :params {:tools [] :maxTokens 10
                                                    :messages (lazy-seq (throw (ex-info "History unavailable" {})))}}}))))
    (are [expose? message] (= {:code -32603 :message message} (sample expose?))
      false "Internal server error"
      true "History unavailable")))

(deftest raw-sampling-shorthands-test
  (let [sample (fn [params] {"s" {:method "sampling/createMessage" :params params}})
        check (fn [sampling params]
                (input-required/input-required->result {:sampling sampling} (c/input-required (sample params))))
        text (c/text-content "hi")
        card {:type "vendor/card" :content [42 false] :other {:type "tool_use"}}
        call {:type "tool_use" :name "lookup" :input {} :id "a"}
        result {:type "tool_result" :toolUseId "a" :content "hi"}
        history {:messages [{:role :assistant :content call} {:role :user :content result}]}]
    (are [cap params expected] (= {:resultType "input_required" :inputRequests (sample expected)}
                                  (check cap params))
      {} {:messages ["hi" {:role :user :content "hi"}] :maxTokens 5}
      {:messages [(c/message :user text) (c/message :user text)] :maxTokens 5}

      {} {"messages" [42 {"role" "assistant" "content" ["hi" false card] :extra true}]}
      {"messages" [(c/message :user "42") {"role" "assistant" "content" [text (c/text-content "false") card] :extra true}]}

      {:tools {}} history
      {:messages [{:role "assistant" :content call}
                  {:role "user" :content (assoc result :content [text])}]})
    (testing "the same tool history works through both sampling entry points"
      (let [params (assoc-in history [:messages 1 :content :content] [42 false card])
            expected {:messages [{:role "assistant" :content call}
                                 {:role "user" :content (assoc result :content [(c/text-content "42")
                                                                                (c/text-content "false") card])}]}]
        (is (= expected
               (:params (legacy/sampling-input params))
               (get-in (check {:tools {}} params) [:inputRequests "s" :params])))))
    (is (= (c/missing-client-capability {:sampling {:tools {}}}) (check {} history)))))

(deftest input-required-wire-fields-test
  (let [req (assoc (c/elicitation-input "Pick one" {}) :method "vendor/pick" :params nil
                   "method" "other" "params" {:wrong true})
        result (assoc (c/input-required {"x" req} "state")
                      "resultType" "complete" "inputRequests" {} "requestState" "other" :_meta nil)]
    (is (= {:resultType "input_required" :inputRequests {"x" {:method "vendor/pick"}} :requestState "state"}
           (input-required/->wire result)))))

(deftest resource-read-modern-mrtr-test
  (let [{:keys [session] :as s} (make-stream-fixture)
        resolved (atom nil)]
    (server/set-resources-provider session
                                   (reify resources/Resources
                                     (read-resource [_ request _uri]
                                       (reset! resolved request)
                                       (CompletableFuture/completedFuture (c/input-required nil "state")))))
    (let [response (call s {:id 1 :method "resources/read"
                            :params {:_meta (meta*) :uri "test://resource"}})]
      (is (= {:modern? true :result-type "input_required" :state "state"}
             {:modern? (not (legacy/legacy-exchange? @resolved))
              :result-type (get-in response [:result :resultType])
              :state (get-in response [:result :requestState])})))))

(deftest mrtr-sampling-and-roots-wire-test
  (let [s (make-stream-fixture)]
    (server/add-tool (:session s)
                     (server/tool "multi" (server/obj-schema nil {} [])
                                  (fn [_ _]
                                    (c/input-required
                                     {"s" (legacy/sampling-input (legacy/sampling-request [(c/message :user (c/text-content "Q?"))]
                                                                                          nil "sys" 10))
                                      "r" (legacy/roots-input)
                                      "u" (c/elicitation-url-input "Log in" "https://example.com")}))
                                  :description "d"))
    (is (match? {:result {:resultType "input_required"
                          :inputRequests {:s {:method "sampling/createMessage"
                                              :params {:messages [{:role "user" :content {:type "text" :text "Q?"}}]
                                                       :systemPrompt "sys"
                                                       :maxTokens 10}}
                                          :r {:method "roots/list" :params m/absent}
                                          :u {:method "elicitation/create"
                                              :params {:mode "url" :url "https://example.com"}}}
                          :requestState m/absent}}
                (call-tool s "multi" {} (meta* {:sampling {} :roots {} :elicitation {:url {}}}))))
    (is (match? {:error {:code -32021 :data {:requiredCapabilities {:sampling {} :elicitation {:url {}}}}}}
                (call-tool s "multi" {} (meta* {:roots {} :elicitation {}}))))))

(deftest per-request-logging-and-progress-test
  (testing "no log notifications without logLevel; progress only with progressToken"
    (let [{:keys [sent] :as s} (make-stream-fixture)]
      (call-tool s "echo" {:text "x"})
      (is (= [] @sent))))
  (testing "logLevel threshold and progress token"
    (let [{:keys [sent] :as s} (make-stream-fixture)]
      (call-tool s "echo" {:text "x"} (meta* {} {"io.modelcontextprotocol/logLevel" "info" :progressToken "tok"}))
      (is (match? [{:method "notifications/message" :params {:level "info" :logger "echo" :data {:message "debugging"}}}
                   {:method "notifications/progress" :params {:progress 1 :total 2 :progressToken "tok"}}]
                  @sent))))
  (testing "client log level cannot override the server's minimum or enable logging"
    (are [server-level forwarded-levels] (= forwarded-levels
                                            (let [{:keys [session sent] :as s} (make-stream-fixture)]
                                              (swap! (:definition session) assoc-in [:server-info :logging] server-level)
                                              (call-tool s "echo" {:text "x"} (meta* {} {"io.modelcontextprotocol/logLevel" "debug"}))
                                              (mapv #(get-in % [:params :level]) @sent)))
      :info ["info"]
      nil [])))

(deftest modern-request-test
  (let [s (make-stream-fixture)
        captured (promise)]
    (server/add-tool (:session s)
                     (server/tool "probe" (server/obj-schema nil {} [])
                                  (fn [ex _]
                                    (deliver captured
                                             {:legacy? (legacy/legacy-exchange? ex)
                                              :server (some? (:handlers @(c/server ex)))
                                              :client (c/client-spec ex)})
                                    "ok")
                                  :description "d"))
    (call-tool s "probe" {} (meta* {:sampling {}} {"io.modelcontextprotocol/clientInfo" {:name "c" :version "1"}}))
    (is (match? {:legacy? false
                 :server true
                 :client {:protocolVersion version
                          :capabilities {:sampling {}}
                          :clientInfo {:name "c" :version "1"}}}
                @captured))))

(deftest resource-not-found-code-test
  (let [s (make-stream-fixture)]
    (server/add-resource (:session s) (server/resource-spec "file:///other" "other" (constantly "x")))
    (is (match? {:error {:code -32602 :data {:uri "file:///nope"}}}
                (call s {:id 1 :method "resources/read" :params {:_meta (meta*) :uri "file:///nope"}})))))

(deftest subscriptions-listen-test
  (let [{:keys [session sent tracker] :as s} (make-stream-fixture)
        _ (server/add-resource session (server/resource-spec "file:///a" "a" (constantly "x")))
        fut (streams/process (:conn s) (json/write-json-str
                                        {:jsonrpc "2.0" :id 7 :method "subscriptions/listen"
                                         :params {:_meta (meta*)
                                                  :notifications {:toolsListChanged true
                                                                  :resourceSubscriptions ["file:///a"]
                                                                  :unknownThing true}}})
                             tracker)
        outcome (cancel/cancelled-future (get (cancel/in-flight tracker) 7))]
    (server/add-prompt session (server/prompt "p" (fn [_ _] "x") :description "d"))
    (server/add-tool session (server/tool "t" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
    (server/notify-resource-changed session "file:///a")
    (server/notify-resource-changed session "file:///b")
    ;; The modern subscription remains cancellable during the legacy handshake.
    (call s {:id 8 :method "initialize"
             :params {:protocolVersion "2025-11-25" :capabilities {}
                      :clientInfo {:name "legacy" :version "1"}}})
    (call s {:method "notifications/cancelled" :params {:requestId 7}})
    (server/remove-tool session "t")
    (is (= {:result nil :cancellation "Client cancelled" :in-flight {}}
           {:result (deref fut 1000 ::pending)
            :cancellation (.getNow ^CompletableFuture outcome ::pending)
            :in-flight (cancel/in-flight tracker)}))
    (is (= [{:jsonrpc "2.0" :method "notifications/subscriptions/acknowledged"
             :params {:notifications {:toolsListChanged true :resourceSubscriptions ["file:///a"]}
                      :_meta {(keyword "io.modelcontextprotocol" "subscriptionId") 7}}}
            {:jsonrpc "2.0" :method "notifications/tools/list_changed"
             :params {:_meta {(keyword "io.modelcontextprotocol" "subscriptionId") 7}}}
            {:jsonrpc "2.0" :method "notifications/resources/updated"
             :params {:uri "file:///a" :_meta {(keyword "io.modelcontextprotocol" "subscriptionId") 7}}}]
           @sent))))

(deftest cancel-after-disabling-legacy-on-stdio-test
  (let [cancel-target (atom nil)
        middleware (fn [handler]
                     (fn [request params]
                       (when (= "notifications/cancelled" (:method request))
                         (reset! cancel-target (or (:session request) (:server request))))
                       (handler request params)))
        {:keys [session conn tracker] :as s} (make-stream-fixture {:dispatch (server/make-dispatch [middleware])})
        listeners #(count (subscriptions/listeners (:subscriptions session)))]
    (try
      (call s {:id 1 :method "initialize"
               :params {:protocolVersion "2025-11-25" :capabilities {}
                        :clientInfo {:name "legacy" :version "1"}}})
      (call s {:method "notifications/initialized"})
      (server/configure! session {:supported-versions [version]})
      (streams/process conn (json/write-json-str
                             {:jsonrpc "2.0" :id 7 :method "subscriptions/listen"
                              :params {:_meta (meta*) :notifications {:toolsListChanged true}}})
                       tracker)
      (is (= [1 #{7}] [(listeners) (set (keys (cancel/in-flight tracker)))]))
      (call s {:method "notifications/cancelled" :params {:requestId 7}})
      (is (= {:modern? true :listeners 0 :in-flight {}}
             {:modern? (identical? session @cancel-target)
              :listeners (listeners)
              :in-flight (cancel/in-flight tracker)}))
      (finally (streams/close-connection! conn)))))

(defn- legacy-methods [server]
  (let [methods (atom [])
        client {:conn (streams/connection server #(swap! methods conj (:method (json/read-json % :key-fn keyword))) {})}]
    (call client {:id 1 :method "initialize"
                  :params {:protocolVersion "2025-11-25" :capabilities {}
                           :clientInfo {:name "legacy" :version "1"}}})
    (call client {:method "notifications/initialized"})
    methods))

(deftest list-change-bus-delivery-test
  (let [{:keys [session conn sent]} (make-stream-fixture {:auto-notify-list-changes? false})
        legacy (legacy-methods session)
        events #(vector (mapv :method @sent) @legacy)
        changed ["notifications/tools/list_changed"]]
    (streams/process conn (json/write-json-str
                           {:jsonrpc "2.0" :id 7 :method "subscriptions/listen"
                            :params {:_meta (meta*) :notifications {:toolsListChanged true}}}))
    (try
      (reset! sent [])
      (server/remove-tool session "echo")
      (is (= [[] []] (events)))
      (server/notify-list-changed session :tools)
      (is (= [changed changed] (events)))
      (finally
        (server/stop-subscriptions session)))))

(deftest resource-provider-list-changes-test
  (let [{:keys [session conn sent]} (make-stream-fixture)
        provider (listing-provider (constantly {:resources []}) true)
        replacement (listing-provider (constantly {:resources []}) true)
        silent (listing-provider (constantly {:resources []}) false)
        read-only (reify resources/Resources (read-resource [_ _ _] nil))
        _ (server/set-resources-provider session provider)
        legacy (legacy-methods session)
        changed ["notifications/resources/list_changed"]
        events (fn [old new]
                 (server/set-resources-provider session old)
                 (reset! sent [])
                 (reset! legacy [])
                 (server/set-resources-provider session new)
                 [(mapv :method @sent) @legacy])]
    (streams/process conn (json/write-json-str
                           {:jsonrpc "2.0" :id 7 :method "subscriptions/listen"
                            :params {:_meta (meta*) :notifications {:resourcesListChanged true}}}))
    (try
      (are [old new expected] (= [expected expected] (events old new))
        nil provider changed
        provider provider []
        provider replacement changed
        provider nil changed
        provider silent changed
        silent provider changed
        silent read-only changed
        read-only nil changed)
      (finally
        (server/stop-subscriptions session)))))

(deftest subscriptions-accepted-filter-test
  (let [all {"toolsListChanged" true "promptsListChanged" true "resourcesListChanged" true
             "resourceSubscriptions" ["file:///a"]}]
    (are [capabilities requested acknowledged]
         (= acknowledged (#'subscriptions/accepted-filter requested capabilities))
      ;; nothing advertised: nothing acknowledged
      {} all {}
      ;; everything advertised
      {:tools {:listChanged true} :prompts {:listChanged true}
       :resources {:listChanged true :subscribe true}}
      all all
      ;; provider without subscriptions / list changed
      {:resources {:listChanged false :subscribe false}} all {}
      {:resources {:listChanged true :subscribe false}} all {"resourcesListChanged" true}
      ;; only what was requested, keyword keys accepted
      {:tools {:listChanged true} :resources {:subscribe true}}
      {:toolsListChanged true :promptsListChanged true}
      {"toolsListChanged" true}
      ;; duplicate URIs are acknowledged once in request order
      {:resources {:subscribe true}}
      {"resourceSubscriptions" ["file:///b" "file:///a" "file:///b"]}
      {"resourceSubscriptions" ["file:///b" "file:///a"]}
      ;; Client inputs are validated before filtering; filtering itself only selects supported values.
      {:tools {:listChanged true} :resources {:subscribe true}}
      {"toolsListChanged" "yes" "resourceSubscriptions" ["ok" 1]}
      {}
      {} nil {})))

(deftest discover-capabilities-follow-handlers-test
  (let [{:keys [session] :as s} (make-stream-fixture)
        caps #(get-in (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}}) [:result :capabilities])]
    (server/add-prompt session (server/prompt "p" (fn [_ _] "x") :description "d"))
    (server/set-resources-provider session (listing-provider (constantly {:resources []}) true))
    (server/add-completion session (server/completion :prompt "p" (fn [_ _] nil)))
    (let [with-all (caps)]
      (server/remove-completion session :prompt "p")
      (is (= {:with-all {:logging {} :completions {}
                         :tools {:listChanged true}
                         :prompts {:listChanged true}
                         :resources {:listChanged true :subscribe false}}
              :after-remove {:logging {}
                             :tools {:listChanged true}
                             :prompts {:listChanged true}
                             :resources {:listChanged true :subscribe false}}}
             {:with-all with-all :after-remove (caps)})))))

(deftest discover-capabilities-values-test
  (testing "an empty completions map does not advertise completions"
    (is (= {} (discover/->capabilities {} {:completions {}}))))
  (testing "resource capability flags are booleans"
    (is (= {:resources {:subscribe false :listChanged false}}
           (discover/->capabilities {} {:resources-provider
                                        (reify
                                          resources/Resources
                                          (read-resource [_ _ _] nil)
                                          resources/ResourceListing
                                          (list-resources [_ _ _] {:resources []})
                                          (supports-list-changed? [_] nil)
                                          resources/ResourceSubscriptions
                                          (supports-subscriptions? [_] nil)
                                          (filter-subscriptions [_ _ uris] uris))}))))
  (testing "resource templates advertise :resources even without a resource provider"
    (is (= {:legacy {:resources {:subscribe false :listChanged true}}
            :modern {:resources {:subscribe false :listChanged true}}
            :modern-no-subs {:resources {}}}
           (let [handlers {:resource-templates {"t" {:name "t" :uriTemplate "file:///{x}"}}}]
             {:legacy (discover/->capabilities {} handlers false true)
              :modern (discover/->capabilities {} handlers true true)
              :modern-no-subs (discover/->capabilities {} handlers true false)}))))
  (testing ":subscriptions? false omits listChanged and subscribe on modern discover, not legacy initialize"
    (let [s (make-stream-fixture {:subscriptions? false})
          session (:session s)]
      (server/add-prompt session (server/prompt "p" (fn [_ _] "x") :description "d"))
      (server/add-resource session (server/resource-spec "file:///r" "r" (constantly "x")))
      (is (= {:modern {:logging {} :tools {} :prompts {} :resources {}}
              :legacy {:logging {}
                       :tools {:listChanged true}
                       :prompts {:listChanged true}
                       :resources {:subscribe true :listChanged true}}}
             {:modern (get-in (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}})
                              [:result :capabilities])
              :legacy (get-in (call s {:id 2 :method "initialize"
                                       :params {:protocolVersion "2025-11-25"
                                                :capabilities {}
                                                :clientInfo {:name "c" :version "1"}}})
                              [:result :capabilities])})))))

(deftest subscriptions-graceful-close-test
  (let [{:keys [session conn]} (make-stream-fixture)
        fut (streams/process conn (json/write-json-str
                                   {:jsonrpc "2.0" :id 8 :method "subscriptions/listen"
                                    :params {:_meta (meta*) :notifications {}}}))]
    (server/stop-subscriptions session)
    (is (match? {:id 8 :result {:resultType "complete"
                                :_meta {"io.modelcontextprotocol/subscriptionId" 8}}}
                (.get ^CompletableFuture fut)))))

(deftest custom-methods-test
  (testing "raw JSON-RPC responses pass through with the incoming request ID"
    (doseq [response [{:jsonrpc "2.0" :id 42 :result {:hi "me"}}
                      {:jsonrpc "2.0" :error {:code -32602 :message "Invalid params"}}]]
      (let [dispatch (server/assoc-method (server/make-dispatch) "x/raw" (constantly response))
            session (test-in/test-server {:dispatch dispatch})]
        (is (= (assoc response :id 1)
               (call {:session session} {:id 1 :method "x/raw" :params {:_meta (meta*)}}))))))
  (testing "assoc-method adds to both tables with era middleware"
    (let [dispatch (server/assoc-method (server/make-dispatch) "x/hello" (fn [_ params] {:hi (:who params)}))
          session (server/create-server {:server-info (server/server-info "S" "1")
                                         :serde (charred/serde {})
                                         :dispatch dispatch})]
      (is (match? {:result {:hi "me" :resultType "complete"}}
                  (call {:session session} {:id 1 :method "x/hello" :params {:_meta (meta*) :who "me"}})))
      (testing "legacy table requires initialization"
        (is (match? {:error {:code -32602 :message "Session not initialized."}}
                    (call {:session session} {:id 2 :method "x/hello" :params {:who "me"}}))))))
  (testing "plain map dispatch is the legacy table, modern gets the default table"
    (let [session (server/create-server {:server-info (server/server-info "S" "1")
                                         :serde (charred/serde {})
                                         :dispatch {"custom" (fn [_ _] {:custom true})}})]
      (testing "legacy entries require initialization"
        (is (match? {:error {:code -32602 :message "Session not initialized."}}
                    (call {:session session} {:id 1 :method "custom"}))))
      (let [conn (streams/connection session)]
        (swap! conn assoc ::mcp/initialized? true)
        (is (match? {:result {:custom true}} (call {:conn conn} {:id 2 :method "custom"}))))
      (is (match? {:result {:supportedVersions vector?}}
                  (call {:session session} {:id 3 :method "server/discover" :params {:_meta (meta*)}}))))))

(deftest x-mcp-header-annotation-validation-test
  (let [tool (fn [props] (server/tool "t" {:type "object" :properties props} (fn [_ _] nil) :description "d"))
        add! #(server/add-tool (test-in/test-server) (tool %))]
    (testing "valid annotations"
      (is (some? (add! {:region {:type "string" :x-mcp-header "Region"}
                        :nullable {:type ["string" "null"] :x-mcp-header "Nullable"}
                        :nested {:type "object" :properties {:n {:type "integer" :x-mcp-header "N"}}}}))))
    (are [props] (thrown? clojure.lang.ExceptionInfo (add! props))
      {:a {:type "string" :x-mcp-header ""}}
      {:a {:type "string" :x-mcp-header "Bad Header"}}
      {:a {:type "number" :x-mcp-header "A"}}
      {:a {:type ["string" "integer"] :x-mcp-header "A"}}
      {:a {:type ["number" "null"] :x-mcp-header "A"}}
      {:a {:type "string" :x-mcp-header "Dup"} :b {:type "string" :x-mcp-header "dup"}}
      {:a {:type "array" :items {:type "string" :x-mcp-header "A"}}})))

(deftest mcp-header-test
  (testing "annotates string, integer, boolean and nullable schemas"
    (are [schema] (= (assoc schema :x-mcp-header "H") (server/mcp-header schema "H"))
      (server/str-schema "s" nil)
      (server/int-schema "i")
      (server/bool-schema "b")
      {:type ["integer" "null"]}
      (sorted-map :type "boolean"))
    (are [schema] (= (assoc schema "x-mcp-header" "H") (server/mcp-header schema "H"))
      {"type" "boolean"}
      (sorted-map "type" "boolean")))
  (testing "replaces an existing annotation without leaving duplicate keys"
    (are [schema expected] (= expected (server/mcp-header schema "H"))
      {:type "string" :x-mcp-header "Old"}
      {:type "string" :x-mcp-header "H"}

      {"type" "string" "x-mcp-header" "Old"}
      {"type" "string" "x-mcp-header" "H"}

      {"type" "string" "x-mcp-header" "Old" :x-mcp-header "Other"}
      {"type" "string" "x-mcp-header" "H"}))
  (testing "rejects other types and invalid names"
    (are [schema header-name errors]
         (= errors (:errors (ex-data (try (server/mcp-header schema header-name) (catch Exception e e)))))
      (server/num-schema "n") "H"
      ["x-mcp-header may only be applied to string, integer or boolean properties (optionally nullable)"]

      (server/arr-schema "a" (server/str-schema "s" nil)) "H"
      ["x-mcp-header may only be applied to string, integer or boolean properties (optionally nullable)"]

      (server/str-schema "s" nil) "Bad Header"
      ["x-mcp-header values must be non-empty HTTP field-name tokens"]

      {:type ["string" "integer"]} ""
      ["x-mcp-header values must be non-empty HTTP field-name tokens"
       "x-mcp-header may only be applied to string, integer or boolean properties (optionally nullable)"])))

(deftest legacy-input-required-test
  (testing "a legacy handler returning input-required (sync or async) gets an internal error"
    (let [{:keys [server stdout stdin] :as srv} (test-in/create-server)]
      (server/add-tool server (server/tool "ask" (server/obj-schema nil {} [])
                                           (fn [_ _] (c/input-required nil "s")) :description "d"))
      (server/add-tool server (server/tool "ask-async" (server/obj-schema nil {} [])
                                           (fn [_ _] (CompletableFuture/completedFuture (c/input-required nil "s"))) :description "d"))
      (test-in/initialize srv)
      (are [tool id] (match? {"id" id "error" {"code" -32603 "message" #"only supported under MCP 2026-07-28"}}
                             (do (test-in/print-req stdin "tools/call" {:name tool :arguments {}} id)
                                 (json/read-json (.readLine stdout))))
        "ask" 98
        "ask-async" 99)
      (.close stdin))))

(deftest invoke-request-constructor-test
  (let [context (test-in/test-server)
        params {:_meta {"permission" "write"}}
        transport {:permissions #{:write}}
        input (c/input-required nil "state")]
    (doseq [async? [false true]]
      (let [result (common/invoke {:server context :transport-meta transport} params
                                  (fn [request value]
                                    (is (= {:server? true :permissions #{:write} :meta {"permission" "write"}}
                                           {:server? (identical? context (c/server request))
                                            :permissions (:permissions (c/transport-meta request))
                                            :meta (c/request-meta request)}))
                                    (if async? (CompletableFuture/completedFuture value) value))
                                  input)]
        (is (identical? input (if async? @result result)))))))

(deftest warn-deprecated-test
  (let [feature (keyword (gensym "test-feature-"))
        logged (atom [])]
    (binding [log/*logger-factory* (impl/jul-factory)]
      (with-redefs [log/log* (fn [_ level _ msg] (swap! logged conj [level msg]))]
        (dotimes [_ 2]
          (c/warn-deprecated feature "feature is deprecated"))))
    (is (= [[:warn "feature is deprecated"]] @logged))))

(deftest request-params-accessors-test
  (let [session (server/create-server {:server-info (server/server-info "S" "1")
                                       :serde (charred/serde {})})
        params {:name "t" :arguments {:a 1} :_meta {"x/y" 1 :progressToken "tok" :com.example/nested {:a 1}}
                :inputResponses {:k {:action "accept"}} :requestState "st"}]
    (testing "untracked request returns nil for cancelled-future"
      (let [dispatch-request {:server session :transport-meta {:ring :req ::mcp/request-id 5}
                              ::mcp/cancel-request (fn [_ _])}
            r (common/exchange dispatch-request params)
            explicit-nil (common/exchange (assoc dispatch-request :lifecycle nil) params)]
        (is (= {:transport-meta {:ring :req ::mcp/request-id 5}
                :_meta {"x/y" 1 "progressToken" "tok" "com.example/nested" {:a 1}}
                :input-responses {:k {:action "accept"}}
                :request-state "st"
                :cancelled-fut nil
                :explicit-nil nil}
               {:transport-meta (c/transport-meta r)
                :_meta (c/request-meta r)
                :input-responses (c/input-responses r)
                :request-state (c/request-state r)
                :cancelled-fut (c/cancelled-future r)
                :explicit-nil (c/cancelled-future explicit-nil)}))))
    (testing "handlers observe cancellation through a copy and transport-meta hides the original"
      (let [cancellation (cancel/lifecycle)
            cancelled (cancel/cancelled-future cancellation)
            dispatch-request {:server session :transport-meta {:ring :req ::mcp/request-id 5}
                              ::mcp/outbound-mailbox :internal-mailbox
                              ::mcp/outbound-batch? true
                              :lifecycle cancellation :signal cancelled}
            r (common/exchange dispatch-request params)
            ^CompletableFuture copy (c/cancelled-future r)
            other (common/exchange dispatch-request params)
            seen (promise)]
        (.thenAccept (c/cancelled-future other) #(deliver seen %))
        (.complete copy "handler value")
        (cancel/cancel! cancellation "client disconnected")
        (is (= {:transport-meta {:ring :req ::mcp/request-id 5}
                :same-copy? true
                :handler-value "handler value"
                :server-value "client disconnected"
                :observed-value "client disconnected"}
               {:transport-meta (c/transport-meta r)
                :same-copy? (identical? copy (c/cancelled-future r))
                :handler-value (.getNow copy ::pending)
                :server-value (.getNow cancelled ::pending)
                :observed-value (deref seen 1000 ::pending)}))))))

(deftest notification-sender-test
  (let [context (atom {:serde (charred/serde {})
                       ::mcp/send-to-client (fn [_] (throw (ex-info "Wrong sender" {})))})
        sent (atom [])
        sender #(swap! sent conj %)
        request (common/exchange {:server context ::mcp/send-to-client sender} {})
        without-channel (common/exchange {:server context ::mcp/send-to-client nil} {})
        notification (ser/serialize (charred/serde {})
                                    {:jsonrpc "2.0" :method "notifications/progress"
                                     :params {:progressToken "t" :progress 1}})]
    ((c/notification-sender request) "notifications/progress" {:progressToken "t" :progress 1})
    (is (= {:sent [notification] :no-channel nil}
           {:sent @sent :no-channel (c/notification-sender without-channel)}))
    (let [failure (ex-info "Send failed" {})
          failing (common/exchange {:server context ::mcp/send-to-client (fn [_] (throw failure))} {})]
      (is (identical? failure
                      (try ((c/notification-sender failing) "notifications/custom" {})
                           (catch Exception e e)))))))

(deftest jsonrpc-error-reexport-test
  (is (= (c/->JSONRPCError -32099 "custom" {:a 1})
         (c/map->JSONRPCError {:code -32099 :message "custom" :data {:a 1}}))))

(deftest legacy-exchange?-test
  (let [session (server/create-server {:server-info (server/server-info "S" "1")
                                       :serde (charred/serde {})})]
    (are [x expected] (= expected (legacy/legacy-exchange? x))
      (common/exchange (request/create (streams/connection session)) nil) true
      (common/exchange (request/create session) {}) false
      {} false
      nil false)))

(deftest era-coexistence-on-stdio-test
  (testing "legacy session and modern requests on the same stdio connection"
    (let [{:keys [stdout stdin] :as srv} (test-in/create-server)]
      (test-in/initialize srv)
      (with-open [out stdout
                  in stdin]
        (are [method params id expected]
             (match? expected
                     (do (test-in/print-req in method params id)
                         (json/read-json (.readLine out))))
          "ping" {} 1 {"id" 1 "result" {}}
          "tools/list" {:_meta (meta*)} 2 {"id" 2 "result" {"resultType" "complete" "tools" []}}
          "tools/list" {} 3 {"id" 3 "result" {"tools" [] "resultType" m/absent}})))))

(deftest modern-shared-server-and-state-test
  (let [{:keys [session] :as s} (make-stream-fixture {:context (atom {:counter 0})})
        servers (atom [])
        states (atom [])]
    (server/add-tool session
                     (server/tool "increment" (server/obj-schema nil {} [])
                                  (fn [request _]
                                    (swap! servers conj (c/server request))
                                    (swap! states conj (c/context request))
                                    (str (:counter (swap! (c/context request) update :counter inc))))
                                  :description "Increment shared state"))
    (let [results (mapv (fn [_] (get-in (call-tool s "increment" {}) [:result :content 0 :text])) [1 2])]
      (is (= {:results ["1" "2"] :state {:counter 2} :same-server? true :same-state? true :request-data {}}
             {:results results
              :state @(server/context session)
              :same-server? (every? #(identical? session %) @servers)
              :same-state? (every? #(identical? (server/context session) %) @states)
              :request-data (select-keys @session [::mcp/client-info ::mcp/client-capabilities
                                                   ::mcp/protocol-version ::mcp/log-level ::mcp/transport])})))))

(deftest request-lazy-caching-and-validated-meta-stripping-test
  (let [session (server/create-server {:server-info (server/server-info "S" "1")
                                       :serde (charred/serde {})})
        dispatch-request {:server session :transport-meta {:ring :req ::mcp/request-id 7} ::mcp/validated-meta {:checked true}
                          ::mcp/validated-tools {"weather" {:handler identity}}}
        params {:_meta {:progressToken "tok"}}
        modern-req (common/exchange dispatch-request params)
        legacy-req (common/exchange (assoc dispatch-request :session (streams/connection session)) params)]
    (are [req] (= {:tm {:ring :req ::mcp/request-id 7}
                   :tm-cached? true
                   :rm {"progressToken" "tok"}
                   :rm-cached? true}
                  {:tm (c/transport-meta req)
                   :tm-cached? (identical? (c/transport-meta req) (c/transport-meta req))
                   :rm (c/request-meta req)
                   :rm-cached? (identical? (c/request-meta req) (c/request-meta req))})
      modern-req
      legacy-req)))

(deftest wire-server-info-cache-invalidation-test
  (let [{:keys [session] :as s} (make-stream-fixture)
        call-list #(get-in (call s {:id % :method "tools/list" :params {:_meta (meta*)}})
                           [:result :_meta (keyword "io.modelcontextprotocol" "serverInfo")])
        initial (call-list 1)
        _ (server/configure! session {:server-info (server/server-info "Updated" "2.0" :title "T2")})
        configured (call-list 2)
        _ (swap! (:definition session) assoc :server-info {:name "Swapped" :version "3.0"})
        swapped (call-list 3)]
    (is (= {:initial {:name "Modern" :version "1.0"}
            :configured {:name "Updated" :version "2.0" :title "T2"}
            :swapped {:name "Swapped" :version "3.0"}}
           {:initial initial
            :configured configured
            :swapped swapped}))))
