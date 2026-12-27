(ns org.clojars.roklenarcic.mcp-server.resource-limits-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [ring.core.protocols])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream StringReader)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CompletableFuture TimeUnit)))

(def ^:private serde (json/serde {}))
(def ^:private version "2026-07-28")
(def ^:private metadata {"io.modelcontextprotocol/protocolVersion" version
                         "io.modelcontextprotocol/clientCapabilities" {}})

(defn- context
  ([opts] (context opts serde))
  ([opts serializer]
   (server/create-server (merge {:server-info (server/server-info "S" "1")
                                 :serde serializer}
                                opts))))

(defn- utf8 ^bytes [^String s] (.getBytes s StandardCharsets/UTF_8))

(defn- ring-call [handler req async?]
  (if async?
    (let [result (promise)]
      (handler req #(deliver result %) #(deliver result %))
      (deref result 2000 ::timeout))
    (handler req)))

(deftest unknown-transport-options-test
  (let [ctx (context {})]
    (are [k call] (= {:unknown [k]}
                     (try call (catch clojure.lang.ExceptionInfo e (ex-data e))))
      :allowed-host (http/ring-handler ctx {:allowed-host ["localhost"]})
      :allowed-origin (http/ring-handler ctx {:allowed-origin []})
      :max-request-bytes (http/ring-handler ctx {:max-request-bytes 1024})
      :max-session (legacy-http/memory-sessions-store {:max-session 10})
      :replay-capacity (legacy-http/create-session ctx {:replay-capacity 5})
      :transport-metadata (streams/run ctx (ByteArrayInputStream. (byte-array 0))
                                       (ByteArrayOutputStream.) {:transport-metadata {}}))))

(deftest utf8-limit-matches-jdk-test
  (let [prefix (.repeat "a" 4095)
        high (char 0xd800)
        low (char 0xdc00)]
    (are [text] (let [size (alength (utf8 text))]
                  (= [true false false]
                     (mapv #(bounded/exceeds-utf8-limit? text %) [(dec size) size (inc size)])))
      "ascii"
      "é漢🙂"
      (str prefix "🙂" prefix "🙂")
      (str prefix high "x" low high)
      (.repeat "漢" 8193))))

(deftest http-body-limit-test
  (doseq [async? [false true]
          [method params] [["initialize" {:protocolVersion "2025-11-25"
                                          :capabilities {}
                                          :clientInfo {:name "c" :version "1"}}]
                           ["server/discover" {:_meta metadata}]]]
    (testing (str method " async=" async?)
      (let [text (ser/serialize serde {:jsonrpc "2.0" :id "é" :method method :params params})
            byte-size (alength (utf8 text))
            parsed (atom 0)
            serializer (reify ser/Serializer
                         (serialize [_ value] (ser/serialize serde value))
                         (deserialize [_ input] (swap! parsed inc) (ser/deserialize serde input)))
            ctx (context {} serializer)
            sessions (legacy-http/memory-sessions-store)
            req {:request-method :post
                 :headers (cond-> {"content-type" "application/json" "accept" "application/json, text/event-stream"}
                            (= method "server/discover")
                            (assoc "mcp-method" method "mcp-protocol-version" version))}]
        (doseq [source [:stream :reader :string]]
          (let [size (if (= source :reader) (count text) byte-size)
                reject (http/ring-handler ctx {:legacy-sessions sessions :max-request-body-bytes (dec size)})
                accept (http/ring-handler ctx {:legacy-sessions sessions :max-request-body-bytes size})
                make-body #(case source
                             :stream (ByteArrayInputStream. (utf8 text))
                             :reader (StringReader. text)
                             :string text)
                n @parsed]
            (is (= {:rejected 413 :accepted 200 :parsed 1}
                   {:rejected (:status (ring-call reject (assoc req :body (make-body)) async?))
                    :accepted (:status (ring-call accept (assoc req :body (make-body)) async?))
                    :parsed (- @parsed n)}))))))))

(deftest http-overflow-does-not-drain-body-test
  (let [closed? (atom false)
        in (proxy [ByteArrayInputStream] [(byte-array 123)]
             (close [] (reset! closed? true)))
        handler (http/ring-handler (context {}) {:max-request-body-bytes 10})
        result (handler {:request-method :post :headers {"content-type" "application/json"} :body in})]
    (is (= {:status 413 :closed? true :remaining 112}
           {:status (:status result) :closed? @closed? :remaining (.available in)})))
  (testing "declared Content-Length above limit rejects before reading any bytes"
    (doseq [extra [{:content-length 123}
                   {:headers {"content-type" "application/json" "content-length" "123"}}
                   {:content-length -1
                    :headers {"content-type" "application/json" "content-length" "2147483648"}}]]
      (let [closed? (atom false)
            in (proxy [ByteArrayInputStream] [(byte-array 123)]
                 (close [] (reset! closed? true)))
            handler (http/ring-handler (context {}) {:max-request-body-bytes 10})
            result (handler (merge {:request-method :post :headers {"content-type" "application/json"} :body in}
                                   extra))]
        (is (= {:status 413 :closed? true :remaining 123}
               {:status (:status result) :closed? @closed? :remaining (.available in)}))))))

(deftest parse-error-message-exposure-test
  (let [ctx (context {} (json/serde {:key-fn (fn [_] (throw (Exception. "bad key")))}))
        conn (streams/connection ctx)
        handler (http/ring-handler ctx)
        msg "{\"x\":1}"
        error {:code -32700 :message "Parse error"}]
    (doseq [expose? [false true]]
      (server/configure! ctx {:expose-error-messages? expose?})
      (let [resp (handler {:request-method :post :headers {"content-type" "application/json"} :body msg})
            expected {:jsonrpc "2.0" :id nil :error (cond-> error expose? (assoc :data "bad key"))}]
        (is (= [400 expected expected]
               [(:status resp) (ser/deserialize serde (:body resp)) (streams/process conn msg)]))))))

(deftest deeply-nested-json-returns-parse-error-test
  ;; A valid nested array can parse successfully depending on stack size and JIT
  ;; compilation. Use malformed input and exercise overflow handling independently.
  (doseq [[parser input] [[serde (str (.repeat "[" 20000) "!")]
                          [(json/serde {:key-fn (fn [_] (throw (StackOverflowError.)))}) "{\"x\":1}"]]]
    (let [ctx (context {} parser)
          handler (http/ring-handler ctx)
          http-resp (handler {:request-method :post
                              :headers {"content-type" "application/json" "accept" "application/json, text/event-stream"}
                              :body (ByteArrayInputStream. (utf8 input))})
          stdio-resp (streams/process (streams/connection ctx) input)]
      (is (= {:http-status 400 :http-code -32700 :stdio-code -32700}
             {:http-status (:status http-resp)
              :http-code (get-in (ser/deserialize serde (:body http-resp)) [:error :code])
              :stdio-code (get-in stdio-resp [:error :code])})))))

(defn- content-stream-call [method in completion]
  (let [ctx (context {:executor nil :max-content-stream-bytes 3})
        uri "file:///sample"
        result (case method
                 "tools/call" (c/image-content in "image/png")
                 "prompts/get" (c/message :user (c/embedded-content (c/resource in nil uri)))
                 "resources/read" (c/resource in nil uri))
        handler (constantly (or completion result))
        tracker (cancel/make-tracker)
        conn (streams/connection ctx)
        call #(streams/process conn (ser/serialize serde (assoc % :jsonrpc "2.0")) tracker)]
    (server/add-tool ctx (server/tool "sample" (server/obj-schema nil {} []) handler :description "Sample"))
    (server/add-prompt ctx (server/prompt "sample" handler :description "Sample"))
    (server/add-resource ctx (server/resource-spec uri "sample" handler :description "Sample"))
    {:response (call {:id 1 :method method :params {:_meta metadata :name "sample" :uri uri}})
     :result result
     :cancel! #(call {:method "notifications/cancelled" :params {:_meta metadata :requestId 1}})}))

(deftest cancelled-content-stream-test
  (doseq [method ["tools/call" "prompts/get" "resources/read"]]
    (testing method
      (let [closed? (atom false)
            in (proxy [ByteArrayInputStream] [(byte-array 4)]
                 (close [] (reset! closed? true)))
            completion (CompletableFuture.)
            {:keys [response result cancel!]} (content-stream-call method in completion)]
        (cancel!)
        (.complete completion result)
        (is (= {:reply nil :closed? true :unread 4}
               {:reply (deref response 2000 ::pending) :closed? @closed? :unread (.available in)}))))))

(deftest content-stream-limit-test
  (doseq [method ["tools/call" "prompts/get" "resources/read"]
          async? [false true]
          [size supported?] [[3 true] [4 false]]]
    (testing (str method " async=" async? " bytes=" size)
      (let [closed? (atom false)
            in (proxy [ByteArrayInputStream] [(byte-array size)]
                 (close [] (reset! closed? true)))
            completion (when async? (CompletableFuture.))
            {:keys [response result]} (content-stream-call method in completion)
            response (if async?
                       (do (.complete completion result) (.get ^CompletableFuture response 2 TimeUnit/SECONDS))
                       response)]
        (is (= {:id 1 :closed? true :result? supported? :error (when-not supported? -32603)}
               {:id (:id response) :closed? @closed? :result? (contains? response :result)
                :error (get-in response [:error :code])}))))))

(deftest content-stream-failure-closes-remaining-streams-test
  (doseq [method ["tools/call" "prompts/get" "resources/read"]]
    (testing method
      (let [closed (atom [])
            make-in (fn [tag size]
                      (proxy [ByteArrayInputStream] [(byte-array size)]
                        (close [] (swap! closed conj tag))))
            in1 (make-in :first 4)
            in2 (make-in :second 2)
            ctx (context {:executor nil :max-content-stream-bytes 3})
            uri "file:///multi"
            result (case method
                     "tools/call" [(c/image-content in1 "image/png") (c/audio-content in2 "audio/mpeg")]
                     "prompts/get" (c/prompt-result [(c/message :user (c/image-content in1 "image/png"))
                                                     (c/message :user (c/embedded-content (c/resource in2 nil uri)))]
                                                    :description "p")
                     "resources/read" (c/resource-result [(c/resource in1 nil uri) (c/resource in2 nil uri)]))
            handler (constantly result)]
        (server/add-tool ctx (server/tool "multi" (server/obj-schema nil {} []) handler :description "Multi"))
        (server/add-prompt ctx (server/prompt "multi" handler :description "Multi"))
        (server/add-resource ctx (server/resource-spec uri "multi" handler :description "Multi"))
        (let [response (streams/process (streams/connection ctx) (ser/serialize serde {:jsonrpc "2.0" :id 1 :method method
                                                                                       :params {:_meta metadata :name "multi" :uri uri}}))]
          (is (= {:error -32603 :closed #{:first :second}}
                 {:error (get-in response [:error :code])
                  :closed (set @closed)})))))))

(deftest subscriptions-disabled-with-boolean-flag-test
  (let [on-sub-calls (atom 0)
        ctx (context {:subscriptions? false
                      :on-subscribe (fn [_ accepted] (swap! on-sub-calls inc) accepted)})
        _ (server/add-tool ctx (server/tool "ping" (server/obj-schema nil {} []) (fn [_ _] "pong") :description "Ping"))
        handler (http/ring-handler ctx)
        body (ser/serialize serde {:jsonrpc "2.0" :id 1 :method "subscriptions/listen"
                                   :params {:_meta metadata :notifications {:toolsListChanged true}}})
        resp (handler {:request-method :post
                       :headers {"content-type" "application/json"
                                 "accept" "text/event-stream"
                                 "mcp-method" "subscriptions/listen"
                                 "mcp-protocol-version" version}
                       :body (ByteArrayInputStream. (utf8 body))})
        out (ByteArrayOutputStream.)]
    (ring.core.protocols/write-body-to-stream (:body resp) resp out)
    (let [line (first (filter #(.startsWith ^String % "data: ") (.split (.toString out "UTF-8") "\n")))
          payload (when line (ser/deserialize serde (subs line 6)))
          discover-body (ser/serialize serde {:jsonrpc "2.0" :id 2 :method "server/discover"
                                              :params {:_meta metadata}})
          discover-resp (handler {:request-method :post
                                  :headers {"content-type" "application/json"
                                            "accept" "application/json"
                                            "mcp-method" "server/discover"
                                            "mcp-protocol-version" version}
                                  :body (ByteArrayInputStream. (utf8 discover-body))})
          discover-payload (ser/deserialize serde (:body discover-resp))]
      (is (= {:status 200
              :on-sub-calls 0
              :payload {:jsonrpc "2.0" :id 1
                        :error {:code -32000 :message "Subscriptions are disabled"}}
              :discover-status 200
              :discover-caps {:tools {}}}
             {:status (:status resp)
              :on-sub-calls @on-sub-calls
              :payload payload
              :discover-status (:status discover-resp)
              :discover-caps (get-in discover-payload [:result :capabilities])})))))

(deftest limit-configuration-test
  (is (= {:subscriptions? true :max-subscription-listeners 1024 :max-subscription-uris 1024 :max-content-stream-bytes nil}
         (select-keys @(context {}) [:subscriptions? :max-subscription-listeners :max-subscription-uris
                                     :max-content-stream-bytes])))
  (is (= {:subscriptions? false :max-subscription-listeners nil :max-subscription-uris nil}
         (select-keys @(context {:subscriptions? false :max-subscription-listeners nil :max-subscription-uris nil})
                      [:subscriptions? :max-subscription-listeners :max-subscription-uris])))
  (are [opts] (thrown? clojure.lang.ExceptionInfo (context opts))
    {:max-subscription-listeners 0}
    {:max-subscription-listeners -1}
    {:max-subscription-uris 0}
    {:max-subscription-uris -2}
    {:max-content-stream-bytes 0}
    {:max-content-stream-bytes 2.5}
    {:subscriptions? nil}
    {:subscriptions? "no"})
  (is (thrown? clojure.lang.ExceptionInfo
               (http/ring-handler (context {}) {:max-request-body-bytes false}))))
