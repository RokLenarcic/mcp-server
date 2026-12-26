(ns org.clojars.roklenarcic.mcp-server.mcp-headers-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.util Base64 Locale Locale$Category)))

(defn- b64-header [^bytes bs]
  (str "=?base64?" (.encodeToString (Base64/getEncoder) bs) "?="))

(deftest decode-value-test
  (testing "raw header value boundaries and base64 decoding"
    (are [input expected] (= expected (mcp-headers/decode-value input))
      "" ""
      "Paris" "Paris"
      "a\tb ~" "a\tb ~"
      (str (char 0x1F)) ::mcp-headers/invalid
      (str (char 0x7F)) ::mcp-headers/invalid
      "Zürich" ::mcp-headers/invalid
      (b64-header (.getBytes "Zürich" "UTF-8")) "Zürich"
      (b64-header (byte-array [65 -1 66])) "A\uFFFDB"
      "=?base64?%%%?=" ::mcp-headers/invalid)))

(deftest annotation-errors-test
  (testing "names in schema maps are not annotations"
    (are [schema] (= [] (mcp-headers/annotation-errors schema))
      {"properties" {"x-mcp-header" {"type" "string"}}}
      {:patternProperties {"x-mcp-header" {:type "string"}}}
      {"dependentSchemas" {"x-mcp-header" true}}
      {:properties {:nested {:properties {:x-mcp-header {:type "string" :x-mcp-header "Header"}}}}}))
  (testing "a present annotation must have a valid header name"
    (are [property] (= ["x-mcp-header values must be non-empty HTTP field-name tokens"]
                       (mcp-headers/annotation-errors {:properties {:field property}}))
      {:type "string" :x-mcp-header false}
      {"type" "string" "x-mcp-header" nil}))
  (testing "only property maps are walked for reachable annotations"
    (are [properties] (= [] (mcp-headers/header-annotations {:properties properties}))
      true
      "not a map"
      [{:type "string" :x-mcp-header "Header"}])
    (let [field {:type "string" :x-mcp-header "Header"}]
      (are [schema] (= ["x-mcp-header may only be used on properties statically reachable via `properties` from the schema root"]
                       (mcp-headers/annotation-errors schema))
        field
        {:properties {:field {:items field}}}
        {"$defs" {"x-mcp-header" field}}
        {:anyOf [{:properties {:field field}}]}
        {:items [field]}
        {:if true :then {:additionalProperties field}}))))

(deftest tool-registration-ignores-header-like-data-test
  (let [srv (test-in/test-server)
        literal {"x-mcp-header" "sample"}]
    (are [schema] (identical? srv (server/add-tool srv {:name "example" :handler (constantly "ok")
                                                        :inputSchema (assoc schema :type "object")}))
      {:examples [literal]}
      {:$defs {"x-mcp-header" {:type "integer"}}}
      {:properties {:field {:type "object" :default literal :const literal :enum [literal]}}}
      {:x-ui {:properties {:field {:x-mcp-header "sample"}}}})))

(deftest header-names-use-root-locale-test
  (let [default-locale (Locale/getDefault)
        display-locale (Locale/getDefault Locale$Category/DISPLAY)
        format-locale (Locale/getDefault Locale$Category/FORMAT)
        property {:type "integer" :x-mcp-header "ID"}
        tool {:inputSchema {:properties {:id property}}}]
    (try
      (Locale/setDefault (Locale/forLanguageTag "tr-TR"))
      (is (= ["x-mcp-header values must be case-insensitively unique"]
             (mcp-headers/annotation-errors {:properties {:a property :b (assoc property :x-mcp-header "id")}})))
      (is (nil? (#'mcp-headers/param-errors {:headers {"mcp-param-id" "42"}} tool {:id 42})))
      (finally
        (Locale/setDefault default-locale)
        (Locale/setDefault Locale$Category/DISPLAY display-locale)
        (Locale/setDefault Locale$Category/FORMAT format-locale)))))

(deftest validate-string-keyed-params-test
  (let [version era/latest-modern-version
        req {:headers {"mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "weather"
                       "mcp-param-city" "Paris"}}
        parsed {:method "tools/call" :item-type :request
                :params {"name" "weather" "arguments" {"city" "Paris"}
                         "_meta" {era/meta-protocol-version version}}}
        session {:handlers {:tools {"weather" {:inputSchema {:properties {:city {:type "string" :x-mcp-header "City"}}}}}}}]
    (are [message request] (= (some-> message c/header-mismatch) (mcp-headers/validate req request session))
      nil parsed
      "Header mismatch: Mcp-Param-City header value does not match body value"
      (assoc-in parsed [:params "arguments" "city"] "Rome")
      (format "Header mismatch: MCP-Protocol-Version header value '%s' does not match body value '2099-01-01'" version)
      (assoc-in parsed [:params "_meta" era/meta-protocol-version] "2099-01-01"))))

(deftest tool-registration-caches-header-annotations-test
  (let [srv (test-in/test-server)
        tool {:name "weather" :handler (constantly "Sunny")
              :inputSchema {:properties {:city {:type "string" :x-mcp-header "City"}}}}
        validate (fn [header-name]
                   (mcp-headers/validate
                    {:headers {"mcp-protocol-version" era/latest-modern-version "mcp-method" "tools/call"
                               "mcp-name" "weather" header-name "Paris"}}
                    {:method "tools/call" :item-type :request
                     :params {:name "weather" :arguments {:city "Paris"}}}
                    @srv))]
    (server/add-tool srv tool)
    (with-redefs [mcp-headers/header-annotations (fn [& _] (throw (AssertionError. "Unexpected schema walk")))]
      (is (nil? (validate "mcp-param-city"))))
    (swap! (:definition srv) assoc-in [:handlers :tools "weather" :inputSchema :properties :city :x-mcp-header] "Location")
    (is (= [nil (c/header-mismatch "Missing Mcp-Param-Location header")]
           [(validate "mcp-param-location") (validate "mcp-param-city")]))))

(deftest value-matches-test
  (are [type value header expected] (= expected (#'mcp-headers/value-matches? type value header))
    "integer" 3 "3" true
    "integer" 3 "3.0" true
    "integer" 3 "+3" false
    "integer" 100 "1e2" false
    "integer" 3.0 "3" true
    "integer" (float 1234567936) "1234567936" true
    "integer" (biginteger 3) "3.000" true
    "integer" 3N "3" true
    "integer" -3.00M "-3" true
    "integer" 3.5 "3.5" false
    "integer" 3.00000000000000000001M "3" false
    "integer" 3 "3.00000000000000000001" false
    "integer" ##NaN "3" false
    "integer" ##Inf "3" false
    "integer" -9007199254740991 "-9007199254740991.0" true
    "integer" 9007199254740991.0 "9007199254740991" true
    "integer" -9007199254740992 "-9007199254740992" false
    "integer" 9007199254740992.0 "9007199254740992" false
    "integer" "3" "3" false
    "boolean" true "true" true
    "boolean" false "false" true
    "boolean" 0 "true" false
    "boolean" "false" "true" false
    "string" "Paris" "Paris" true
    "string" 3 "3" false))

(deftest param-errors-test
  (let [tool {:inputSchema {"type" "object"
                            "properties" {"city" {"type" "string" "x-mcp-header" "City"}}}}
        errors (fn [header arguments]
                 (#'mcp-headers/param-errors {:headers (cond-> {} header (assoc "mcp-param-city" header))}
                                             tool arguments))]
    (testing "a matching value is accepted under string or keyword keys"
      (are [arguments] (nil? (errors "Paris" arguments))
        {:city "Paris"}
        {"city" "Paris"}))

    (testing "a header is rejected when the body has no value"
      (are [arguments] (= (c/header-mismatch "Header mismatch: Mcp-Param-City header sent but the body has no value")
                          (errors "Paris" arguments))
        nil
        []
        "text"
        {}
        {:other "x"}))

    (testing "a body value needs its header"
      (is (= (c/header-mismatch "Missing Mcp-Param-City header")
             (errors nil {:city "Paris"}))))

    (testing "a value that differs from the body is rejected"
      (is (= (c/header-mismatch "Header mismatch: Mcp-Param-City header value does not match body value")
             (errors "Rome" {:city "Paris"}))))

    (testing "no header and no value is valid"
      (is (nil? (errors nil {}))))))

(deftest nested-nullable-param-test
  (let [tool {:inputSchema {:properties {:options {:properties {:enabled {:type ["boolean" "null"]
                                                                          :x-mcp-header "Enabled"}}}}}}
        errors (fn [value header]
                 (#'mcp-headers/param-errors {:headers (cond-> {} (some? header) (assoc "mcp-param-enabled" header))}
                                             tool {"options" {:enabled value}}))]
    (are [value header message] (= (some-> message c/header-mismatch) (errors value header))
      false "false" nil
      false nil "Missing Mcp-Param-Enabled header"
      false "FALSE" "Header mismatch: Mcp-Param-Enabled header value does not match body value"
      false "=?base64?%%%%?=" "Invalid Mcp-Param-Enabled header value"
      nil nil nil
      nil "false" "Header mismatch: Mcp-Param-Enabled header sent but the body has no value")))
