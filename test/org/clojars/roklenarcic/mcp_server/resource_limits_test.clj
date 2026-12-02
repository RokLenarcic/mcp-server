(ns org.clojars.roklenarcic.mcp-server.resource-limits-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream StringReader)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture TimeUnit)))

(def ^:private serde (json/serde {}))
(def ^:private version "2026-07-28")
(def ^:private metadata {"io.modelcontextprotocol/protocolVersion" version
                         "io.modelcontextprotocol/clientCapabilities" {}})

(defn- context
  ([opts] (context opts serde))
  ([opts serializer] (server/make-session (server/server-info "S" "1" nil) serializer opts)))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- ring-call [handler req async?]
  (if async?
    (let [result (promise)]
      (handler req #(deliver result %) #(deliver result %))
      (deref result 2000 ::timeout))
    (handler req)))

(deftest http-body-limit-test
  (doseq [async? [false true]
          [method params] [["initialize" {:protocolVersion "2025-11-25"}]
                           ["server/discover" {:_meta metadata}]]]
    (testing (str method " async=" async?)
      (let [text (rpc/json-serialize serde {:jsonrpc "2.0" :id "é" :method method :params params})
            size (alength (utf8 text))
            parsed (atom 0)
            serializer (reify rpc/JSONSerialization
                         (json-serialize [_ value] (rpc/json-serialize serde value))
                         (json-deserialize [_ input] (swap! parsed inc) (rpc/json-deserialize serde input)))
            ctx (context {} serializer)
            sessions (http/memory-sessions-store)
            req {:request-method :post
                 :headers (cond-> {"content-type" "application/json" "accept" "application/json, text/event-stream"}
                            (= method "server/discover")
                            (assoc "mcp-method" method "mcp-protocol-version" version))}]
        (doseq [source [:stream :reader]]
          (let [reject (http/ring-handler ctx sessions {:max-request-body-bytes (dec size)})
                accept (http/ring-handler ctx sessions {:max-request-body-bytes size})
                make-body #(case source
                             :stream (ByteArrayInputStream. (utf8 text))
                             :reader (StringReader. text))
                n @parsed]
            (is (= {:rejected 413 :accepted 200 :parsed 1}
                   {:rejected (:status (ring-call reject (assoc req :body (make-body)) async?))
                    :accepted (:status (ring-call accept (assoc req :body (make-body)) async?))
                    :parsed (- @parsed n)}))))))))

(deftest http-overflow-does-not-drain-body-test
  (let [closed? (atom false)
        in (proxy [ByteArrayInputStream] [(byte-array 123)]
             (close [] (reset! closed? true)))
        handler (http/ring-handler (context {}) (http/memory-sessions-store) {:max-request-body-bytes 10})
        result (handler {:request-method :post :headers {"content-type" "application/json"} :body in})]
    (is (= {:status 413 :closed? true :remaining 112}
           {:status (:status result) :closed? @closed? :remaining (.available in)}))))

(deftest stdio-line-limit-test
  (are [limit expected] (= expected
                           (let [seen (atom [])
                                 closed (atom [])
                                 in (proxy [ByteArrayInputStream] [(utf8 "é\r\nx\ry\nabc\nz")]
                                      (close [] (swap! closed conj :input)))
                                 out (proxy [ByteArrayOutputStream] []
                                       (close [] (swap! closed conj :output)))]
                             (with-redefs [streams/process (fn [_ msg & _] (swap! seen conj msg) nil)]
                               (server/start-server-on-streams (context {}) in out {:max-line-bytes limit}))
                             {:seen @seen :closed @closed}))
    1 {:seen [] :closed []}
    2 {:seen ["é" "x" "y"] :closed []}
    3 {:seen ["é" "x" "y" "abc" "z"] :closed []}
    nil {:seen ["é" "x" "y" "abc" "z"] :closed []}))

(deftest content-stream-limit-test
  (doseq [method ["tools/call" "prompts/get" "resources/read"]
          async? [false true]
          [size supported?] [[3 true] [4 false]]]
    (testing (str method " async=" async? " bytes=" size)
      (let [closed? (atom false)
            in (proxy [ByteArrayInputStream] [(byte-array size)]
                 (close [] (reset! closed? true)))
            ctx (context {::mcp/max-content-stream-bytes 3})
            uri "file:///sample"
            result (case method
                     "tools/call" (c/image-content in "image/png")
                     "prompts/get" (c/message :user (c/embedded-content (c/resource in nil uri)))
                     "resources/read" (c/resource in nil uri))
            completion (CompletableFuture.)
            handler (fn [_ _] (if async? completion result))]
        (server/add-tool ctx (server/tool "sample" "Sample" (server/obj-schema nil {} []) handler))
        (server/add-prompt ctx (server/prompt "sample" "Sample" {} {} handler))
        (server/set-resources-handler ctx (lookup/lookup-map false))
        (lookup/add-resource ctx {:uri uri :name "sample" :description "Sample"} handler)
        (let [response (streams/process ctx (rpc/json-serialize serde {:jsonrpc "2.0" :id 1 :method method
                                                                       :params {:_meta metadata :name "sample" :uri uri}}))
              response (if async?
                         (do (.complete completion result) (.get ^CompletableFuture response 2 TimeUnit/SECONDS))
                         response)]
          (is (= {:id 1 :closed? true :result? supported? :error (when-not supported? -32603)}
                 {:id (:id response) :closed? @closed? :result? (contains? response :result)
                  :error (get-in response [:error :code])})))))))

(deftest limit-configuration-test
  (is (= {::mcp/max-subscription-listeners 128 ::mcp/max-subscription-uris 256 ::mcp/max-content-stream-bytes nil}
         (select-keys @(context {}) [::mcp/max-subscription-listeners ::mcp/max-subscription-uris
                                     ::mcp/max-content-stream-bytes])))
  (are [opts] (thrown? clojure.lang.ExceptionInfo (context opts))
    {::mcp/max-subscription-listeners 0}
    {::mcp/max-subscription-uris -2}
    {::mcp/max-content-stream-bytes 2.5})
  (is (thrown? clojure.lang.ExceptionInfo
               (http/ring-handler (context {}) (http/memory-sessions-store) {:max-request-body-bytes false})))
  (is (thrown? clojure.lang.ExceptionInfo
               (server/start-server-on-streams (context {}) nil nil {:max-line-bytes 0}))))
