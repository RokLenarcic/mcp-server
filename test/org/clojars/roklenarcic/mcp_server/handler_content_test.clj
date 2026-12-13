(ns org.clojars.roklenarcic.mcp-server.handler-content-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.protocol :as p])
  (:import (java.io ByteArrayInputStream File StringReader)))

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

(deftest proto->message-role-test
  (are [input expected] (= expected (content/proto->message input))
    "plain" {:role "user" :content {:type "text" :text "plain"}}
    (c/text-content "hi") {:role "user" :content {:type "text" :text "hi"}}
    (c/message nil (c/text-content "hi")) {:role "user" :content {:type "text" :text "hi"}}
    (c/message :assistant (c/text-content "hi")) {:role "assistant" :content {:type "text" :text "hi"}}
    (c/message "assistant" (c/text-content "hi")) {:role "assistant" :content {:type "text" :text "hi"}}))

(deftest embedded-resource-uri-required-test
  (testing "embedded resources include their URI"
    (is (= {:type "resource"
            :resource {:uri "file:///a.txt" :mimeType "text/plain" :text "hello"}}
           (content/proto->content (c/embedded-content (c/resource "hello" "text/plain" "file:///a.txt"))))))

  (testing "embedded resources without a non-empty string URI are rejected"
    (are [item] (thrown? clojure.lang.ExceptionInfo (content/proto->content item))
      (c/embedded-content "text")
      (c/embedded-content (byte-array [1]))
      (c/embedded-content (c/resource "text" "text/plain" nil))
      (c/embedded-content (c/resource "text" "text/plain" ""))
      (c/resource "text" "text/plain" nil)
      (byte-array [1])))

  (testing "close-streams! handles primitive ResourceContents without recursing infinitely"
    (let [closed? (atom false)
          in (proxy [ByteArrayInputStream] [(byte-array [1])]
               (close [] (reset! closed? true)))]
      (content/close-streams! [(c/embedded-content "text")
                               (c/embedded-content (byte-array [1]))
                               (c/embedded-content (c/resource in nil nil))])
      (is (true? @closed?)))))

(deftest conversion-cleanup-isolates-throwing-accessors-test
  (let [original (ex-info "Conversion failed" {})
        broken-resource (reify p/ResourceContents
                          (-res-body [_] (throw (ex-info "Body accessor failed" {}))))
        broken-embedded (reify p/EmbeddedResourceContent
                          (-embedded-resource [_] (throw (AssertionError. "Embedded accessor failed"))))
        closed? (atom false)
        in (proxy [ByteArrayInputStream] [(byte-array [1])]
             (close [] (reset! closed? true)))
        result (c/resource-read-result [broken-resource broken-embedded (c/resource in nil nil)])
        failure (try
                  (content/convert-result result (fn [_] (throw original)))
                  (catch Throwable t t))]
    (is (= [original true] [failure @closed?]))))
