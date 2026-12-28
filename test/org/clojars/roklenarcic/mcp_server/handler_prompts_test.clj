(ns org.clojars.roklenarcic.mcp-server.handler-prompts-test
  (:require [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.prompts :as prompts]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]))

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

(defn- init-ctx [& prompt-specs]
  (test-in/test-server {:prompts prompt-specs}))

(deftest prompts-list-test
  (let [empty-ctx (atom {:handlers {:prompts {}}})
        one-ctx (init-ctx sample-prompt)
        two-ctx (atom {:handlers {:prompts {"prompt1" sample-prompt "prompt2" sample-prompt}}})]
    (is (= {:empty {:prompts []}
            :one {:prompts [{:name "weather-prompt"
                             :description "Get weather information for a location"
                             :arguments [{:name "location"
                                          :description "The location to get weather for"
                                          :required true
                                          :title "Location"}
                                         {:name "units"
                                          :description "Temperature units (optional)"
                                          :required false}]}]}
            :invalid-cursor (c/invalid-params "Invalid cursor")}
           {:empty (prompts/prompts-list (request/create empty-ctx) {})
            :one (prompts/prompts-list (request/create one-ctx) {})
            :invalid-cursor (prompts/prompts-list (request/create two-ctx) {:cursor "page-2"})}))))

(deftest prompts-list-pagination-test
  (testing "prompts sorted and paginated when :page-size is set"
    (let [make-prompt (fn [n] (server/prompt n (fn [_ _] (c/prompt-result n :description n)) :description n))
          ctx (test-in/test-server {:page-size 1})]
      (doseq [n ["zebra" "ant" "monkey"]]
        (server/add-prompt ctx (make-prompt n)))
      (let [p1 (prompts/prompts-list (request/create ctx) {})
            p2 (prompts/prompts-list (request/create ctx) {:cursor (:nextCursor p1)})
            p3 (prompts/prompts-list (request/create ctx) {:cursor (:nextCursor p2)})]
        (is (= [["ant" "ant"] ["monkey" "monkey"] ["zebra" nil]]
               (mapv (fn [p] [(-> p :prompts first :name) (:nextCursor p)]) [p1 p2 p3])))))))

(deftest prompts-get-test
  (let [ctx (init-ctx sample-prompt)]
    (are [params expected] (match? expected (prompts/prompts-get (request/create ctx) params))
      {:name "weather-prompt" :arguments {:location "New York" :units "celsius"}}
      {:description "Weather for New York"
       :messages [{:content {:text "It's sunny in New York (units: celsius)" :type "text"}}]}

      {:name "weather-prompt" :arguments {:location "London"}}
      {:description "Weather for London"
       :messages [{:content {:text "It's sunny in London" :type "text"}}]}

      {:name "non-existent" :arguments {}}
      (c/invalid-params "Prompt non-existent not found"))))

(deftest prompt-validation-and-arg-builder-test
  (testing "prompt-arg builds wire-shaped PromptArgument maps"
    (are [args expected] (= expected (apply server/prompt-arg args))
      ["code"] {:name "code"}
      [:code :description "Source code" :required true :title "Code"]
      {:name "code" :description "Source code" :required true :title "Code"}
      ["opt" :required false :description nil] {:name "opt" :required false})
    (are [args field] (thrown-with-msg? clojure.lang.ExceptionInfo field (apply server/prompt-arg args))
      [nil] #":name"
      ['code] #":name"
      [" " :required "yes"] #":name"
      [:code :required "yes"] #":required"
      ["code" :title 1] #":title"
      ["code" :description []] #":description"))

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
          ctx (init-ctx complex-prompt)]
      (are [arguments] (match? {:description "Complex response" :messages vector?}
                               (prompts/prompts-get (request/create ctx) {:name "complex-prompt" :arguments arguments}))
        {:required-param "test"}
        {:required-param "test" :optional-param "optional-value"}))))

(deftest prompt-complex-responses-test
  (let [rich-prompt (server/prompt "rich-prompt"
                                   (fn [_ _]
                                     (c/prompt-result
                                      [(c/text-content "Text message" {:annotations {:priority 1.0 :audience :user}})
                                       (c/image-content (byte-array [1 2 3]) "image/png" {:annotations {:priority 2.0 :audience :assistant}})
                                       (c/text-content "Simple string")
                                       (c/audio-content (byte-array [4 5 6]) "audio/mp3")]
                                      :description "Rich content response"))
                                   :description "Prompt with rich content")
        resource-prompt (server/prompt "resource-prompt"
                                       (fn [_ _]
                                         (c/prompt-result
                                          [(c/embedded-content (c/resource "JSON data" "text/plain" "resource://example/data")
                                                               {:annotations {:priority 1.0 :audience :user}})]
                                          :description "Resource response"))
                                       :description "Prompt with resource")
        ctx (init-ctx rich-prompt resource-prompt)]
    (is (match? {:rich {:description "Rich content response"
                        :messages [{:role "user" :content {:type "text"}}
                                   {:role "user" :content {:type "image"}}
                                   {:role "user" :content {:type "text"}}
                                   {:role "user" :content {:type "audio"}}]}
                 :resource {:description "Resource response"
                            :messages [{:role "user"
                                        :content {:type "resource"
                                                  :resource {:uri "resource://example/data"
                                                             :text "JSON data"}}}]}}
                {:rich (prompts/prompts-get (request/create ctx) {:name "rich-prompt" :arguments {}})
                 :resource (prompts/prompts-get (request/create ctx) {:name "resource-prompt" :arguments {}})}))))

(deftest prompt-error-handling-test
  (testing "missing name parameter and plain-string prompt result"
    (let [ctx (init-ctx sample-prompt (server/prompt "string-prompt" (fn [_ _] "plain-string")))]
      (is (= {:missing-name (c/invalid-params "Prompt null not found")
              :plain-string {:messages [{:role "user" :content {:type "text" :text "plain-string"}}]}}
             {:missing-name (prompts/prompts-get (request/create ctx) {:arguments {}})
              :plain-string (prompts/prompts-get (request/create ctx) {:name "string-prompt" :arguments {}})}))))

  (testing "a handler result that is not a message sequence is an internal error"
    (are [ret] (= (c/internal-error "Prompt handler returned an invalid result")
                  (prompts/prompts-get (request/create (init-ctx (server/prompt "bad" (fn [_ _] ret) :description "Bad"))) {:name "bad" :arguments {}}))
      42
      {:not :a-message}
      nil)))

(deftest prompt-message-conversion-test
  (testing "Message extraction from various response types"
    (let [text-content (c/text-content "Hello" {:annotations {:priority 1.0 :audience :user}})
          wire-content {:annotations {:audience ["user"] :priority 1.0} :text "Hello" :type "text"}]
      (are [arg result]
           (= result (prompts/get-prompt-result arg))
        (c/prompt-result [text-content] :description "Test")
        {:description "Test" :messages [{:role "user" :content wire-content}]}

        {:description "Plain" :messages [{:role "user" :content {:type "text" :text "Plain"}}]}
        {:description "Plain" :messages [{:role "user" :content {:type "text" :text "Plain"}}]}

        text-content
        {:messages [{:role "user" :content wire-content}]}

        [text-content]
        {:messages [{:role "user" :content wire-content}]}

        (c/message :assistant text-content)
        {:messages [{:role "assistant" :content wire-content}]}

        (c/prompt-result {:type "vendor/list" :messages ["x"]})
        {:messages [{:role "user" :content {:type "vendor/list" :messages ["x"]}}]}

        (c/prompt-result (c/message :user {:type "vendor/card" :role "admin" :content [1 2]}))
        {:messages [{:role "user" :content {:type "vendor/card" :role "admin" :content [1 2]}}]}

        (c/invalid-params "Test error")
        (c/invalid-params "Test error")

        (c/prompt-result [text-content]
                         :description "Test"
                         :_meta {:com.example/trace-id "abc-123" :other-key "v"})
        {:description "Test"
         :messages [{:role "user" :content wire-content}]
         :_meta {:com.example/trace-id "abc-123" :other-key "v"}}))))

(deftest prompts-get-validation-test
  (let [ctx (init-ctx sample-prompt)]
    (are [arguments expected] (match? expected (prompts/prompts-get (request/create ctx) {:name "weather-prompt" :arguments arguments}))
      {:units "celsius"}
      (c/invalid-params "Missing required prompt arguments" {:missing ["location"]})

      {"location" "London"}
      {:messages vector?}

      ["London"]
      (c/invalid-params "Prompt arguments must be an object"))))

(deftest prompts-get-rejects-non-string-values-test
  (let [handler (fn [_ _] (throw (AssertionError. "Invalid arguments reached the prompt handler")))
        ctx (init-ctx (assoc sample-prompt :handler handler))]
    (are [arguments] (= (c/invalid-params "Prompt argument values must be strings")
                        (prompts/prompts-get (request/create ctx) {:name "weather-prompt" :arguments arguments}))
      {:location ["London"]}
      {"location" 42}
      {:location nil}
      {:location "London" :units false}
      {:location "London" :units nil}
      {:location "London" :extra {:key "value"}})))

(deftest prompt-result-element-validation-test
  (testing "elements must be messages, content or resource contents"
    (are [result] (= (c/internal-error "Prompt handler returned an invalid result")
                     (prompts/get-prompt-result result))
      [1]
      [nil]
      [{:a 1}]
      [:keyword]
      [[(c/text-content "nested")]]
      {:description "desc" :messages [1]}
      {:role "user" :content {:a 1}}
      {:type "vendor/card" :role "admin" :content [1 2]}
      {:type "vendor/card" :role "admin" :content {:a 1}}
      {:messages [{:type "vendor/card" :role "admin" :content nil}]}
      {:a 1}
      {}
      42
      nil))

  (testing "messages, content and strings are accepted in a vector or a set"
    (let [text (c/text-content "hi")]
      (is (= {:vec {:messages [{:role "user" :content {:type "text" :text "hi"}}
                               {:role "user" :content {:type "text" :text "plain"}}]}
              :set {:messages [{:role "user" :content {:type "text" :text "hi"}}]}}
             {:vec (prompts/get-prompt-result [(c/message :user text) "plain"])
              :set (prompts/get-prompt-result #{text})})))))
