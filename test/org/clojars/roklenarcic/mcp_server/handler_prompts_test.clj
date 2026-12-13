(ns org.clojars.roklenarcic.mcp-server.handler-prompts-test
  (:require [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as prompts]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def sample-prompt
  (server/prompt "weather-prompt"
                 "Get weather information for a location"
                 {:location "The location to get weather for"}
                 {:units "Temperature units (optional)"}
                 (fn [exchange arguments]
                   (c/prompt-result
                    [(c/text-content
                      (str "It's sunny in " (:location arguments)
                           (when (:units arguments)
                             (str " (units: " (:units arguments) ")")))
                      {:annotations {:priority 1.0 :audience :user}})]
                    :description (str "Weather for " (:location arguments))))))

(deftest prompts-list-test
  (testing "List prompts when none exist"
    (let [session (atom {::mcp/handlers {:prompts {}}})
          result (prompts/prompts-list session {} {})]
      (is (match? {:prompts []} result))))

  (testing "List prompts with one prompt"
    (let [session (atom {::mcp/handlers {:prompts {"weather-prompt" (#'prompts/->prompt sample-prompt)}}})
          result (prompts/prompts-list session {} {})]
      (is (match? {:prompts [{:name "weather-prompt"
                              :description "Get weather information for a location"
                              :arguments [{:name :location
                                           :description "The location to get weather for"
                                           :required true}
                                          {:name :units
                                           :description "Temperature units (optional)"
                                           :required false}]}]}
                  result))))

  (testing "List prompts with cursor when pagination is disabled returns invalid cursor"
    (let [session (atom {::mcp/handlers {:prompts {"prompt1" sample-prompt
                                                   "prompt2" sample-prompt}}})]
      (is (= (c/invalid-params "Invalid cursor")
             (prompts/prompts-list session {} {:cursor "page-2"}))))))

(deftest prompts-list-pagination-test
  (testing "prompts sorted and paginated when ::mcp/page-size is set"
    (let [make-prompt (fn [n] (server/prompt n n {} {} (fn [_ _] (c/prompt-result n :description n))))
          session (atom {::mcp/page-size 1
                         ::mcp/handlers {:prompts {"zebra"  (#'prompts/->prompt (make-prompt "zebra"))
                                                   "ant"    (#'prompts/->prompt (make-prompt "ant"))
                                                   "monkey" (#'prompts/->prompt (make-prompt "monkey"))}}})]
      (let [p1 (prompts/prompts-list session {} {})
            p2 (prompts/prompts-list session {} {:cursor (:nextCursor p1)})
            p3 (prompts/prompts-list session {} {:cursor (:nextCursor p2)})]
        (is (= "ant"    (-> p1 :prompts first :name)))
        (is (= "ant"    (:nextCursor p1)))
        (is (= "monkey" (-> p2 :prompts first :name)))
        (is (= "monkey" (:nextCursor p2)))
        (is (= "zebra"  (-> p3 :prompts first :name)))
        (is (nil? (:nextCursor p3)))))))

(deftest prompts-get-test
  (testing "Get existing prompt"
    (let [session (atom {::mcp/handlers {:prompts {"weather-prompt" sample-prompt}}
                         ::mcp/initialized? true})
          result (prompts/prompts-get session {} {:name "weather-prompt"
                                                  :arguments {:location "New York"
                                                              :units "celsius"}})]
      (is (match? {:description "Weather for New York"
                   :messages [{:content {:text "It's sunny in New York (units: celsius)"
                                         :type "text"}}]}
                  result))))

  (testing "Get prompt with only required arguments"
    (let [session (atom {::mcp/handlers {:prompts {"weather-prompt" sample-prompt}}
                         ::mcp/initialized? true})
          result (prompts/prompts-get session {} {:name "weather-prompt"
                                                  :arguments {:location "London"}})]
      (is (match? {:description "Weather for London"
                   :messages [{:content {:text "It's sunny in London"
                                         :type "text"}}]}
                  result))))

  (testing "Get non-existent prompt"
    (let [session (atom {::mcp/handlers {:prompts {}}
                         ::mcp/initialized? true})
          result (prompts/prompts-get session {} {:name "non-existent"
                                                  :arguments {}})]
      (is (match? {:code -32602
                   :message "Invalid Params"
                   :data "Prompt non-existent not found"}
                  result)))))

(deftest prompt-validation-test
  (testing "Prompt with required and optional arguments"
    (let [complex-prompt (server/prompt "complex-prompt"
                                        "A complex prompt"
                                        {:required-param "This is required"}
                                        {:optional-param "This is optional"
                                         :another-optional "Another optional"}
                                        (fn [exchange arguments]
                                          (c/prompt-result
                                           [(c/text-content
                                             (str "Required: " (:required-param arguments)
                                                  ", Optional: " (:optional-param arguments)))]
                                           :description "Complex response")))
          session (atom {::mcp/handlers {:prompts {"complex-prompt" complex-prompt}}
                         ::mcp/initialized? true})]

      ;; Should succeed with required parameter
      (is (match? {:description "Complex response"
                   :messages vector?}
                  (prompts/prompts-get session {} {:name "complex-prompt"
                                                   :arguments {:required-param "test"}})))

      ;; Should succeed with both required and optional
      (is (match? {:description "Complex response"
                   :messages vector?}
                  (prompts/prompts-get session {} {:name "complex-prompt"
                                                   :arguments {:required-param "test"
                                                               :optional-param "optional-value"}})))))

  (testing "Prompt argument list structure"
    (let [session (atom {::mcp/handlers {:prompts {"complex-prompt"
                                                   (#'prompts/->prompt
                                                    (server/prompt "complex-prompt"
                                                                   "Complex prompt"
                                                                   {:req1 "Required 1" :req2 "Required 2"}
                                                                   {:opt1 "Optional 1" :opt2 "Optional 2"}
                                                                   (fn [e a] (c/prompt-result [] :description "test"))))}}})
          result (prompts/prompts-list session {} {})]
      (is (= {:prompts [{:arguments [{:description "Required 1"
                                      :name :req1
                                      :required true}
                                     {:description "Required 2"
                                      :name :req2
                                      :required true}
                                     {:description "Optional 1"
                                      :name :opt1
                                      :required false}
                                     {:description "Optional 2"
                                      :name :opt2
                                      :required false}]
                         :description "Complex prompt"
                         :name "complex-prompt"}]}
             result)))))

(deftest prompt-complex-responses-test
  (testing "Prompt with multiple content types"
    (let [rich-prompt (server/prompt "rich-prompt"
                                     "Prompt with rich content"
                                     {}
                                     {}
                                     (fn [exchange arguments]
                                       (c/prompt-result
                                        [(c/text-content "Text message" {:annotations {:priority 1.0 :audience :user}})
                                         (c/image-content (byte-array [1 2 3]) "image/png" {:annotations {:priority 2.0 :audience :assistant}})
                                         (c/text-content "Simple string")
                                         (c/audio-content (byte-array [4 5 6]) "audio/mp3")]
                                        :description "Rich content response")))
          session (atom {::mcp/handlers {:prompts {"rich-prompt" rich-prompt}}
                         ::mcp/initialized? true})
          result (prompts/prompts-get session {} {:name "rich-prompt"
                                                  :arguments {}})]
      (is (match? {:description "Rich content response"
                   :messages [{:role "user" :content {:type "text"}}
                              {:role "user" :content {:type "image"}}
                              {:role "user" :content {:type "text"}}
                              {:role "user" :content {:type "audio"}}]}
                  result))))

  (testing "Prompt with resource content"
    (let [resource-prompt (server/prompt "resource-prompt"
                                         "Prompt with resource"
                                         {}
                                         {}
                                         (fn [exchange arguments]
                                           (c/prompt-result
                                            [(c/embedded-content (c/resource "JSON data" "text/plain" "resource://example/data")
                                                                 {:annotations {:priority 1.0 :audience :user}})]
                                            :description "Resource response")))
          session (atom {::mcp/handlers {:prompts {"resource-prompt" resource-prompt}}
                         ::mcp/initialized? true})
          result (prompts/prompts-get session {} {:name "resource-prompt"
                                                  :arguments {}})]
      (is (match? {:description "Resource response"
                   :messages [{:role "user"
                               :content {:type "resource"
                                         :resource {:uri "resource://example/data"
                                                    :text "JSON data"}}}]}
                  result)))))

(deftest prompt-error-handling-test
  (testing "Missing name parameter"
    (let [session (atom {::mcp/handlers {:prompts {"test" sample-prompt}}
                         ::mcp/initialized? true})
          result (prompts/prompts-get session {} {:arguments {}})]
      (is (match? {:code -32602
                   :message "Invalid Params"}
                  result))))

  (testing "Prompt function returning a plain string produces a text message"
    (let [string-prompt (server/prompt "string-prompt"
                                       "Returns a plain string"
                                       {}
                                       {}
                                       (fn [_ _] "plain-string"))
          session (atom {::mcp/handlers {:prompts {"string-prompt" string-prompt}}
                         ::mcp/initialized? true})]
      (is (= {:messages [{:role "user" :content {:type "text" :text "plain-string"}}]}
             (prompts/prompts-get session {} {:name "string-prompt"
                                              :arguments {}}))))))

(deftest prompt-message-conversion-test
  (testing "Message extraction from various response types"
    (let [text-content (c/text-content "Hello" {:annotations {:priority 1.0 :audience :user}})]
      (are [arg result]
           (= result (#'prompts/get-prompt-result arg))
        (c/prompt-result [text-content] :description "Test")
        {:description "Test"
         :messages [{:role "user"
                     :content {:annotations {:audience ["user"]
                                             :priority 1.0}
                               :text "Hello"
                               :type "text"}}]}
        {:description "Plain" :messages [{:role "user" :content {:type "text" :text "Plain"}}]}
        {:description "Plain" :messages [{:role "user" :content {:type "text" :text "Plain"}}]}
        text-content
        {:messages [{:role "user"
                     :content {:annotations {:audience ["user"] :priority 1.0}
                               :text "Hello"
                               :type "text"}}]}
        [text-content]
        {:messages [{:role "user"
                     :content {:annotations {:audience ["user"]
                                             :priority 1.0}
                               :text "Hello"
                               :type "text"}}]}
        (c/message :assistant text-content)
        {:messages [{:role "assistant"
                     :content {:annotations {:audience ["user"] :priority 1.0}
                               :text "Hello"
                               :type "text"}}]})))

  (testing "Error response handling"
    (is (= (c/invalid-params "Test error")
           (#'prompts/get-prompt-result (c/invalid-params "Test error")))))

  (testing ":_meta on prompt result envelope flows through verbatim"
    (let [text-content (c/text-content "Hello" {:annotations {:priority 1.0 :audience :user}})
          resp (c/prompt-result [text-content]
                                :description "Test"
                                :_meta {:com.example/trace-id "abc-123"
                                        :other-key "v"})]
      (is (= {:description "Test"
              :messages [{:role "user"
                          :content {:annotations {:audience ["user"]
                                                  :priority 1.0}
                                    :text "Hello"
                                    :type "text"}}]
              :_meta {:com.example/trace-id "abc-123"
                      :other-key "v"}}
             (#'prompts/get-prompt-result resp))))))

(deftest prompt-preprocessing-test
  (testing "Prompt preprocessing for API response"
    (let [raw-prompt {:name "test-prompt"
                      :description "Test description"
                      :required-args {:param1 "Required param"}
                      :optional-args {:param2 "Optional param"}
                      :handler (fn [e a] nil)}
          processed (#'prompts/->prompt raw-prompt)]
      (is (= {:arguments [{:description "Required param" :name :param1 :required true}
                          {:description "Optional param" :name :param2 :required false}]
              :description "Test description"
              :handler (:handler raw-prompt)
              :name "test-prompt"}
             processed))))

  (testing "Prompt preprocessing preserves keys as-is"
    (let [raw-prompt {:name "test"
                      :description "test"
                      :required-args {}
                      :optional-args {}
                      :some-kebab-key "value"}
          processed (#'prompts/->prompt raw-prompt)]
      ;; Keys are preserved without camelCase transformation
      (is (contains? processed :some-kebab-key)))))

(deftest nil-description-omitted-test
  (is (= {:arguments [{:name "x" :required true} {:name "y" :required false}]}
         (#'prompts/->prompt {:required-args {"x" nil} :optional-args {"y" nil}})))
  (is (= {:messages [{:role "user" :content {:type "text" :text "hi"}}]}
         (prompts/get-prompt-result [(c/text-content "hi")]))))

(deftest prompts-get-validation-test
  (let [prompt (#'prompts/->prompt sample-prompt)
        session (atom {::mcp/handlers {:prompts {"weather-prompt" prompt}}
                       ::mcp/initialized? true})]
    (testing "a missing required argument is an invalid params error"
      (is (= (c/invalid-params {:missing [:location]} "Missing required prompt arguments")
             (prompts/prompts-get session {} {:name "weather-prompt" :arguments {:units "celsius"}}))))

    (testing "required arguments are found under string keys"
      (is (contains? (prompts/prompts-get session {} {:name "weather-prompt" :arguments {"location" "London"}})
                     :messages)))

    (testing "arguments must be an object"
      (is (= (c/invalid-params "Prompt arguments must be an object")
             (prompts/prompts-get session {} {:name "weather-prompt" :arguments ["London"]}))))))

(deftest prompt-result-element-validation-test
  (testing "elements must be messages, content or resource contents"
    (are [result] (= (c/internal-error nil "Prompt handler returned an invalid result")
                     (prompts/get-prompt-result result))
      [1]
      [nil]
      [{:a 1}]
      [:keyword]
      [[(c/text-content "nested")]]
      {:description "desc" :messages [1]}
      {:role "user" :content {:a 1}}))

  (testing "a map, a number or nil as the whole result is rejected"
    (are [result] (= (c/internal-error nil "Prompt handler returned an invalid result")
                     (prompts/get-prompt-result result))
      {:a 1}
      {}
      42
      nil))

  (testing "messages, content and strings are accepted in a vector or a set"
    (let [text (c/text-content "hi")]
      (is (= {:messages [{:role "user" :content {:type "text" :text "hi"}}
                         {:role "user" :content {:type "text" :text "plain"}}]}
             (prompts/get-prompt-result [(c/message :user text) "plain"])))
      (is (= {:messages [{:role "user" :content {:type "text" :text "hi"}}]}
             (prompts/get-prompt-result #{text}))))))

(deftest prompts-get-invalid-result-test
  (testing "a handler result that is not a message sequence is an internal error"
    (are [ret] (= (c/internal-error nil "Prompt handler returned an invalid result")
                  (let [bad (#'prompts/->prompt (server/prompt "bad" "Bad" {} {} (fn [_ _] ret)))
                        session (atom {::mcp/handlers {:prompts {"bad" bad}} ::mcp/initialized? true})]
                    (prompts/prompts-get session {} {:name "bad" :arguments {}})))
      42
      {:not :a-message}
      nil)))
