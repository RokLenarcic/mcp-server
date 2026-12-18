(ns org.clojars.roklenarcic.mcp-server.server.http-integration-test
  (:require [charred.api :as json]
            [clj-http.client :as client]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io Closeable)
           (java.util.concurrent CompletableFuture CountDownLatch TimeUnit)))

(def origin "http://localhost:3000")
(def post-accept "application/json, text/event-stream")
(def get-accept "text/event-stream")

(defn create-test-session []
  (server/create-server
   {:server-info (server/server-info "Test HTTP MCP Server" "1.0.0"
                                     :instructions "Test server for HTTP integration"
                                     :logging :debug)
    :serde (charred/serde {})}))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/let} with-test-server
  "Starts a legacy HTTP test server. `spec` is a server or
  {:template server :async? bool}."
  [[binding spec] & body]
  `(let [spec# ~spec
         template# (:template spec# spec#)
         opts# (if (contains? spec# :template) (dissoc spec# :template) {})
         sessions# (legacy-http/memory-sessions-store)
         handler# (http/ring-handler template#
                                     {:legacy-sessions sessions#
                                      :allowed-origins ["http://localhost:3000" "http://127.0.0.1:3000"]})]
     (test-in/with-jetty [jetty-info# (assoc opts# :handler handler#)]
       (let [~binding (assoc jetty-info# :sessions sessions#)]
         ~@body))))

(defn post-request
  ([url body] (post-request url body {}))
  ([url body headers] (post-request url body headers {}))
  ([url body headers opts]
   (client/post url
                (merge {:body (if (string? body) body (json/write-json-str body))
                        :headers (merge {"Content-Type" "application/json"
                                         "Accept" post-accept
                                         "Origin" origin}
                                        headers)
                        :throw-exceptions false}
                       opts))))

(defn- post-rpc
  ([url session-id method params id]
   (post-rpc url session-id method params id {} {}))
  ([url session-id method params id headers]
   (post-rpc url session-id method params id headers {}))
  ([url session-id method params id headers opts]
   (post-request url
                 (cond-> {:jsonrpc "2.0" :method method :params params}
                   (some? id) (assoc :id id))
                 (cond-> headers
                   session-id (assoc "Mcp-Session-Id" session-id))
                 opts)))

(defn get-request
  ([url] (get-request url {}))
  ([url headers] (get-request url headers {}))
  ([url headers opts]
   (client/get url (merge {:headers (merge {"Accept" get-accept
                                            "Origin" origin}
                                           headers)
                           :throw-exceptions false
                           :socket-timeout 2000
                           :connection-timeout 2000}
                          opts))))

(defn delete-request
  ([url] (delete-request url {}))
  ([url headers]
   (client/delete url {:headers (merge {"Origin" origin} headers)
                       :throw-exceptions false})))

(defn- init-req
  ([] (init-req init/server-protocol-version 1 {}))
  ([version id] (init-req version id {}))
  ([version id capabilities]
   {:jsonrpc "2.0"
    :method "initialize"
    :params {:protocolVersion version
             :capabilities capabilities
             :clientInfo {:name "Test HTTP Client" :version "1.0.0"}}
    :id id}))

(defn- sse-resp [response]
  (let [events (test-in/parse-sse-events (:body response))
        ids (mapv :event-id events)]
    {:status (:status response)
     :content-type (get-in response [:headers "content-type"])
     :event-ids ids
     :increasing-ids? (and (every? some? ids) (or (< (count ids) 2) (apply < ids)))
     :events (mapv :data events)}))

(defn- json-resp [response]
  {:status (:status response)
   :content-type (get-in response [:headers "content-type"])
   :body (some-> (:body response) not-empty json/read-json)})

(defn initialize-session [{:keys [base-url]}]
  (let [response (post-request base-url (init-req))
        session-id (get-in response [:headers "mcp-session-id"])]
    (post-rpc base-url session-id "notifications/initialized" {} nil)
    session-id))

(deftest http-initialization-test
  (with-test-server [{:keys [base-url sessions]} (create-test-session)]
    (testing "Initialize with invalid params does not leave a session in the store"
      (let [response (post-request base-url (init-req init/server-protocol-version 1 "not-an-object"))]
        (is (match? {:status 200
                     :session-id nil
                     :sessions 0
                     :body {"jsonrpc" "2.0"
                            "error" {"code" -32602 "message" "Param 'capabilities' must be an object"}
                            "id" 1}}
                    (assoc (json-resp response)
                           :session-id (get-in response [:headers "mcp-session-id"])
                           :sessions (count (legacy-http/all-sessions sessions)))))))

    (testing "POST /mcp without Mcp-Session-Id and a valid initialize request creates a session"
      (let [response (post-request base-url (init-req))
            session-id (get-in response [:headers "mcp-session-id"])]
        (is (match? {:status 200
                     :content-type "application/json"
                     :session-id some?
                     :stored? true
                     :body {"jsonrpc" "2.0"
                            "result" {"protocolVersion" init/server-protocol-version
                                      "capabilities" map?
                                      "serverInfo" map?}
                            "id" 1}}
                    (assoc (json-resp response)
                           :session-id session-id
                           :stored? (some? (legacy-http/get-session sessions session-id)))))))

    (testing "Initialize negotiates supported and unknown legacy protocol versions"
      (are [req-version id]
           (match? {:status 200
                    :body {"jsonrpc" "2.0"
                           "result" {"protocolVersion" init/server-protocol-version}
                           "id" id}}
                   (json-resp (post-request base-url (init-req req-version id))))
        init/server-protocol-version 1
        "1999-01-01" 2))))

(deftest http-session-management-test
  (testing "Invalid DELETE leaves the session usable; valid DELETE removes it"
    (with-test-server [{:keys [base-url sessions] :as server-info} (create-test-session)]
      (let [session-id (initialize-session server-info)
            headers {"Mcp-Session-Id" session-id}
            stored-before? (some? (legacy-http/get-session sessions session-id))
            invalid-deletes (mapv #(:status (delete-request base-url (assoc headers "MCP-Protocol-Version" %)))
                                  ["1999-01-01" "2026-07-28"])
            ping-before (sse-resp (post-rpc base-url session-id "ping" {} 2))
            del-status (:status (delete-request base-url headers))
            stored-after? (some? (legacy-http/get-session sessions session-id))
            ping-after-status (:status (post-rpc base-url session-id "ping" {} 3))]
        (is (match? {:stored-before? true
                     :invalid-deletes [400 400]
                     :ping-before {:status 200
                                   :content-type "text/event-stream"
                                   :events [{"jsonrpc" "2.0" "result" {} "id" 2}]}
                     :del-status 200
                     :stored-after? false
                     :ping-after-status 404}
                    {:stored-before? stored-before?
                     :invalid-deletes invalid-deletes
                     :ping-before ping-before
                     :del-status del-status
                     :stored-after? stored-after?
                     :ping-after-status ping-after-status}))))))

(deftest http-tools-integration-test
  (testing "Tool listing and invocation over HTTP return SSE-wrapped JSON bodies"
    (let [template (create-test-session)]
      (server/add-tool template
                       (server/tool "calculator"
                                    (server/obj-schema "Calculator params"
                                                       {:operation (server/str-schema "Operation" nil)
                                                        :a (server/num-schema "First number")
                                                        :b (server/num-schema "Second number")}
                                                       ["operation" "a" "b"])
                                    (fn [_ params]
                                      (case (:operation params)
                                        "add" (+ (:a params) (:b params))
                                        "multiply" (* (:a params) (:b params))))
                                    :description "Simple calculator"))
      (with-test-server [{:keys [base-url] :as server-info} template]
        (let [session-id (initialize-session server-info)]
          (is (match? {:list {:status 200
                              :content-type "text/event-stream"
                              :events [{"jsonrpc" "2.0"
                                        "result" {"tools" [{"name" "calculator"
                                                            "description" "Simple calculator"
                                                            "inputSchema" map?}]}
                                        "id" 2}]}
                       :call {:status 200
                              :content-type "text/event-stream"
                              :events [{"jsonrpc" "2.0"
                                        "result" {"content" [{"type" "text" "text" "8"}]
                                                  "isError" false}
                                        "id" 3}]}}
                      {:list (sse-resp (post-rpc base-url session-id "tools/list" {} 2))
                       :call (sse-resp (post-rpc base-url session-id "tools/call"
                                                 {:name "calculator"
                                                  :arguments {:operation "add" :a 5 :b 3}}
                                                 3))})))))))

(deftest http-post-sse-piggyback-notification-test
  (testing "A tool handler that sends a notification mid-dispatch piggybacks it on the POST-SSE response stream"
    (let [template (create-test-session)]
      (server/add-tool template
                       (server/tool "notify-then-reply"
                                    (server/obj-schema "params" {} [])
                                    (fn [exchange _]
                                      ((c/notification-sender exchange)
                                       "notifications/message"
                                       {:level "info" :data "piggyback"})
                                      "ok")
                                    :description "Sends a notification and replies"))
      (with-test-server [{:keys [base-url] :as server-info} template]
        (let [session-id (initialize-session server-info)]
          (is (match? {:status 200
                       :content-type "text/event-stream"
                       :increasing-ids? true
                       :events [{"jsonrpc" "2.0"
                                 "method" "notifications/message"
                                 "params" {"level" "info" "data" "piggyback"}}
                                {"jsonrpc" "2.0"
                                 "result" {"content" [{"type" "text" "text" "ok"}]
                                           "isError" false}
                                 "id" 7}]}
                      (sse-resp (post-rpc base-url session-id "tools/call"
                                          {:name "notify-then-reply" :arguments {}} 7)))))))))

(deftest http-post-sse-cross-request-isolation-test
  (testing "Concurrent POST handlers route their notifications strictly to their own POST-SSE stream"
    (let [latch (CountDownLatch. 2)
          template (create-test-session)]
      (server/add-tool template
                       (server/tool "tag-notify"
                                    (server/obj-schema "params" {:tag (server/str-schema "tag" nil)} ["tag"])
                                    (fn [exchange {:keys [tag]}]
                                      ((c/notification-sender exchange)
                                       "notifications/message"
                                       {:level "info" :data tag})
                                      (.countDown latch)
                                      (.await latch 5 TimeUnit/SECONDS)
                                      tag)
                                    :description "Sends a tagged notification then awaits the sibling before replying"))
      (with-test-server [{:keys [base-url] :as server-info} template]
        (let [session-id (initialize-session server-info)
              send-post (fn [tag req-id]
                          (future
                            (sse-resp (post-rpc base-url session-id "tools/call"
                                                {:name "tag-notify" :arguments {:tag tag}} req-id))))
              expected-for (fn [tag req-id]
                             {:status 200
                              :content-type "text/event-stream"
                              :increasing-ids? true
                              :events [{"jsonrpc" "2.0" "method" "notifications/message"
                                        "params" {"level" "info" "data" tag}}
                                       {"jsonrpc" "2.0" "id" req-id
                                        "result" {"content" [{"type" "text" "text" tag}] "isError" false}}]})
              f-a (send-post "A" 100)
              f-b (send-post "B" 101)]
          (is (match? {:a (expected-for "A" 100)
                       :b (expected-for "B" 101)}
                      {:a @f-a :b @f-b})))))))

(deftest http-post-sse-flush-commits-headers-before-handler-test
  (testing "Initial flush() in post-sse-resp commits 200+SSE headers before the handler finishes"
    (let [handler-started (promise)
          handler-finished (promise)
          handler-unblock (promise)
          template (create-test-session)]
      (server/add-tool template
                       (server/tool "slow-tool"
                                    (server/obj-schema "params" {} [])
                                    (fn [_ _]
                                      (deliver handler-started true)
                                      (deref handler-unblock 5000 nil)
                                      (deliver handler-finished true)
                                      "done")
                                    :description "blocks until released"))
      (with-test-server [{:keys [base-url] :as server-info} {:template template :async? true}]
        (try
          (let [session-id (initialize-session server-info)
                resp (post-rpc base-url session-id "tools/call" {:name "slow-tool" :arguments {}} 42
                               {} {:as :stream :socket-timeout 5000})]
            (with-open [^Closeable _ (:body resp)]
              (let [before-unblock {:status (:status resp)
                                    :content-type (get-in resp [:headers "content-type"])
                                    :started? (deref handler-started 2000 false)
                                    :finished-early? (realized? handler-finished)}]
                (deliver handler-unblock true)
                (is (= {:status 200
                        :content-type "text/event-stream"
                        :started? true
                        :finished-early? false
                        :finished-after? true}
                       (assoc before-unblock :finished-after? (deref handler-finished 2000 false)))))))
          (finally
            (deliver handler-unblock true)))))))

(deftest http-post-sse-async-completable-future-test
  (let [result (CompletableFuture.)
        template (create-test-session)]
    (server/add-tool template
                     (server/tool "async-notify-then-reply"
                                  (server/obj-schema nil {} [])
                                  (fn [exchange _]
                                    ((c/notification-sender exchange)
                                     "notifications/message"
                                     {:level "info" :data "starting"})
                                    result)
                                  :description "Notify before completing"))
    (with-test-server [{:keys [base-url] :as server-info} {:template template :async? true}]
      (try
        (let [session-id (initialize-session server-info)
              response (post-rpc base-url session-id "tools/call"
                                 {:name "async-notify-then-reply" :arguments {}} 200
                                 {} {:as :stream :socket-timeout 5000 :connection-timeout 5000})]
          (with-open [reader (io/reader (:body response))]
            (let [notification (test-in/read-sse-event reader)
                  done-before? (.isDone result)
                  _ (.complete result "hello")
                  reply (test-in/read-sse-event reader)
                  eof (test-in/read-sse-event reader)]
              (is (match? {:status 200
                           :content-type "text/event-stream"
                           :done-before? false
                           :increasing-ids? true
                           :eof nil
                           :events [{"jsonrpc" "2.0" "method" "notifications/message"
                                     "params" {"level" "info" "data" "starting"}}
                                    {"jsonrpc" "2.0" "id" 200
                                     "result" {"content" [{"type" "text" "text" "hello"}] "isError" false}}]}
                          {:status (:status response)
                           :content-type (get-in response [:headers "content-type"])
                           :done-before? done-before?
                           :increasing-ids? (< (:event-id notification) (:event-id reply))
                           :eof eof
                           :events (mapv :data [notification reply])})))))
        (finally (.complete result "hello"))))))

(deftest http-resources-integration-test
  (testing "Resource listing and reading over HTTP return SSE-wrapped JSON bodies"
    (let [template (create-test-session)]
      (server/add-resource
       template
       (server/resource-spec "file:///test.txt" "Test File"
                             (fn [_ _] "Hello from file!")
                             :description "A test file"
                             :mime-type "text/plain"))
      (with-test-server [{:keys [base-url] :as server-info} template]
        (let [session-id (initialize-session server-info)]
          (is (match? {:list {:status 200
                              :content-type "text/event-stream"
                              :events [{"jsonrpc" "2.0"
                                        "result" {"resources" [{"uri" "file:///test.txt"
                                                                "name" "Test File"
                                                                "description" "A test file"
                                                                "mimeType" "text/plain"}]}
                                        "id" 2}]}
                       :read {:status 200
                              :content-type "text/event-stream"
                              :events [{"jsonrpc" "2.0"
                                        "result" {"contents" [{"uri" "file:///test.txt"
                                                               "text" "Hello from file!"
                                                               "mimeType" "text/plain"}]}
                                        "id" 3}]}}
                      {:list (sse-resp (post-rpc base-url session-id "resources/list" {} 2))
                       :read (sse-resp (post-rpc base-url session-id "resources/read"
                                                 {:uri "file:///test.txt"} 3))})))))))

(deftest http-get-sse-test
  (testing "GET /mcp with valid session returns text/event-stream and drains queued notifications"
    (with-test-server [{:keys [base-url sessions] :as server-info} (create-test-session)]
      (let [session-id (initialize-session server-info)
            headers {"Mcp-Session-Id" session-id}
            session (legacy-http/get-session sessions session-id)
            empty-resp (sse-resp (get-request base-url headers))]
        (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "hello"})
        (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "world"})
        (is (match? {:empty {:status 200 :content-type "text/event-stream" :events []}
                     :drained {:status 200
                               :content-type "text/event-stream"
                               :events [{"jsonrpc" "2.0" "method" "notifications/message"
                                         "params" {"level" "info" "data" "hello"}}
                                        {"jsonrpc" "2.0" "method" "notifications/message"
                                         "params" {"level" "info" "data" "world"}}]}}
                    {:empty empty-resp
                     :drained (sse-resp (get-request base-url headers))}))))))

(deftest http-async-get-sse-test
  (with-test-server [{:keys [base-url sessions] :as server-info} {:template (create-test-session) :async? true}]
    (let [session-id (initialize-session server-info)
          headers {"Mcp-Session-Id" session-id}
          session (:session (legacy-http/get-session sessions session-id))
          notify! #(rpc/send-notification session "notifications/message" {:level "info" :data %})]
      (notify! "queued")
      (let [response (get-request base-url headers {:as :stream})]
        (with-open [reader (io/reader (:body response))]
          (let [queued (test-in/read-sse-event reader)
                _ (notify! "live")
                live (test-in/read-sse-event reader)
                del-status (:status (delete-request base-url headers))
                eof (test-in/read-sse-event reader)]
            (is (= {:status 200
                    :type "text/event-stream"
                    :messages ["queued" "live"]
                    :del-status 200
                    :eof nil}
                   {:status (:status response)
                    :type (get-in response [:headers "content-type"])
                    :messages (mapv #(get-in % [:data "params" "data"]) [queued live])
                    :del-status del-status
                    :eof eof}))))))))

(deftest http-get-sse-server-request-response-test
  (testing "Server-initiated request via SSE + client POST response completes the pending future"
    (with-test-server [{:keys [base-url sessions] :as server-info} (create-test-session)]
      (let [session-id (initialize-session server-info)
            headers {"Mcp-Session-Id" session-id}
            session (legacy-http/get-session sessions session-id)
            fut (l.rpc/send-request (:session session) "sampling/createMessage" {:question "hi"} (fn [_]) 30)
            get-resp (sse-resp (get-request base-url headers))
            req-id (get-in get-resp [:events 0 "id"])
            post-resp (post-request base-url {:jsonrpc "2.0" :id req-id :result {:answer "yo"}} headers)]
        (is (match? {:get {:status 200
                           :events [{"jsonrpc" "2.0"
                                     "method" "sampling/createMessage"
                                     "params" {"question" "hi"}
                                     "id" req-id}]}
                     :post-status 202
                     :done? true
                     :result {:answer "yo"}}
                    {:get get-resp
                     :post-status (:status post-resp)
                     :done? (.isDone fut)
                     :result (.get fut 1 TimeUnit/SECONDS)}))))))

(deftest http-get-sse-cross-session-isolation-test
  (testing "Concurrent sessions get distinct IDs and a response on the wrong session never completes the originating future"
    (with-test-server [{:keys [base-url sessions] :as server-info} (create-test-session)]
      (let [session-a-id (initialize-session server-info)
            session-b-id (initialize-session server-info)
            session-a (legacy-http/get-session sessions session-a-id)
            fut-a (l.rpc/send-request (:session session-a) "sampling/createMessage" {:question "a"} (fn [_]) 30)
            messages-a (test-in/parse-sse-body (:body (get-request base-url {"Mcp-Session-Id" session-a-id})))
            req-id (get (first messages-a) "id")
            wrong-status (:status (post-request base-url {:jsonrpc "2.0" :id req-id :result {:answer "wrong"}}
                                                {"Mcp-Session-Id" session-b-id}))
            done-after-wrong? (.isDone fut-a)
            right-status (:status (post-request base-url {:jsonrpc "2.0" :id req-id :result {:answer "right"}}
                                                {"Mcp-Session-Id" session-a-id}))]
        (is (= {:distinct? true
                :count 1
                :wrong-status 202
                :done-after-wrong? false
                :right-status 202
                :done-after-right? true
                :result {:answer "right"}}
               {:distinct? (not= session-a-id session-b-id)
                :count (count messages-a)
                :wrong-status wrong-status
                :done-after-wrong? done-after-wrong?
                :right-status right-status
                :done-after-right? (.isDone fut-a)
                :result (.get fut-a 1 TimeUnit/SECONDS)}))))))

(deftest http-get-sse-last-event-id-replay-test
  (testing "GET reconnect with Last-Event-ID replays only events newer than the supplied id"
    (with-test-server [{:keys [base-url sessions] :as server-info} (create-test-session)]
      (let [session-id (initialize-session server-info)
            session (legacy-http/get-session sessions session-id)]
        (doseq [d ["a" "b" "c"]]
          (rpc/send-notification (:session session) "notifications/message" {:level "info" :data d}))
        (let [first-resp (sse-resp (get-request base-url {"Mcp-Session-Id" session-id}))
              _ (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "d"})
              second-resp (sse-resp (get-request base-url {"Mcp-Session-Id" session-id "Last-Event-ID" "2"}))]
          (is (match? {:first {:status 200 :event-ids [1 2 3]}
                       :second {:status 200
                                :event-ids [3 4]
                                :events [{"jsonrpc" "2.0" "method" "notifications/message"
                                          "params" {"level" "info" "data" "c"}}
                                         {"jsonrpc" "2.0" "method" "notifications/message"
                                          "params" {"level" "info" "data" "d"}}]}}
                      {:first first-resp :second second-resp})))))))

(deftest http-status-validation-and-errors-test
  (with-test-server [{:keys [base-url] :as server-info} (create-test-session)]
    (let [session-id (initialize-session server-info)
          ping {:jsonrpc "2.0" :method "ping" :params {} :id 9}]
      (testing "GET session and Accept validation"
        (are [headers expected] (= expected (:status (get-request base-url headers)))
          {} 400
          {"Mcp-Session-Id" "not-a-real-session"} 404
          {"Mcp-Session-Id" session-id "Accept" "application/json"} 406
          {"Mcp-Session-Id" session-id "Accept" "*/*, text/event-stream;q=0"} 406))

      (testing "POST Origin, Content-Type, Accept, protocol version, session, and JSON validation"
        (are [body headers expected] (= expected (:status (post-request base-url body headers)))
          (init-req) {"Origin" origin} 200
          ping {"Origin" "http://evil.com"} 403
          ping {"Mcp-Session-Id" session-id "Content-Type" "text/plain"} 415
          ping {"Mcp-Session-Id" session-id "Accept" "application/json"} 406
          ping {"Mcp-Session-Id" session-id "Accept" "text/event-stream"} 406
          ping {"Mcp-Session-Id" session-id "Accept" "application/json, text/event-stream;q=0"} 406
          ping {"Mcp-Session-Id" session-id "Accept" "Application/*, TEXT/*;Q=0.5"} 200
          ping {"Mcp-Session-Id" session-id "MCP-Protocol-Version" "1999-01-01"} 400
          ping {} 400
          "invalid json{" {} 400
          ping {"Mcp-Session-Id" "invalid-session-id"} 404))

      (testing "Valid MCP-Protocol-Version header, 202 notification, and 405 unsupported method"
        (let [notif (post-rpc base-url session-id "notifications/initialized" {} nil)
              put-status (:status (client/put base-url
                                              {:body "{}"
                                               :headers {"Origin" origin "Content-Type" "application/json"}
                                               :throw-exceptions false}))]
          (is (match? {:versioned {:status 200
                                   :content-type "text/event-stream"
                                   :events [{"jsonrpc" "2.0" "result" {} "id" 1}]}
                       :notif {:status 202 :empty-body? true}
                       :put-status 405}
                      {:versioned (sse-resp (post-rpc base-url session-id "ping" {} 1
                                                      {"MCP-Protocol-Version" init/server-protocol-version}))
                       :notif {:status (:status notif) :empty-body? (str/blank? (:body notif))}
                       :put-status put-status}))))

      (testing "Malformed messages and batches return 400 Invalid Request JSON bodies"
        (are [body expected-data]
             (= {:status 400
                 :content-type "application/json"
                 :body {"jsonrpc" "2.0"
                        "id" nil
                        "error" {"code" -32600 "message" "Invalid Request" "data" expected-data}}}
                (json-resp (post-request base-url body {"Mcp-Session-Id" session-id})))
          {:jsonrpc "2.0"} "Method must be a string"
          [{:jsonrpc "2.0" :method "ping" :params {} :id 1}
           {:jsonrpc "2.0" :method "tools/list" :params {} :id 2}] "Batch requests are not supported")))))
