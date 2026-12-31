(ns org.clojars.roklenarcic.mcp-server.handler-content-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy])
  (:import (java.io ByteArrayInputStream File StringReader)
           (java.util HashMap)
           (java.util.concurrent CompletableFuture)))

(deftest base64-encode-test
  (testing "input streams are read fully and closed"
    (let [closed (atom false)
          in (proxy [ByteArrayInputStream] [(.getBytes "hello")]
               (close [] (reset! closed true) (proxy-super close)))]
      (is (= {:encoded "aGVsbG8=" :closed true}
             {:encoded (content/base64-encode in) :closed @closed}))))
  (testing "strings are returned unchanged and byte arrays are encoded"
    (is (= {:text "text" :bytes "aGk="}
           {:text (content/base64-encode "text")
            :bytes (content/base64-encode (.getBytes "hi"))})))
  (testing "other content types are rejected"
    (are [x] (thrown? clojure.lang.ExceptionInfo (content/base64-encode x))
      nil
      (StringReader. "text")
      (File. "image.png")
      (char-array "text"))))

(deftest normalize-message-role-test
  (are [input expected] (= expected (content/normalize-message input))
    "plain" {:role "user" :content {:type "text" :text "plain"}}
    (c/text-content "hi") {:role "user" :content {:type "text" :text "hi"}}
    {:type "text" :text "hi"} {:role "user" :content {:type "text" :text "hi"}}
    (c/message nil (c/text-content "hi")) {:role "user" :content {:type "text" :text "hi"}}
    (c/message :assistant (c/text-content "hi")) {:role "assistant" :content {:type "text" :text "hi"}}
    (c/message "assistant" (c/text-content "hi")) {:role "assistant" :content {:type "text" :text "hi"}}
    {:role :assistant :content "hi"} {:role "assistant" :content {:type "text" :text "hi"}}))

(deftest text-block-requires-string-test
  (is (= {:type "text" :text ""} (content/normalize-content (c/text-content ""))))
  (are [form] (thrown-with-msg? clojure.lang.ExceptionInfo #":text must be a string" form)
    (c/text-content nil)
    (c/text-content 42 {:annotations {:priority 1}})
    (c/tool-result {:type "text" :text false})
    (c/message :assistant {:type "text"})
    (content/normalize-content {:type "text"})
    (content/normalize-content {:type "text" :text nil})
    (content/normalize-content {:type "text" :text 42})))

(deftest normalize-content-plain-maps-and-rejections-test
  (testing "plain wire maps are normalized directly, never stringified"
    (are [input expected] (= expected (content/normalize-content input))
      {:type "text" :text "Hello"}
      {:type "text" :text "Hello"}

      {:type "text" :text "Hello" :annotations {:audience :user :priority 0.5}}
      {:type "text" :text "Hello" :annotations {:audience ["user"] :priority 0.5}}

      {:type "image" :data (byte-array [1 2 3]) :mimeType "image/png"}
      {:type "image" :data "AQID" :mimeType "image/png"}

      {:type "resource" :resource {:uri "file:///a.txt" :text "hi"}}
      {:type "resource" :resource {:uri "file:///a.txt" :text "hi"}}

      {:uri "file:///a.txt" :text "hi"}
      {:type "resource" :resource {:uri "file:///a.txt" :text "hi"}}

      {:type "resource_link" :uri "file:///a.txt" :name "a"}
      {:type "resource_link" :uri "file:///a.txt" :name "a"}))

  (testing "extension blocks pass through without standard field normalization"
    (let [block {:type "vendor/chart" :content [1 2] :annotations {:audience "team"} :_meta nil}]
      (is (= [block] (content/->content-vector (:content (c/tool-result block)))))))

  (testing "invalid media and link blocks are rejected even without a builder"
    (are [item] (thrown? clojure.lang.ExceptionInfo (content/normalize-content item))
      {:type "image" :data "AQ=="}
      {:type "audio" :data "AQ==" :mimeType nil}
      {:type "audio" :data false :mimeType "audio/wav"}
      {:type "resource_link" :uri "file:///a"}
      {:type "resource_link" :name "a"}))

  (testing "unrecognized maps and raw binary values are rejected"
    (are [item] (thrown? clojure.lang.ExceptionInfo (content/normalize-content item))
      {}
      {:foo 1}
      {:type " " :text "hi"}
      {:type :unknown :text "hi"}
      {:role "user" :content {:type "text" :text "hi"}}
      {:text "a" :blob "b"}
      (HashMap.)
      (byte-array [1]))))

(deftest embedded-resource-uri-required-test
  (testing "embedded resources include their URI"
    (is (= {:type "resource"
            :resource {:uri "file:///a.txt" :mimeType "text/plain" :text "hello"}}
           (content/normalize-content (c/embedded-content (c/resource "hello" "text/plain" "file:///a.txt"))))))

  (testing "embedded resources without a non-empty string URI are rejected"
    (are [item] (thrown? clojure.lang.ExceptionInfo (content/normalize-content item))
      (c/embedded-content "text")
      (c/embedded-content (byte-array [1]))
      (c/embedded-content (c/resource "text" "text/plain" nil))
      (c/embedded-content (c/resource "text" "text/plain" ""))
      (c/resource "text" "text/plain" nil)
      (byte-array [1])))

  (testing "close-streams! closes nested streams safely"
    (let [closed? (atom false)
          in (proxy [ByteArrayInputStream] [(byte-array [1])]
               (close [] (reset! closed? true)))]
      (content/close-streams! [(c/embedded-content (c/resource "text" nil "file:///a"))
                               (c/embedded-content (c/resource (byte-array [1]) nil "file:///b"))
                               (c/embedded-content (c/resource in nil "file:///c"))])
      (is (true? @closed?)))))

(deftest invalid-media-closes-unread-stream-test
  (let [closed? (atom false)
        in (proxy [ByteArrayInputStream] [(byte-array [1])]
             (close [] (reset! closed? true)))
        result {:type "image" :data in}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":mimeType"
                          (content/convert-result result nil content/normalize-content)))
    (is @closed?)))

(deftest cleanup-stops-at-unrealized-tail-test
  (testing "a conversion error does not force the rest of a cons"
    (let [tail (lazy-seq ["unused"])
          result (cons {:type ""} tail)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (content/convert-result result nil content/->content-vector)))
      (is (not (realized? tail)))))
  (testing "all streams in an already realized chunk are closed without opening more"
    (let [opened (atom [])
          closed (atom [])
          items (map (fn [id]
                       (swap! opened conj id)
                       {:blob (proxy [ByteArrayInputStream] [(byte-array 1)]
                                (close [] (swap! closed conj id)))})
                     (range 100))]
      (first items)
      (let [prefix @opened]
        (content/close-streams! {:contents items})
        (is (= {:opened prefix :closed prefix}
               {:opened @opened :closed @closed}))))))

(deftest conversion-cleanup-isolates-throwing-close-test
  (let [original (ex-info "Conversion failed" {})
        closed (atom [])
        broken-in (proxy [ByteArrayInputStream] [(byte-array [1])]
                    (close [] (throw (ex-info "close failed" {}))))
        good-in (proxy [ByteArrayInputStream] [(byte-array [1])]
                  (close [] (swap! closed conj :good)))
        result (c/resource-result [(c/resource broken-in nil "file:///1")
                                   (c/resource good-in nil "file:///2")])
        failure (try
                  (content/convert-result result nil (fn [_] (throw original)))
                  (catch Throwable t t))]
    (is (= [original [:good]] [failure @closed]))))

(deftest convert-result-arities-test
  (let [collect (fn [& xs] (vec xs))]
    (testing "fixed and variadic arities work for sync and async results"
      (are [extra expected]
           (let [sync-res (apply content/convert-result :resp nil collect extra)
                 async-res (apply content/convert-result (CompletableFuture/completedFuture :resp) nil collect extra)]
             (= {:sync expected :async-fut? true :async expected}
                {:sync sync-res :async-fut? (instance? CompletableFuture async-res) :async @async-res}))
        []        [:resp]
        [1]       [:resp 1]
        [1 2]     [:resp 1 2]
        [1 2 3]   [:resp 1 2 3]
        [1 2 3 4] [:resp 1 2 3 4])))

  (testing "over-limit binary stream converts to internal-error and closes remaining streams"
    (let [closed? (atom false)
          over-in (ByteArrayInputStream. (byte-array [1 2 3 4]))
          tail-in (proxy [ByteArrayInputStream] [(byte-array [1])]
                    (close [] (reset! closed? true)))
          res (content/convert-result {:contents [(c/resource over-in nil "file:///1")
                                                  (c/resource tail-in nil "file:///2")]}
                                      nil
                                      (fn [r limit]
                                        (mapv #(content/normalize-resource nil % limit) (:contents r)))
                                      2)]
      (is (= {:error (c/internal-error "Binary content stream exceeds the configured size limit")
              :closed? true}
             {:error res :closed? @closed?})))))

(deftest sampling-message-blocks-test
  (let [call {:type "tool_use" :id "a" :name "lookup" :input {:x 1} :_meta {:cache true}}
        calls [call (assoc call :id "b" :input {:x 2})]
        result {:type "tool_result" :toolUseId "a" :content ["one"] :structuredContent {:value 1}}
        results [result {:type "tool_result" :toolUseId "b" :content [{:type "vendor/card" :id 2}]}]
        messages [(assoc (legacy/sampling-message :assistant calls) :_meta {:trace "abc"})
                  {:role :user :content results :extension true}]]
    (is (= {:messages [{:role "assistant" :content calls :_meta {:trace "abc"}}
                       {:role "user" :content (assoc-in results [0 :content] [(c/text-content "one")])
                        :extension true}]
            :maxTokens 10}
           (content/sampling-params (legacy/sampling-request messages nil nil 10))))
    (testing "one block and an array of one stay distinct"
      (are [value expected] (= {:role "user" :content expected} (legacy/sampling-message :user value))
        "Hi" (c/text-content "Hi")
        ["Hi"] [(c/text-content "Hi")]
        42 (c/text-content "42")
        ["Sunny" 42 false] [(c/text-content "Sunny") (c/text-content "42") (c/text-content "false")]))
    (testing "a single tool result item is wrapped in a content array"
      (are [item] (= (legacy/sampling-message :user result)
                     (legacy/sampling-message :user (assoc result :content item)))
        "one" (c/text-content "one")))
    (testing "invalid blocks fail even inside an array"
      (are [bad] (thrown? clojure.lang.ExceptionInfo (legacy/sampling-message :user [bad]))
        nil {} {:type "text"} (dissoc call :id) (assoc call :input [])
        (dissoc result :toolUseId) (assoc result :isError 1) (dissoc result :content)
        (assoc result :content [nil]) (assoc result :content [call]))
      (is (thrown? clojure.lang.ExceptionInfo (legacy/sampling-message :user [result "extra"]))))
    (testing "prompt messages still require a single block"
      (is (thrown? clojure.lang.ExceptionInfo (c/message :user ["Hi"])))
      (is (thrown? clojure.lang.ExceptionInfo (content/normalize-message {:role :user :content ["Hi"]}))))))

(deftest sampling-history-test
  (let [a {:type "tool_use" :id "a" :name "lookup" :input {}}
        b (assoc a :id "b")
        ra {:type "tool_result" :toolUseId "a" :content []}
        rb (assoc ra :toolUseId "b" :isError true)
        assistant #(legacy/sampling-message :assistant %)
        user #(legacy/sampling-message :user %)
        calls (assistant [a b])
        answers (user [rb ra])
        normalize #(content/sampling-params (legacy/sampling-request % nil nil 10))]
    (testing "match by ID within each turn, independent of order or array representation"
      (is (= {:messages [calls answers (assistant a) (user ra)] :maxTokens 10}
             (normalize (object-array [{:role :assistant :content (java.util.ArrayList. [a b])}
                                       {:role :user :content (object-array [rb ra])}
                                       (assistant a) ra])))))
    (testing "reject incomplete, non-adjacent, ambiguous or incorrectly attributed tool histories"
      (are [messages] (thrown? clojure.lang.ExceptionInfo (normalize messages))
        [calls]
        [calls (user ra)]
        [calls "interrupted" answers]
        [calls (user [ra ra])]
        [calls (user [ra (assoc rb :toolUseId "c")])]
        [(assistant a) answers]
        [(assistant [a a]) (user [ra ra])]
        [answers]
        [(user a) (user ra)]
        [calls (assistant [ra rb])]
        [(legacy/sampling-message "unknown" "hello")]))))

(deftest sampling-resource-blocks-test
  (let [resource (c/resource "report" "text/plain" "file:///report")
        embedded (c/embedded-content resource)
        link (c/resource-link "file:///report" "report")
        call {:type "tool_use" :id "a" :name "lookup" :input {}}
        result {:type "tool_result" :toolUseId "a" :content [resource link]}]
    (are [content] (thrown-with-msg? clojure.lang.ExceptionInfo #"only inside tool results"
                                     (legacy/sampling-message :user content))
      resource embedded link ["see" embedded] ["see" link])
    (is (= {:messages [{:role "assistant" :content call}
                       {:role "user" :content (assoc result :content [embedded link])}]}
           (content/sampling-params {:messages [(legacy/sampling-message :assistant call)
                                                (legacy/sampling-message :user result)]})))))

(deftest sampling-params-wire-map-test
  (testing "extension blocks that look like messages require an explicit wrapper"
    (let [block {:type "vendor/card" :role "admin" :content [1 2]}
          wrapped {:messages [(c/message :user block)]}]
      (is (thrown? clojure.lang.ExceptionInfo (content/sampling-params {:messages [block]})))
      (is (= wrapped (content/sampling-params wrapped)))))
  (testing "a malformed message closes streams in later messages and propagates the error"
    (let [closed? (atom false)
          in (proxy [ByteArrayInputStream] [(byte-array [1])]
               (close [] (reset! closed? true)))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Content map"
                            (content/sampling-params
                             {:messages ["ok" {:type ""} {:role "user" :content {:type "image" :data in}}]})))
      (is @closed?)))
  (testing "raw wire sampling maps work unchanged while still normalizing :messages"
    (is (= {:messages [{:role "user" :content {:type "text" :text "Hello"}}
                       {:role "assistant" :content {:type "text" :text "World"}}]
            :modelPreferences {:hints [{:name "claude-3"}] :costPriority 0.5 :intelligencePriority 0.9}
            :systemPrompt "Be concise"
            :maxTokens 256
            :temperature 0.2
            :stopSequences ["END"]}
           (content/sampling-params
            {:messages ["Hello" {:role :assistant :content {:type "text" :text "World"}}]
             :modelPreferences {:hints [{:name "claude-3"}] :costPriority 0.5 :intelligencePriority 0.9}
             :systemPrompt "Be concise"
             :maxTokens 256
             :temperature 0.2
             :stopSequences ["END"]}))))
  (testing "nil optional wire keys and empty :modelPreferences are omitted"
    (is (= {:messages [{:role "user" :content {:type "text" :text "Hi"}}]}
           (content/sampling-params
            {:messages "Hi" :modelPreferences {} :systemPrompt nil :maxTokens nil})))))
