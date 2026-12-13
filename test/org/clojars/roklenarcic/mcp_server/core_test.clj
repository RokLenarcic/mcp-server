(ns org.clojars.roklenarcic.mcp-server.core-test
  (:require [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.io ByteArrayInputStream)
           (java.util.concurrent CompletableFuture)))

(deftest resource-desc-test
  (testing "Basic resource description creation"
    (is (= {:description "A test file"
            :mimeType "text/plain"
            :name "Test File"
            :uri "file:///test.txt"}
           (c/resource-desc "file:///test.txt" "Test File" "A test file" "text/plain" nil))))

  (testing "Resource description with annotations"
    (is (= {:annotations {:audience ["user" "assistant"] :priority 1.0}
            :mimeType "application/json"
            :name "Web Resource"
            :uri "http://example.com"}
           (c/resource-desc "http://example.com" "Web Resource" nil "application/json"
                            {:audience [:user :assistant] :priority 1.0}))))

  (testing "Resource description with :title (MCP 2025-06-18)"
    (is (= {:description "A test file"
            :mimeType "text/plain"
            :name "test_file"
            :title "Friendly Test File"
            :uri "file:///test.txt"}
           (c/resource-desc "file:///test.txt" "test_file" "A test file" "text/plain" nil
                            :title "Friendly Test File"))))

  (testing "Resource description omits :title when not supplied"
    (is (not (contains? (c/resource-desc "file:///test.txt" "test_file" "A test file" "text/plain" nil)
                        :title)))))

(deftest content-annotations-test
  (are [options expected] (= expected (apply modern/content-annotations options))
    [] {}
    [:audience :user] {:audience ["user"]}
    [:audience :example/reviewer] {:audience ["reviewer"]}
    [:audience [:user :assistant] :priority 0 :last-modified "2026-08-01T00:00:00Z"]
    {:audience ["user" "assistant"] :priority 0 :lastModified "2026-08-01T00:00:00Z"})
  (is (= {"user" 1 "assistant" 1}
         (frequencies (:audience (modern/content-annotations :audience #{:user "assistant"}))))))

(deftest virtual-thread-detection-observes-compile-binding-test
  (let [available? (try
                     (boolean (Class/forName "java.lang.Thread$Builder$OfVirtual"))
                     (catch ClassNotFoundException _ false))]
    (is (= [false available?]
           [(binding [*compile-files* true] (util/runtime-vthreads?))
            (binding [*compile-files* false] (util/runtime-vthreads?))]))))

(deftest content-creation-test
  (let [opts {:annotations {:lastModified "2026-08-01T00:00:00Z"}
              :_meta {"example.org/label" "block"}}
        data (byte-array [1 2 3])
        resource (c/resource "Embedded text" nil "file:///text.txt" :_meta {:label "resource"})]
    (testing "Type-specific protocols expose payloads and Content exposes common fields"
      (are [content payload expected]
           (= [expected (:annotations opts) (:_meta opts)]
              [(payload content) (p/-con-annotations content) (p/-con-meta content)])
        (c/text-content "Hello world" opts) p/-con-text "Hello world"
        (c/image-content data "image/png" opts) (juxt p/-con-data p/-con-mime-type) [data "image/png"]
        (c/audio-content data "audio/mp3" opts) (juxt p/-aud-data p/-aud-mime-type) [data "audio/mp3"]
        (c/embedded-content resource opts) p/-embedded-resource resource))

    (testing "An embedded content block contains a resource but is not one"
      (is (not (satisfies? p/ResourceContents (c/embedded-content resource opts))))
      (is (= {:label "resource"} (p/-res-meta resource)))))

  (testing "Resource link stores a descriptor and exposes its annotations and metadata"
    (let [uri "file:///tmp/bar.json"
          annotations {:priority 0.5 :audience ["user"] :lastModified "2026-08-01T00:00:00Z"}
          metadata {"example.org/label" "link"}
          icons [{:src "https://example.org/icon.png"}]
          descriptor (c/resource-desc uri "bar" "Configuration file" "application/json" annotations
                                      :title "Bar Config" :size 0 :icons icons :_meta metadata)
          fields (juxt p/-link-resource p/-con-annotations p/-con-meta)]
      (is (= {:uri uri :name "bar" :description "Configuration file" :mimeType "application/json"
              :title "Bar Config" :size 0 :icons icons :annotations annotations :_meta metadata}
             descriptor))
      (is (= [descriptor annotations metadata]
             (fields (c/resource-link descriptor))
             (fields (c/resource-link uri "bar" :title "Bar Config" :description "Configuration file"
                                      :mime-type "application/json" :size 0 :icons icons :_meta metadata
                                      :priority 1.0 :audience :assistant :annotations annotations))))
      (is (= [{:uri uri :name "bar"} nil nil]
             (fields (c/resource-link uri "bar")))))))

(deftest resource-test
  (testing "A wrapped resource inherits fields and accepts explicit overrides"
    (let [inner (c/resource "text" "text/plain" "file:///inner" :_meta {:label "inner"})
          fields (juxt p/-res-body p/-res-mime p/-res-uri p/-res-meta)]
      (is (= [["text" "text/plain" "file:///inner" {:label "inner"}]
              ["text" "text/markdown" "file:///outer" {}]]
             (mapv fields [(c/resource inner nil nil)
                           (c/resource inner "text/markdown" "file:///outer" :_meta {})])))))
  (testing "Resource with string content"
    (let [res (c/resource "Hello, World!" "text/plain" "http://example.com/hello.txt")]
      (is (= "Hello, World!" (p/-res-body res)))
      (is (= "text/plain" (p/-res-mime res)))
      (is (= "http://example.com/hello.txt" (p/-res-uri res)))))

  (testing "Resource with byte array"
    (let [data (byte-array [1 2 3 4])
          res (c/resource data "application/octet-stream" nil)]
      (is (= data (p/-res-body res)))
      (is (= "application/octet-stream" (p/-res-mime res)))
      (is (nil? (p/-res-uri res)))))

  (testing "Resource with input stream"
    (let [data (byte-array [10 20 30])
          stream (ByteArrayInputStream. data)
          res (c/resource stream nil "http://example.com/data")]
      (is (= stream (p/-res-body res)))
      (is (= "application/octet-stream" (p/-res-mime res)))
      (is (= "http://example.com/data" (p/-res-uri res)))))

  (testing "Resource with automatic MIME type inference"
    (let [res (c/resource "Text content" nil nil)]
      (is (= "Text content" (p/-res-body res)))
      (is (= "text/plain" (p/-res-mime res)))
      (is (nil? (p/-res-uri res))))))

(deftest message-test
  (testing "Message creation"
    (let [content (c/text-content "Hello" 1.0 :user)
          msg (c/message :assistant content)]
      (is (= :assistant (p/-msg-role msg)))
      (is (= content (p/-msg-content msg)))))

  (testing "Message with different content types"
    (let [image-content (c/image-content (byte-array [1 2 3]) "image/png")
          msg (c/message :user image-content)]
      (is (= :user (p/-msg-role msg)))
      (is (= image-content (p/-msg-content msg))))))

(deftest prompt-response-test
  (testing "Simple prompt response"
    (let [content (c/text-content "Hello" 1.0 :user)
          resp (c/prompt-resp "Test description" [content])]
      (is (= "Test description" (p/-prompt-desc resp)))
      (is (= [content] (p/-prompt-msgs resp)))))

  (testing "Prompt response with multiple messages"
    (let [content1 (c/text-content "First message" 1.0 :user)
          content2 (c/text-content "Second message" 1.0 :assistant)
          resp (c/prompt-resp "Multi-message prompt" [content1 content2])]
      (is (= "Multi-message prompt" (p/-prompt-desc resp)))
      (is (= [content1 content2] (p/-prompt-msgs resp))))))

(deftest completion-response-test
  (testing "Basic completion response (1-arg)"
    (let [resp (c/completion-resp ["option1" "option2" "option3"])]
      (is (= ["option1" "option2" "option3"] (:values resp)))
      (is (= 3 (:total resp)))
      (is (false? (:hasMore resp)))))

  (testing "Completion response with many items (1-arg)"
    (let [many-items (map str (range 150))
          resp (c/completion-resp many-items)]
      (is (= 100 (count (:values resp))))
      (is (= 150 (:total resp)))
      (is (true? (:hasMore resp)))))

  (testing "Completion response with explicit total (2-arg)"
    (let [resp (c/completion-resp ["option1"] 10)]
      (is (= ["option1"] (:values resp)))
      (is (= 10 (:total resp)))
      (is (true? (:hasMore resp)))))

  (testing "Completion response with all parameters (3-arg)"
    (let [resp (c/completion-resp ["option1" "option2"] 5 false)]
      (is (= ["option1" "option2"] (:values resp)))
      (is (= 5 (:total resp)))
      (is (false? (:hasMore resp))))))

(deftest completion-response-has-more-test
  (testing "hasMore is computed against the 100 values returned, not the input size"
    (let [resp (c/completion-resp (map str (range 150)) 150)]
      (is (= {:total 150 :hasMore true} (select-keys resp [:total :hasMore])))
      (is (= 100 (count (:values resp))))))

  (testing "a response whose values are all the total has no more"
    (is (= {:total 3 :hasMore false}
           (select-keys (c/completion-resp ["a" "b" "c"] 3) [:total :hasMore]))))

  (testing "nil total and has-more are omitted from the response"
    (is (= {:values ["a"]} (c/completion-resp ["a"] nil)))))

(deftest error-functions-test
  (testing "Invalid request error"
    (let [error (c/invalid-request "Missing field")]
      (is (instance? org.clojars.roklenarcic.mcp_server.core.JSONRPCError error))
      (is (= -32600 (:code error)))
      (is (= "Invalid Request" (:message error)))
      (is (= "Missing field" (:data error)))))

  (testing "Invalid request error with custom message"
    (let [error (c/invalid-request "Custom data" "Custom message")]
      (is (= -32600 (:code error)))
      (is (= "Custom message" (:message error)))
      (is (= "Custom data" (:data error)))))

  (testing "Invalid params error"
    (let [error (c/invalid-params "Wrong type")]
      (is (= -32602 (:code error)))
      (is (= "Invalid Params" (:message error)))
      (is (= "Wrong type" (:data error)))))

  (testing "Internal error"
    (let [error (c/internal-error "Database error" "Connection failed")]
      (is (= -32603 (:code error)))
      (is (= "Connection failed" (:message error)))
      (is (= "Database error" (:data error)))))

  (testing "Resource not found error"
    (is (= {:code -32002
            :message "Resource Not Found"
            :data {:uri "file:///missing.txt"}}
           (into {} (c/resource-not-found "file:///missing.txt"))))))

(deftest tool-error-test
  (testing "Tool error with single content"
    (let [content (c/text-content "Error occurred" 1.0 :user)
          error (c/tool-error content)]
      (is (= content (p/-err-contents error)))))

  (testing "Tool error with multiple content items"
    (let [content1 (c/text-content "Error: " 1.0 :user)
          content2 (c/text-content "Something went wrong" 1.0 :user)
          error (c/tool-error [content1 content2])]
      (is (= [content1 content2] (p/-err-contents error))))))

(deftest tool-result-test
  (testing "Tool result exposes content and structured payload"
    (let [content (c/text-content "Done")
          structured {:answer 42 :note "ok"}
          result (c/tool-result content structured)]
      (is (= content (p/-result-content result)))
      (is (= structured (p/-result-structured result)))))

  (testing "Tool result with multiple content items"
    (let [contents [(c/text-content "Step 1") (c/text-content "Step 2")]
          structured {:steps 2}
          result (c/tool-result contents structured)]
      (is (= contents (p/-result-content result)))
      (is (= structured (p/-result-structured result))))))

(deftest model-preferences-test
  (testing "Basic model preferences"
    (let [prefs (c/model-preferences [{:name "gpt-4"} {:name "claude-3"}] nil nil)]
      (is (= [{:name "gpt-4"} {:name "claude-3"}] (:hints prefs)))
      (is (nil? (:intelligence-priority prefs)))
      (is (nil? (:speed-priority prefs)))))

  (testing "Model preferences with priorities"
    (let [prefs (c/model-preferences [] 0.8 0.2)]
      (is (= [] (:hints prefs)))
      (is (= 0.8 (:intelligence-priority prefs)))
      (is (= 0.2 (:speed-priority prefs))))))

(deftest sampling-request-test
  (testing "Basic sampling request"
    (let [content (c/text-content "Hello" 1.0 :user)
          prefs (c/model-preferences [{:name "gpt-4"}] nil nil)
          req (c/sampling-request [content] prefs "System prompt" 1000)]
      (is (= [content] (:messages req)))
      (is (= prefs (:model-preferences req)))
      (is (= "System prompt" (:system-prompt req)))
      (is (= 1000 (:max-tokens req)))))

  (testing "Sampling request with minimal parameters"
    (let [req (c/sampling-request [] nil nil nil)]
      (is (= [] (:messages req)))
      (is (nil? (:model-preferences req)))
      (is (nil? (:system-prompt req)))
      (is (nil? (:max-tokens req))))))

(deftest protocol-implementation-test
  (testing "Strings, byte arrays, and streams implement ResourceContents"
    (are [body mime-type]
         (let [resource body]
           (= [resource mime-type nil nil]
              ((juxt p/-res-body p/-res-mime p/-res-uri p/-res-meta) resource)))
      "Hello, World!" "text/plain"
      (byte-array [1 2 3 4]) "application/octet-stream"
      (ByteArrayInputStream. (byte-array [10 20 30])) "application/octet-stream")))

(deftest message-protocol-test
  (testing "Message implements protocol correctly"
    (let [content (c/text-content "Message content")
          msg (c/message :user content)]
      (is (satisfies? p/Message msg))
      (is (= :user (p/-msg-role msg)))
      (is (= content (p/-msg-content msg))))))

(deftest prompt-response-protocol-test
  (testing "Prompt response implements protocol correctly"
    (let [content (c/text-content "Response content")
          resp (c/prompt-resp "Description" [content])]
      (is (satisfies? p/PromptResponse resp))
      (is (= "Description" (p/-prompt-desc resp)))
      (is (= [content] (p/-prompt-msgs resp))))))

(deftest tool-error-protocol-test
  (testing "Tool error implements protocol correctly"
    (let [content (c/text-content "Error message")
          error (c/tool-error content)]
      (is (satisfies? p/ToolErrorResponse error))
      (is (= content (p/-err-contents error))))))

(deftest request-exchange-test
  (testing "Progress reporting functionality"
    (let [progress-calls (atom [])
          mock-exchange (reify c/RequestExchange
                          (req-meta [this] nil)
                          (client-spec [this] {:info {} :capabilities {}})
                          (get-session [this] (atom {}))
                          (log-msg [this level logger msg data] nil)
                          (list-roots [this] nil)
                          (list-roots [this progress-callback] nil)
                          (sampling [this req] nil)
                          (sampling [this req progress-callback] nil)
                          (elicitation [this message json-schema] nil)
                          (elicitation [this message json-schema progress-callback] nil)
                          (elicitation-url [this message url elicitation-id] nil)
                          (elicitation-url [this message url elicitation-id progress-callback] nil)
                          (report-progress [this msg]
                            (swap! progress-calls conj msg))
                          (req-cancelled-future [this] (CompletableFuture/completedFuture nil)))]

      (testing "Basic progress reporting"
        (c/report-progress mock-exchange {:progress 50 :total 100 :message "Processing..."})
        (is (= 1 (count @progress-calls)))
        (is (= {:progress 50 :total 100 :message "Processing..."} (first @progress-calls))))

      (testing "Multiple progress reports"
        (reset! progress-calls [])
        (c/report-progress mock-exchange {:progress 25 :total 100 :message "Starting..."})
        (c/report-progress mock-exchange {:progress 75 :total 100 :message "Almost done..."})
        (c/report-progress mock-exchange {:progress 100 :total 100 :message "Completed!"})

        (is (= 3 (count @progress-calls)))
        (is (= {:progress 25 :total 100 :message "Starting..."} (first @progress-calls)))
        (is (= {:progress 75 :total 100 :message "Almost done..."} (second @progress-calls)))
        (is (= {:progress 100 :total 100 :message "Completed!"} (last @progress-calls))))

      (testing "Progress with minimal data"
        (reset! progress-calls [])
        (c/report-progress mock-exchange {:message "Simple update"})
        (is (= 1 (count @progress-calls)))
        (is (= {:message "Simple update"} (first @progress-calls)))))))

(deftest request-cancellation-test
  (testing "Request cancellation functionality"
    (let [cancelled-future (atom (CompletableFuture/completedFuture nil))
          mock-exchange (reify c/RequestExchange
                          (req-meta [this] nil)
                          (client-spec [this] {:info {} :capabilities {}})
                          (get-session [this] (atom {}))
                          (log-msg [this level logger msg data] nil)
                          (list-roots [this] nil)
                          (list-roots [this progress-callback] nil)
                          (sampling [this req] nil)
                          (sampling [this req progress-callback] nil)
                          (elicitation [this message json-schema] nil)
                          (elicitation [this message json-schema progress-callback] nil)
                          (elicitation-url [this message url elicitation-id] nil)
                          (elicitation-url [this message url elicitation-id progress-callback] nil)
                          (report-progress [this msg] false)
                          (req-cancelled-future [this] @cancelled-future))]

      (testing "Initially not cancelled"
        (let [future (c/req-cancelled-future mock-exchange)]
          (is (.isDone future))
          (is (nil? (.get future)))))

      (testing "Can be cancelled with reason"
        (let [cancelled-with-reason (CompletableFuture/completedFuture "User requested cancellation")]
          (reset! cancelled-future cancelled-with-reason)
          (let [future (c/req-cancelled-future mock-exchange)]
            (is (.isDone future))
            (is (= "User requested cancellation" (.get future)))))))))

(deftest edge-cases-test
  (testing "Empty collections and nil values"
    (let [empty-completion (c/completion-resp [])
          empty-prefs (c/model-preferences [] nil nil)
          empty-sampling (c/sampling-request [] nil nil nil)]
      (is (= [] (:values empty-completion)))
      (is (= 0 (:total empty-completion)))
      (is (false? (:hasMore empty-completion)))

      (is (= [] (:hints empty-prefs)))
      (is (nil? (:intelligence-priority empty-prefs)))
      (is (nil? (:speed-priority empty-prefs)))

      (is (= [] (:messages empty-sampling)))
      (is (nil? (:model-preferences empty-sampling)))))

  (testing "Content with no annotations or metadata"
    (are [content] (= [nil nil] ((juxt p/-con-annotations p/-con-meta) content))
      (c/text-content "Text")
      (c/text-content "Text" nil nil)
      (c/image-content (byte-array [1]) "image/png" nil nil)))

  (testing "Resource with all nil parameters"
    (let [res (c/resource "content" nil nil)]
      (is (= "content" (p/-res-body res)))
      (is (= "text/plain" (p/-res-mime res)))
      (is (nil? (p/-res-uri res))))))
