(ns org.clojars.roklenarcic.mcp-server.server.http-integration-test
  (:require [charred.api :as json]
            [clj-http.client :as client]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.adapter.jetty :as jetty])
  (:import (java.util.concurrent CompletableFuture CountDownLatch TimeUnit)))

(def origin "http://localhost:3000")
(def post-accept "application/json, text/event-stream")
(def get-accept "text/event-stream")

(defn create-test-session []
  (server/create-server
   {:server-info (server/server-info "Test HTTP MCP Server" "1.0.0"
                                     :instructions "Test server for HTTP integration"
                                     :logging :debug)
    :serde (charred/serde {})}))

(defn start-test-server
  ([session-template] (start-test-server session-template {}))
  ([session-template {:keys [async?] :or {async? false}}]
   (let [sessions (legacy-http/memory-sessions-store)
         handler (http/ring-handler session-template
                                    {:legacy-sessions sessions
                                     :allowed-origins ["http://localhost:3000" "http://127.0.0.1:3000"]
                                     :client-req-timeout-ms 30000})
         server (jetty/run-jetty handler {:port 0 :join? false :async? async?})
         port (test-in/local-port server)]
     {:server server :sessions sessions :port port :base-url (str "http://localhost:" port)})))

(defn stop-test-server [server-info]
  (.stop (:server server-info)))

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

(defn- parse-sse-events
  "Parses an SSE response body into a vector of `{:event-id :data}` maps.

  Each event has the shape `id: <event-id>\\ndata: <json>\\n\\n`; we split
  on the SSE event terminator, pull the `id:` and `data:` lines, parse
  the data payload via charred, and parse the id as a Long. Keys come
  back as strings to match the other tests in this namespace."
  [body]
  (->> (str/split body #"\n\n")
       (remove str/blank?)
       (mapv (fn [event]
               (let [lines (str/split-lines event)
                     id-line (some #(when (str/starts-with? % "id: ") %) lines)
                     data-line (some #(when (str/starts-with? % "data: ") %) lines)]
                 {:event-id (when id-line (Long/parseLong (subs id-line (count "id: "))))
                  :data (json/read-json (subs data-line (count "data: ")))})))))

(defn- parse-sse-body
  "Parses an SSE response body into a vector of JSON-decoded events (data only).

  See `parse-sse-events` for a variant that also returns the SSE event id."
  [body]
  (mapv :data (parse-sse-events body)))

(defn- read-sse-event [^java.io.BufferedReader reader]
  (loop [lines []]
    (when-let [line (.readLine reader)]
      (if (str/blank? line)
        (or (when (some #(str/starts-with? % "data: ") lines)
              (first (parse-sse-events (str/join "\n" lines))))
            (recur []))
        (recur (conj lines line))))))

(defn delete-request
  ([url] (delete-request url {}))
  ([url headers]
   (client/delete url {:headers (merge {"Origin" origin} headers)
                       :throw-exceptions false})))

(defn initialize-session [{:keys [base-url]}]
  (let [init-request {:jsonrpc "2.0"
                      :method "initialize"
                      :params {:protocolVersion init/server-protocol-version
                               :capabilities {}
                               :clientInfo {:name "Test HTTP Client" :version "1.0.0"}}
                      :id 1}
        response (post-request base-url init-request)
        session-id (get-in response [:headers "mcp-session-id"])]
    (post-request base-url {:jsonrpc "2.0"
                            :method "notifications/initialized"
                            :params {}}
                  {"Mcp-Session-Id" session-id})
    session-id))

(deftest http-initialization-test
  (testing "POST /mcp without Mcp-Session-Id and a valid initialize request creates a session"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "initialize"
                                      :params {:protocolVersion init/server-protocol-version
                                               :capabilities {}
                                               :clientInfo {:name "Test HTTP Client" :version "1.0.0"}}
                                      :id 1})
              session-id (get-in response [:headers "mcp-session-id"])]
          (is (= 200 (:status response)))
          (is (= "application/json" (get-in response [:headers "content-type"])))
          (is (some? session-id))
          (is (match? {"jsonrpc" "2.0"
                       "result" {"protocolVersion" init/server-protocol-version
                                 "capabilities" map?
                                 "serverInfo" map?}
                       "id" 1}
                      (json/read-json (:body response))))
          (is (some? (legacy-http/get-session (:sessions server-info) session-id))))
        (finally
          (stop-test-server server-info))))))

(deftest http-session-management-test
  (testing "Session lifecycle: ping, delete, ping after delete returns 404"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0" :method "ping" :params {} :id 2}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (match? [{"jsonrpc" "2.0" "result" {} "id" 2}]
                      (parse-sse-body (:body response)))))

        (let [response (delete-request base-url {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response))))

        (let [response (post-request base-url
                                     {:jsonrpc "2.0" :method "ping" :params {} :id 3}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 404 (:status response))))
        (finally
          (stop-test-server server-info))))))

(deftest http-cors-test
  (testing "Origin allowlist blocks unknown origins"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "initialize"
                                      :params {:protocolVersion init/server-protocol-version
                                               :capabilities {}
                                               :clientInfo {:name "Test Client" :version "1.0.0"}}
                                      :id 1}
                                     {"Origin" origin})]
          (is (= 200 (:status response))))

        (let [response (post-request base-url
                                     {:jsonrpc "2.0" :method "ping" :params {} :id 1}
                                     {"Origin" "http://evil.com"})]
          (is (= 403 (:status response))))
        (finally
          (stop-test-server server-info))))))

(deftest http-tools-integration-test
  (testing "Tool listing and invocation over HTTP return SSE-wrapped JSON bodies"
    (let [session-template (create-test-session)
          calculator-tool (server/tool "calculator"
                                       (server/obj-schema "Calculator params"
                                                          {:operation (server/str-schema "Operation" nil)
                                                           :a (server/num-schema "First number")
                                                           :b (server/num-schema "Second number")}
                                                          ["operation" "a" "b"])
                                       (fn [_ params]
                                         (case (:operation params)
                                           "add" (+ (:a params) (:b params))
                                           "multiply" (* (:a params) (:b params))))
                                       :description "Simple calculator")
          _ (server/add-tool session-template calculator-tool)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0" :method "tools/list" :params {} :id 2}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (match? [{"jsonrpc" "2.0"
                        "result" {"tools" [{"name" "calculator"
                                            "description" "Simple calculator"
                                            "inputSchema" map?}]}
                        "id" 2}]
                      (parse-sse-body (:body response)))))

        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "tools/call"
                                      :params {:name "calculator"
                                               :arguments {:operation "add" :a 5 :b 3}}
                                      :id 3}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (match? [{"jsonrpc" "2.0"
                        "result" {"content" [{"type" "text" "text" "8"}]
                                  "isError" false}
                        "id" 3}]
                      (parse-sse-body (:body response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-post-sse-piggyback-notification-test
  (testing "A tool handler that sends a notification mid-dispatch piggybacks it on the POST-SSE response stream"
    (let [session-template (create-test-session)
          notify-tool (server/tool "notify-then-reply"
                                   (server/obj-schema "params" {} [])
                                   (fn [exchange _]
                                     (rpc/send-notification
                                      (c/server exchange)
                                      "notifications/message"
                                      {:level "info" :data "piggyback"})
                                     "ok")
                                   :description "Sends a notification and replies")
          _ (server/add-tool session-template notify-tool)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "tools/call"
                                      :params {:name "notify-then-reply"
                                               :arguments {}}
                                      :id 7}
                                     {"Mcp-Session-Id" session-id})
              events (parse-sse-events (:body response))
              event-ids (mapv :event-id events)]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (= 2 (count events))
              "Notification (piggybacked) and JSON-RPC response should arrive as two SSE events")
          (is (= event-ids (sort event-ids))
              "Event IDs must be strictly monotonic across notification + response")
          (is (apply < event-ids)
              "Event IDs must be strictly increasing")
          (is (match? [{"jsonrpc" "2.0"
                        "method" "notifications/message"
                        "params" {"level" "info" "data" "piggyback"}}
                       {"jsonrpc" "2.0"
                        "result" {"content" [{"type" "text" "text" "ok"}]
                                  "isError" false}
                        "id" 7}]
                      (mapv :data events))
              "Notification must be delivered before the response on the POST-SSE stream"))
        (finally
          (stop-test-server server-info))))))

(deftest http-post-sse-cross-request-isolation-test
  (testing "Notifications produced by concurrently in-flight POST handlers
route to the originating request's POST-SSE response stream, not to a
sibling request's stream. A CountDownLatch forces the two handlers to
overlap so both POST streams are simultaneously registered when each
notification is sent."
    (let [latch (CountDownLatch. 2)
          session-template (create-test-session)
          tag-tool (server/tool "tag-notify"
                                (server/obj-schema "params"
                                                   {:tag (server/str-schema "tag" nil)}
                                                   ["tag"])
                                (fn [exchange params]
                                  (let [tag (:tag params)]
                                    (rpc/send-notification
                                     (c/server exchange)
                                     "notifications/message"
                                     {:level "info" :data tag})
                                    (.countDown latch)
                                    (.await latch 5 TimeUnit/SECONDS)
                                    tag))
                                :description "Sends a tagged notification then awaits the sibling before replying")
          _ (server/add-tool session-template tag-tool)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [send-post (fn [tag req-id]
                          (future
                            (post-request base-url
                                          {:jsonrpc "2.0"
                                           :method "tools/call"
                                           :params {:name "tag-notify"
                                                    :arguments {:tag tag}}
                                           :id req-id}
                                          {"Mcp-Session-Id" session-id})))
              f-a (send-post "A" 100)
              f-b (send-post "B" 101)
              r-a @f-a
              r-b @f-b
              events-a (parse-sse-events (:body r-a))
              events-b (parse-sse-events (:body r-b))
              event-text (fn [e]
                           (or (get-in e [:data "params" "data"])
                               (get-in e [:data "result" "content" 0 "text"])))]
          (is (= 200 (:status r-a)))
          (is (= 200 (:status r-b)))
          (is (= "text/event-stream" (get-in r-a [:headers "content-type"])))
          (is (= "text/event-stream" (get-in r-b [:headers "content-type"])))
          (is (= 2 (count events-a))
              "Request A's stream carries exactly its own notification + response")
          (is (= 2 (count events-b))
              "Request B's stream carries exactly its own notification + response")
          (is (every? #(= "A" (event-text %)) events-a)
              "Every event on request A's stream references tag A — no cross-talk from B")
          (is (every? #(= "B" (event-text %)) events-b)
              "Every event on request B's stream references tag B — no cross-talk from A")
          (is (apply < (mapv :event-id events-a))
              "Event IDs on stream A are strictly increasing")
          (is (apply < (mapv :event-id events-b))
              "Event IDs on stream B are strictly increasing")
          (is (match? [{"jsonrpc" "2.0"
                        "method" "notifications/message"
                        "params" {"level" "info" "data" "A"}}
                       {"jsonrpc" "2.0"
                        "result" {"content" [{"type" "text" "text" "A"}]
                                  "isError" false}
                        "id" 100}]
                      (mapv :data events-a))
              "Stream A delivers notification before response, both tagged A")
          (is (match? [{"jsonrpc" "2.0"
                        "method" "notifications/message"
                        "params" {"level" "info" "data" "B"}}
                       {"jsonrpc" "2.0"
                        "result" {"content" [{"type" "text" "text" "B"}]
                                  "isError" false}
                        "id" 101}]
                      (mapv :data events-b))
              "Stream B delivers notification before response, both tagged B"))
        (finally
          (stop-test-server server-info))))))

(defn- read-until-double-crlf
  "Reads bytes from `in` until the sequence \\r\\n\\r\\n (end-of-headers) is
  found. Returns the header block (including the terminator) as a String.
  Throws if the connection is closed before the terminator is found."
  [^java.io.InputStream in]
  (let [baos (java.io.ByteArrayOutputStream.)]
    (loop [state 0]
      ;; State machine: 0=idle 1=\\r 2=\\r\\n 3=\\r\\n\\r 4=done
      (let [b (.read in)]
        (when (neg? b)
          (throw (ex-info "Connection closed before end of HTTP headers" {})))
        (.write baos b)
        (let [next (case state
                     0 (if (= b 13) 1 0)
                     1 (if (= b 10) 2 (if (= b 13) 1 0))
                     2 (if (= b 13) 3 0)
                     3 (if (= b 10) 4 (if (= b 13) 1 0))
                     4 4)]
          (if (= next 4)
            (String. (.toByteArray baos) "UTF-8")
            (recur next)))))))

(deftest http-post-sse-flush-commits-headers-before-handler-test
  (testing "Initial flush() in post-sse-resp commits 200+SSE headers to the client
before any handler code runs. Verified with a raw socket: we can read the HTTP
status line and headers while the handler is still blocked on a promise latch,
proving that channelWrite(EMPTY_BUFFER, last=false) fires the TCP send synchronously
before dispatch() is invoked."
    (let [handler-started  (promise)
          handler-finished (promise)
          handler-unblock  (promise)
          session-template (create-test-session)
          _ (server/add-tool session-template
                             (server/tool "slow-tool"
                                          (server/obj-schema "params" {} [])
                                          (fn [_ _]
                                            (deliver handler-started true)
                                            (deref handler-unblock 5000 nil)
                                            (deliver handler-finished true)
                                            "done")
                                          :description "blocks until released"))
          {:keys [base-url] :as server-info} (start-test-server session-template {:async? true})
          session-id (initialize-session server-info)]
      (try
        (with-open [sock (java.net.Socket. "localhost" (:port server-info))]
          (.setSoTimeout sock 5000)
          (let [sock-in  (.getInputStream sock)
                sock-out (.getOutputStream sock)
                body-json (json/write-json-str
                           {:jsonrpc "2.0" :id 42
                            :method "tools/call"
                            :params {:name "slow-tool" :arguments {}}})
                body-bytes (.getBytes ^String body-json "UTF-8")
                raw-req (str "POST / HTTP/1.1\r\n"
                             "Host: localhost:" (:port server-info) "\r\n"
                             "Origin: " origin "\r\n"
                             "Mcp-Session-Id: " session-id "\r\n"
                             "Content-Type: application/json\r\n"
                             "Accept: " post-accept "\r\n"
                             "Content-Length: " (count body-bytes) "\r\n"
                             "Connection: close\r\n"
                             "\r\n"
                             body-json)]
            (.write sock-out (.getBytes ^String raw-req "UTF-8"))
            (.flush sock-out)
            ;; Read exactly the header block (up to and including \r\n\r\n).
            (let [header-block (read-until-double-crlf sock-in)
                  lines (str/split-lines header-block)
                  status-line (first lines)
                  header-map (into {}
                                   (for [line (rest lines)
                                         :when (str/includes? line ":")
                                         :let [[k v] (str/split line #":\s+" 2)]]
                                     [(str/lower-case (str/trim k)) (str/trim v)]))]
              (is (str/starts-with? status-line "HTTP/1.1 200")
                  "Server responded 200 before handler finished")
              (is (str/starts-with? (get header-map "content-type" "") "text/event-stream")
                  "text/event-stream header arrived before any body was written")
              ;; Handler must have been dispatched (async) but MUST NOT have
              ;; finished yet — it blocks on handler-unblock which we have not
              ;; delivered. If handler-finished were already realized here, the
              ;; test would be vacuously true (flush wouldn't matter).
              (is (deref handler-started 2000 false)
                  "Handler was dispatched within 2s")
              (is (not (realized? handler-finished))
                  "Handler is still blocking: headers arrived independently of the body write — flush() works"))
            ;; Release the handler so the server can finish and the test can exit.
            (deliver handler-unblock true)
            (is (deref handler-finished 2000 false) "Handler completes after unblock")))
        (finally
          (stop-test-server server-info))))))

(deftest http-post-sse-async-completable-future-test
  (let [result (CompletableFuture.)
        template (create-test-session)
        tool (server/tool "async-notify-then-reply"
                          (server/obj-schema nil {} [])
                          (fn [exchange _]
                            (rpc/send-notification (c/server exchange)
                                                   "notifications/message"
                                                   {:level "info" :data "starting"})
                            result)
                          :description "Notify before completing")
        _ (server/add-tool template tool)
        {:keys [base-url] :as server-info} (start-test-server template {:async? true})]
    (try
      (let [session-id (initialize-session server-info)
            response (post-request base-url
                                   {:jsonrpc "2.0" :id 200 :method "tools/call"
                                    :params {:name "async-notify-then-reply" :arguments {}}}
                                   {"Mcp-Session-Id" session-id}
                                   {:as :stream :socket-timeout 5000 :connection-timeout 5000})]
        (with-open [reader (io/reader (:body response))]
          (let [notification (read-sse-event reader)]
            (is (match? {:status 200 :headers {"content-type" "text/event-stream"}}
                        (select-keys response [:status :headers])))
            (is (false? (.isDone result)) "The notification arrives before the tool finishes")
            (.complete result "hello")
            (let [reply (read-sse-event reader)]
              (is (match? [{"jsonrpc" "2.0" "method" "notifications/message"
                            "params" {"level" "info" "data" "starting"}}
                           {"jsonrpc" "2.0" "id" 200
                            "result" {"content" [{"type" "text" "text" "hello"}] "isError" false}}]
                          (mapv :data [notification reply])))
              (is (< (:event-id notification) (:event-id reply)))
              (is (nil? (read-sse-event reader)) "The final response ends the stream")))))
      (finally
        (.complete result "hello")
        (stop-test-server server-info)))))

(deftest http-resources-integration-test
  (testing "Resource listing and reading over HTTP return SSE-wrapped JSON bodies"
    (let [session-template (create-test-session)
          _ (server/add-resource
             session-template
             (server/resource-spec "file:///test.txt" "Test File"
                                   (fn [_ _] "Hello from file!")
                                   :description "A test file"
                                   :mime-type "text/plain"))
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0" :method "resources/list" :params {} :id 2}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (match? [{"jsonrpc" "2.0"
                        "result" {"resources" [{"uri" "file:///test.txt"
                                                "name" "Test File"
                                                "description" "A test file"
                                                "mimeType" "text/plain"}]}
                        "id" 2}]
                      (parse-sse-body (:body response)))))

        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "resources/read"
                                      :params {:uri "file:///test.txt"}
                                      :id 3}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (match? [{"jsonrpc" "2.0"
                        "result" {"contents" [{"uri" "file:///test.txt"
                                               "text" "Hello from file!"
                                               "mimeType" "text/plain"}]}
                        "id" 3}]
                      (parse-sse-body (:body response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-notification-returns-202-test
  (testing "Notifications and client responses over POST return 202 with no body"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "notifications/initialized"
                                      :params {}}
                                     {"Mcp-Session-Id" session-id})]
          (is (= 202 (:status response)))
          (is (or (nil? (:body response)) (= "" (:body response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-sse-test
  (testing "GET /mcp with valid session returns text/event-stream"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (get-request base-url {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"]))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-sse-queued-delivery-test
  (testing "Server-to-client notifications queued before GET are delivered on connect"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)
          session (legacy-http/get-session (:sessions server-info) session-id)]
      (try
         ;; Queue two notifications while no SSE stream is attached.
        (rpc/send-notification (:session session) "notifications/message"
                               {:level "info" :data "hello"})
        (rpc/send-notification (:session session) "notifications/message"
                               {:level "info" :data "world"})
        (let [response (get-request base-url {"Mcp-Session-Id" session-id})
              messages (parse-sse-body (:body response))]
          (is (= 200 (:status response)))
          (is (= "text/event-stream" (get-in response [:headers "content-type"])))
          (is (= 2 (count messages)))
          (is (match? [{"jsonrpc" "2.0"
                        "method" "notifications/message"
                        "params" {"level" "info" "data" "hello"}}
                       {"jsonrpc" "2.0"
                        "method" "notifications/message"
                        "params" {"level" "info" "data" "world"}}]
                      messages)))
        (finally
          (stop-test-server server-info))))))

(deftest http-async-get-sse-test
  (let [{:keys [base-url sessions] :as server-info} (start-test-server (create-test-session) {:async? true})]
    (try
      (let [session-id (initialize-session server-info)
            headers {"Mcp-Session-Id" session-id}
            session (:session (legacy-http/get-session sessions session-id))
            notify! #(rpc/send-notification session "notifications/message" {:level "info" :data %})]
        (notify! "queued")
        (let [response (get-request base-url headers {:as :stream})]
          (with-open [reader (io/reader (:body response))]
            (let [queued (read-sse-event reader)]
              (notify! "live")
              (let [live (read-sse-event reader)]
                (is (= {:status 200 :type "text/event-stream" :messages ["queued" "live"]}
                       {:status (:status response)
                        :type (get-in response [:headers "content-type"])
                        :messages (mapv #(get-in % [:data "params" "data"]) [queued live])}))
                (is (= 200 (:status (delete-request base-url headers))))
                (is (nil? (read-sse-event reader)) "Deleting the session ends the GET stream"))))))
      (finally (stop-test-server server-info)))))

(deftest http-get-sse-server-request-response-test
  (testing "Server-initiated request via SSE + client POST response completes the pending future"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)
          session (legacy-http/get-session (:sessions server-info) session-id)]
      (try
        (let [fut (l.rpc/send-request (:session session) "sampling/createMessage"
                                      {:question "hi"} (fn [_]))
              get-response (get-request base-url {"Mcp-Session-Id" session-id})
              messages (parse-sse-body (:body get-response))
              server-req (first messages)
              req-id (get server-req "id")
              post-response (post-request base-url
                                          {:jsonrpc "2.0"
                                           :id req-id
                                           :result {:answer "yo"}}
                                          {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status get-response)))
          (is (= 1 (count messages)))
          (is (match? {"jsonrpc" "2.0"
                       "method" "sampling/createMessage"
                       "params" {"question" "hi"}
                       "id" req-id}
                      server-req))
          (is (= 202 (:status post-response)))
          (is (.isDone fut))
          (is (= {:answer "yo"} (.get fut 1 TimeUnit/SECONDS))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-sse-cross-session-isolation-test
  (testing "Client response delivered on the wrong session never completes the originating future"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-a-id (initialize-session server-info)
          session-b-id (initialize-session server-info)
          session-a (legacy-http/get-session (:sessions server-info) session-a-id)]
      (try
        (let [fut-a (l.rpc/send-request (:session session-a) "sampling/createMessage"
                                        {:question "a"} (fn [_]))
              get-a (get-request base-url {"Mcp-Session-Id" session-a-id})
              messages-a (parse-sse-body (:body get-a))
              req-id (get (first messages-a) "id")
              ;; Send a response with id=req-id on session B; must be silently
              ;; ignored because the composite pending key differs.
              wrong-response (post-request base-url
                                           {:jsonrpc "2.0"
                                            :id req-id
                                            :result {:answer "wrong"}}
                                           {"Mcp-Session-Id" session-b-id})]
          (is (= 1 (count messages-a)))
          (is (= 202 (:status wrong-response)))
          (is (not (.isDone fut-a))
              "Future on session A must NOT complete from session B response")
          ;; Now deliver the response on the originating session.
          (let [right-response (post-request base-url
                                             {:jsonrpc "2.0"
                                              :id req-id
                                              :result {:answer "right"}}
                                             {"Mcp-Session-Id" session-a-id})]
            (is (= 202 (:status right-response)))
            (is (.isDone fut-a))
            (is (= {:answer "right"} (.get fut-a 1 TimeUnit/SECONDS)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-sse-last-event-id-replay-test
  (testing "GET reconnect with Last-Event-ID replays only events newer than the supplied id"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)
          session (legacy-http/get-session (:sessions server-info) session-id)]
      (try
         ;; Queue three notifications before any SSE stream is attached.
        (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "a"})
        (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "b"})
        (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "c"})
        (let [first-resp (get-request base-url {"Mcp-Session-Id" session-id})
              first-events (parse-sse-events (:body first-resp))]
          (is (= 200 (:status first-resp)))
          (is (= 3 (count first-events)))
          (is (= [1 2 3] (mapv :event-id first-events)))
          ;; In sync Ring mode the previous GET detaches its stream on
          ;; return, so the next notification is queued.
          (rpc/send-notification (:session session) "notifications/message" {:level "info" :data "d"})
          (let [second-resp (get-request base-url {"Mcp-Session-Id" session-id
                                                   "Last-Event-ID" "2"})
                second-events (parse-sse-events (:body second-resp))]
            (is (= 200 (:status second-resp)))
            ;; Replay buffer yields event 3 (eid > 2); queue drain yields
            ;; event 4 from the notification queued after the disconnect.
            (is (= [3 4] (mapv :event-id second-events)))
            (is (match? [{"jsonrpc" "2.0"
                          "method" "notifications/message"
                          "params" {"level" "info" "data" "c"}}
                         {"jsonrpc" "2.0"
                          "method" "notifications/message"
                          "params" {"level" "info" "data" "d"}}]
                        (mapv :data second-events)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-without-session-test
  (testing "GET /mcp without Mcp-Session-Id returns 400"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [response (get-request base-url)]
          (is (= 400 (:status response))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-unknown-session-test
  (testing "GET /mcp with unknown session id returns 404"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [response (get-request base-url {"Mcp-Session-Id" "not-a-real-session"})]
          (is (= 404 (:status response))))
        (finally
          (stop-test-server server-info))))))

(deftest http-get-wrong-accept-test
  (testing "GET /mcp without text/event-stream in Accept returns 406"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (are [accept] (= 406 (:status (get-request base-url {"Mcp-Session-Id" session-id "Accept" accept})))
          "application/json"
          "*/*, text/event-stream;q=0")
        (finally
          (stop-test-server server-info))))))

(deftest http-post-wrong-content-type-test
  (testing "POST /mcp without application/json Content-Type returns 415"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0" :method "ping" :params {} :id 9}
                                     {"Mcp-Session-Id" session-id
                                      "Content-Type" "text/plain"})]
          (is (= 415 (:status response))))
        (finally
          (stop-test-server server-info))))))

(deftest http-post-wrong-accept-test
  (testing "POST /mcp without both required media types in Accept returns 406"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (are [accept expected] (= expected (:status (post-request base-url
                                                                  {:jsonrpc "2.0" :method "ping" :params {} :id 9}
                                                                  {"Mcp-Session-Id" session-id "Accept" accept})))
          "application/json" 406
          "text/event-stream" 406
          "application/json, text/event-stream;q=0" 406
          "Application/*, TEXT/*;Q=0.5" 200)
        (finally
          (stop-test-server server-info))))))

(deftest http-batch-requests-test
  (testing "JSON-RPC batches are rejected with 400 + Invalid Request error"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (let [batch [{:jsonrpc "2.0" :method "ping" :params {} :id 1}
                     {:jsonrpc "2.0" :method "tools/list" :params {} :id 2}]
              response (post-request base-url batch {"Mcp-Session-Id" session-id})]
          (is (= 400 (:status response)))
          (is (= "application/json" (get-in response [:headers "content-type"])))
          (is (match? {"jsonrpc" "2.0"
                       "error" {"code" -32600
                                "message" "Invalid Request"
                                "data" "Batch requests are not supported"}
                       "id" nil}
                      (json/read-json (:body response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-error-handling-test
  (testing "Errors map to the correct HTTP status codes"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (testing "POST without session header and not initialize -> 400"
          (let [response (post-request base-url
                                       {:jsonrpc "2.0" :method "ping" :params {} :id 1})]
            (is (= 400 (:status response)))))

        (testing "POST without session header and invalid JSON -> 400"
          (let [response (post-request base-url "invalid json{")]
            (is (= 400 (:status response)))))

        (testing "Malformed messages without an ID return Invalid Request on an initialized session"
          (let [session-id (initialize-session server-info)
                {:keys [status body]} (post-request base-url {:jsonrpc "2.0"} {"Mcp-Session-Id" session-id})]
            (is (= [400 {"jsonrpc" "2.0" "id" nil
                         "error" {"code" -32600 "message" "Invalid Request" "data" "Method must be a string"}}]
                   [status (some-> body not-empty json/read-json)]))))

        (testing "POST with unknown session id -> 404"
          (let [response (post-request base-url
                                       {:jsonrpc "2.0" :method "ping" :params {} :id 1}
                                       {"Mcp-Session-Id" "invalid-session-id"})]
            (is (= 404 (:status response)))))

        (testing "Unsupported HTTP method -> 405"
          (let [response (client/put base-url
                                     {:body "{}"
                                      :headers {"Origin" origin
                                                "Content-Type" "application/json"}
                                      :throw-exceptions false})]
            (is (= 405 (:status response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-protocol-version-header-test
  (testing "MCP-Protocol-Version header validation"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (testing "Matching version is accepted (response arrives as SSE)"
          (let [response (post-request base-url
                                       {:jsonrpc "2.0" :method "ping" :params {} :id 1}
                                       {"Mcp-Session-Id" session-id
                                        "MCP-Protocol-Version" init/server-protocol-version})]
            (is (= 200 (:status response)))
            (is (= "text/event-stream" (get-in response [:headers "content-type"])))
            (is (match? [{"jsonrpc" "2.0" "result" {} "id" 1}]
                        (parse-sse-body (:body response))))))

        (testing "Mismatched version is rejected with 400 (plain JSON error response)"
          (let [response (post-request base-url
                                       {:jsonrpc "2.0" :method "ping" :params {} :id 2}
                                       {"Mcp-Session-Id" session-id
                                        "MCP-Protocol-Version" "1999-01-01"})]
            (is (= 400 (:status response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-concurrent-sessions-test
  (testing "Multiple concurrent sessions remain isolated"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [session1-id (initialize-session server-info)
              session2-id (initialize-session server-info)]
          (is (not= session1-id session2-id))

          (let [r1 (post-request base-url
                                 {:jsonrpc "2.0" :method "ping" :params {} :id 2}
                                 {"Mcp-Session-Id" session1-id})
                r2 (post-request base-url
                                 {:jsonrpc "2.0" :method "ping" :params {} :id 3}
                                 {"Mcp-Session-Id" session2-id})]
            (is (= 200 (:status r1)))
            (is (= 200 (:status r2)))
            (is (match? [{"jsonrpc" "2.0" "result" {} "id" 2}]
                        (parse-sse-body (:body r1))))
            (is (match? [{"jsonrpc" "2.0" "result" {} "id" 3}]
                        (parse-sse-body (:body r2))))))
        (finally
          (stop-test-server server-info))))))

(deftest http-session-cleanup-test
  (testing "DELETE removes a session from the store"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)]
      (try
        (is (some? (legacy-http/get-session (:sessions server-info) session-id)))

        (let [response (delete-request base-url {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response))))

        (is (nil? (legacy-http/get-session (:sessions server-info) session-id)))
        (finally
          (stop-test-server server-info))))))

(deftest http-init-failure-no-session-leak-test
  (testing "Initialize with invalid params does not leave a session in the store"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "initialize"
                                      :params {:protocolVersion init/server-protocol-version
                                               :capabilities "not-an-object"
                                               :clientInfo {:name "Test" :version "1.0.0"}}
                                      :id 1})]
          (is (= {:status 200
                  :session-id nil
                  :sessions 0}
                 {:status (:status response)
                  :session-id (get-in response [:headers "mcp-session-id"])
                  :sessions (count (legacy-http/all-sessions (:sessions server-info)))}))
          (is (match? {"jsonrpc" "2.0"
                       "error" {"code" -32602 "message" "Param 'capabilities' must be an object"}
                       "id" 1}
                      (json/read-json (:body response)))))
        (finally
          (stop-test-server server-info))))))

(deftest http-delete-detaches-sse-stream-test
  (testing "DELETE /mcp detaches an attached SSE stream from the session"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)
          session-id (initialize-session server-info)
          session (legacy-http/get-session (:sessions server-info) session-id)
          os (java.io.ByteArrayOutputStream.)]
      (try
         ;; Pretend an SSE stream is attached.
        (reset! (:os session) os)
        (is (some? @(:os session)))

        (let [response (delete-request base-url {"Mcp-Session-Id" session-id})]
          (is (= 200 (:status response))))

        (is (nil? (legacy-http/get-session (:sessions server-info) session-id))
            "Session removed from store")
        (is (nil? @(:os session))
            "Attached SSE stream is detached on DELETE")
        (finally
          (stop-test-server server-info))))))

(deftest http-protocol-version-negotiation-test
  (testing "Initialize accepts the supported protocol version"
    (let [session-template (create-test-session)
          {:keys [base-url] :as server-info} (start-test-server session-template)]
      (try
        (let [response (post-request base-url
                                     {:jsonrpc "2.0"
                                      :method "initialize"
                                      :params {:protocolVersion init/server-protocol-version
                                               :capabilities {}
                                               :clientInfo {:name "Test Client" :version "1.0.0"}}
                                      :id 1})]
          (is (= 200 (:status response)))
          (is (match? {"jsonrpc" "2.0"
                       "result" {"protocolVersion" init/server-protocol-version}
                       "id" 1}
                      (json/read-json (:body response)))))

        (testing "Initialize with an unknown legacy version negotiates the latest server legacy version"
          (let [response (post-request base-url
                                       {:jsonrpc "2.0"
                                        :method "initialize"
                                        :params {:protocolVersion "1999-01-01"
                                                 :capabilities {}
                                                 :clientInfo {:name "Test Client" :version "1.0.0"}}
                                        :id 2})]
            (is (= 200 (:status response)))
            (is (match? {"jsonrpc" "2.0"
                         "result" {"protocolVersion" init/server-protocol-version}
                         "id" 2}
                        (json/read-json (:body response))))))
        (finally
          (stop-test-server server-info))))))
