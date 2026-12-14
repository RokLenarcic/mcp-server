(ns org.clojars.roklenarcic.mcp-server.handler-tools-test
  (:require [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.handler.tools :as tools]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as legacy-client]
            [org.clojars.roklenarcic.mcp-server.schema.common :as schema-common]
            [org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def sample-tool
  (server/tool "calculator"
               (server/obj-schema "Calculator parameters"
                                  {:operation (server/str-schema "Math operation" nil)
                                   :a (server/num-schema "First number")
                                   :b (server/num-schema "Second number")}
                                  ["operation" "a" "b"])
               (fn [_ params]
                 (case (:operation params)
                   "add" (+ (:a params) (:b params))
                   "multiply" (* (:a params) (:b params))
                   "divide" (if (zero? (:b params))
                              (c/tool-error "Division by zero")
                              (/ (:a params) (:b params)))))
               :description "A simple calculator tool"))

(deftest tools-list-test
  (testing "List tools when none exist"
    (let [ctx (atom {})]
      (is (= {:tools []} (tools/tools-list ctx {} {})))
      (server/add-tool ctx sample-tool)
      (is (match? {:tools [{:description "A simple calculator tool"
                            :inputSchema {:description "Calculator parameters"
                                          :properties {:a {:description "First number"
                                                           :type "number"}
                                                       :b {:description "Second number"
                                                           :type "number"}
                                                       :operation {:description "Math operation"
                                                                   :type "string"}}
                                          :required ["operation" "a" "b"]
                                          :type "object"}
                            :name "calculator"}]}
                  (tools/tools-list ctx {} {})))))

  (testing "Listed tools include :title and :outputSchema when provided"
    (let [ctx (atom {})
          out-schema {:type "object"
                      :properties {:result {:type "number"}}
                      :required ["result"]}]
      (server/add-tool ctx
                       (server/tool "structured-calc"
                                    (server/obj-schema "Args"
                                                       {:a (server/num-schema "A")
                                                        :b (server/num-schema "B")}
                                                       ["a" "b"])
                                    (fn [_ _] nil)
                                    :description "Calculator with structured output"
                                    :title "Calculator (structured)"
                                    :output-schema out-schema))
      (is (match? {:tools [{:name "structured-calc"
                            :title "Calculator (structured)"
                            :outputSchema out-schema}]}
                  (tools/tools-list ctx {} {})))))

  (testing "Listed tools include behavior annotations when provided"
    (let [ctx (atom {})]
      (server/add-tool ctx
                       (server/tool "read-only"
                                    (server/obj-schema nil {} [])
                                    (fn [_ _] nil)
                                    :description "Reads data without changing it"
                                    :annotations (server/tool-annotations :read-only-hint true
                                                                          :idempotent-hint true)))
      (is (match? {:tools [{:name "read-only"
                            :annotations {:readOnlyHint true
                                          :idempotentHint true}}]}
                  (tools/tools-list ctx {} {}))))))

(deftest tools-list-pagination-test
  (testing "tools sorted and paginated when :page-size is set"
    (let [ctx (atom {:page-size 1})
          slim (fn [r] (update r :tools #(mapv (fn [t] (select-keys t [:name :description])) %)))]
      (server/add-tool ctx (server/tool "charlie" (server/obj-schema nil {} []) (fn [_ _] nil) :description "C"))
      (server/add-tool ctx (server/tool "alpha" (server/obj-schema nil {} []) (fn [_ _] nil) :description "A"))
      (server/add-tool ctx (server/tool "bravo" (server/obj-schema nil {} []) (fn [_ _] nil) :description "B"))
      (let [p1 (slim (tools/tools-list ctx {} {}))
            p2 (slim (tools/tools-list ctx {} {:cursor (:nextCursor p1)}))
            p3 (slim (tools/tools-list ctx {} {:cursor (:nextCursor p2)}))]
        (is (= [{:tools [{:name "alpha" :description "A"}] :nextCursor "alpha"}
                {:tools [{:name "bravo" :description "B"}] :nextCursor "bravo"}
                {:tools [{:name "charlie" :description "C"}]}]
               [p1 p2 p3]))))))

(deftest tools-call-test
  (testing "Call existing tool successfully"
    (let [ctx (atom {})]
      (server/add-tool ctx sample-tool)
      (is (= {:content [{:text "8" :type "text"}] :isError false}
             (tools/tools-call ctx {} {:name "calculator" :arguments {:operation "add" :a 5 :b 3}})))
      (is (= {:content [{:text "Division by zero" :type "text"}] :isError true}
             (tools/tools-call ctx {} {:name "calculator" :arguments {:operation "divide" :a 10 :b 0}})))
      (is (= (c/invalid-params "Tool non-existent not found")
             (tools/tools-call ctx {} {:name "non-existent" :arguments {}})))
      (server/add-tool ctx (server/tool "complex-tool"
                                        (server/obj-schema "No params" {} [])
                                        (fn [_ _]
                                          [(c/text-content "Text result" {:annotations {:priority 1.0
                                                                                        :audience :user
                                                                                        :lastModified "2026-08-01T00:00:00Z"}
                                                                          :_meta {"example.org/source" "text"}})
                                           (c/image-content (byte-array [1 2 3]) "image/png"
                                                            {:annotations {:priority 2.0 :audience :assistant}
                                                             :_meta {"example.org/source" "image"}})
                                           (c/audio-content (byte-array [1]) "audio/mpeg"
                                                            {:_meta {"example.org/source" "audio"}})
                                           "Simple string"])
                                        :description "Returns various content types"))
      (is (= {:content [{:annotations {:audience ["user"]
                                       :priority 1.0
                                       :lastModified "2026-08-01T00:00:00Z"}
                         :_meta {"example.org/source" "text"}
                         :text "Text result"
                         :type "text"}
                        {:annotations {:audience ["assistant"]
                                       :priority 2.0}
                         :data "AQID"
                         :mimeType "image/png"
                         :_meta {"example.org/source" "image"}
                         :type "image"}
                        {:type "audio" :data "AQ==" :mimeType "audio/mpeg"
                         :_meta {"example.org/source" "audio"}}
                        {:text "Simple string"
                         :type "text"}]
              :isError false}
             (tools/tools-call ctx {} {:name "complex-tool" :arguments {}})))
      (server/add-tool ctx (server/tool "link-tool"
                                        (server/obj-schema "No params" {} [])
                                        (fn [_ _]
                                          [(c/resource-link "file:///tmp/notes.md" "notes"
                                                            :title "Project Notes"
                                                            :description "Top-level notes"
                                                            :mime-type "text/markdown"
                                                            :annotations {:priority 0.7 :audience :user})])
                                        :description "Returns a resource_link"))
      (is (= {:content [{:type "resource_link"
                         :uri "file:///tmp/notes.md"
                         :name "notes"
                         :annotations {:priority 0.7 :audience ["user"]}
                         :title "Project Notes"
                         :description "Top-level notes"
                         :mimeType "text/markdown"}]
              :isError false}
             (tools/tools-call ctx {} {:name "link-tool" :arguments {}})))
      (server/add-tool ctx (server/tool "structured-tool"
                                        (server/obj-schema "No params" {} [])
                                        (fn [_ _]
                                          (c/tool-result
                                           [(c/text-content "Sum is 7")]
                                           :structured {:result 7 :note "added"}))
                                        :description "Returns structured + content"
                                        :output-schema {:type "object"
                                                        :properties {:result {:type "number"}
                                                                     :note {:type "string"}}}))
      (is (= {:content [{:type "text" :text "Sum is 7"}]
              :structuredContent {:result 7 :note "added"}
              :isError false}
             (tools/tools-call ctx {} {:name "structured-tool" :arguments {}})))
      (server/add-tool ctx (server/tool "meta-tool"
                                        (server/obj-schema "No params" {} [])
                                        (fn [_ _]
                                          (c/tool-result
                                           [(c/text-content "ok")]
                                           :structured {:result 42}
                                           :_meta {:com.example/trace-id "abc-123"
                                                   :other-key "v"}))
                                        :description "Returns structured + _meta"
                                        :output-schema {:type "object"
                                                        :properties {:result {:type "number"}}}))
      (is (= {:content [{:type "text" :text "ok"}]
              :structuredContent {:result 42}
              :isError false
              :_meta {:com.example/trace-id "abc-123"
                      :other-key "v"}}
             (tools/tools-call ctx {} {:name "meta-tool" :arguments {}}))))))

(defn- mock-validator
  [errors & {:keys [schema-atom data-atom]}]
  (reify schema/SchemaValidator
    (-prepare [_ schema-map] schema-map)
    (-validate [_ schema-map data]
      (when schema-atom (reset! schema-atom schema-map))
      (when data-atom (reset! data-atom data))
      (seq errors))))

(deftest tools-call-schema-validation-test
  (testing "No validator set → tool is called without validation"
    (let [ctx (atom {})
          called? (atom false)]
      (server/add-tool ctx (server/tool "t" (server/obj-schema "s" {:x (server/num-schema "x")} ["x"])
                                        (fn [_ _] (reset! called? true) "ok") :description "desc"))
      (tools/tools-call ctx {} {:name "t" :arguments {:x 1}})
      (is (true? @called?))))

  (testing "Validator returns nil (valid) → tool handler is invoked"
    (let [ctx (atom {})
          called? (atom false)
          schema-got (atom nil)
          data-got (atom nil)
          validator (mock-validator nil
                                    :schema-atom schema-got
                                    :data-atom data-got)]
      (server/add-tool ctx (server/tool "t" (server/obj-schema "s" {:x (server/num-schema "x")} ["x"])
                                        (fn [_ _] (reset! called? true) "ok") :description "desc"))
      (server/configure! ctx {:params-validator validator})
      (tools/tools-call ctx {} {:name "t" :arguments {:x 42}})
      (is (= {:called? true :has-x? true :data {:x 42}}
             {:called? @called? :has-x? (contains? (:properties @schema-got) :x) :data @data-got}))))

  (testing "Validator returns errors → invalid-params returned, handler not called"
    (let [ctx (atom {})
          called? (atom false)
          validator (mock-validator ["x must be a number" "x is required"])]
      (server/add-tool ctx (server/tool "t" (server/obj-schema "s" {:x (server/num-schema "x")} ["x"])
                                        (fn [_ _] (reset! called? true) "ok") :description "desc"))
      (server/configure! ctx {:params-validator validator})
      (is (= (c/invalid-params "Schema validation failed: x must be a number; x is required")
             (tools/tools-call ctx {} {:name "t" :arguments {}})))
      (is (false? @called?))))

  (testing "Tool with no :inputSchema is not validated even when validator is set"
    (let [ctx (atom {})
          called? (atom false)
          validator (mock-validator ["should not see this"])]
      (swap! ctx assoc-in [:handlers :tools "bare"]
             {:name "bare" :handler (fn [_ _] (reset! called? true) "ok")})
      (server/configure! ctx {:params-validator validator})
      (tools/tools-call ctx {} {:name "bare" :arguments {}})
      (is (true? @called?))))

  (testing "configure! with :params-validator nil removes the validator"
    (let [ctx (atom {})
          validator (mock-validator ["oops"])]
      (server/add-tool ctx (server/tool "t" (server/obj-schema "s" {:x (server/num-schema "x")} ["x"])
                                        (fn [_ _] "ok") :description "desc"))
      (server/configure! ctx {:params-validator validator})
      (is (match? {:code -32602} (tools/tools-call ctx {} {:name "t" :arguments {}})))
      (server/configure! ctx {:params-validator nil})
      (is (match? {:isError false} (tools/tools-call ctx {} {:name "t" :arguments {:x 1}}))))))

(deftest tool-runtime-keys-stay-out-of-list-results-and-notices-test
  (let [ctx (atom {::mcp/initialized? true :params-validator (mock-validator nil)})
        notices (atom [])
        runtime-key :org.clojars.roklenarcic.mcp-server.custom/runtime
        tool (assoc sample-tool
                    runtime-key (Object.)
                    :example/extension true
                    :org.clojars.roklenarcic.mcp-server-extra/extension true
                    :_meta {runtime-key "nested metadata"})]
    (add-watch ctx :modern subscriptions/template-watcher)
    (add-watch ctx :legacy legacy-client/change-watcher)
    (with-redefs [subscriptions/notify-list-changed (fn [_ kind _] (swap! notices conj [:modern kind]))
                  rpc/send-notification (fn [_ method _] (swap! notices conj [:legacy method]))]
      (server/add-tool ctx tool)
      (server/configure! ctx {:params-validator (mock-validator nil)})
      (is (= {:listed {:tools [(dissoc tool :handler runtime-key)]}
              :notices #{[:modern :tools] [:legacy "notifications/tools/list_changed"]}
              :notice-count 2}
             {:listed (tools/tools-list ctx {} {})
              :notices (set @notices)
              :notice-count (count @notices)})))))

(deftest prepared-schema-follows-tool-and-validator-test
  (let [calls (atom [])
        validator (fn [id]
                    (schema-common/validator
                     (fn [input-schema]
                       (swap! calls conj [id (:title input-schema)])
                       id)
                     (fn [prepared _]
                       (when (not= id prepared) ["Wrong validator"]))))
        first-validator (validator :first)
        ctx (atom {:params-validator first-validator})
        spec #(server/tool "tool" {:type "object" :title %} (fn [_ _] "ok"))
        call #(tools/tools-call ctx {} {:name "tool"})
        success? #(false? (:isError (call)))]
    (server/add-tool ctx (spec "original"))
    (is (empty? @calls))
    (is (success?))
    (server/configure! ctx {:params-validator first-validator})
    (is (success?))
    (server/add-tool ctx (spec "replacement"))
    (is (success?))
    (server/configure! ctx {:params-validator (validator :second)})
    (is (success?))
    (server/remove-tool ctx "tool")
    (server/add-tool ctx (spec "replacement"))
    (is (success?))
    (is (= [[:first "original"] [:first "replacement"] [:second "replacement"] [:second "replacement"]]
           @calls))))

(deftest each-active-tool-keeps-its-prepared-schema-test
  (let [calls (atom [])
        validator (schema-common/validator (fn [s] (swap! calls conj (:title s)) s) (constantly nil))
        ctx (atom {:params-validator validator})
        names (mapv str (range 129))]
    (doseq [name names]
      (server/add-tool ctx (server/tool name {:type "object" :title name} (fn [_ _] "ok"))))
    (dotimes [_ 2]
      (doseq [name names]
        (tools/tools-call ctx {} {:name name})))
    (is (= names @calls))))

(deftest simultaneous-tool-schema-preparation-test
  (let [preparing (promise)
        resume (promise)
        calls (atom [])
        validator (schema-common/validator
                   (fn [{:keys [title] :as s}]
                     (swap! calls conj title)
                     (when (= "slow" title)
                       (deliver preparing true)
                       @resume)
                     s)
                   (constantly nil))
        ctx (atom {:params-validator validator})
        call #(tools/tools-call ctx {} {:name %})]
    (doseq [name ["slow" "fast"]]
      (server/add-tool ctx (server/tool name {:type "object" :title name} (fn [_ _] "ok"))))
    (let [first-call (future (call "slow"))]
      (try
        (is (true? (deref preparing 5000 false)))
        (let [same-tool (future (call "slow"))
              other-tool (future (call "fast"))]
          (is (false? (:isError (deref other-tool 5000 ::timeout))))
          (deliver resume true)
          (is (= [false false ["slow" "fast"]]
                 [(:isError (deref first-call 5000 ::timeout))
                  (:isError (deref same-tool 5000 ::timeout))
                  @calls])))
        (finally (deliver resume true))))))

(deftest failed-tool-schema-preparation-can-be-retried-test
  (let [attempts (atom 0)
        validator (schema-common/validator
                   (fn [s]
                     (when (= 1 (swap! attempts inc))
                       (throw (ex-info "Preparation failed" {})))
                     s)
                   (constantly nil))
        ctx (atom {:params-validator validator})
        call #(tools/tools-call ctx {} {:name "calculator" :arguments {:operation "add" :a 1 :b 2}})]
    (server/add-tool ctx sample-tool)
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Preparation failed" (call)))
    (is (= [false false 2] [(:isError (call)) (:isError (call)) @attempts]))))

(deftest tools-call-schema-validation-exception-test
  (let [called? (atom false)
        serde (charred/serde {})
        ctx (doto (server/create-server {:server-info (server/server-info "Test" "1")
                                         :serde serde})
              (swap! assoc ::mcp/initialized? true))
        dispatch (rpc/dispatch-for (:dispatch @ctx) false)
        invoke (fn [validator expose?]
                 (server/configure! ctx {:params-validator validator
                                         :expose-error-messages? expose?})
                 (:error (rpc/handle-parsed {:item-type :request :id 1 :method "tools/call"
                                             :params {:name "t" :arguments {}}}
                                            dispatch ctx {})))
        exploding (reify schema/SchemaValidator
                    (-prepare [_ schema-map] schema-map)
                    (-validate [_ _ _]
                      (throw (ex-info "boom" {:reason :test}))))]
    (server/add-tool ctx (server/tool "t" {:type "object" :required "invalid"}
                                      (fn [_ _] (reset! called? true) "ok") :description "desc"))
    (are [validator expose? expected] (match? {:code -32603 :message expected :data m/absent}
                                              (invoke validator expose?))
      exploding false "Internal server error"
      exploding true  "boom"
      (harrel/validator serde) false "Internal server error"
      (harrel/validator serde) true  #"^Invalid JSON Schema: ")
    (is (false? @called?))))

(deftest tools-call-arguments-shape-test
  (let [seen (atom [])
        ctx (atom {})]
    (server/add-tool ctx (server/tool "t" (server/obj-schema nil {} [])
                                      (fn [_ arguments] (swap! seen conj arguments) "ok") :description "desc"))
    (testing "absent arguments reach the handler as an empty object"
      (tools/tools-call ctx {} {:name "t"})
      (is (= [{}] @seen)))

    (testing "non-object arguments are rejected before the handler runs"
      (is (= (c/invalid-params "Tool arguments must be an object")
             (tools/tools-call ctx {} {:name "t" :arguments ["x"]})))
      (is (= [{}] @seen)))

    (testing "an empty error list from the validator is not a failure"
      (server/configure! ctx {:params-validator (reify schema/SchemaValidator
                                                  (-prepare [_ schema-map] schema-map)
                                                  (-validate [_ _ _] []))})
      (tools/tools-call ctx {} {:name "t" :arguments {:x 1}})
      (is (= [{} {:x 1}] @seen)))))

(deftest structured-result-and-plain-maps-test
  (are [input expected] (= expected (tools/map->tool-message input))
    (c/tool-result [(c/text-content "ok")] :structured nil)
    {:content [{:type "text" :text "ok"}] :isError false}

    (c/tool-result "ok" :_meta {:trace "t"})
    {:content [{:type "text" :text "ok"}] :isError false :_meta {:trace "t"}}

    (c/tool-error "boom" :structured {:code "E1"} :_meta {:trace "err"})
    {:content [{:type "text" :text "boom"}] :isError true :structuredContent {:code "E1"} :_meta {:trace "err"}}

    {:content [{:type "text" :text "Hello"}]}
    {:content [{:type "text" :text "Hello"}] :isError false}

    {:type "text" :text "Single block"}
    {:content [{:type "text" :text "Single block"}] :isError false}

    nil
    {:content [] :isError false})

  (testing "unrecognized maps are rejected rather than stringified"
    (are [bad] (thrown? clojure.lang.ExceptionInfo (tools/map->tool-message bad))
      {}
      {:foo 1}
      {:role "user" :content {:type "text" :text "hi"}}
      [{:foo 1}])))
