(ns org.clojars.roklenarcic.mcp-server.schema-validators-test
  "Integration tests for the three built-in SchemaValidator adapters."
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel]
            [org.clojars.roklenarcic.mcp-server.schema.harrel.nodes :as nodes]
            [org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema]
            [org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn])
  (:import (com.networknt.schema InvalidSchemaException SchemaException)
           (dev.harrel.jsonschema JsonNode MetaSchemaResolvingException)
           (java.io File)
           (java.math BigInteger)
           (java.util.concurrent.atomic AtomicInteger AtomicLong)))

(def ^:private serde (charred/serde {}))

(def ^:private string-schema {:type "string"})
(def ^:private number-schema {:type "number"})
(def ^:private obj-schema
  {:type "object"
   :properties {:name {:type "string"}
                :age  {:type "number"}}
   :required ["name"]})

(defn- validate [v schema-map data]
  (schema/-validate v (schema/-prepare v schema-map) data))

(defn- errors-are-strings? [errs]
  (and (seq errs) (every? string? errs)))

(deftest nil-validator-test
  (are [schema-map data] (nil? (validate nil schema-map data))
    string-schema 42
    obj-schema {}
    nil nil))

(defn- validators []
  {:harrel (harrel/validator serde) :json-skema (skema/validator) :networknt (nnt/validator)})

(deftest valid-and-invalid-data-test
  (doseq [[adapter v] (validators)]
    (testing (str (name adapter) " accepts valid data")
      (are [schema-map data] (nil? (validate v schema-map data))
        string-schema "hello"
        number-schema 42
        obj-schema    {:name "Alice" :age 30}
        obj-schema    {:name "Bob"}))
    (testing (str (name adapter) " rejects invalid data with string errors")
      (are [schema-map data] (errors-are-strings? (validate v schema-map data))
        string-schema 42
        number-schema "not-a-number"
        obj-schema    {}
        obj-schema    {:name 123}))))

(deftest networknt-options-and-dialect-test
  (testing "explicit draft selection still validates correctly"
    (let [v (nnt/validator {:draft :draft-2020-12})
          prepared (schema/-prepare v string-schema)]
      (is (= [nil true]
             [(schema/-validate v prepared "ok")
              (boolean (seq (schema/-validate v prepared 0)))]))))
  (testing "invalid options throw"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (nnt/validator opts))
      {:draft :draft-99}
      {:draf :draft-07}
      :not-a-map))
  (testing "unknown dialect throws"
    (is (thrown-with-msg? Exception #"Unknown dialect"
                          (schema/-prepare (nnt/validator) {:$schema "urn:example:unknown-dialect"})))))

(deftest harrel-serde-validation-test
  (let [kebab #(str/lower-case (str/replace % #"([a-z])([A-Z])" "$1-$2"))]
    (are [bad-serde] (thrown? clojure.lang.ExceptionInfo (harrel/validator bad-serde))
      nil
      (edn/serde)
      (charred/serde {:key-fn kebab})
      (charred/serde {:key-fn str/lower-case})
      (charred/serde {:key-fn #(keyword "custom.ns" %)}))))

(deftest harrel-scalar-errors-test
  (let [h (harrel/validator serde)]
    (are [constraint valid invalid] (let [p (schema/-prepare h {:$defs {:value constraint}
                                                                :$ref "#/$defs/value"})]
                                      (= [nil true]
                                         [(schema/-validate h p valid)
                                          (errors-are-strings? (schema/-validate h p invalid))]))
      {:const false} false true
      {:const 1.5} 1.50M 1.6M
      {:enum [true 1.50M 1/4 nil]} 1.5 "other")))

(deftest canonical-number-test
  (doseq [[adapter v] (select-keys (validators) [:harrel :json-skema])]
    (testing (name adapter)
      (let [unique (schema/-prepare v {:uniqueItems true})
            integers (schema/-prepare v {:type "integer"})]
        (are [items] (errors-are-strings? (schema/-validate v unique items))
          [1 1.0]
          [1.50M 1.5M]
          [1.0e-5 0.00001M]
          [1.0e-8 0.000000010M]
          [0.00M -0.0]
          [{:n 1e20} {:n 100000000000000000000N}])
        (is (nil? (schema/-validate v unique [1.5M 1.5000000000000001M
                                              9007199254740992 9007199254740993])))
        (are [n valid?] (= valid? (nil? (schema/-validate v integers n)))
          1230 true
          1e20 true
          1.23e20 true
          1e-8 false
          1.23e-8 false)
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"JSON integer expansion exceeds limit"
                              (schema/-validate v unique [1E10001M 1])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"JSON integer expansion exceeds limit"
                              (schema/-prepare v {:const 1E10001M})))))))

(deftest json-skema-max-scale-test
  (let [v (skema/validator)]
    (are [n] (= [nil true nil true]
                [(validate v number-schema n)
                 (errors-are-strings? (validate v {:type "integer"} n))
                 (validate v {:const n} n)
                 (errors-are-strings? (validate v {:uniqueItems true} [n n]))])
      1E-2147483646M
      1E-2147483647M
      -9E-2147483647M)))

(deftest number-and-integer-types-test
  (let [int-schema {:type "integer"}
        big-long 9007199254740993
        big-atomic (AtomicLong. big-long)
        overflow-ratio (/ (.pow BigInteger/TEN 400) 3)]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (is (= [nil nil nil nil nil nil nil nil true true]
               [(validate v int-schema 42)
                (validate v int-schema (AtomicInteger. 42))
                (validate v int-schema big-atomic)
                (validate v {:const big-long} big-atomic)
                (validate v int-schema 1.0)
                (validate v int-schema 10N)
                (validate v number-schema 1.5M)
                (validate v number-schema 1/2)
                (errors-are-strings? (validate v int-schema 1.5))
                (errors-are-strings? (validate v int-schema "42"))]))
        (when-not (= :json-skema adapter)
          (is (errors-are-strings? (validate v {:maximum (dec big-long)} big-atomic))))
        (are [bad-num] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Non-finite number"
                                         (validate v number-schema bad-num))
          Double/NaN
          Double/POSITIVE_INFINITY
          Float/NEGATIVE_INFINITY
          overflow-ratio)))))

(deftest conversion-errors-test
  (doseq [[adapter v] (validators)]
    (testing (name adapter)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Duplicate JSON object key: "
                            (schema/-prepare v {:type "integer" "type" "string"})))
      (let [prepared (schema/-prepare v {:type "object"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Duplicate JSON object key: "
                              (schema/-validate v prepared {:a 1 "a" 2})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Unsupported JSON value: "
                              (schema/-validate v prepared {:a {:b (Object.)}})))))))

(deftest instance-path-test
  (let [nested-schema {:properties {:items {:items {:properties {"a~b/c" number-schema}}}}}]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (are [schema-map data prefix] (let [errors (validate v schema-map data)]
                                        (and (seq errors) (every? #(str/starts-with? % prefix) errors)))
          nested-schema {:items [{"a~b/c" "wrong"}]} "#/items/0/a~0b~1c: "
          number-schema "wrong" "#: ")))))

(deftest bounded-argument-diagnostics-test
  (let [long-key (str "field-" (.repeat "🍎" 1000) "-end")
        input-schema {:additionalProperties {:items {:properties {"a/b" string-schema}}}}
        items (vec (repeat 50 {"a/b" 4}))]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (let [prepared (schema/-prepare v input-schema)
              short (schema/-validate v prepared {:items items})
              long-paths (schema/-validate v prepared {long-key items})]
          (is (= 10 (count short)))
          (is (and (seq long-paths)
                   (<= (reduce + (map count long-paths)) 4096)
                   (every? (fn [^String message]
                             (and (<= (count message) 1024)
                                  (.canEncode (.newEncoder java.nio.charset.StandardCharsets/UTF_8) message)
                                  (re-find #"^#/field-.*….*-end/\d+/a~1b: .*string" message)))
                           long-paths))))
        (testing "failed alternatives do not turn a valid input into a tool error"
          (is (nil? (validate v {:items {:anyOf [string-schema number-schema]}} (vec (range 50))))))
        (testing "schema preparation still reports the full path"
          (is (thrown-with-msg? Exception (re-pattern long-key)
                                (schema/-prepare v {:properties {long-key {:type "invalid"}}}))))))))

(deftest harrel-lazy-instance-pointer-test
  (let [factory (nodes/instance-factory serde)
        path "/a~0b~1c/0//🍎"]
    ;; Only enough room for the leaf, not its ancestors or siblings.
    (with-redefs [nodes/max-instance-pointer-chars (count path)]
      (let [root (.wrap factory {"a~b/c" [{"" {"🍎" 1}} 2]})
            ^JsonNode items (.get (.asObject root) "a~b/c")
            ^JsonNode item (.get (.asArray items) 0)
            ^JsonNode nested (.get (.asObject item) "")
            ^JsonNode leaf (.get (.asObject nested) "🍎")]
        (is (= ["" path path] [(.getJsonPointer root) (.getJsonPointer leaf) (.getJsonPointer leaf)]))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"instance path limit" (.getJsonPointer item)))))))

(deftest harrel-instance-snapshot-test
  (testing "deferred wrappers preserve the values seen at wrap time"
    (let [n (AtomicLong. 42)
          values (object-array (conj (vec (range 10)) n))
          root (.wrap (nodes/instance-factory serde) {:items values})
          last-node (fn []
                      (let [^JsonNode items (.get (.asObject root) "items")]
                        (.get (.asArray items) 10)))]
      (.set n 99)
      (aset values 10 nil)
      (let [^JsonNode leaf (last-node)]
        (is (= [42 "/items/10" true]
               [(.asInteger leaf) (.getJsonPointer leaf) (identical? leaf (last-node))])))))
  (testing "unvisited subtrees still undergo conversion checks"
    (let [v (harrel/validator serde)
          prepared (schema/-prepare v {:type "object"})]
      (are [x message] (thrown-with-msg? clojure.lang.ExceptionInfo message
                                         (schema/-validate v prepared {:items [x]}))
        (array-map :a nil "a" 1) #"Duplicate JSON object key"
        Double/NaN #"Non-finite number"
        1E10001M #"JSON integer expansion exceeds limit"
        (Object.) #"Unsupported JSON value"))))

(deftest harrel-instance-pointer-budget-test
  (let [v (harrel/validator serde)
        typed (schema/-prepare v {:properties {:items {:items {:type "integer"}}}})
        alternatives (schema/-prepare v {:properties {:items {:items {:anyOf [string-schema number-schema]}}}})
        limit-error ["Tool arguments exceed the Harrel instance path limit"]]
    ;; /items and /items/0 fit exactly. Harrel also requests paths for
    ;; annotations, even if an alternative succeeds and no errors survive.
    (with-redefs [nodes/max-instance-pointer-chars 14]
      (are [prepared items expected] (= expected (schema/-validate v prepared {:items items}))
        typed (vec (range 1000)) nil
        typed ["x" "y"] limit-error
        alternatives [1 2] limit-error
        alternatives [1] nil)
      (is (str/starts-with? (first (schema/-validate v typed {:items ["x"]})) "#/items/0: ")))))

(deftest malformed-schema-test
  (doseq [[adapter v] (validators)]
    (testing (name adapter)
      (are [schema-map] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: "
                                          (schema/-prepare v schema-map))
        nil [] {:type "strng"} {:required "name"} {:properties {:nested {:minLength -1}}})
      (are [schema-map] (thrown? Exception (schema/-prepare v schema-map))
        {:pattern "["}
        {:properties {:x {:pattern "["}}}
        {:patternProperties {"[" {}}}
        {:$ref "#/$defs/missing"}
        {:properties {:a {:$ref "#/$defs/missing"}}}
        {:not {:$ref "#/$defs/missing"}}
        {:anyOf [{:$ref "#/$defs/missing"} {:type "object"}]})
      (is (= [nil nil true nil nil nil nil]
             [(validate v {} {})
              (validate v true {})
              (errors-are-strings? (validate v false {}))
              (validate v {:format "email"} "not-an-email")
              (validate v {:const {:pattern "["}} {:pattern "["})
              (validate v {:properties {:pattern {:type "string"}}} {:pattern "["})
              (validate v {:const {:$ref "http://[bad"}} {:$ref "http://[bad"})])))))

(deftest referenced-schema-preparation-test
  (doseq [[adapter v] (validators)]
    (testing (name adapter)
      (let [schema-for (fn [target]
                         {:type "object"
                          :components {:schemas {:s target}}
                          :properties {:a {:$ref "#/components/schemas/s"}}})]
        (are [target] (thrown? Exception (schema/-prepare v (schema-for target)))
          {:type "string" :pattern "[unclosed"}
          {:patternProperties {"[" {}}}
          {:$ref "http://[bad"}
          {:$ref "#/missing"}
          {:properties {:nested {:pattern "["}}})
        (is (thrown? Exception
                     (schema/-prepare v (assoc-in (schema-for {:$ref "#/components/other"})
                                                  [:components :other] {:pattern "["}))))
        (let [p (schema/-prepare v (schema-for {:type "string" :pattern "^a"}))]
          (is (= [nil true]
                 [(schema/-validate v p {:a "abc"})
                  (errors-are-strings? (schema/-validate v p {:a "xyz"}))])))))))

(deftest offline-dynamic-ref-test
  (let [id "https://schemas.example.invalid/value"
        resource {:$id id :$dynamicAnchor "node" :type "integer"}
        remote (str id "#node")]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (are [s] (thrown? Exception (schema/-prepare v s))
          {:$dynamicRef id}
          {:properties {:unused {:$dynamicRef remote}}}
          {:$id "https://schemas.example.invalid/tool" :$dynamicRef "value#node"})
        (let [p (schema/-prepare v {:properties {:a {:$dynamicRef remote}}
                                    :$defs {:value resource}})]
          (is (= [nil true]
                 [(schema/-validate v p {:a 1})
                  (errors-are-strings? (schema/-validate v p {:a "hi"}))])))))
    (doseq [[adapter v] (select-keys (validators) [:harrel :networknt])]
      (testing (name adapter)
        (are [s] (thrown? Exception (schema/-prepare v s))
          {:$defs {:unused {:$dynamicRef remote}}}
          {:$ref "#/custom" :custom {:$dynamicRef remote}}
          {:$dynamicRef "classpath:draft/2020-12/schema#node"})
        (are [s] (nil? (validate v s {}))
          {:examples [{:$dynamicRef remote}]}
          {:$dynamicRef "https://json-schema.org/draft/2020-12/meta/validation"}
          {:$schema "http://json-schema.org/draft-07/schema#" :$dynamicRef remote})
        (let [s {:$id "https://schemas.example.invalid/tool"
                 :properties {:a {:$dynamicRef "value#node"}}
                 :$defs {:value (assoc resource :$id "value")}}
              overridden (assoc s :$dynamicAnchor "node" :type "object")]
          (are [schema-map valid invalid]
               (let [p (schema/-prepare v schema-map)]
                 (= [nil true]
                    [(schema/-validate v p {:a valid})
                     (errors-are-strings? (schema/-validate v p {:a invalid}))]))
            s 1 {}
            overridden {} 1))))))

(deftest recursive-ref-preparation-test
  (doseq [[adapter v] (select-keys (validators) [:harrel :networknt])]
    (testing (name adapter)
      (are [ref] (thrown? Exception
                          (schema/-prepare v {:$schema "https://json-schema.org/draft/2019-09/schema"
                                              :$recursiveRef ref}))
        "https://schemas.example.invalid/missing"
        "#/other"))))

(deftest json-skema-pointer-errors-test
  (let [v (skema/validator)]
    (are [s] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: "
                               (schema/-prepare v s))
      {:$ref "#missing"}
      {:$defs {:a false} :$ref "#/$defs/a/b"})))

(deftest harrel-schema-locations-test
  (let [h (harrel/validator serde)
        draft7 {:$schema "http://json-schema.org/draft-07/schema#"}
        draft2019 {:$schema "https://json-schema.org/draft/2019-09/schema"}
        missing {:$ref "#/missing"}]
    (testing "a metaschema reference at the same pointer cannot mask a bad URI"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"#/allOf/0/\$ref: Invalid \$ref URI"
                            (schema/-prepare h {:allOf [{:$ref "http://[bad"}]}))))
    (testing "a document pointer cannot substitute for an unresolved Draft-07 URI"
      (let [s (assoc draft7 :$id "https://example.org/root" :$ref "sub#item"
                     :definitions {:x {:$id "sub#item" :type "integer"}})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"#/\$ref: Resolution of \$ref https://example\.org/sub#item failed"
                              (schema/-prepare h s)))))
    (testing "ordinary references can target both static and dynamic anchors"
      (are [anchor] (let [p (schema/-prepare h {:$ref "sub#item"
                                                :custom {:$id "sub" anchor "item" :type "integer"}})]
                      (= [nil true]
                         [(schema/-validate h p 1)
                          (errors-are-strings? (schema/-validate h p "x"))]))
        :$anchor
        :$dynamicAnchor))
    (testing "only applicable schema keywords are checked, including in nested resources"
      (are [s] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: "
                                 (schema/-prepare h s))
        (assoc draft7 :dependencies {:a missing})
        (assoc draft7 :items [missing])
        {:$defs {:old (assoc draft7 :$id "old" :dependencies {:a missing})}}
        {:prefixItems [missing]}
        {:dependentSchemas {:a missing}}
        {:$dynamicRef "http://[bad"}
        (assoc draft2019 :$recursiveRef "http://[bad")
        {:$ref "#/custom" :custom {:$ref false}}
        {:$ref "#/custom" :custom {:pattern 1}}
        {:$ref "#/custom" :custom {:patternProperties []}}))
    (testing "references into arbitrary containers follow encoded pointers, anchors and cycles"
      (are [s] (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid regex pattern"
                                 (schema/-prepare h s))
        {:$ref "#/custom/0/a%23b" :custom [{"a#b" {:pattern "["}}]}
        {:$ref "#item" :custom {:$anchor "item" :pattern "["}}
        {:$ref "#/custom" :custom {:pattern "["} :examples [{:id "literal"}]}
        (assoc draft7 :$ref "#item" :custom {:$id "#item" :pattern "["})
        {:$dynamicRef "#item" :custom {:$dynamicAnchor "item" :pattern "["}}
        {:$ref "https://schemas.example.invalid/part#/item"
         :custom {:$id "https://schemas.example.invalid/part" :item {:pattern "["}}}
        {:$ref "#/a" :a {:$ref "#/b"} :b {:$ref "#/a" :pattern "["}})
      (is (some? (schema/-prepare h {:$ref "#/a" :a {:$ref "#/b"} :b {:$ref "#/a"}}))))
    (testing "inactive keywords, property dependencies and literal data are not schemas"
      (are [s] (nil? (validate h s {}))
        (assoc draft7 :dependencies {:a ["b"]} :prefixItems [missing] :$dynamicRef "#unknown")
        (assoc draft2019 :$dynamicRef "#unknown")
        {:additionalItems missing :dependencies {:a missing} :$recursiveRef "#"}
        {:examples [missing] :default {:pattern "["} :properties {"$ref" string-schema}}))
    (testing "2019-09 recursive references validate the nested instance"
      (let [p (schema/-prepare h (assoc draft2019 :$recursiveAnchor true :type "object"
                                        :properties {:child {:$recursiveRef "#"}}))]
        (is (= [nil true]
               [(schema/-validate h p {:child {}})
                (errors-are-strings? (schema/-validate h p {:child {:child 1}}))]))))))

(deftest harrel-encoded-ref-test
  (let [h (harrel/validator serde)
        defs {"a" {:type "integer"} "a#b" string-schema "a%23b" {:type "boolean"}
              "a b" string-schema "a/b~c" string-schema}]
    (testing "decode exactly once and keep distinct pointer targets"
      (are [ref valid invalid] (let [p (schema/-prepare h {:$defs defs :$ref ref})]
                                 (= [nil true]
                                    [(schema/-validate h p valid)
                                     (errors-are-strings? (schema/-validate h p invalid))]))
        "#/$defs/a%23b" "ok" 1
        "#/$defs/a%2523b" true "wrong"
        "#/$defs/a%20b" "ok" 1
        "#/$defs/%61~1b~0c" "ok" 1))
    (testing "instance error paths retain the original key"
      (let [s {:$defs defs :properties {"a#b" {:$ref "#/$defs/a%23b"}}}]
        (is (str/starts-with? (first (validate h s {"a#b" 1})) "#/a#b: "))))
    (testing "encoded fragments cannot skip preparation"
      (are [ref] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: .*Resolution of \$ref "
                                   (schema/-prepare h {:$defs defs :$ref ref}))
        "#/$defs/a%23missing"
        "#/$defs/missing%20def"
        "https://schemas.example.invalid/external.json#a%20b"))))

(deftest harrel-dynamic-ref-and-concurrency-test
  (let [h (harrel/validator serde)]
    (testing "unresolved $dynamicRef inside not throws instead of validating"
      (let [prepared (schema/-prepare h {:not {:$dynamicRef "#missing"}})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: .*: Resolution of \$dynamicRef "
                              (schema/-validate h prepared {})))))
    (testing "valid $dynamicAnchor/$dynamicRef and cyclic $ref prepare cleanly"
      (let [dyn-schema {:$id "https://schemas.example.invalid/dyn"
                        :$dynamicAnchor "node"
                        :type "object"
                        :$defs {:sub {:$dynamicRef "#node"}}
                        :properties {:child {:$ref "#/$defs/sub"}}}]
        (is (= [nil true]
               [(validate h dyn-schema {:child {}})
                (some? (schema/-prepare h {:$ref "#"}))]))))
    (testing "concurrent validation on a shared prepared schema is thread-safe"
      (let [prepared (schema/-prepare
                      h
                      {:$defs {:item {:type "object"
                                      :properties {:name {:type "string" :minLength 1}
                                                   :meta {:$ref "https://json-schema.org/draft/2020-12/meta/validation"}}
                                      :required ["name"]}}
                       :type "object"
                       :properties {:items {:type "array" :items {:$ref "#/$defs/item"}}}
                       :required ["items"]})
            futs (mapv (fn [tid]
                         (future
                           (every?
                            (fn [i]
                              (let [valid? (even? i)
                                    data (if valid?
                                           {:items [{:name (str "t" tid "-" i) :meta {:minLength 1}}]}
                                           {:items [{:name "" :meta {:minLength -1}}]})
                                    errs (schema/-validate h prepared data)]
                                (if valid? (nil? errs) (errors-are-strings? errs))))
                            (range 100))))
                       (range 8))]
        (is (every? true? (map deref futs)))))))

(deftest schema-draft-defaults-test
  (let [prefix-schema {:prefixItems [{:type "string"}]}
        explicit-schema (assoc prefix-schema :$schema "https://json-schema.org/draft/2020-12/schema")]
    (is (= [nil true true true true]
           [(validate (nnt/validator {:draft :draft-07}) prefix-schema [42])
            (errors-are-strings? (validate (nnt/validator {:draft :draft-07}) explicit-schema [42]))
            (errors-are-strings? (validate (nnt/validator) prefix-schema [42]))
            (errors-are-strings? (validate (harrel/validator serde) prefix-schema [42]))
            (errors-are-strings? (validate (skema/validator) prefix-schema [42]))]))))

(deftest offline-resolution-test
  (doseq [[adapter v] (validators)]
    (testing (str (name adapter) " resolves local references and bundled metaschemas")
      (are [schema-map data] (nil? (validate v schema-map data))
        {:$id "https://schemas.example.invalid/tool"
         :$defs {:name string-schema}
         :$ref "#/$defs/name"} "local"
        {:$defs {:node {:type "object" :properties {:next {:$ref "#/$defs/node"}}}}
         :$ref "#/$defs/node"} {:next {}}
        {:$schema "https://json-schema.org/draft/2020-12/schema#" :type "string"} "bundled"
        {:$ref "https://json-schema.org/draft/2020-12/meta/validation"} {:minLength 1})))
  (let [{:keys [harrel json-skema networknt]} (validators)
        file (File/createTempFile "mcp-external-schema-" ".json")
        file-uri (str (.toUri (.toPath file)))]
    (try
      (spit file "{\"type\":\"object\"}")
      (doseq [uri ["http://schemas.example.invalid/external.json"
                   "https://schemas.example.invalid/external.json"
                   "classpath:draft/2020-12/schema"
                   "https://json-schema.org/../draft/2020-12/schema"
                   file-uri]]
        (testing (str "external reference " uri)
          (let [schema-map {:$ref uri}]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: #/\$ref: Resolution of \$ref "
                                  (schema/-prepare harrel schema-map)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^External JSON Schema URI is not allowed: "
                                  (schema/-prepare json-skema schema-map)))
            (is (thrown-with-msg? InvalidSchemaException #"is not allowed to be loaded"
                                  (schema/-prepare networknt schema-map))))))
      (finally (.delete file))))
  (testing "unknown external metaschemas are rejected"
    (let [{:keys [harrel json-skema networknt]} (validators)
          schema-map {:$schema "https://schemas.example.invalid/meta.json"}]
      (is (thrown-with-msg? MetaSchemaResolvingException #"^Cannot resolve meta-schema"
                            (schema/-prepare harrel schema-map)))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"^External JSON Schema URI is not allowed: "
                            (schema/-prepare json-skema schema-map)))
      (is (thrown-with-msg? SchemaException #"^Unknown dialect"
                            (schema/-prepare networknt schema-map))))))
