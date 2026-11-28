(ns org.clojars.roklenarcic.mcp-server.mcp-headers-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.server.mcp-headers :as mcp-headers])
  (:import (java.util Base64)))

(defn- b64-header [^bytes bs]
  (str "=?base64?" (.encodeToString (Base64/getEncoder) bs) "?="))

(deftest decode-value-test
  (testing "printable ASCII is returned as is"
    (is (= "Paris" (mcp-headers/decode-value "Paris"))))

  (testing "base64 UTF-8 is decoded"
    (is (= "Zürich" (mcp-headers/decode-value (b64-header (.getBytes "Zürich" "UTF-8"))))))

  (testing "malformed UTF-8 is rejected instead of replaced with U+FFFD"
    (is (= ::mcp-headers/invalid (mcp-headers/decode-value (b64-header (byte-array [-1])))))))

(deftest value-matches-test
  (are [type value header expected] (= expected (#'mcp-headers/value-matches? type value header))
    "integer" 3 "3" true
    "integer" 3 "3.0" false
    "integer" 3 "+3" false
    "integer" 100 "1e2" false
    "integer" 3.0 "3" false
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
