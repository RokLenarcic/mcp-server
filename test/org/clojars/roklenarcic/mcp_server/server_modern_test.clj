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
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.util.concurrent CompletableFuture)))

(def version "2026-07-28")

(defn meta*
  ([] (meta* {}))
  ([caps] (meta* caps nil))
  ([caps extra]
   (merge {"io.modelcontextprotocol/protocolVersion" version
           "io.modelcontextprotocol/clientCapabilities" caps
           "io.modelcontextprotocol/clientInfo" {:name "c" :version "1"}}
          extra)))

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

(defn make-session
  ([] (make-session {}))
  ([ctx]
   (let [sent (atom [])
         session (server/create-server
                  (merge {:server-info (server/server-info "Modern" "1.0"
                                                           :instructions "Use it well"
                                                           :logging :debug
                                                           :cache {:ttl-ms 60000 :scope "public"})
                          :serde (charred/serde {})}
                         ctx))]
     (swap! session assoc ::mcp/send-to-client #(swap! sent conj (json/read-json % :key-fn keyword)))
     (server/add-tool session (ask-tool))
     (server/add-tool session (server/tool "echo" (server/obj-schema nil {:text (server/str-schema "t" nil)} [])
                                           (fn [ex {:keys [text]}]
                                             (c/log-msg ex :info "echo" "debugging" nil)
                                             (c/log-msg ex :debug "echo" "verbose" nil)
                                             (c/report-progress ex {:progress 1 :total 2})
                                             text)
                                           :description "Echo"))
     {:session session :sent sent :tracker (cancel/make-tracker)})))

(defn call
  "Processes a request map and returns the parsed response (keyword keys)."
  [{:keys [session tracker]} msg]
  (let [r (streams/process session (json/write-json-str (assoc msg :jsonrpc "2.0")) tracker)
        r (if (instance? CompletableFuture r) (.get ^CompletableFuture r) r)]
    (when r (json/read-json (json/write-json-str r) :key-fn keyword))))

(deftest discover-test
  (let [s (make-session)]
    (is (match? {:id 1
                 :result {:resultType "complete"
                          :supportedVersions ["2026-07-28" "2025-11-25" "2025-06-18"]
                          :capabilities {:tools {:listChanged true} :logging {}}
                          :instructions "Use it well"
                          :ttlMs 60000
                          :cacheScope "public"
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
  (let [s (make-session)]
    (are [_meta expected] (match? {:id 1 :error expected}
                                  (call s {:id 1 :method "tools/list"
                                           :params {:_meta _meta :x 1}}))
      (meta* {} {"io.modelcontextprotocol/protocolVersion" "2099-01-01"})
      {:code -32022 :data {:supported ["2026-07-28" "2025-11-25" "2025-06-18"] :requested "2099-01-01"}}

      ;; legacy version in modern _meta
      (meta* {} {"io.modelcontextprotocol/protocolVersion" "2025-11-25"})
      {:code -32022}

      (dissoc (meta*) "io.modelcontextprotocol/clientCapabilities")
      {:code -32602 :data {:missing ["io.modelcontextprotocol/clientCapabilities"]}}

      (meta* {} {"io.modelcontextprotocol/logLevel" "loud"})
      {:code -32602})))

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
    (let [modern (context #{version})]
      (is (= [-32600 -32600]
             (mapv #(get-in % [:error :code])
                   [(initialize modern older) (call modern {:id 3 :method "ping"})]))))
    (are [versions] (thrown? clojure.lang.ExceptionInfo (context versions))
      [] nil ["2099-01-01"] version)))

(deftest legacy-only-methods-test
  (let [s (make-session)]
    (are [method] (match? {:error {:code -32601}}
                          (call s {:id 1 :method method :params {:_meta (meta*) :uri "x" :level "info"}}))
      "ping"
      "logging/setLevel"
      "resources/subscribe"
      "resources/unsubscribe")))

(deftest initialize-with-modern-version-test
  (is (match? {:error {:code -32600 :data {:supported vector? :requested version}}}
              (call (make-session) {:id 1 :method "initialize"
                                    :params {:protocolVersion version :capabilities {}
                                             :clientInfo {:name "c" :version "1"}}}))))

(deftest result-decoration-test
  (let [s (make-session)]
    (is (match? {:result {:tools [{:name "ask"} {:name "echo"}]
                          :resultType "complete"
                          :ttlMs 60000
                          :cacheScope "public"
                          :_meta server-info-meta}}
                (call s {:id 1 :method "tools/list" :params {:_meta (meta*)}})))
    (testing "non-cacheable results have resultType and serverInfo but no cache fields"
      (is (match? {:result {:content [{:type "text" :text "hi"}]
                            :resultType "complete"
                            :ttlMs m/absent
                            :_meta server-info-meta}}
                  (call s {:id 2 :method "tools/call" :params {:_meta (meta*) :name "echo" :arguments {:text "hi"}}}))))))

(deftest resources-list-result-decoration-test
  (let [{:keys [session] :as s} (make-session)
        call-list (fn [result async?]
                    (server/set-resources-provider session
                                                   (reify
                                                     resources/Resources
                                                     (read-resource [_ _ _] nil)
                                                     resources/ResourceListing
                                                     (list-resources [_ _ _]
                                                       (if async?
                                                         (CompletableFuture/completedFuture result)
                                                         result))
                                                     (supports-list-changed? [_] false)))
                    (call s {:id 1 :method "resources/list" :params {:_meta (meta*)}}))
        result {:resources [] :nextCursor "next"
                :_meta {:example/trace "listed"}
                :ttlMs 0 :cacheScope "private"}
        input-required (c/input-required nil "state")]
    (doseq [async? [false true]]
      (is (= {:result (-> result
                          (assoc :resultType "complete")
                          (update :_meta merge server-info-meta))}
             (select-keys (call-list result async?) [:result :error])))
      (is (= {:error {:code -32603 :message "resources/list does not support input-required"}}
             (select-keys (call-list input-required async?) [:result :error]))))))

(deftest mrtr-modern-test
  (let [s (make-session)]
    (testing "round 1: input required"
      (is (match? {:result {:resultType "input_required"
                            :inputRequests {:name {:method "elicitation/create"
                                                   :params {:mode "form" :message "Name?"}}}
                            :requestState "state-1"
                            :_meta server-info-meta}}
                  (call s {:id 1 :method "tools/call" :params {:_meta (meta* {:elicitation {}}) :name "ask" :arguments {}}}))))
    (testing "round 2: retry with input responses completes"
      (is (match? {:result {:resultType "complete" :content [{:text "hello Bob state-1"}]}}
                  (call s {:id 2 :method "tools/call"
                           :params {:_meta (meta* {:elicitation {}}) :name "ask" :arguments {}
                                    :inputResponses {:name {:action "accept" :content {:name "Bob"}}}
                                    :requestState "state-1"}}))))
    (testing "client without the elicitation capability gets -32021"
      (is (match? {:error {:code -32021 :data {:requiredCapabilities {:elicitation {:form {}}}}}}
                  (call s {:id 3 :method "tools/call" :params {:_meta (meta*) :name "ask" :arguments {}}}))))))

(deftest unknown-input-request-method-test
  (let [s (make-session)]
    (server/add-tool (:session s)
                     (server/tool "unknown-input" (server/obj-schema nil {} [])
                                  (fn [_ _] (c/input-required {"input" (c/->InputRequest "unknown/method" nil)}))
                                  :description "d"))
    (is (match? {:error {:code -32603
                         :data {:method "unknown/method"}}}
                (call s {:id 1 :method "tools/call"
                         :params {:_meta (meta*) :name "unknown-input" :arguments {}}})))))

(deftest elicitation-mode-capabilities-test
  (let [s (make-session)]
    (are [caps allowed?]
         (= allowed? (= "input_required"
                        (get-in (call s {:id 1 :method "tools/call"
                                         :params {:_meta (meta* caps) :name "ask" :arguments {}}})
                                [:result :resultType])))
      {:elicitation {}} true
      {:elicitation {:form {}}} true
      {:elicitation {:form {} :url {}}} true
      {:elicitation {:url {}}} false
      {} false)
    (is (match? {:error {:code -32021 :data {:requiredCapabilities {:elicitation {:form {}}}}}}
                (call s {:id 2 :method "tools/call"
                         :params {:_meta (meta* {:elicitation {:url {}}}) :name "ask" :arguments {}}})))))

(deftest resource-read-modern-mrtr-test
  (let [{:keys [session] :as s} (make-session)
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
  (let [s (make-session)]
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
                (call s {:id 1 :method "tools/call"
                         :params {:_meta (meta* {:sampling {} :roots {} :elicitation {:url {}}}) :name "multi" :arguments {}}})))
    (is (match? {:error {:code -32021 :data {:requiredCapabilities {:sampling {} :elicitation {:url {}}}}}}
                (call s {:id 2 :method "tools/call"
                         :params {:_meta (meta* {:roots {} :elicitation {}}) :name "multi" :arguments {}}})))))

(deftest per-request-logging-and-progress-test
  (testing "no log notifications without logLevel; progress only with progressToken"
    (let [{:keys [sent] :as s} (make-session)]
      (call s {:id 1 :method "tools/call" :params {:_meta (meta*) :name "echo" :arguments {:text "x"}}})
      (is (= [] @sent))))
  (testing "logLevel threshold and progress token"
    (let [{:keys [sent] :as s} (make-session)]
      (call s {:id 1 :method "tools/call"
               :params {:_meta (meta* {} {"io.modelcontextprotocol/logLevel" "info" :progressToken "tok"})
                        :name "echo" :arguments {:text "x"}}})
      (is (match? [{:method "notifications/message" :params {:level "info" :logger "echo" :data {:message "debugging"}}}
                   {:method "notifications/progress" :params {:progress 1 :total 2 :progressToken "tok"}}]
                  @sent))))
  (testing "client log level cannot override the server's minimum or enable logging"
    (are [server-level forwarded-levels] (= forwarded-levels
                                            (let [{:keys [session sent] :as s} (make-session)]
                                              (swap! session assoc-in [:server-info :logging] server-level)
                                              (call s {:id 1 :method "tools/call"
                                                       :params {:_meta (meta* {} {"io.modelcontextprotocol/logLevel" "debug"})
                                                                :name "echo" :arguments {:text "x"}}})
                                              (mapv #(get-in % [:params :level]) @sent)))
      :info ["info"]
      nil [])))

(deftest modern-request-test
  (let [s (make-session)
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
    (call s {:id 1 :method "tools/call" :params {:_meta (meta* {:sampling {}}) :name "probe" :arguments {}}})
    (is (match? {:legacy? false
                 :server true
                 :client {:protocolVersion version
                          :capabilities {:sampling {}}
                          :clientInfo {:name "c" :version "1"}}}
                @captured))))

(deftest resource-not-found-code-test
  (let [s (make-session)]
    (server/add-resource (:session s) (server/resource-spec "file:///other" "other" (constantly "x")))
    (is (match? {:error {:code -32602 :data {:uri "file:///nope"}}}
                (call s {:id 1 :method "resources/read" :params {:_meta (meta*) :uri "file:///nope"}})))))

(deftest subscriptions-listen-test
  (let [{:keys [session sent tracker] :as s} (make-session)
        _ (server/add-resource session (server/resource-spec "file:///a" "a" (constantly "x")))
        fut (streams/process session (json/write-json-str
                                      {:jsonrpc "2.0" :id 7 :method "subscriptions/listen"
                                       :params {:_meta (meta*)
                                                :notifications {:toolsListChanged true
                                                                :resourceSubscriptions ["file:///a"]
                                                                :unknownThing true}}})
                             tracker)
        outcome (get (cancel/in-flight tracker) 7)]
    (server/add-prompt session (server/prompt "p" (fn [_ _] "x") :description "d"))
    (server/add-tool session (server/tool "t" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
    (server/notify-resource-changed session "file:///a")
    (server/notify-resource-changed session "file:///b")
    (call s {:method "notifications/cancelled" :params {:requestId 7}})
    (server/remove-tool session "t")
    (is (= {:result nil :cancellation "Client cancelled" :in-flight {}}
           {:result (.get ^CompletableFuture fut)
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
      ;; malformed values are ignored
      {:tools {:listChanged true} :resources {:subscribe true}}
      {"toolsListChanged" "yes" "resourceSubscriptions" ["ok" 1]}
      {}
      {} nil {})))

(deftest discover-capabilities-follow-handlers-test
  (let [{:keys [session] :as s} (make-session)
        caps #(get-in (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}}) [:result :capabilities])]
    (server/add-prompt session (server/prompt "p" (fn [_ _] "x") :description "d"))
    (server/set-resources-provider session (reify
                                             resources/Resources
                                             (read-resource [_ _ _] nil)
                                             resources/ResourceListing
                                             (list-resources [_ _ _] {:resources []})
                                             (supports-list-changed? [_] true)))
    (is (match? {:tools {:listChanged true}
                 :prompts {:listChanged true}
                 :resources {:listChanged true :subscribe false}}
                (caps)))))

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
    (let [s (make-session {:subscriptions? false})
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

(deftest completions-capability-follows-handlers-test
  (let [{:keys [session] :as s} (make-session)
        caps #(get-in (call s {:id 1 :method "server/discover" :params {:_meta (meta*)}}) [:result :capabilities])]
    (server/add-completion session (server/completion :prompt "p" (fn [_ _] nil)))
    (is (= {:logging {} :completions {} :tools {:listChanged true}} (caps)))
    (server/remove-completion session :prompt "p")
    (is (= {:logging {} :tools {:listChanged true}} (caps)))))

(deftest subscriptions-graceful-close-test
  (let [{:keys [session]} (make-session)
        fut (streams/process session (json/write-json-str
                                      {:jsonrpc "2.0" :id 8 :method "subscriptions/listen"
                                       :params {:_meta (meta*) :notifications {}}}))]
    (server/stop-subscriptions session)
    (is (match? {:id 8 :result {:resultType "complete"
                                :_meta {"io.modelcontextprotocol/subscriptionId" 8}}}
                (.get ^CompletableFuture fut)))))

(deftest custom-methods-test
  (testing "assoc-method adds to both tables with era middleware"
    (let [dispatch (server/assoc-method (server/make-dispatch) "x/hello" (fn [_ _ params] {:hi (:who params)}))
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
                                         :dispatch {"custom" (fn [_ _ _] {:custom true})}})]
      (testing "legacy entries require initialization"
        (is (match? {:error {:code -32602 :message "Session not initialized."}}
                    (call {:session session} {:id 1 :method "custom"}))))
      (swap! session assoc ::mcp/initialized? true)
      (is (match? {:result {:custom true}} (call {:session session} {:id 2 :method "custom"})))
      (is (match? {:result {:supportedVersions vector?}}
                  (call {:session session} {:id 3 :method "server/discover" :params {:_meta (meta*)}}))))))

(deftest x-mcp-header-annotation-validation-test
  (let [tool (fn [props] (server/tool "t" {:type "object" :properties props} (fn [_ _] nil) :description "d"))
        add! #(server/add-tool (atom {}) (tool %))]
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
      {"type" "boolean"}))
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
  (let [context (atom {})
        params {:_meta {"permission" "write"}}
        req-meta {::mcp/exchange-fn h.modern/create-exchange :permissions #{:write}}
        input (c/input-required nil "state")]
    (doseq [async? [false true]]
      (let [result (common/invoke context req-meta params
                                  (fn [request]
                                    (is (= {:server? true :permissions #{:write} :meta {"permission" "write"}}
                                           {:server? (identical? context (c/server request))
                                            :permissions (:permissions (c/transport-meta request))
                                            :meta (c/request-meta request)}))
                                    (if async? (CompletableFuture/completedFuture input) input)))]
        (is (identical? input (if async? @result result)))))))

(deftest warn-deprecated-test
  (let [logged (atom [])]
    (binding [log/*logger-factory* (impl/jul-factory)]
      (with-redefs [log/log* (fn [_ level _ msg] (swap! logged conj [level msg]))]
        (dotimes [_ 2]
          (c/warn-deprecated ::test-feature "feature is deprecated"))))
    (is (= [[:warn "feature is deprecated"]] @logged))))

(deftest request-params-accessors-test
  (let [session (server/create-server {:server-info (server/server-info "S" "1")
                                       :serde (charred/serde {})})
        params {:name "t" :arguments {:a 1} :_meta {"x/y" 1 :progressToken "tok" :com.example/nested {:a 1}}
                :inputResponses {:k {:action "accept"}} :requestState "st"}]
    (testing "untracked request returns nil for cancelled-future"
      (let [req-meta {:ring :req ::mcp/request-id 5 ::mcp/exchange-fn identity
                      ::mcp/cancel-request (fn [_ _])}
            r (h.modern/create-exchange session req-meta params)
            explicit-nil (h.modern/create-exchange
                          session (assoc req-meta ::mcp/cancelled-future nil) params)]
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
      (let [cancelled (CompletableFuture.)
            req-meta {:ring :req ::mcp/request-id 5 ::mcp/exchange-fn identity
                      ::mcp/outbound-mailbox :internal-mailbox
                      ::mcp/outbound-batch? true
                      ::mcp/cancelled-future cancelled}
            r (h.modern/create-exchange session req-meta params)
            ^CompletableFuture copy (c/cancelled-future r)
            other (h.modern/create-exchange session req-meta params)
            seen (promise)]
        (.thenAccept (c/cancelled-future other) #(deliver seen %))
        (.complete copy "handler value")
        (.complete cancelled "client disconnected")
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
        request (h.modern/create-exchange
                 context {::mcp/send-to-client sender} {})
        without-channel (h.modern/create-exchange
                         context {::mcp/send-to-client nil} {})
        notification (ser/serialize (charred/serde {})
                                    {:jsonrpc "2.0" :method "notifications/progress"
                                     :params {:progressToken "t" :progress 1}})]
    ((c/notification-sender request) "notifications/progress" {:progressToken "t" :progress 1})
    (is (= {:sent [notification] :no-channel nil}
           {:sent @sent :no-channel (c/notification-sender without-channel)}))
    (let [failure (ex-info "Send failed" {})
          failing (h.modern/create-exchange context {::mcp/send-to-client (fn [_] (throw failure))} {})]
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
      (legacy/exchange session) true
      (h.modern/create-exchange session {} {}) false
      {} false
      nil false)))

(deftest era-coexistence-on-stdio-test
  (testing "legacy session and modern requests on the same stdio connection"
    (let [{:keys [server stdout stdin] :as srv} (test-in/create-server)]
      (test-in/initialize srv)
      (test-in/print-req stdin "ping" {} 1)
      (is (match? {"id" 1 "result" {}} (json/read-json (.readLine stdout))))
      (test-in/print-req stdin "tools/list" {:_meta (meta*)} 2)
      (is (match? {"id" 2 "result" {"resultType" "complete" "tools" []}} (json/read-json (.readLine stdout))))
      (test-in/print-req stdin "tools/list" {} 3)
      (is (match? {"id" 3 "result" {"tools" [] "resultType" m/absent}} (json/read-json (.readLine stdout))))
      (.close stdin))))

(deftest modern-shared-server-and-state-test
  (let [{:keys [session] :as s} (make-session {:state {:counter 0}})
        servers (atom [])
        states (atom [])]
    (server/add-tool session
                     (server/tool "increment" (server/obj-schema nil {} [])
                                  (fn [request _]
                                    (swap! servers conj (c/server request))
                                    (swap! states conj (c/state request))
                                    (str (:counter (swap! (c/state request) update :counter inc))))
                                  :description "Increment shared state"))
    (let [results (mapv (fn [id]
                          (get-in (call s {:id id :method "tools/call"
                                           :params {:_meta (meta*) :name "increment" :arguments {}}})
                                  [:result :content 0 :text]))
                        [1 2])]
      (is (= {:results ["1" "2"] :state {:counter 2} :same-server? true :same-state? true :request-data {}}
             {:results results
              :state @(server/state session)
              :same-server? (every? #(identical? session %) @servers)
              :same-state? (every? #(identical? (server/state session) %) @states)
              :request-data (select-keys @session [::mcp/client-info ::mcp/client-capabilities
                                                   ::mcp/protocol-version ::mcp/log-level ::mcp/transport])}))))

  (deftest request-lazy-caching-and-validated-meta-stripping-test
    (let [session (server/create-server {:server-info (server/server-info "S" "1")
                                         :serde (charred/serde {})})
          req-meta {:ring :req ::mcp/request-id 7 ::mcp/validated-meta {:checked true}}
          params {:_meta {:progressToken "tok"}}
          modern-req (h.modern/create-exchange session req-meta params)
          legacy-req (legacy/create-req-session session req-meta params)]
      (is (= {:modern-tm {:ring :req ::mcp/request-id 7}
              :modern-tm-cached? true
              :modern-rm {"progressToken" "tok"}
              :modern-rm-cached? true
              :legacy-tm {:ring :req ::mcp/request-id 7}
              :legacy-tm-cached? true
              :legacy-rm {"progressToken" "tok"}
              :legacy-rm-cached? true}
             {:modern-tm (c/transport-meta modern-req)
              :modern-tm-cached? (identical? (c/transport-meta modern-req) (c/transport-meta modern-req))
              :modern-rm (c/request-meta modern-req)
              :modern-rm-cached? (identical? (c/request-meta modern-req) (c/request-meta modern-req))
              :legacy-tm (c/transport-meta legacy-req)
              :legacy-tm-cached? (identical? (c/transport-meta legacy-req) (c/transport-meta legacy-req))
              :legacy-rm (c/request-meta legacy-req)
              :legacy-rm-cached? (identical? (c/request-meta legacy-req) (c/request-meta legacy-req))}))))

  (deftest wire-server-info-cache-invalidation-test
    (let [{:keys [session] :as s} (make-session)
          call-list #(get-in (call s {:id % :method "tools/list" :params {:_meta (meta*)}})
                             [:result :_meta "io.modelcontextprotocol/serverInfo"])]
      (let [initial (call-list 1)]
        (server/configure! session {:server-info (server/server-info "Updated" "2.0" :title "T2")})
        (let [configured (call-list 2)]
          (swap! session assoc :server-info {:name "Swapped" :version "3.0"})
          (let [swapped (call-list 3)]
            (is (= {:initial {:name "ModernTest" :version "1.0"}
                    :configured {:name "Updated" :version "2.0" :title "T2"}
                    :swapped {:name "Swapped" :version "3.0"}}
                   {:initial initial
                    :configured configured
                    :swapped swapped}))))))))
