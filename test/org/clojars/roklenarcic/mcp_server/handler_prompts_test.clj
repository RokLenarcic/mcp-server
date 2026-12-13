(ns org.clojars.roklenarcic.mcp-server.handler-prompts-test
  (:require [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as prompts]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def sample-prompt
  (server/prompt "weather-prompt"
                 (fn [_ arguments]
                   (c/prompt-result
                    [(c/text-content
                      (str "It's sunny in " (:location arguments)
                           (when (:units arguments)
                             (str " (units: " (:units arguments) ")")))
                      {:annotations {:priority 1.0 :audience :user}})]
                    :description (str "Weather for " (:location arguments))))
                 :description "Get weather information for a location"
                 :arguments [(server/prompt-arg "location"
                                                :description "The location to get weather for"
                                                :required true
                                                :title "Location")
                             (server/prompt-arg "units"
                                                :description "Temperature units (optional)"
                                                :required false)]))

(deftest prompts-list-test
  (testing "List prompts when none exist"
    (let [ctx (atom {::mcp/handlers {:prompts {}}})]
      (is (= {:prompts []} (prompts/prompts-list ctx {} {})))))

  (testing "List prompts with one prompt (wire-shaped directly from server/prompt)"
    (let [ctx (doto (atom {}) (server/add-prompt sample-prompt))]
      (is (= {:prompts [{:name "weather-prompt"
                         :description "Get weather information for a location"
                         :arguments [{:name "location"
                                      :description "The location to get weather for"
                                      :required true
                                      :title "Location"}
                                     {:name "units"
                                      :description "Temperature units (optional)"
                                      :required false}]}]}
             (prompts/prompts-list ctx {} {})))))

  (testing "List prompts with cursor when pagination is disabled returns invalid cursor"
    (let [ctx (atom {::mcp/handlers {:prompts {"prompt1" sample-prompt
                                               "prompt2" sample-prompt}}})]
      (is (= (c/invalid-params "Invalid cursor")
             (prompts/prompts-list ctx {} {:cursor "page-2"}))))))

(deftest prompts-list-pagination-test
  (testing "prompts sorted and paginated when ::mcp/page-size is set"
    (let [make-prompt (fn [n] (server/prompt n (fn [_ _] (c/prompt-result n :description n)) :description n))
          ctx (atom {::mcp/page-size 1})]
      (doseq [n ["zebra" "ant" "monkey"]]
        (server/add-prompt ctx (make-prompt n)))
      (let [p1 (prompts/prompts-list ctx {} {})
            p2 (prompts/prompts-list ctx {} {:cursor (:nextCursor p1)})
            p3 (prompts/prompts-list ctx {} {:cursor (:nextCursor p2)})]
        (is (= [["ant" "ant"] ["monkey" "monkey"] ["zebra" nil]]
               [[(-> p1 :prompts first :name) (:nextCursor p1)]
                [(-> p2 :prompts first :name) (:nextCursor p2)]
                [(-> p3 :prompts first :name) (:nextCursor p3)]]))))))

(deftest prompts-get-test
  (testing "Get existing prompt with optional and required arguments"
    (let [ctx (doto (atom {::mcp/initialized? true}) (server/add-prompt sample-prompt))]
      (is (match? {:description "Weather for New York"
                   :messages [{:content {:text "It's sunny in New York (units: celsius)"
                                         :type "text"}}]}
                  (prompts/prompts-get ctx {} {:name "weather-prompt"
                                               :arguments {:location "New York"
                                                           :units "celsius"}})))
      (is (match? {:description "Weather for London"
                   :messages [{:content {:text "It's sunny in London"
                                         :type "text"}}]}
                  (prompts/prompts-get ctx {} {:name "weather-prompt"
                                               :arguments {:location "London"}})))))

  (testing "Get non-existent prompt"
    (let [ctx (atom {::mcp/handlers {:prompts {}} ::mcp/initialized? true})]
      (is (match? {:code -32602 :message "Invalid Params" :data "Prompt non-existent not found"}
                  (prompts/prompts-get ctx {} {:name "non-existent" :arguments {}}))))))

(deftest prompt-validation-and-arg-builder-test
  (testing "prompt-arg builds wire-shaped PromptArgument maps"
    (are [args expected] (= expected (apply server/prompt-arg args))
      ["code"] {:name "code"}
      [:code :description "Source code" :required true :title "Code"]
      {:name "code" :description "Source code" :required true :title "Code"}
      ["opt" :required false] {:name "opt" :required false}))

  (testing "Prompt with required and optional arguments"
    (let [complex-prompt (server/prompt "complex-prompt"
                                        (fn [_ arguments]
                                          (c/prompt-result
                                           [(c/text-content
                                             (str "Required: " (:required-param arguments)
                                                  ", Optional: " (:optional-param arguments)))]
                                           :description "Complex response"))
                                        :description "A complex prompt"
                                        :arguments [(server/prompt-arg "required-param" :description "This is required" :required true)
                                                    (server/prompt-arg "optional-param" :description "This is optional" :required false)
                                                    (server/prompt-arg "another-optional" :description "Another optional")])
          ctx (doto (atom {::mcp/initialized? true}) (server/add-prompt complex-prompt))]
      (is (match? {:description "Complex response" :messages vector?}
                  (prompts/prompts-get ctx {} {:name "complex-prompt"
                                               :arguments {:required-param "test"}})))
      (is (match? {:description "Complex response" :messages vector?}
                  (prompts/prompts-get ctx {} {:name "complex-prompt"
                                               :arguments {:required-param "test"
                                                           :optional-param "optional-value"}}))))))

(deftest prompt-complex-responses-test
  (testing "Prompt with multiple content types"
    (let [rich-prompt (server/prompt "rich-prompt"
                                     (fn [_ _]
                                       (c/prompt-result
                                        [(c/text-content "Text message" {:annotations {:priority 1.0 :audience :user}})
                                         (c/image-content (byte-array [1 2 3]) "image/png" {:annotations {:priority 2.0 :audience :assistant}})
                                         (c/text-content "Simple string")
                                         (c/audio-content (byte-array [4 5 6]) "audio/mp3")]
                                        :description "Rich content response"))
                                     :description "Prompt with rich content")
          ctx (doto (atom {::mcp/initialized? true}) (server/add-prompt rich-prompt))]
      (is (match? {:description "Rich content response"
                   :messages [{:role "user" :content {:type "text"}}
                              {:role "user" :content {:type "image"}}
                              {:role "user" :content {:type "text"}}
                              {:role "user" :content {:type "audio"}}]}
                  (prompts/prompts-get ctx {} {:name "rich-prompt" :arguments {}})))))

  (testing "Prompt with resource content"
    (let [resource-prompt (server/prompt "resource-prompt"
                                         (fn [_ _]
                                           (c/prompt-result
                                            [(c/embedded-content (c/resource "JSON data" "text/plain" "resource://example/data")
                                                                 {:annotations {:priority 1.0 :audience :user}})]
                                            :description "Resource response"))
                                         :description "Prompt with resource")
          ctx (doto (atom {::mcp/initialized? true}) (server/add-prompt resource-prompt))]
      (is (match? {:description "Resource response"
                   :messages [{:role "user"
                               :content {:type "resource"
                                         :resource {:uri "resource://example/data"
                                                    :text "JSON data"}}}]}
                  (prompts/prompts-get ctx {} {:name "resource-prompt" :arguments {}}))))))

(deftest prompt-error-handling-test
  (testing "Missing name parameter"
    (let [ctx (doto (atom {::mcp/initialized? true}) (server/add-prompt sample-prompt))]
      (is (match? {:code -32602 :message "Invalid Params"}
                  (prompts/prompts-get ctx {} {:arguments {}})))))

  (testing "Prompt function returning a plain string produces a text message"
    (let [ctx (doto (atom {::mcp/initialized? true})
                (server/add-prompt (server/prompt "string-prompt" (fn [_ _] "plain-string"))))]
      (is (= {:messages [{:role "user" :content {:type "text" :text "plain-string"}}]}
             (prompts/prompts-get ctx {} {:name "string-prompt" :arguments {}}))))))

(deftest prompt-message-conversion-test
  (testing "Message extraction from various response types"
    (let [text-content (c/text-content "Hello" {:annotations {:priority 1.0 :audience :user}})]
      (are [arg result]
           (= result (prompts/get-prompt-result arg))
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
                               :type "text"}}]}
        (c/invalid-params "Test error")
        (c/invalid-params "Test error")
        (c/prompt-result [text-content]
                         :description "Test"
                         :_meta {:com.example/trace-id "abc-123"
                                 :other-key "v"})
        {:description "Test"
         :messages [{:role "user"
                     :content {:annotations {:audience ["user"]
                                             :priority 1.0}
                               :text "Hello"
                               :type "text"}}]
         :_meta {:com.example/trace-id "abc-123"
                 :other-key "v"}}))))

(deftest prompts-get-validation-test
  (let [ctx (doto (atom {::mcp/initialized? true}) (server/add-prompt sample-prompt))]
    (testing "a missing required argument is an invalid params error"
      (is (= (c/invalid-params {:missing ["location"]} "Missing required prompt arguments")
             (prompts/prompts-get ctx {} {:name "weather-prompt" :arguments {:units "celsius"}}))))

    (testing "required arguments are found under string keys"
      (is (contains? (prompts/prompts-get ctx {} {:name "weather-prompt" :arguments {"location" "London"}})
                     :messages)))

    (testing "arguments must be an object"
      (is (= (c/invalid-params "Prompt arguments must be an object")
             (prompts/prompts-get ctx {} {:name "weather-prompt" :arguments ["London"]}))))))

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
      {:role "user" :content {:a 1}}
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
                  (let [ctx (doto (atom {::mcp/initialized? true})
                              (server/add-prompt (server/prompt "bad" (fn [_ _] ret) :description "Bad")))]
                    (prompts/prompts-get ctx {} {:name "bad" :arguments {}})))
      42
      {:not :a-message}
      nil)))
