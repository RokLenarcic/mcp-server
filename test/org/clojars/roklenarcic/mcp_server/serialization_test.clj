(ns org.clojars.roklenarcic.mcp-server.serialization-test
  (:require [babashka.json :as bb-json]
            [clojure.test :refer [deftest is are testing]]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.babashka :as babashka]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.json.clj-data :as clj-data]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.json.jsonista :as jsonista]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization.fast-edn :as fast-edn]
            [org.clojars.roklenarcic.mcp-server.serialization.nippy :as nippy]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]))

(def value {:a 1 :b "x" :c [1 2 {:d #{:e}}] :f nil :g 1.5 :h 'sym :i false})

(def ^:private json-adapters
  {:babashka (babashka/serde {}) :charred (charred/serde {}) :cheshire (cheshire/serde {})
   :clj-data (clj-data/serde {}) :jsonista (jsonista/serde {})})

(deftest json-protocol-test
  (doseq [[adapter serde] json-adapters]
    (testing (name adapter)
      (let [v {:text "hello" :items [1 false nil]}
            encoded (ser/serialize serde v)]
        (is (= {:serializer? true :decoded v :throws? true}
               {:serializer? (satisfies? ser/Serializer serde)
                :decoded (ser/deserialize serde encoded)
                :throws? (try (ser/deserialize serde "{\"a\"") false
                              (catch Exception _ true))}))))))

(deftest non-json-serializers-rejected-as-server-serde-test
  (are [serde] (thrown? clojure.lang.ExceptionInfo
                        (server/create-server {:server-info (server/server-info "t" "1")
                                               :serde serde}))
    (edn/serde)
    (fast-edn/serde)
    (nippy/serde)))

(deftest json-preserves-namespaces-test
  (doseq [[adapter serde] json-adapters]
    (testing (name adapter)
      (are [value expected] (= expected (ser/deserialize serde (ser/serialize serde value)))
        :example/kw "example/kw"
        'example/sym "example/sym"
        {:example/key :example/kw, 'example/sym ['example/nested {:example/key :value}], :key 'sym}
        {"example/key" "example/kw", "example/sym" ["example/nested" {"example/key" "value"}], :key "sym"}))))

(deftest safe-key-fn-test
  (let [key-fn (json-common/safe-key-fn 4)]
    (are [input expected] (= expected (key-fn input))
      "city" :city
      "_meta" :_meta
      "progressToken" :progressToken
      "x-mcp-header" :x-mcp-header
      "a_1-b2" :a_1-b2
      "_" :_
      "" ""
      "123" "123"
      "-flag" "-flag"
      "a b" "a b"
      "foo.bar" "foo.bar"
      "$schema" "$schema"
      ":foo" ":foo"
      "io.modelcontextprotocol/protocolVersion" "io.modelcontextprotocol/protocolVersion"
      "text/html" "text/html"
      "a/b/c" "a/b/c"
      "/etc/hosts" "/etc/hosts"
      "foo/" "foo/"
      "https://example.com/a" "https://example.com/a"
      :already-keyword :already-keyword)
    (testing "bounded cache continues to convert keys past max-entries"
      (let [ks (mapv #(str "key_" %) (range 20))]
        (is (= (mapv keyword ks) (mapv key-fn ks)))))
    (testing "identifier keys longer than 256 characters stay strings"
      (let [max-key (apply str (repeat 256 "k"))
            long-key (str max-key "k")]
        (is (= [(keyword max-key) long-key] (mapv key-fn [max-key long-key])))))))

(deftest json-safe-key-fn-adapters-test
  (let [raw-json (str "{"
                      "\"method\":\"tools/call\","
                      "\"_meta\":{"
                      "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                      "\"progressToken\":\"t1\","
                      "\"\":1,"
                      "\"a b\":2,"
                      "\"https://example.com/x\":3,"
                      "\"a/b/c\":4,"
                      "\"/etc/hosts\":5,"
                      "\":foo\":6,"
                      "\"123\":7,"
                      "\"$schema\":8,"
                      "\"foo.bar\":9"
                      "},"
                      "\"x-mcp-header\":\"v\""
                      "}")
        expected {:method "tools/call"
                  :_meta {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
                          :progressToken "t1"
                          "" 1
                          "a b" 2
                          "https://example.com/x" 3
                          "a/b/c" 4
                          "/etc/hosts" 5
                          ":foo" 6
                          "123" 7
                          "$schema" 8
                          "foo.bar" 9}
                  :x-mcp-header "v"}]
    (doseq [[adapter serde] json-adapters]
      (testing (name adapter)
        (let [decoded (ser/deserialize serde raw-json)]
          (is (= {:decoded expected
                  :edn-round-trip expected
                  :fast-edn-round-trip expected}
                 {:decoded decoded
                  :edn-round-trip (ser/deserialize (edn/serde) (ser/serialize (edn/serde) decoded))
                  :fast-edn-round-trip (ser/deserialize (fast-edn/serde) (ser/serialize (fast-edn/serde) decoded))})))))))

(deftest json-key-fn-override-test
  (let [raw "{\"city\":\"Paris\",\"io.modelcontextprotocol/ui\":1}"]
    (are [serde expected] (= expected (ser/deserialize serde raw))
      (charred/serde {:key-fn identity}) {"city" "Paris" "io.modelcontextprotocol/ui" 1}
      (charred/serde {:key-fn keyword}) {:city "Paris" :io.modelcontextprotocol/ui 1}
      (clj-data/serde {:key-fn identity}) {"city" "Paris" "io.modelcontextprotocol/ui" 1}
      (babashka/serde {:key-fn identity}) {"city" "Paris" "io.modelcontextprotocol/ui" 1}
      (jsonista/serde {:decode-key-fn false}) {"city" "Paris" "io.modelcontextprotocol/ui" 1}
      (jsonista/serde {:decode-key-fn true}) {:city "Paris" :io.modelcontextprotocol/ui 1})))

(deftest clj-data-custom-writer-options-test
  (let [serde (clj-data/serde {:encode-key-fn name
                               :value-fn (fn transform [k v]
                                           (case k
                                             :example/replace (if (= :old/value v) [:new/value] v)
                                             :example/omit transform
                                             v))})
        encoded (ser/serialize serde {:example/replace :old/value :example/omit 1
                                      :example/array (object-array ['example/sym :example/kw])})]
    (is (= {:replace ["new/value"] :array ["example/sym" "example/kw"]}
           (ser/deserialize (clj-data/serde {}) encoded)))))

(deftest json-key-options-are-directional-test
  (with-redefs [bb-json/get-provider (constantly 'org.clojure/data.json)]
    (doseq [make-serde [clj-data/serde babashka/serde]]
      (let [opts {:key-fn keyword :escape-unicode false :escape-slash false}
            value {:example/city "Malmö"}
            codec (make-serde opts)]
        (is (= ["{\"example/city\":\"Malmö\"}" value "{\"city\":\"Malmö\"}"]
               [(ser/serialize codec value)
                (ser/deserialize codec "{\"example/city\":\"Malmö\"}")
                (ser/serialize (make-serde (assoc opts :encode-key-fn name)) value)]))))))

(deftest json-parse-edge-cases-test
  (doseq [[adapter serde] json-adapters]
    (testing (name adapter)
      (are [input] (thrown? Exception (ser/deserialize serde input))
        nil "" " \n\r\t" "[1," "{\"k\":")
      (is (= [nil "" []] (mapv #(ser/deserialize serde %) [" null " "\"\"" "[]"]))))))

(deftest charred-propagates-key-conversion-exceptions-and-parse-string-handles-them-test
  (let [failure (IllegalArgumentException. "bad key")
        serde (charred/serde {:key-fn (fn [_] (throw failure))})]
    (is (= [true :error -32700 "bad key"]
           [(try (ser/deserialize serde "{\"x\":1}") false
                 (catch Exception e (identical? failure e)))
            (:item-type (rpc/parse-string "{\"x\":1}" serde))
            (get-in (rpc/parse-string "{\"x\":1}" serde) [:error :code])
            (get-in (rpc/parse-string "{\"x\":1}" serde) [:error :data])]))))

(deftest custom-serializer-implementation-test
  (let [delegate (charred/serde {})
        serde (reify ser/Serializer
                (serialize [_ value] (ser/serialize delegate value))
                (deserialize [_ text] (ser/deserialize delegate text)))]
    (is (= {:method "tools/list" :response {:ok true} :notification {:method "notifications/test"}}
           {:method (:method (rpc/parse-string "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}" serde))
            :response (ser/deserialize serde (:body (http-util/json-resp 200 {:ok true} serde)))
            :notification (let [sent (atom nil)]
                            (rpc/send-notification (atom {:serde serde
                                                          :org.clojars.roklenarcic.mcp-server/send-to-client #(reset! sent %)})
                                                   "notifications/test" nil)
                            (select-keys (ser/deserialize serde @sent) [:method]))}))))

(deftest round-trip-test
  (are [serde] (= value (ser/deserialize serde (ser/serialize serde value)))
    (edn/serde)
    (fast-edn/serde)
    (nippy/serde)))

(deftest nil-value-test
  (doseq [serde (concat (vals json-adapters) [(edn/serde) (fast-edn/serde) (nippy/serde)])]
    (is (= [true nil] [(try (ser/deserialize serde nil) false
                            (catch Exception _ true))
                       (ser/deserialize serde (ser/serialize serde nil))]))))

(deftest nippy-base64url-test
  (is (re-matches #"[A-Za-z0-9_-]+" (ser/serialize (nippy/serde) value))))

(deftest edn-printer-bindings-test
  (are [serde] (= value
                  (ser/deserialize serde
                                   (binding [*print-length* 1 *print-level* 1
                                             *print-readably* false *print-dup* true]
                                     (ser/serialize serde value))))
    (edn/serde)
    (fast-edn/serde)))

(deftest edn-metadata-and-namespace-printing-test
  (doseq [serde [(edn/serde) (fast-edn/serde)]]
    (let [value (with-meta {:example/key "text"} {:unreadable (Object.)})
          encoded (binding [*print-meta* true *print-namespace-maps* true
                            *print-length* 1 *print-level* 1
                            *print-readably* false *print-dup* true]
                    (ser/serialize serde value))
          decoded (ser/deserialize serde encoded)]
      (is (= {:encoded "{:example/key \"text\"}" :decoded value :metadata nil}
             {:encoded encoded :decoded decoded :metadata (meta decoded)})))))

(deftest json-is-lossy-test
  (testing "the JSON serializers implement the same protocol, but do not preserve Clojure types"
    (is (= {:a 1 :c [1 2 {:d ["e"]}]}
           (ser/deserialize (charred/serde {}) (ser/serialize (charred/serde {}) {:a 1 :c [1 2 {:d #{:e}}]}))))))

(deftest malformed-input-test
  (are [serde s] (thrown? Exception (ser/deserialize serde s))
    (edn/serde) "{:a"
    (fast-edn/serde) "{:a"
    (nippy/serde) "not-nippy"
    (nippy/serde) "!!!"
    (charred/serde {}) "{\"a\""))

(deftest edn-nil-opts-test
  (is (= {:a 1} (ser/deserialize (edn/serde nil) "{:a 1}"))))

(deftest deeply-nested-edn-throws-parse-exception-test
  (let [nested (str (apply str (repeat 50000 "[")) (apply str (repeat 50000 "]")))]
    (is (thrown? clojure.lang.ExceptionInfo (ser/deserialize (edn/serde) nested)))))
