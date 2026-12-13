(ns org.clojars.roklenarcic.mcp-server.core-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.io ByteArrayInputStream)
           (java.util.concurrent CompletableFuture)))

(deftest resource-desc-test
  (are [args expected] (= expected (apply c/resource-desc args))
    ["file:///test.txt" "Test File" "A test file" "text/plain" nil]
    {:description "A test file"
     :mimeType "text/plain"
     :name "Test File"
     :uri "file:///test.txt"}

    ["http://example.com" "Web Resource" nil "application/json"
     {:audience [:user :assistant] :priority 1.0}]
    {:annotations {:audience ["user" "assistant"] :priority 1.0}
     :mimeType "application/json"
     :name "Web Resource"
     :uri "http://example.com"}

    ["file:///test.txt" "test_file" "A test file" "text/plain" nil :title "Friendly Test File"]
    {:description "A test file"
     :mimeType "text/plain"
     :name "test_file"
     :title "Friendly Test File"
     :uri "file:///test.txt"}))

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
  (let [opts {:annotations {:audience :user :lastModified "2026-08-01T00:00:00Z"}
              :_meta {"example.org/label" "block"}}
        wire-annotations {:audience ["user"] :lastModified "2026-08-01T00:00:00Z"}
        data (byte-array [1 2 3])
        resource (c/resource "Embedded text" nil "file:///text.txt" :_meta {:label "resource"})]
    (testing "Content constructors return plain wire maps with normalized annotations"
      (are [actual expected] (= expected actual)
        (c/text-content "Hello world")
        {:type "text" :text "Hello world"}

        (c/text-content "Hello world" opts)
        {:type "text" :text "Hello world" :annotations wire-annotations :_meta (:_meta opts)}

        (c/image-content data "image/png" opts)
        {:type "image" :data data :mimeType "image/png" :annotations wire-annotations :_meta (:_meta opts)}

        (c/audio-content data "audio/mp3" opts)
        {:type "audio" :data data :mimeType "audio/mp3" :annotations wire-annotations :_meta (:_meta opts)}

        (c/embedded-content resource opts)
        {:type "resource" :resource resource :annotations wire-annotations :_meta (:_meta opts)})))

  (testing "Resource link returns a plain wire map from a descriptor or kwargs"
    (let [uri "file:///tmp/bar.json"
          annotations {:priority 0.5 :audience ["user"] :lastModified "2026-08-01T00:00:00Z"}
          metadata {"example.org/label" "link"}
          icons [{:src "https://example.org/icon.png"}]
          descriptor (c/resource-desc uri "bar" "Configuration file" "application/json" annotations
                                      :title "Bar Config" :size 0 :icons icons :_meta metadata)
          expected (assoc descriptor :type "resource_link")]
      (is (= expected
             (c/resource-link descriptor)
             (c/resource-link uri "bar" :title "Bar Config" :description "Configuration file"
                              :mime-type "application/json" :size 0 :icons icons :_meta metadata
                              :annotations {:priority 0.5 :audience :user :lastModified "2026-08-01T00:00:00Z"})))
      (is (= {:type "resource_link" :uri uri :name "bar"}
             (c/resource-link uri "bar"))))))

(deftest resource-test
  (let [data (byte-array [1 2 3 4])
        stream (ByteArrayInputStream. (byte-array [10 20 30]))
        inner (c/resource "text" "text/plain" "file:///inner" :_meta {:label "inner"})]
    (are [actual expected] (= expected actual)
      (c/resource "Hello, World!" "text/plain" "http://example.com/hello.txt")
      {:text "Hello, World!" :mimeType "text/plain" :uri "http://example.com/hello.txt"}

      (c/resource data "application/octet-stream" nil)
      {:blob data :mimeType "application/octet-stream"}

      (c/resource stream nil "http://example.com/data")
      {:blob stream :mimeType "application/octet-stream" :uri "http://example.com/data"}

      (c/resource "Text content" nil nil)
      {:text "Text content" :mimeType "text/plain"}

      (c/resource inner nil nil)
      {:text "text" :mimeType "text/plain" :uri "file:///inner" :_meta {:label "inner"}}

      (c/resource inner "text/markdown" "file:///outer" :_meta {})
      {:text "text" :mimeType "text/markdown" :uri "file:///outer" :_meta {}})))

(deftest message-test
  (let [img (c/image-content (byte-array [1 2 3]) "image/png")]
    (are [actual expected] (= expected actual)
      (c/message :assistant (c/text-content "Hello" {:annotations {:priority 1.0 :audience :user}}))
      {:role "assistant"
       :content {:type "text" :text "Hello" :annotations {:priority 1.0 :audience ["user"]}}}

      (c/message :user img)
      {:role "user" :content img}

      (c/message nil "Plain text")
      {:role "user" :content {:type "text" :text "Plain text"}})))

(deftest prompt-result-test
  (let [c1 (c/text-content "First" {:annotations {:priority 1.0 :audience :user}})
        c2 (c/text-content "Second" {:annotations {:priority 1.0 :audience :assistant}})]
    (are [actual expected] (= expected actual)
      (c/prompt-result [c1] :description "Test description")
      {:description "Test description"
       :messages [{:role "user" :content c1}]}

      (c/prompt-result [c1 (c/message :assistant c2)] :description "Multi" :_meta {:trace "t1"})
      {:description "Multi"
       :messages [{:role "user" :content c1} {:role "assistant" :content c2}]
       :_meta {:trace "t1"}}

      (c/prompt-result "Just a string")
      {:messages [{:role "user" :content {:type "text" :text "Just a string"}}]})))

(deftest completion-result-test
  (let [many-items (map str (range 150))
        many-resp (c/completion-result many-items)]
    (is (= {:count 100 :total 150 :hasMore true}
           {:count (count (get-in many-resp [:completion :values]))
            :total (get-in many-resp [:completion :total])
            :hasMore (get-in many-resp [:completion :hasMore])}))
    (are [actual expected] (= expected actual)
      (c/completion-result ["option1" "option2" "option3"])
      {:completion {:values ["option1" "option2" "option3"] :total 3 :hasMore false}}

      (c/completion-result ["option1"] :total 10)
      {:completion {:values ["option1"] :total 10 :hasMore true}}

      (c/completion-result ["option1" "option2"] :total 5 :has-more? false)
      {:completion {:values ["option1" "option2"] :total 5 :hasMore false}}

      (c/completion-result ["a" "b" "c"] :total 3)
      {:completion {:values ["a" "b" "c"] :total 3 :hasMore false}}

      (c/completion-result ["a"] :total nil)
      {:completion {:values ["a"]}}

      (c/completion-result ["a"] :_meta {:trace "x"})
      {:completion {:values ["a"] :total 1 :hasMore false} :_meta {:trace "x"}}

      (c/completion-result [])
      {:completion {:values [] :total 0 :hasMore false}})))

(deftest error-functions-test
  (are [actual expected] (= expected (into {} actual))
    (c/invalid-request "Missing field")
    {:code -32600 :message "Invalid Request" :data "Missing field"}

    (c/invalid-request "Custom data" "Custom message")
    {:code -32600 :message "Custom message" :data "Custom data"}

    (c/invalid-params "Wrong type")
    {:code -32602 :message "Invalid Params" :data "Wrong type"}

    (c/internal-error "Database error" "Connection failed")
    {:code -32603 :message "Connection failed" :data "Database error"}

    (c/resource-not-found "file:///missing.txt")
    {:code -32002 :message "Resource Not Found" :data {:uri "file:///missing.txt"}}))

(deftest tool-result-and-error-test
  (let [c1 (c/text-content "Step 1")
        c2 (c/text-content "Step 2")]
    (are [actual expected] (= expected actual)
      (c/tool-result "Done" :structured {:answer 42 :note "ok"})
      {:content [{:type "text" :text "Done"}] :isError false :structuredContent {:answer 42 :note "ok"}}

      (c/tool-result [c1 c2] :structured {:steps 2} :_meta {:trace "t"})
      {:content [c1 c2] :isError false :structuredContent {:steps 2} :_meta {:trace "t"}}

      (c/tool-result "Just meta" :_meta {:trace "t"})
      {:content [{:type "text" :text "Just meta"}] :isError false :_meta {:trace "t"}}

      (c/tool-result nil :structured {:only true})
      {:content [] :isError false :structuredContent {:only true}}

      (c/tool-error "Error occurred")
      {:content [{:type "text" :text "Error occurred"}] :isError true}

      (c/tool-error [c1 c2] :structured {:code "E1"} :_meta {:trace "err"})
      {:content [c1 c2] :isError true :structuredContent {:code "E1"} :_meta {:trace "err"}})))

(deftest resource-result-test
  (let [r1 (c/resource "A" "text/plain" "file:///a.txt")
        r2 (c/resource "B" "text/plain" "file:///b.txt")]
    (are [actual expected] (= expected actual)
      (c/resource-result r1)
      {:contents [r1]}

      (c/resource-result [r1 r2] :_meta {:trace "r"})
      {:contents [r1 r2] :_meta {:trace "r"}}

      (c/resource-result "Plain text" :_meta {:trace "s"})
      {:contents [{:text "Plain text" :mimeType "text/plain"}] :_meta {:trace "s"}})))

(deftest model-preferences-and-sampling-request-test
  (let [content (c/text-content "Hello" {:annotations {:priority 1.0 :audience :user}})
        prefs (c/model-preferences [{:name "gpt-4"}] 0.8 0.2)]
    (is (= {:hints [{:name "gpt-4"}] :intelligence-priority 0.8 :speed-priority 0.2}
           prefs))
    (is (= {:messages [content] :model-preferences prefs :system-prompt "System prompt" :max-tokens 1000}
           (c/sampling-request [content] prefs "System prompt" 1000)))
    (is (= {:messages [] :model-preferences nil :system-prompt nil :max-tokens nil}
           (c/sampling-request [] nil nil nil)))))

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
      (c/report-progress mock-exchange {:progress 25 :total 100 :message "Starting..."})
      (c/report-progress mock-exchange {:progress 100 :total 100 :message "Completed!"})
      (c/report-progress mock-exchange {:message "Simple update"})
      (is (= [{:progress 25 :total 100 :message "Starting..."}
              {:progress 100 :total 100 :message "Completed!"}
              {:message "Simple update"}]
             @progress-calls)))))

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
      (let [f1 (c/req-cancelled-future mock-exchange)]
        (is (= [true nil] [(.isDone f1) (.get f1)])))
      (reset! cancelled-future (CompletableFuture/completedFuture "User requested cancellation"))
      (let [f2 (c/req-cancelled-future mock-exchange)]
        (is (= [true "User requested cancellation"] [(.isDone f2) (.get f2)]))))))
