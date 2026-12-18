(ns org.clojars.roklenarcic.mcp-server.serialization-test
  (:require [babashka.json :as bb-json]
            [clojure.string :as str]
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

(deftest single-line-json-test
  (let [compact "{\"text\":\"first\\r\\nsecond\"}"]
    (is (identical? compact (json-common/single-line-json compact))))
  (is (= " {  \"text\": \"λ\\n🚀\" } "
         (json-common/single-line-json "\r{\r\n\"text\": \"λ\\n🚀\"\n}\r"))))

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
        (is (= [(keyword max-key) long-key] (mapv key-fn [max-key long-key])))))
    (testing "cache bounds across 0, 1-way, 2-way, 4-way, and non-power-of-2 sizes"
      (let [inputs ["method" "params" "id" "arguments" "result" "method" "io.modelcontextprotocol/ui" :kw 42]
            expected [:method :params :id :arguments :result :method "io.modelcontextprotocol/ui" :kw 42]]
        (are [max-entries] (= expected (mapv (json-common/safe-key-fn max-entries) inputs))
          -1
          0
          1
          2
          3
          4
          10)))
    (testing "concurrent lookups under cache overflow stay consistent"
      (let [concurrent-fn (json-common/safe-key-fn 16)
            hot ["jsonrpc" "method" "params" "id" "arguments" "_meta" "progressToken"]
            invalid ["io.modelcontextprotocol/protocolVersion" "a b" "123"]
            inputs (into (into hot invalid) (map #(str "dyn_" %) (range 64)))
            expected (mapv #(if (some #{%} invalid) % (keyword %)) inputs)
            futs (mapv (fn [_]
                         (future
                           (every? (fn [_] (= expected (mapv concurrent-fn inputs))) (range 50))))
                       (range 8))]
        (is (= (vec (repeat 8 true)) (mapv deref futs)))))))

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

(deftest charred-options-and-concurrency-test
  (let [max-key (apply str (repeat 256 "k"))
        long-key (str max-key "k")
        default-serde (charred/serde nil)
        escaped-json (str "{\"\\u0061b\":1,\"a\\nb\":2,\"\":3,\"" max-key "\":4,\"" long-key "\":5}")
        elide-serde (charred/serde {:value-fn (fn [k v] (if (= k :drop) :charred.api/elided v))})
        mutable-serde (charred/serde {:profile :mutable})
        bigdec-serde (charred/serde {:bigdec true})
        write-serde (charred/serde {:escape-slash false :escape-unicode false})
        nil-key-serde (charred/serde {:key-fn nil})
        mutable-val (ser/deserialize mutable-serde "{\"method\":\"ping\",\"io.modelcontextprotocol/v\":\"1\"}")]
    (is (= {:escaped {:ab 1 "a\nb" 2 "" 3 (keyword max-key) 4 long-key 5}
            :elided {:keep 1 "io.modelcontextprotocol/ui" 2}
            :mutable-map? true
            :mutable-entries {:method "ping" "io.modelcontextprotocol/v" "1"}
            :bigdec 1.25M
            :write "{\"path\":\"a/b\",\"city\":\"Malmö\"}"
            :nil-key {"city" "Paris"}}
           {:escaped (ser/deserialize default-serde escaped-json)
            :elided (ser/deserialize elide-serde "{\"keep\":1,\"drop\":9,\"io.modelcontextprotocol/ui\":2}")
            :mutable-map? (instance? java.util.HashMap mutable-val)
            :mutable-entries (into {} mutable-val)
            :bigdec (:n (ser/deserialize bigdec-serde "{\"n\":1.25}"))
            :write (ser/serialize write-serde {:path "a/b" :city "Malmö"})
            :nil-key (ser/deserialize nil-key-serde "{\"city\":\"Paris\"}")})))

  (testing "concurrent parsing across many distinct keys stays consistent and thread-safe"
    (let [serde (charred/serde {})
          payloads (mapv (fn [t]
                           (let [pairs (for [i (range 128)]
                                         (if (zero? (mod i 8))
                                           [(str "ns.example/k_" t "_" i) i]
                                           [(str "key_" t "_" i) i]))
                                 json (str "{"
                                           (str/join
                                            ","
                                            (map (fn [[k v]] (str "\"" k "\":" v)) pairs))
                                           "}")
                                 expected (into {} (map (fn [[k v]]
                                                          [(if (.contains ^String k "/") k (keyword k)) v])
                                                        pairs))]
                             [json expected]))
                         (range 8))
          futs (mapv (fn [[json expected]]
                       (future
                         (every? (fn [_] (= expected (ser/deserialize serde json))) (range 25))))
                     payloads)]
      (is (= (vec (repeat 8 true)) (mapv deref futs))))))

(deftest clj-data-write-value-fast-path-test
  (let [serde (clj-data/serde {})
        write-value @(var clj-data/write-value)
        plain-vec [1 "a" [2 3] {:example/k :example/v}]
        plain-set #{:a :b}
        prim-arr (int-array [1 2 3])
        qual-input {:nested [[1 2] [:example/kw {:example/inner 'example/sym}]]
                    :lazy (map identity [:example/first :plain])
                    :prim prim-arr
                    :obj-arr (object-array ['example/a :plain])}]
    (is (= {:plain-vec-identical? true
            :plain-set-identical? true
            :prim-arr-identical? true
            :decoded {:nested [[1 2] ["example/kw" {"example/inner" "example/sym"}]]
                      :lazy ["example/first" "plain"]
                      :prim [1 2 3]
                      :obj-arr ["example/a" "plain"]}}
           {:plain-vec-identical? (identical? plain-vec (write-value plain-vec))
            :plain-set-identical? (identical? plain-set (write-value plain-set))
            :prim-arr-identical? (identical? prim-arr (write-value prim-arr))
            :decoded (ser/deserialize serde (ser/serialize serde qual-input))}))))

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
