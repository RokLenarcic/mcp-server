(ns org.clojars.roklenarcic.mcp-server.schema-validators-test
  "Integration tests for the three built-in SchemaValidator adapters.
  Each adapter is exercised against a real JSON Schema and a real JSON serializer."
  (:require [clojure.string :as str]
            [clojure.test :refer :all]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.schema.harrel :as harrel]
            [org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema]
            [org.clojars.roklenarcic.mcp-server.schema.networknt :as nnt]))

(def ^:private json-impl
  ;; Custom wire serializers need only implement the explicit JSON protocol.
  (let [delegate (charred/serde {})]
    (reify rpc/JSONSerialization
      (json-serialize [_ value] (rpc/json-serialize delegate value))
      (json-deserialize [_ text] (rpc/json-deserialize delegate text)))))

(def ^:private string-schema {:type "string"})
(def ^:private number-schema {:type "number"})
(def ^:private obj-schema
  {:type "object"
   :properties {:name {:type "string"}
                :age  {:type "number"}}
   :required ["name"]})

(defn- validate [v schema data]
  (p/-validate v json-impl schema data))

(defn- errors-are-strings? [errs]
  (and (seq errs) (every? string? errs)))

(deftest nil-validator-test
  (are [schema data] (nil? (p/-validate nil nil schema data))
    string-schema 42
    obj-schema {}
    nil nil))

;;; ──────────────────────────────────────────────────────────────
;;; com.networknt/json-schema-validator
;;; ──────────────────────────────────────────────────────────────

(deftest networknt-valid-data-test
  (let [v (nnt/validator)]
    (are [schema data] (nil? (validate v schema data))
      string-schema "hello"
      number-schema 42
      obj-schema    {:name "Alice" :age 30}
      obj-schema    {:name "Bob"})))          ; age is optional

(deftest networknt-invalid-data-test
  (let [v (nnt/validator)]
    (are [schema data] (errors-are-strings? (validate v schema data))
      string-schema 42
      number-schema "not-a-number"
      obj-schema    {}                        ; missing required "name"
      obj-schema    {:name 123})))            ; wrong type for name

(deftest networknt-draft-option-test
  (testing "explicit draft selection still validates correctly"
    (let [v (nnt/validator {:draft :draft-2020-12})]
      (is (nil?  (validate v string-schema "ok")))
      (is (seq   (validate v string-schema 0)))))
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
    (are [schema data] (nil? (validate v schema data))
      string-schema "hello"
      number-schema 42
      obj-schema    {:name "Alice" :age 30}
      obj-schema    {:name "Bob"})))

(deftest skema-invalid-data-test
  (let [v (skema/validator)]
    (are [schema data] (errors-are-strings? (validate v schema data))
      string-schema 42
      number-schema "not-a-number"
      obj-schema    {}
      obj-schema    {:name 123})))

;;; ──────────────────────────────────────────────────────────────
;;; dev.harrel/json-schema
;;; ──────────────────────────────────────────────────────────────

(deftest harrel-valid-data-test
  (let [v (harrel/validator)]
    (are [schema data] (nil? (validate v schema data))
      string-schema "hello"
      number-schema 42
      obj-schema    {:name "Alice" :age 30}
      obj-schema    {:name "Bob"})))

(deftest harrel-invalid-data-test
  (let [v (harrel/validator)]
    (are [schema data] (errors-are-strings? (validate v schema data))
      string-schema 42
      number-schema "not-a-number"
      obj-schema    {}
      obj-schema    {:name 123})))

(defn- validators []
  {:harrel (harrel/validator) :json-skema (skema/validator) :networknt (nnt/validator)})

(deftest instance-path-test
  (let [schema {:properties {:items {:items {:properties {"a~b/c" number-schema}}}}}]
    (doseq [[adapter v] (validators)]
      (testing (name adapter)
        (are [schema data prefix] (let [errors (validate v schema data)]
                                    (and (seq errors) (every? #(str/starts-with? % prefix) errors)))
          schema {:items [{"a~b/c" "wrong"}]} "#/items/0/a~0b~1c: "
          number-schema "wrong" "#: ")))))

(deftest malformed-schema-test
  (doseq [[adapter v] (validators)]
    (testing (name adapter)
      (are [schema] (thrown-with-msg? clojure.lang.ExceptionInfo #"^Invalid JSON Schema: "
                                      (validate v schema {}))
        nil [] {:type "strng"} {:required "name"} {:properties {:nested {:minLength -1}}})
      (is (= [nil nil true] [(validate v {} {}) (validate v true {}) (errors-are-strings? (validate v false {}))])))))

(deftest schema-draft-defaults-test
  (let [schema {:prefixItems [{:type "string"}]}
        explicit-schema (assoc schema :$schema "https://json-schema.org/draft/2020-12/schema")]
    (is (= [nil true true true true]
           [(validate (nnt/validator {:draft :draft-07}) schema [42])
            (errors-are-strings? (validate (nnt/validator {:draft :draft-07}) explicit-schema [42]))
            (errors-are-strings? (validate (nnt/validator) schema [42]))
            (errors-are-strings? (validate (harrel/validator) schema [42]))
            (errors-are-strings? (validate (skema/validator) schema [42]))]))))

(deftest skema-offline-resolution-test
  (let [v (skema/validator)]
    (testing "local references and bundled metaschemas still resolve"
      (are [schema data] (nil? (validate v schema data))
        {:$id "https://schemas.example.invalid/tool"
         :$defs {:name string-schema}
         :$ref "#/$defs/name"} "local"
        {:$schema "https://json-schema.org/draft/2020-12/schema#" :type "string"} "bundled"
        {:$ref "https://json-schema.org/draft/2020-12/meta/validation"} {:minLength 1}))
    (testing "no fallback to network or file access"
      (are [schema] (thrown-with-msg? clojure.lang.ExceptionInfo #"External JSON Schema URI is not allowed"
                                      (validate v schema {}))
        {:$ref "http://127.0.0.1:0/external.json"}
        {:$schema "https://127.0.0.1:0/meta.json"}
        {:$ref "file:///not-a-bundled-schema.json"}))))

(defn- counting-json-impl [calls]
  (reify rpc/JSONSerialization
    (json-serialize [_ value]
      (when (map? value) (swap! calls conj value))
      (rpc/json-serialize json-impl value))
    (json-deserialize [_ text] (rpc/json-deserialize json-impl text))))

(deftest compiled-schema-cache-test
  (doseq [[adapter v] (validators)]
    (testing (name adapter)
      (let [calls (atom [])
            codec-a (counting-json-impl calls)
            codec-b (counting-json-impl calls)
            check #(p/-validate v %1 string-schema %2)]
        (is (= [nil nil true nil [string-schema string-schema]]
               [(check codec-a "ok") (check codec-a "also ok")
                (errors-are-strings? (check codec-a 42))
                (check codec-b "different codec") @calls]))))))

(deftest compiled-schema-cache-eviction-test
  (let [calls (atom [])
        codec (counting-json-impl calls)
        v (skema/validator)
        schemas (mapv #(assoc string-schema :title (str %)) (range 129))
        check #(p/-validate v codec % "ok")]
    (run! check (subvec schemas 0 128))
    (run! check (map schemas [0 128 0 1]))
    (is (= (conj schemas (schemas 1)) @calls))))

(deftest simultaneous-schema-compilation-test
  (let [compiling (promise)
        resume (promise)
        calls (atom [])
        v (common/validator (fn [schema-json]
                              (swap! calls conj schema-json)
                              (when (= "\"slow\"" schema-json)
                                (deliver compiling true)
                                @resume)
                              schema-json)
                            (constantly nil))
        first-call (future (validate v "slow" {}))]
    (try
      (is (true? (deref compiling 5000 false)))
      (let [same-schema (future (validate v "slow" {}))
            other-schema (future (validate v "fast" {}))]
        (is (nil? (deref other-schema 5000 ::timeout)))
        (deliver resume true)
        (is (= [nil nil ["\"slow\"" "\"fast\""]]
               [(deref first-call 5000 ::timeout) (deref same-schema 5000 ::timeout) @calls])))
      (finally (deliver resume true)))))
