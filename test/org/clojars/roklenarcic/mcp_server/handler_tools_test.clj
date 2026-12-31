(ns org.clojars.roklenarcic.mcp-server.handler-tools-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.handler.tools :as tools]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.schema.common :as schema-common]
            [org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel]
            [org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema]
            [org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.util.concurrent CompletableFuture)))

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

(deftest tool-response-content-coercion-test
  (are [response] (= #{{:type "text" :text "a"} {:type "text" :text "b"}}
                     (set (:content (tools/map->tool-message response))))
    #{"a" "b"}
    {:content #{"a" "b"}})
  (are [response] (thrown? clojure.lang.ExceptionInfo (tools/map->tool-message response))
    [nil]
    {:content [nil]}
    {:type "resource" :resource {:uri "file:///a" :text nil}}))

(deftest tool-handler-shorthands-test
  (let [ctx (test-in/test-server)
        resource {:uri "file:///forecast" :text "Sunny"}
        chart {:type "vendor/chart" :content [1 2]}
        call (fn [result]
               (server/add-tool ctx (server/tool "forecast" {} (constantly result)))
               (tools/tools-call (request/create ctx) {:name "forecast"}))]
    (testing "a handler can return the same shorthand directly or in a CompletableFuture"
      (are [value expected] (= [expected expected]
                               [(call value) @(call (CompletableFuture/completedFuture value))])
        "Sunny" {:content [(c/text-content "Sunny")] :isError false}
        42 {:content [(c/text-content "42")] :isError false}
        ["Sunny" false resource chart]
        {:content [(c/text-content "Sunny") (c/text-content "false") (c/embedded-content resource) chart]
         :isError false}
        {:content 42 :structuredContent {:value 42}}
        {:content [(c/text-content "42")] :structuredContent {:value 42} :isError false}))
    (are [result] (thrown-with-msg? clojure.lang.ExceptionInfo #"Return a CompletableFuture directly" (call result))
      (future "text")
      {:content ["text" (CompletableFuture/completedFuture 42)]})))

(deftest tools-list-test
  (let [ctx (test-in/test-server)
        empty-list (tools/tools-list (request/create ctx) {})
        out-schema {:type "object"
                    :properties {:result {:type "number"}}
                    :required ["result"]}]
    (server/add-tool ctx sample-tool)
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
    (server/add-tool ctx
                     (server/tool "read-only"
                                  (server/obj-schema nil {} [])
                                  (fn [_ _] nil)
                                  :description "Reads data without changing it"
                                  :annotations (server/tool-annotations :read-only-hint true
                                                                        :idempotent-hint true)))
    (is (match? {:empty {:tools []}
                 :listed {:tools [{:name "calculator"
                                   :description "A simple calculator tool"
                                   :inputSchema {:description "Calculator parameters"
                                                 :properties {:a {:description "First number" :type "number"}
                                                              :b {:description "Second number" :type "number"}
                                                              :operation {:description "Math operation" :type "string"}}
                                                 :required ["operation" "a" "b"]
                                                 :type "object"}}
                                  {:name "read-only"
                                   :annotations {:readOnlyHint true :idempotentHint true}}
                                  {:name "structured-calc"
                                   :title "Calculator (structured)"
                                   :outputSchema out-schema}]}}
                {:empty empty-list
                 :listed (tools/tools-list (request/create ctx) {})}))))

(deftest tools-list-pagination-test
  (testing "tools sorted and paginated when :page-size is set"
    (let [ctx (test-in/test-server {:page-size 1})
          slim (fn [r] (update r :tools #(mapv (fn [t] (select-keys t [:name :description])) %)))]
      (doseq [[n d] [["charlie" "C"] ["alpha" "A"] ["bravo" "B"]]]
        (server/add-tool ctx (server/tool n (server/obj-schema nil {} []) (fn [_ _] nil) :description d)))
      (let [p1 (slim (tools/tools-list (request/create ctx) {}))
            p2 (slim (tools/tools-list (request/create ctx) {:cursor (:nextCursor p1)}))
            p3 (slim (tools/tools-list (request/create ctx) {:cursor (:nextCursor p2)}))]
        (is (= [{:tools [{:name "alpha" :description "A"}] :nextCursor "alpha"}
                {:tools [{:name "bravo" :description "B"}] :nextCursor "bravo"}
                {:tools [{:name "charlie" :description "C"}]}]
               [p1 p2 p3]))))))

(deftest tools-call-test
  (testing "Call existing tool successfully"
    (let [ctx (test-in/test-server)]
      (server/add-tool ctx sample-tool)
      (are [params expected] (= expected (tools/tools-call (request/create ctx) params))
        {:name "calculator" :arguments {:operation "add" :a 5 :b 3}}
        {:content [{:text "8" :type "text"}] :isError false}

        {:name "calculator" :arguments {:operation "divide" :a 10 :b 0}}
        {:content [{:text "Division by zero" :type "text"}] :isError true}

        {:name "non-existent" :arguments {}}
        (c/invalid-params "Tool non-existent not found"))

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
      (server/add-tool ctx (server/tool "link-tool"
                                        (server/obj-schema "No params" {} [])
                                        (fn [_ _]
                                          [(c/resource-link "file:///tmp/notes.md" "notes"
                                                            :title "Project Notes"
                                                            :description "Top-level notes"
                                                            :mime-type "text/markdown"
                                                            :annotations {:priority 0.7 :audience :user})])
                                        :description "Returns a resource_link"))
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
      (server/add-tool ctx (server/tool "meta-tool"
                                        (server/obj-schema "No params" {} [])
                                        (fn [_ _]
                                          (assoc (c/tool-result
                                                  [(c/text-content "ok")]
                                                  :structured {:result 42}
                                                  :_meta {:com.example/trace-id "abc-123"
                                                          :other-key "v"})
                                                 :extraField {:value 1}))
                                        :description "Returns structured data, metadata, and an extra wire field"
                                        :output-schema {:type "object"
                                                        :properties {:result {:type "number"}}}))
      (are [tool-name expected] (= expected (tools/tools-call (request/create ctx) {:name tool-name :arguments {}}))
        "complex-tool"
        {:content [{:annotations {:audience ["user"]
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

        "link-tool"
        {:content [{:type "resource_link"
                    :uri "file:///tmp/notes.md"
                    :name "notes"
                    :annotations {:priority 0.7 :audience ["user"]}
                    :title "Project Notes"
                    :description "Top-level notes"
                    :mimeType "text/markdown"}]
         :isError false}

        "structured-tool"
        {:content [{:type "text" :text "Sum is 7"}]
         :structuredContent {:result 7 :note "added"}
         :isError false}

        "meta-tool"
        {:content [{:type "text" :text "ok"}]
         :structuredContent {:result 42}
         :isError false
         :extraField {:value 1}
         :_meta {:com.example/trace-id "abc-123"
                 :other-key "v"}}))))

(defn- mock-validator
  [errors & {:keys [schema-atom data-atom]}]
  (reify schema/SchemaValidator
    (-prepare [_ schema-map] schema-map)
    (-validate [_ schema-map data]
      (when schema-atom (reset! schema-atom schema-map))
      (when data-atom (reset! data-atom data))
      (seq errors))))

(deftest tool-input-schema-root-test
  (let [handler (constantly "ok")
        input {:$ref "#/$defs/args" :$defs {:args {:required ["x"]}}}
        expected (assoc input :type "object")
        validated (atom nil)
        ctx (test-in/test-server {:params-validator (mock-validator nil :schema-atom validated)})
        req (request/create ctx)]
    (are [schema normalized] (= normalized (:inputSchema (server/tool "t" schema handler)))
      {} {:type "object"}
      {"type" "object"} {"type" "object"}
      {'type "object"} {:type "object"}
      input expected)
    (are [schema] (thrown-with-msg? clojure.lang.ExceptionInfo #":inputSchema"
                                    (server/add-tool ctx {:name "t" :inputSchema schema :handler handler}))
      {'type "array"}
      {'type "object" :type "object"}
      {'type "object" "type" "object"})
    (testing "plain tool maps advertise the same schema the validator receives"
      (are [schema normalized]
           (do (server/add-tool ctx {:name "t" :inputSchema schema :handler handler})
               (tools/tools-call req {:name "t" :arguments {:x 1}})
               (= [[{:name "t" :inputSchema normalized}] normalized]
                  [(:tools (tools/tools-list req {})) @validated]))
        input expected
        {'type "object"} {:type "object"}
        (sorted-map "properties" {}) {"properties" {} :type "object"}
        (sorted-map "type" "object") {"type" "object"}
        (sorted-map :type "object") {:type "object"}))))

(deftest tools-call-schema-validation-test
  (let [make-x-tool (fn [called?]
                      (server/tool "t" (server/obj-schema "s" {:x (server/num-schema "x")} ["x"])
                                   (fn [_ _] (reset! called? true) "ok")
                                   :description "desc"))
        run-validation (fn [{:keys [validator bare? args]}]
                         (let [ctx (test-in/test-server)
                               called? (atom false)]
                           (if bare?
                             (swap! (:definition ctx) assoc-in [:handlers :tools "t"]
                                    {:name "t" :handler (fn [_ _] (reset! called? true) "ok")})
                             (server/add-tool ctx (make-x-tool called?)))
                           (when validator
                             (server/configure! ctx {:params-validator validator}))
                           {:res (tools/tools-call (request/create ctx) {:name "t" :arguments args})
                            :called? @called?}))]
    (testing "validator presence, errors, and bare tools"
      (are [opts expected] (= expected (run-validation opts))
        {:args {:x 1}}
        {:res {:content [{:type "text" :text "ok"}] :isError false} :called? true}

        {:validator (mock-validator ["x must be a number" "x is required"]) :args {}}
        {:res {:isError true
               :content [{:type "text" :text "Schema validation failed: x must be a number; x is required"}]}
         :called? false}

        {:validator (mock-validator ["should not see this"]) :bare? true :args {}}
        {:res {:content [{:type "text" :text "ok"}] :isError false} :called? true}))

    (testing "validating passes tool inputSchema and arguments to validator"
      (let [schema-got (atom nil)
            data-got (atom nil)
            {:keys [called?]} (run-validation {:validator (mock-validator nil :schema-atom schema-got :data-atom data-got)
                                               :args {:x 42}})]
        (is (= {:called? true :has-x? true :data {:x 42}}
               {:called? called? :has-x? (contains? (:properties @schema-got) :x) :data @data-got}))))

    (testing "configure! with :params-validator nil removes the validator"
      (let [ctx (test-in/test-server)
            called? (atom false)]
        (server/add-tool ctx (make-x-tool called?))
        (server/configure! ctx {:params-validator (mock-validator ["oops"])})
        (let [rejected (tools/tools-call (request/create ctx) {:name "t" :arguments {}})]
          (server/configure! ctx {:params-validator nil})
          (is (match? {:rejected {:isError true}
                       :allowed {:isError false}}
                      {:rejected rejected
                       :allowed (tools/tools-call (request/create ctx) {:name "t" :arguments {:x 1}})})))))))

(deftest tool-runtime-keys-stay-out-of-list-results-and-notices-test
  (let [ctx (server/create-server {:server-info (server/server-info "Test" "1")
                                   :serde (charred/serde {}) :params-validator (mock-validator nil)})
        notices (atom [])
        runtime-key :org.clojars.roklenarcic.mcp-server.custom/runtime
        tool (assoc sample-tool
                    runtime-key (Object.)
                    :example/extension true
                    :org.clojars.roklenarcic.mcp-server-extra/extension true
                    :_meta {runtime-key "nested metadata"})]
    (runtime/initialized! (runtime/new-session ctx {::mcp/initialized? false ::mcp/send-to-client identity}))
    (with-redefs [subscriptions/notify-list-changed (fn [_ kind _] (swap! notices conj [:modern kind]))
                  rpc/send-notification (fn [_ method _] (swap! notices conj [:legacy method]))]
      (server/add-tool ctx tool)
      (server/configure! ctx {:params-validator (mock-validator nil)})
      (is (= {:listed {:tools [(dissoc tool :handler runtime-key)]}
              :notices #{[:modern :tools] [:legacy "notifications/tools/list_changed"]}
              :notice-count 2}
             {:listed (tools/tools-list (request/create ctx) {})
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
        ctx (test-in/test-server {:params-validator first-validator})
        spec #(server/tool "tool" {:type "object" :title %} (fn [_ _] "ok"))
        success? #(false? (:isError (tools/tools-call (request/create ctx) {:name "tool"})))]
    (server/add-tool ctx (spec "original"))
    (let [before-first-call @calls
          r1 (success?)
          _ (server/configure! ctx {:params-validator first-validator})
          r2 (success?)
          _ (server/add-tool ctx (spec "replacement"))
          r3 (success?)
          _ (server/configure! ctx {:params-validator (validator :second)})
          r4 (success?)
          _ (do (server/remove-tool ctx "tool")
                (server/add-tool ctx (spec "replacement")))
          r5 (success?)]
      (is (= {:before-first-call []
              :successes [true true true true true]
              :calls [[:first "original"] [:first "replacement"]
                      [:second "replacement"] [:second "replacement"]]}
             {:before-first-call before-first-call
              :successes [r1 r2 r3 r4 r5]
              :calls @calls})))))

(deftest each-active-tool-keeps-its-prepared-schema-test
  (let [calls (atom [])
        validator (schema-common/validator (fn [s] (swap! calls conj (:title s)) s) (constantly nil))
        ctx (test-in/test-server {:params-validator validator})
        names (mapv str (range 129))]
    (doseq [name names]
      (server/add-tool ctx (server/tool name {:type "object" :title name} (fn [_ _] "ok"))))
    (dotimes [_ 2]
      (doseq [name names]
        (tools/tools-call (request/create ctx) {:name name})))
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
        ctx (test-in/test-server {:params-validator validator})
        call #(tools/tools-call (request/create ctx) {:name %})]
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

(deftest failed-tool-schema-preparation-is-cached-test
  (doseq [failure [(ex-info "Preparation failed" {}) (AssertionError. "Preparation failed")]]
    (let [attempts (atom 0)
          validator (schema-common/validator
                     (fn [s]
                       (when (= 1 (swap! attempts inc))
                         (throw failure))
                       s)
                     (constantly nil))
          ctx (test-in/test-server {:params-validator validator})
          call #(tools/tools-call (request/create ctx) {:name "calculator" :arguments {:operation "add" :a 1 :b 2}})]
      (server/add-tool ctx sample-tool)
      (dotimes [_ 2]
        (is (thrown-with-msg? Throwable #"Preparation failed" (call))))
      (is (= 1 @attempts))
      (server/add-tool ctx sample-tool)
      (is (= [false false 2] [(:isError (call)) (:isError (call)) @attempts])))))

(defn- schema-validators [serde]
  {:harrel (harrel/validator serde) :json-skema (skema/validator) :networknt (nnt/validator)})

(deftest tools-call-bounded-validation-test
  (let [ctx (test-in/test-server)
        input-schema {:type "object" :properties {:items {:items {:type "string"}}}}
        invoke (fn [validator]
                 (server/configure! ctx {:params-validator validator})
                 (tools/tools-call (request/create ctx) {:name "t" :arguments {:items (vec (range 50))}}))
        prefix "Schema validation failed: "
        suffix "; Additional validation errors omitted."
        ten (repeat 10 "bad")
        full (conj (vec (repeat 3 (.repeat "x" 1024))) (.repeat "y" 992))
        over-read (lazy-seq (throw (AssertionError. "Read past the error budget")))]
    (server/add-tool ctx (server/tool "t" input-schema
                                      (fn [_ _] (throw (AssertionError. "Called invalid tool")))))
    (testing "custom validators: exact limits, one lookahead and Unicode-safe abbreviation"
      (are [errors expected] (= (c/tool-error expected) (invoke (mock-validator errors)))
        ten (str prefix (str/join "; " ten))
        (concat ten ["more"] over-read) (str prefix (str/join "; " ten) suffix)
        full (str prefix (str/join "; " full))
        (concat full ["more"] over-read) (str prefix (str/join "; " (take 3 full)) suffix)
        [(.repeat "🍎" 1000)] (str prefix (.repeat "🍎" 255) "…" (.repeat "🍎" 256))))
    (doseq [[adapter v] (schema-validators (charred/serde {}))]
      (testing (name adapter)
        (let [{:keys [isError content]} (invoke v)
              text (:text (first content))]
          (is (and isError (str/starts-with? text prefix) (str/ends-with? text suffix)
                   (= 10 (count (re-seq #"#/items/\d+:" text))))))))))

(deftest tools-call-schema-validation-exception-test
  (let [called? (atom false)
        serde (charred/serde {})
        ctx (server/create-server {:server-info (server/server-info "Test" "1") :serde serde})
        session (runtime/new-session ctx {::mcp/initialized? true})
        dispatch (rpc/dispatch-for (:dispatch @ctx) false)
        invoke (fn [validator expose?]
                 (server/configure! ctx {:params-validator validator
                                         :expose-error-messages? expose?})
                 (:error @(test-in/dispatch session dispatch
                                            {:item-type :request :id 1 :method "tools/call"
                                             :params {:name "t" :arguments {}}})))
        exploding (schema-common/validator identity (fn [_ _] (throw (ex-info "boom" {:reason :test}))))
        overflowing (schema-common/validator identity (fn [_ _] (throw (StackOverflowError.))))]
    (server/add-tool ctx (server/tool "t" {:type "object" :required "invalid"}
                                      (fn [_ _] (reset! called? true) "ok") :description "desc"))
    (are [validator expose? expected] (match? {:code -32603 :message expected :data m/absent}
                                              (invoke validator expose?))
      exploding false "Internal server error"
      exploding true  "boom"
      overflowing false "Internal server error")
    (doseq [[adapter validator] (schema-validators serde)]
      (testing (name adapter)
        (are [expose? expected] (match? {:code -32603 :message expected :data m/absent}
                                        (invoke validator expose?))
          false "Internal server error"
          true #"^Invalid JSON Schema: ")))
    (is (false? @called?))))

(deftest tools-call-schema-reference-validation-test
  (let [serde (charred/serde {})
        ctx (server/create-server {:server-info (server/server-info "Test" "1") :serde serde})
        session (runtime/new-session ctx {::mcp/initialized? true})
        dispatch (rpc/dispatch-for (:dispatch @ctx) false)
        called? (atom false)
        invoke (fn [input-schema]
                 (server/add-tool ctx (server/tool "t" input-schema
                                                   (fn [_ _] (reset! called? true) "ok")))
                 @(test-in/dispatch session dispatch
                                    {:item-type :request :id 1 :method "tools/call"
                                     :params {:name "t" :arguments {:value 42}}}))]
    (doseq [[adapter validator] (schema-validators serde)]
      (testing (name adapter)
        (server/configure! ctx {:params-validator validator})
        (are [input-schema expected] (match? expected (invoke input-schema))
          {:$ref "#/$defs/missing"} {:error {:code -32603 :message "Internal server error"}}
          {:$defs {:value {:type "string"}}
           :properties {:value {:$ref "#/$defs/value"}}}
          {:error m/absent :result {:isError true :content [{:type "text" :text #"^Schema validation failed: "}]}})
        (when (= :harrel adapter)
          (is (match? {:error {:code -32603 :message "Internal server error"}}
                      (invoke {:$dynamicRef "#missing"}))))))
    (is (false? @called?))))

(deftest tools-call-arguments-shape-test
  (let [seen (atom [])
        ctx (test-in/test-server)]
    (server/add-tool ctx (server/tool "t" (server/obj-schema nil {} [])
                                      (fn [_ arguments] (swap! seen conj arguments) "ok") :description "desc"))
    (let [absent-res (tools/tools-call (request/create ctx) {:name "t"})
          non-obj-res (tools/tools-call (request/create ctx) {:name "t" :arguments ["x"]})
          _ (server/configure! ctx {:params-validator (schema-common/validator identity (constantly []))})
          empty-errs-res (tools/tools-call (request/create ctx) {:name "t" :arguments {:x 1}})]
      (is (= {:absent-res {:content [{:type "text" :text "ok"}] :isError false}
              :non-obj-res (c/invalid-params "Tool arguments must be an object")
              :empty-errs-res {:content [{:type "text" :text "ok"}] :isError false}
              :seen [{} {:x 1}]}
             {:absent-res absent-res
              :non-obj-res non-obj-res
              :empty-errs-res empty-errs-res
              :seen @seen})))))

(deftest structured-result-and-plain-maps-test
  (are [input expected] (= expected (tools/map->tool-message input))
    (c/tool-result [(c/text-content "ok")] :structured nil)
    {:content [{:type "text" :text "ok"}] :isError false}

    (c/tool-result "ok" :_meta {:trace "t"})
    {:content [{:type "text" :text "ok"}] :isError false :_meta {:trace "t"}}

    (c/tool-result {:type "vendor/chart" :content [1 2]})
    {:content [{:type "vendor/chart" :content [1 2]}] :isError false}

    (assoc (c/tool-error "oops") :type "vendor/err")
    {:content [{:type "text" :text "oops"}] :isError true :type "vendor/err"}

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
