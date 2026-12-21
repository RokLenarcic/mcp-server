(ns org.clojars.roklenarcic.mcp-server.core-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.io ByteArrayInputStream)
           (java.util.concurrent CompletableFuture)))

(deftest input-required-test
  (let [input (c/elicitation-input "Confirm" {:type "object"})]
    (are [requests] (thrown-with-msg? clojure.lang.ExceptionInfo #":input-requests must be a map or nil"
                                      (c/input-required requests "state"))
      [input]
      []
      "request"
      false)
    (are [requests] (thrown-with-msg? clojure.lang.ExceptionInfo #"needs at least one"
                                      (c/input-required requests))
      nil
      {})
    (are [requests state] (= {:input-requests requests :request-state state}
                             (into {} (c/input-required requests state)))
      {"confirm" input} nil
      nil "state"
      {} "state")))

(deftest resource-desc-test
  (are [args expected] (= expected (apply c/resource-desc args))
    ["file:///test.txt" "Test File" :description "A test file" :mime-type "text/plain"]
    {:description "A test file"
     :mimeType "text/plain"
     :name "Test File"
     :uri "file:///test.txt"}

    ["http://example.com" "Web Resource" :mime-type "application/json"
     :annotations {:audience [:user :assistant] :priority 1.0}]
    {:annotations {:audience ["user" "assistant"] :priority 1.0}
     :mimeType "application/json"
     :name "Web Resource"
     :uri "http://example.com"}

    ["file:///test.txt" "test_file" :description "A test file" :mime-type "text/plain" :title "Friendly Test File"]
    {:description "A test file"
     :mimeType "text/plain"
     :name "test_file"
     :title "Friendly Test File"
     :uri "file:///test.txt"}))

(deftest content-annotations-test
  (are [options expected] (= expected (apply c/content-annotations options))
    [] {}
    [:audience :user] {:audience ["user"]}
    [:audience :example/reviewer] {:audience ["reviewer"]}
    [:audience [:user :assistant] :priority 0 :last-modified "2026-08-01T00:00:00Z"]
    {:audience ["user" "assistant"] :priority 0 :lastModified "2026-08-01T00:00:00Z"})
  (is (= {"user" 1 "assistant" 1}
         (frequencies (:audience (c/content-annotations :audience #{:user "assistant"}))))))

(deftest content-builders-reject-unknown-options-test
  (are [options form] (= {:unknown options}
                         (try form (catch clojure.lang.ExceptionInfo e (ex-data e))))
    [:lastModified] (c/content-annotations :lastModified "2026-08-01T00:00:00Z")
    [:metadata] (c/text-content "hi" {:metadata {}})
    [:mimeType] (c/image-content "AQ==" "image/png" {:mimeType "image/png"})
    [:audience] (c/audio-content "AQ==" "audio/wav" {:audience :user})
    [:uri] (c/embedded-content {:text "hi" :uri "file:///a"} {:uri "file:///b"})
    [:mimeType] (c/resource "hi" nil "file:///a" :mimeType "text/plain")
    [:mimeType] (c/resource-desc "file:///a" "a" :mimeType "text/plain")
    [:mimeType] (c/resource-link "file:///a" "a" {:mimeType "text/plain"})
    [:structuredContent :isError] (c/tool-result "hi" :structuredContent {} :isError false)
    [:isError] (c/tool-error "oops" {:isError true})
    [:metadata] (c/prompt-result "hi" :metadata {})
    [:metadata] (c/resource-result "hi" :metadata {})
    [:hasMore] (c/completion-result ["a"] :hasMore nil)))

(deftest content-block-validation-test
  (testing "options and annotations must be maps or nil"
    (is (= {:type "text" :text "hi"} (c/text-content "hi" nil)))
    (are [opts] (= {:opts opts}
                   (try (c/text-content "hi" opts) (catch clojure.lang.ExceptionInfo e (ex-data e))))
      false [] 42 '(:annotations {}))
    (are [form] (thrown-with-msg? clojure.lang.ExceptionInfo #":annotations must be a map" form)
      (c/text-content "hi" {:annotations false})
      (c/image-content "AQ==" "image/png" {:annotations []})
      (c/message :assistant {:type "text" :text "hi" :annotations "user"})))
  (testing "media, links and embedded resources require their wire fields"
    (are [form] (thrown? clojure.lang.ExceptionInfo form)
      (c/image-content nil "image/png")
      (c/audio-content [1 2] "audio/wav")
      (c/image-content "AQ==" nil)
      (c/audio-content "AQ==" " ")
      (c/resource-link {:name "missing-uri"})
      (c/resource-link "file:///a" "")
      (c/embedded-content {:text "hi"})
      (c/tool-result {:text "hi"})
      (c/prompt-result {:type "resource" :resource {:blob "AQ==" :uri ""}})))
  (testing "resources/read can supply the URI later"
    (is (= {:contents [{:text "hi"}]} (c/resource-result {:text "hi"})))))

(deftest result-content-coercion-test
  (is (= {:content [] :isError false} (c/tool-result nil)))
  (is (= #{{:type "text" :text "a"} {:type "text" :text "b"}}
         (set (:content (c/tool-result #{"a" "b"})))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Content items must not be nil"
                        (c/tool-result ["a" nil])))
  (doseq [invalid [{:text nil} {:blob nil} {:text false} {:blob 1} {:text "" :blob nil}]]
    (are [build] (thrown? clojure.lang.ExceptionInfo (build invalid))
      #(c/resource % nil nil)
      c/embedded-content
      c/tool-result
      c/prompt-result
      c/resource-result))
  (is (= {:type "text" :text "hi" :annotations {:priority 0.5}}
         (c/text-content "hi" {:annotations {:audience nil :priority 0.5}}))))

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
          descriptor (c/resource-desc uri "bar" :description "Configuration file" :mime-type "application/json"
                                      :annotations annotations :title "Bar Config" :size 0 :icons icons :_meta metadata)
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
    {:code -32600 :message "Missing field" :data nil}

    (c/invalid-request "Custom message" "Custom data")
    {:code -32600 :message "Custom message" :data "Custom data"}

    (c/method-not-found "tools/unknown")
    {:code -32601 :message "Method 'tools/unknown' not found." :data nil}

    (c/invalid-params "Wrong type")
    {:code -32602 :message "Wrong type" :data nil}

    (c/invalid-params "Wrong type" {:field "x"})
    {:code -32602 :message "Wrong type" :data {:field "x"}}

    (c/internal-error "Connection failed")
    {:code -32603 :message "Connection failed" :data nil}

    (c/internal-error "Connection failed" "Database error")
    {:code -32603 :message "Connection failed" :data "Database error"}

    (c/header-mismatch "Header mismatch")
    {:code -32020 :message "Header mismatch" :data nil}

    (c/header-mismatch "Header mismatch" {:header "Mcp-Method"})
    {:code -32020 :message "Header mismatch" :data {:header "Mcp-Method"}}

    (c/resource-not-found "file:///missing.txt")
    {:code -32002 :message "Resource Not Found" :data {:uri "file:///missing.txt"}}))

(deftest meta-get-test
  (let [m {"com.example/trace" "abc"
           :progressToken "p1"
           :ns.example/flag false
           "explicit-nil" nil}]
    (are [k expected] (= expected (c/meta-get m k))
      "com.example/trace" "abc"
      :com.example/trace "abc"
      "progressToken" "p1"
      :progressToken "p1"
      "ns.example/flag" false
      :ns.example/flag false
      "explicit-nil" nil
      "missing" nil)
    (is (nil? (c/meta-get nil "progressToken"))))
  (testing "era/meta-get resolves reserved keys in both string and keyword form"
    (let [str-map {era/meta-protocol-version "2026-07-28"
                   era/meta-client-info {:name "c"}
                   era/meta-client-capabilities {:a 1}
                   era/meta-log-level "info"
                   era/meta-server-info {:name "s"}
                   era/meta-subscription-id 9
                   "progressToken" "tok-s"}
          kw-map {:io.modelcontextprotocol/protocolVersion "2026-07-28"
                  :io.modelcontextprotocol/clientInfo {:name "c"}
                  :io.modelcontextprotocol/clientCapabilities {:a 1}
                  :io.modelcontextprotocol/logLevel false
                  :io.modelcontextprotocol/serverInfo nil
                  :io.modelcontextprotocol/subscriptionId 9
                  :progressToken "tok-k"}]
      (are [m k expected] (= expected (era/meta-get m k))
        str-map era/meta-protocol-version "2026-07-28"
        str-map :io.modelcontextprotocol/protocolVersion "2026-07-28"
        str-map :progressToken "tok-s"
        str-map "progressToken" "tok-s"
        kw-map era/meta-protocol-version "2026-07-28"
        kw-map era/meta-client-info {:name "c"}
        kw-map era/meta-client-capabilities {:a 1}
        kw-map era/meta-log-level false
        kw-map era/meta-server-info nil
        kw-map era/meta-subscription-id 9
        kw-map "progressToken" "tok-k"
        kw-map :progressToken "tok-k"
        {} era/meta-log-level nil
        {} :progressToken nil))))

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
      {:content [c1 c2] :isError true :structuredContent {:code "E1"} :_meta {:trace "err"}}

      (c/tool-error "x" {:structured {:foo 1}})
      {:content [{:type "text" :text "x"}] :isError true :structuredContent {:foo 1}}

      (c/tool-error [c1 c2] :structured {:code "E1"} {:_meta {:trace "err"} :error? false})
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
        prefs (legacy/model-preferences [{:name "gpt-4"}] 0.8 0.2)]
    (is (= {:prefs {:hints [{:name "gpt-4"}] :intelligencePriority 0.8 :speedPriority 0.2}
            :empty-prefs {}
            :full {:messages [content] :modelPreferences prefs :systemPrompt "System prompt" :maxTokens 1000}
            :single-msg {:messages ["Hi"]}
            :minimal {:messages []}}
           {:prefs prefs
            :empty-prefs (legacy/model-preferences nil nil nil)
            :full (legacy/sampling-request [content] prefs "System prompt" 1000)
            :single-msg (legacy/sampling-request "Hi" {} nil nil)
            :minimal (legacy/sampling-request [] nil nil nil)}))))

(deftest request-exchange-test
  (testing "Progress reporting functionality"
    (let [progress-calls (atom [])
          mock-request (reify c/Request
                         (server [_] (atom {}))
                         (context [_] nil)
                         (transport-meta [_] {})
                         (notification-sender [_] nil)
                         (request-meta [_] nil)
                         (client-spec [_] {:clientInfo {} :capabilities {} :protocolVersion "2026-07-28"})
                         (input-responses [_] nil)
                         (request-state [_] nil)
                         (log-msg [_ _ _ _ _] nil)
                         (report-progress [_ msg]
                           (swap! progress-calls conj msg))
                         (cancelled-future [_] (CompletableFuture/completedFuture nil)))]
      (c/report-progress mock-request {:progress 25 :total 100 :message "Starting..."})
      (c/report-progress mock-request {:progress 100 :total 100 :message "Completed!"})
      (c/report-progress mock-request {:message "Simple update"})
      (is (= {:version "2026-07-28"
              :progress [{:progress 25 :total 100 :message "Starting..."}
                         {:progress 100 :total 100 :message "Completed!"}
                         {:message "Simple update"}]}
             {:version (c/protocol-version mock-request)
              :progress @progress-calls})))))

(deftest request-cancellation-test
  (testing "Request cancellation functionality"
    (let [cancelled-future (atom (CompletableFuture/completedFuture nil))
          mock-request (reify c/Request
                         (server [_] (atom {}))
                         (context [_] nil)
                         (transport-meta [_] {})
                         (notification-sender [_] nil)
                         (request-meta [_] nil)
                         (client-spec [_] {:clientInfo {} :capabilities {} :protocolVersion "2026-07-28"})
                         (input-responses [_] nil)
                         (request-state [_] nil)
                         (log-msg [_ _ _ _ _] nil)
                         (report-progress [_ _] false)
                         (cancelled-future [_] @cancelled-future))]
      (let [f1 (c/cancelled-future mock-request)]
        (is (= [true nil] [(.isDone f1) (.get f1)])))
      (reset! cancelled-future (CompletableFuture/completedFuture "User requested cancellation"))
      (let [f2 (c/cancelled-future mock-request)]
        (is (= [true "User requested cancellation"] [(.isDone f2) (.get f2)]))))))
