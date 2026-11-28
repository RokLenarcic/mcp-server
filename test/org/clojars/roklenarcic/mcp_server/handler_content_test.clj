(ns org.clojars.roklenarcic.mcp-server.handler-content-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content])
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
