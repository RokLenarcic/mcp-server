(ns org.clojars.roklenarcic.mcp-server.schema-validators-test
  "Integration tests for the three built-in SchemaValidator adapters."
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel]
            [org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema]
            [org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]))

(def ^:private serde (charred/serde {}))

(def ^:private string-schema {:type "string"})
(def ^:private number-schema {:type "number"})
(def ^:private obj-schema
  {:type "object"
   :properties {:name {:type "string"}
                :age  {:type "number"}}
   :required ["name"]})

(defn- validate [v schema-map data]
  (schema/-validate v schema-map data))

(defn- errors-are-strings? [errs]
  (and (seq errs) (every? string? errs)))

(deftest nil-validator-test
  (are [schema-map data] (nil? (schema/-validate nil schema-map data))
    string-schema 42
    obj-schema {}
    nil nil))

;;; ──────────────────────────────────────────────────────────────
;;; com.networknt/json-schema-validator
;;; ──────────────────────────────────────────────────────────────

(deftest networknt-valid-data-test
  (let [v (nnt/validator)]
    (are [schema-map data] (nil? (validate v schema-map data))
      string-schema "hello"
      number-schema 42
      obj-schema    {:name "Alice" :age 30}
      obj-schema    {:name "Bob"})))

(deftest networknt-invalid-data-test
  (let [v (nnt/validator)]
    (are [schema-map data] (errors-are-strings? (validate v schema-map data))
      string-schema 42
      number-schema "not-a-number"
      obj-schema    {}
      obj-schema    {:name 123})))

(deftest networknt-draft-option-test
  (testing "explicit draft selection still validates correctly"
    (let [v (nnt/validator {:draft :draft-2020-12})]
      (is (= [nil true]
             [(validate v string-schema "ok")
              (boolean (seq (validate v string-schema 0)))]))))
  (testing "unknown draft throws"
    (is (thrown? clojure.lang.ExceptionInfo
                 (nnt/validator {:draft :draft-99})))))

(deftest networknt-unknown-dialect-test
  (is (thrown-with-msg? Exception #"Unknown dialect"
                        (validate (nnt/validator) {:$schema "urn:example:unknown-dialect"} {}))))

;;; ──────────────────────────────────────────────────────────────
;;; com.github.erosb/json-sKema
;;; ──────────────────────────────────────────────────────────────

(deftest skema-valid-data-test
  (let [v (skema/validator)]
    (are [schema-map data] (nil? (validate v schema-map data))
      string-schema "hello"
      number-schema 42
      obj-schema    {:name "Alice" :age 30}
      obj-schema    {:name "Bob"})))

(deftest skema-invalid-data-test
  (let [v (skema/validator)]
    (are [schema-map data] (errors-are-strings? (validate v schema-map data))
      string-schema 42
      number-schema "not-a-number"
      obj-schema    {}
      obj-schema    {:name 123})))

;;; ──────────────────────────────────────────────────────────────
;;; dev.harrel/json-schema
;;; ──────────────────────────────────────────────────────────────

(deftest harrel-valid-data-test
  (let [v (harrel/validator serde)]
    (are [schema-map data] (nil? (validate v schema-map data))
      string-schema "hello"
      number-schema 42
      obj-schema    {:name "Alice" :age 30}
      obj-schema    {:name "Bob"})))

(deftest harrel-invalid-data-test
  (let [v (harrel/validator serde)]
    (are [schema-map data] (errors-are-strings? (validate v schema-map data))
      string-schema 42
      number-schema "not-a-number"
      obj-schema    {}
      obj-schema    {:name 123})))

(deftest harrel-requires-json-serializer-test
  (are [bad-serde] (thrown? clojure.lang.ExceptionInfo (harrel/validator bad-serde))
    nil
    (edn/serde)))

(defn- validators []
  {:harrel (harrel/validator serde) :json-skema (skema/validator) :networknt (nnt/validator)})

(deftest number-and-integer-types-test
  (let [int-schema {:type "integer"}]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (is (= [nil nil nil nil nil true true]
               [(validate v int-schema 42)
                (validate v int-schema 1.0)
                (validate v int-schema 10N)
                (validate v number-schema 1.5M)
                (validate v number-schema 1/2)
                (errors-are-strings? (validate v int-schema 1.5))
                (errors-are-strings? (validate v int-schema "42"))]))))))

(deftest instance-path-test
  (let [nested-schema {:properties {:items {:items {:properties {"a~b/c" number-schema}}}}}]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (are [schema-map data prefix] (let [errors (validate v schema-map data)]
                                        (and (seq errors) (every? #(str/starts-with? % prefix) errors)))
          nested-schema {:items [{"a~b/c" "wrong"}]} "#/items/0/a~0b~1c: "
          number-schema "wrong" "#: ")))))

(deftest malformed-schema-test
  (doseq [[adapter v] (validators)]
    (testing (name adapter)
      (are [schema-map] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: "
                                          (validate v schema-map {}))
        nil [] {:type "strng"} {:required "name"} {:properties {:nested {:minLength -1}}})
      (is (= [nil nil true] [(validate v {} {}) (validate v true {}) (errors-are-strings? (validate v false {}))])))))

(deftest schema-draft-defaults-test
  (let [prefix-schema {:prefixItems [{:type "string"}]}
        explicit-schema (assoc prefix-schema :$schema "https://json-schema.org/draft/2020-12/schema")]
    (is (= [nil true true true true]
           [(validate (nnt/validator {:draft :draft-07}) prefix-schema [42])
            (errors-are-strings? (validate (nnt/validator {:draft :draft-07}) explicit-schema [42]))
            (errors-are-strings? (validate (nnt/validator) prefix-schema [42]))
            (errors-are-strings? (validate (harrel/validator serde) prefix-schema [42]))
            (errors-are-strings? (validate (skema/validator) prefix-schema [42]))]))))

(deftest skema-offline-resolution-test
  (let [v (skema/validator)]
    (testing "local references and bundled metaschemas still resolve"
      (are [schema-map data] (nil? (validate v schema-map data))
        {:$id "https://schemas.example.invalid/tool"
         :$defs {:name string-schema}
         :$ref "#/$defs/name"} "local"
        {:$schema "https://json-schema.org/draft/2020-12/schema#" :type "string"} "bundled"
        {:$ref "https://json-schema.org/draft/2020-12/meta/validation"} {:minLength 1}))
    (testing "no fallback to network or file access"
      (are [schema-map] (thrown-with-msg? clojure.lang.ExceptionInfo #"External JSON Schema URI is not allowed"
                                          (validate v schema-map {}))
        {:$ref "http://127.0.0.1:0/external.json"}
        {:$schema "https://127.0.0.1:0/meta.json"}
        {:$ref "file:///not-a-bundled-schema.json"}))))

(deftest compiled-schema-cache-test
  (let [calls (atom [])
        v (common/validator (fn [s] (swap! calls conj s) s)
                            (fn [_ data] (when-not (string? data) ["not a string"])))]
    (is (= [nil nil true [string-schema]]
           [(validate v string-schema "ok")
            (validate v string-schema "also ok")
            (errors-are-strings? (validate v string-schema 42))
            @calls]))))

(deftest compiled-schema-cache-eviction-test
  (let [calls (atom [])
        v (common/validator (fn [s] (swap! calls conj s) s)
                            (constantly nil))
        schemas (mapv #(assoc string-schema :title (str %)) (range 129))
        check #(validate v % "ok")]
    (run! check (subvec schemas 0 128))
    (run! check (map schemas [0 128 0 1]))
    (is (= (conj schemas (schemas 1)) @calls))))

(deftest simultaneous-schema-compilation-test
  (let [compiling (promise)
        resume (promise)
        calls (atom [])
        v (common/validator (fn [s]
                              (swap! calls conj s)
                              (when (= "slow" s)
                                (deliver compiling true)
                                @resume)
                              s)
                            (constantly nil))
        first-call (future (validate v "slow" {}))]
    (try
      (is (true? (deref compiling 5000 false)))
      (let [same-schema (future (validate v "slow" {}))
            other-schema (future (validate v "fast" {}))]
        (is (nil? (deref other-schema 5000 ::timeout)))
        (deliver resume true)
        (is (= [nil nil ["slow" "fast"]]
               [(deref first-call 5000 ::timeout) (deref same-schema 5000 ::timeout) @calls])))
      (finally (deliver resume true)))))
