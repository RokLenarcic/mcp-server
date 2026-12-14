(ns org.clojars.roklenarcic.mcp-server.server.http-modern-test
  "Integration tests for the MCP 2026-07-28 Streamable HTTP transport."
  (:require [charred.api :as json]
            [clj-http.client :as client]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.adapter.jetty :as jetty])
  (:import (java.io BufferedReader)
           (java.nio.charset StandardCharsets)
           (java.util Base64)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException Executors TimeUnit)))

(def ^:dynamic *base-url* nil)
(def version "2026-07-28")

(defn meta*
  ([] (meta* {}))
  ([caps] {"io.modelcontextprotocol/protocolVersion" version
           "io.modelcontextprotocol/clientCapabilities" caps}))

(defn create-template []
  (doto (server/create-server {:server-info (server/server-info "HTTP Modern" "1.0"
                                                                :instructions "instr"
                                                                :logging :debug)
                               :serde (charred/serde {})})
    (server/add-tool (server/tool "weather"
                                  (server/obj-schema nil {:city (server/mcp-header (server/str-schema "City" nil) "City")
                                                          :days (server/mcp-header (server/int-schema "Days") "Days")}
                                                     ["city"])
                                  (fn [ex {:keys [city]}]
                                    (c/report-progress ex {:progress 1 :total 1})
                                    (str "sunny in " city))
                                  :description "Weather"))))

(defn- start
  ([template async?] (start template async? {}))
  ([template async? opts]
   (let [handler (http/ring-handler template opts)]
     (jetty/run-jetty handler {:port 0 :join? false :async? async?}))))

(defmacro ^{:clj-kondo/lint-as (quote clojure.core/let)} with-server
  "Second binding form is async? or a map of ring-handler opts plus :async?."
  [[template-sym opts] & body]
  `(let [~template-sym (create-template)
         o# ~opts
         o# (if (map? o#) o# {:async? o#})
         server# (start ~template-sym (:async? o#) (dissoc o# :async?))]
     (try
       (binding [*base-url* (str "http://localhost:" (test-in/local-port server#))]
         ~@body)
       (finally (.stop server#)))))

(defn post
  ([body] (post body {}))
  ([body headers] (post body headers {}))
  ([body headers opts]
   (client/post *base-url* (merge {:body (json/write-json-str body)
                                   :headers (merge {"Content-Type" "application/json"
                                                    "Accept" "application/json, text/event-stream"}
                                                   headers)
                                   :throw-exceptions false}
                                  opts))))

(defn std-headers [method & [name]]
  (cond-> {"MCP-Protocol-Version" version "Mcp-Method" method}
    name (assoc "Mcp-Name" name)))

(defn body [resp] (json/read-json (:body resp) :key-fn keyword))

(deftest handler-error-exposure-on-http-test
  (let [dispatch (server/assoc-method (server/make-dispatch) "test/fail"
                                      (fn [& _] (throw (ex-info "Diagnostic detail" {:private true})))
                                      :modern)
        call (fn [context]
               (let [session (server/create-server (merge {:server-info (server/server-info "Test" "1")
                                                           :serde (charred/serde {})
                                                           :dispatch dispatch}
                                                          context))
                     handler (http/ring-handler session)
                     response (handler {:request-method :post
                                        :headers {"content-type" "application/json"
                                                  "accept" "application/json"
                                                  "mcp-protocol-version" version
                                                  "mcp-method" "test/fail"}
                                        :body (java.io.StringReader.
                                               (json/write-json-str {:jsonrpc "2.0" :id 1 :method "test/fail"
                                                                     :params {:_meta (meta*)}}))})]
                 [(:status response) (body response)]))]
    (are [context message] (= [200 {:jsonrpc "2.0" :id 1 :error {:code -32603 :message message}}]
                              (call context))
      {} "Internal server error"
      {:expose-error-messages? true} "Diagnostic detail")))

(deftest configured-versions-on-http-test
  (let [older "2025-06-18"
        newer "2025-11-25"
        setup (fn [versions sessions]
                (http/ring-handler
                 (server/create-server {:server-info (server/server-info "Versions" "1")
                                        :serde (charred/serde {})
                                        :supported-versions versions})
                 {:legacy-sessions sessions}))
        call (fn [handler method headers params]
               (handler {:request-method :post
                         :headers (merge {"content-type" "application/json"
                                          "accept" "application/json, text/event-stream"} headers)
                         :body (java.io.StringReader.
                                (json/write-json-str {:jsonrpc "2.0" :id 1 :method method :params params}))}))
        discover #(call % "server/discover" {"mcp-protocol-version" version "mcp-method" "server/discover"}
                        {:_meta (meta*)})
        initialize #(call %1 "initialize" {} {:protocolVersion %2
                                              :capabilities {}
                                              :clientInfo {:name "c" :version "1"}})
        legacy (setup #{older} (legacy-http/memory-sessions-store))
        modern (setup #{version} nil)
        accepted (initialize legacy older)
        session-id (get-in accepted [:headers "Mcp-Session-Id"])
        disabled-header (call legacy "ping" {"mcp-session-id" session-id "mcp-protocol-version" newer} {})]
    (is (= {:accepted older :negotiated older :disabled-header 400
            :legacy-discover 400 :advertised [version] :modern-only-init 400}
           {:accepted (get-in (body accepted) [:result :protocolVersion])
            :negotiated (get-in (body (initialize legacy newer)) [:result :protocolVersion])
            :disabled-header (:status disabled-header)
            :legacy-discover (:status (discover legacy))
            :advertised (get-in (body (discover modern)) [:result :supportedVersions])
            :modern-only-init (:status (initialize modern older))}))
    (is (match? {:error {:code -32022 :data {:supported [older] :requested version}}}
                (body (discover legacy))))
    (testing "A modern-only endpoint allows only POST"
      (are [method] (match? {:status 405 :headers {"Allow" "POST"}}
                            (modern {:request-method method}))
        :get :delete :put))
    (testing "Legacy POST is rejected before Accept negotiation"
      (let [response (call modern "ping" {"accept" "text/plain"} {})]
        (is (= [400 "Legacy protocol versions are disabled"]
               [(:status response) (get-in (body response) [:error :message])]))))))

(defn- b64 [s] (str "=?base64?" (.encodeToString (Base64/getEncoder) (.getBytes ^String s StandardCharsets/UTF_8)) "?="))

(defn call-tool-req [args]
  {:jsonrpc "2.0" :id 1 :method "tools/call" :params {:_meta (meta*) :name "weather" :arguments args}})

(deftest modern-basic-request-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (with-server [_ async?]
        (let [resp (post {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta (meta*)}}
                         (std-headers "tools/list"))]
          (is (match? {:status 200
                       :headers {"Content-Type" #"application/json"
                                 "Mcp-Session-Id" m/absent}}
                      resp))
          (is (match? {:id 1 :result {:resultType "complete" :tools [{:name "weather"}] :ttlMs 0 :cacheScope "private"}}
                      (body resp))))
        (is (match? {:status 200 :body #"sunny in Paris"}
                    (post (call-tool-req {:city "Paris" :days 3})
                          (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "3"}))))))))

(deftest http-host-and-origin-allowlists-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (with-server [_ {:async? async?
                       :allowed-hosts ["LOCALHOST"]
                       :allowed-origins ["https://app.example"]}]
        (let [request {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta (meta*)}}]
          (are [headers status]
               (= status (:status (post request (merge (std-headers "tools/list") headers))))
            {} 200
            {"Origin" "https://app.example"} 200
            {"Origin" "https://other.example"} 403
            {"Origin" "null"} 403
            {"Host" "other.example" "Origin" "https://app.example"} 403))))))

(deftest ring-handler-allowlist-edge-cases-test
  (let [template (atom {:supported-versions #{version}})
        request {:request-method :get
                 :protocol "HTTP/2"
                 :headers {"mcp-protocol-version" version}}
        with-host (assoc request :server-name "mcp.example")]
    (testing "405 means the request reached the modern method router"
      (are [opts req status] (= status (:status ((http/ring-handler template opts) req)))
        {} request 405
        {} (assoc-in with-host [:headers "origin"] "https://other.example") 405
        {:allowed-origins []} with-host 405
        {:allowed-origins []} (assoc-in with-host [:headers "origin"] "") 403
        {:allowed-hosts []} with-host 403
        {:allowed-hosts ["mcp.example"]} with-host 405
        {:allowed-hosts ["mcp.example"]} request 403
        {:allowed-hosts ["mcp.example"]} (assoc-in request [:headers "x-forwarded-host"] "mcp.example") 403))))

(deftest ring-handler-validates-options-at-creation-test
  (let [template (create-template)]
    (are [opts] (= opts (try (http/ring-handler template opts)
                             (catch clojure.lang.ExceptionInfo e (ex-data e))))
      {:allowed-hosts "localhost"}
      {:allowed-origins [false]}
      {:client-req-timeout-ms 0}
      {:client-req-timeout-ms (inc (bigint Long/MAX_VALUE))}
      {:sse-queue-capacity 0}
      {:sse-queue-capacity (inc (long Integer/MAX_VALUE))}
      {:sse-replay-capacity 0}
      {:sse-replay-capacity -1}
      {:sse-keep-alive-ms 0}
      {:sse-keep-alive-ms -1}
      {:sse-keep-alive-ms 1.5}
      {:prefer-sse? "true"}
      {:register-cancel true})
    (are [opts] (fn? (http/ring-handler template opts))
      {:client-req-timeout-ms nil :sse-queue-capacity nil :sse-replay-capacity nil}
      {:sse-keep-alive-ms nil}
      {:sse-buffer-size nil})))

(deftest modern-prefer-sse-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (with-server [_ {:async? async? :prefer-sse? true}]
        (let [resp (post {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta (meta*)}}
                         (std-headers "tools/list"))
              event (json/read-json (subs (:body resp) (count "data: ")) :key-fn keyword)]
          (is (= "text/event-stream" (get-in resp [:headers "Content-Type"])))
          (is (= {:id 1 :tools ["weather"]}
                 {:id (:id event) :tools (mapv :name (get-in event [:result :tools]))})))))))

(deftest modern-accept-negotiation-test
  (let [make-handler #(http/ring-handler (create-template) %)
        ordinary (make-handler {})
        prefer-sse (make-handler {:prefer-sse? true})
        string-token-serde (charred/serde {:key-fn (fn [key] (if (= "progressToken" key) key (keyword key)))})
        string-token (http/ring-handler (doto (create-template) (server/configure! {:serde string-token-serde})))
        call (fn [handler accept method metadata]
               (handler {:request-method :post
                         :headers {"content-type" "Application/JSON; charset=utf-8"
                                   "accept" accept "mcp-protocol-version" version "mcp-method" method}
                         :body (java.io.StringReader.
                                (json/write-json-str {:jsonrpc "2.0" :id 1 :method method
                                                      :params {:_meta (merge (meta*) metadata)}}))}))]
    (testing "ordinary requests honor supported formats, even with a server preference"
      (are [handler accept expected] (let [resp (call handler accept "tools/list" nil)]
                                       (= expected [(:status resp) (get-in resp [:headers "Content-Type"])]))
        ordinary "application/json" [200 "application/json"]
        ordinary "application/*, text/event-stream;q=0" [200 "application/json"]
        ordinary "application/json, text/event-stream" [200 "application/json"]
        ordinary "text/*" [200 "text/event-stream"]
        ordinary "*/*, application/json;q=0" [200 "text/event-stream"]
        ordinary "text/plain" [406 "application/json"]
        prefer-sse "application/json, text/event-stream" [200 "text/event-stream"]
        prefer-sse "application/json" [200 "application/json"]
        prefer-sse "*/*, TEXT/EVENT-STREAM;Q=0" [200 "application/json"]))
    (testing "requests that need a stream are rejected when SSE is not acceptable"
      (are [handler method metadata] (= [406 "Accept must include text/event-stream"]
                                        (let [resp (call handler "application/json" method metadata)]
                                          [(:status resp) (get-in (body resp) [:error :data])]))
        ordinary "tools/list" {:progressToken "t"}
        string-token "tools/list" {"progressToken" "t"}
        ordinary "tools/list" {"io.modelcontextprotocol/logLevel" "debug"}
        ordinary "subscriptions/listen" {}))
    (testing "a string-keyed progress token selects SSE when both formats are accepted"
      (let [resp (call string-token "application/json, text/event-stream" "tools/list" {"progressToken" 0})]
        (is (= [200 "text/event-stream"] [(:status resp) (get-in resp [:headers "Content-Type"])]))))))

(deftest modern-shared-context-and-request-isolation-test
  (doseq [async? [false true]]
    (with-server [template async?]
      (let [requests (atom {})
            arrived {"a" (promise) "b" (promise)}
            release (CompletableFuture.)]
        (server/add-tool template
                         (server/tool "context" (server/obj-schema nil {} [])
                                      (fn [request _]
                                        (let [client-name (get-in (c/client-spec request) [:clientInfo :name])]
                                          (swap! requests assoc client-name request)
                                          (deliver (get arrived client-name) true)
                                          (.thenApply release
                                                      (fn [_]
                                                        (str (:counter (swap! (c/state request) update :counter inc)))))))
                                      :description "Inspect shared context"))
        (swap! (server/state template) assoc :counter 0)
        (let [calls (mapv (fn [client-name]
                            (future
                              (post {:jsonrpc "2.0" :id 1 :method "tools/call"
                                     :params {:name "context" :arguments {}
                                              :_meta (assoc (meta* {(keyword client-name) {}})
                                                            "io.modelcontextprotocol/clientInfo" {:name client-name})}}
                                    (std-headers "tools/call" "context"))))
                          ["a" "b"])]
          (try
            (is (= [true true] (mapv #(deref % 5000 ::timeout) (map arrived ["a" "b"]))))
            (is (= {:same-server? true
                    :same-state? true
                    :clients [{:clientInfo {:name "a"} :capabilities {:a {}} :protocolVersion version}
                              {:clientInfo {:name "b"} :capabilities {:b {}} :protocolVersion version}]
                    :methods [:post :post]
                    :request-data {}}
                   {:same-server? (every? #(identical? template (c/server %)) (vals @requests))
                    :same-state? (every? #(identical? (server/state template) (c/state %)) (vals @requests))
                    :clients (mapv #(c/client-spec (get @requests %)) ["a" "b"])
                    :methods (mapv #(:request-method (c/transport-meta (get @requests %))) ["a" "b"])
                    :request-data (select-keys @template [::mcp/client-info ::mcp/client-capabilities
                                                          ::mcp/protocol-version ::mcp/log-level
                                                          ::mcp/send-to-client ::mcp/transport])}))
            ;; Existing request objects expose live state, while their client
            ;; information and transport metadata remain request-local.
            (swap! (c/state (get @requests "a")) assoc :counter 40)
            (finally (.complete release nil)))
          (is (= {:results ["41" "42"] :counter 42}
                 {:results (sort (map #(get-in (body (deref % 5000 nil)) [:result :content 0 :text]) calls))
                  :counter (:counter @(server/state template))})))))))

(deftest modern-header-validation-test
  (with-server [_ false]
    (are [req headers status error] (let [resp (post req headers)]
                                      (and (is (= status (:status resp)))
                                           (is (match? {:error error} (body resp)))))
      ;; missing protocol version header while body has modern _meta
      (call-tool-req {:city "Paris"}) {"Mcp-Method" "tools/call" "Mcp-Name" "weather" "Mcp-Param-City" "Paris"}
      400 {:code -32020}

      ;; header / body version mismatch
      (assoc-in (call-tool-req {:city "Paris"}) [:params :_meta "io.modelcontextprotocol/protocolVersion"] "2099-01-01")
      (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris"})
      400 {:code -32020}

      ;; unsupported version
      (assoc-in (call-tool-req {:city "Paris"}) [:params :_meta "io.modelcontextprotocol/protocolVersion"] "2099-01-01")
      (merge (std-headers "tools/call" "weather") {"MCP-Protocol-Version" "2099-01-01" "Mcp-Param-City" "Paris"})
      400 {:code -32022 :data {:requested "2099-01-01"}}

      ;; Mcp-Method mismatch
      (call-tool-req {:city "Paris"}) (merge (std-headers "tools/list" "weather") {"Mcp-Param-City" "Paris"})
      400 {:code -32020 :message #"Mcp-Method"}

      ;; Mcp-Name missing
      (call-tool-req {:city "Paris"}) (merge (std-headers "tools/call") {"Mcp-Param-City" "Paris"})
      400 {:code -32020 :message #"Mcp-Name"}

      ;; Mcp-Name mismatch
      (call-tool-req {:city "Paris"}) (merge (std-headers "tools/call" "other") {"Mcp-Param-City" "Paris"})
      400 {:code -32020 :message #"Mcp-Name"}

      ;; Mcp-Param missing while the value is in the body
      (call-tool-req {:city "Paris"}) (std-headers "tools/call" "weather")
      400 {:code -32020 :message #"Mcp-Param-City"}

      ;; Mcp-Param mismatch
      (call-tool-req {:city "Paris"}) (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Rome"})
      400 {:code -32020 :message #"Mcp-Param-City"}

      ;; integer header must be the canonical text of the body value
      (call-tool-req {:city "Paris" :days 3}) (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "4"})
      400 {:code -32020 :message #"Mcp-Param-Days"}

      (call-tool-req {:city "Paris" :days 3}) (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "3.0"})
      400 {:code -32020 :message #"Mcp-Param-Days"}

      ;; a string body never matches an integer header
      (call-tool-req {:city "Paris" :days "3"}) (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "3"})
      400 {:code -32020 :message #"Mcp-Param-Days"}

      ;; Mcp-Param sent while the body has no value for it
      (call-tool-req {:city "Paris"}) (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "3"})
      400 {:code -32020 :message #"Mcp-Param-Days"}

      ;; missing required _meta
      {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta {"io.modelcontextprotocol/protocolVersion" version}}}
      (std-headers "tools/list")
      400 {:code -32602}

      ;; unknown method
      {:jsonrpc "2.0" :id 1 :method "nope/nope" :params {:_meta (meta*)}} (std-headers "nope/nope")
      404 {:code -32601}

      ;; legacy-only method
      {:jsonrpc "2.0" :id 1 :method "ping" :params {:_meta (meta*)}} (std-headers "ping")
      404 {:code -32601})

    (testing "base64 encoded Mcp-Name and Mcp-Param values"
      (is (match? {:result {:content [{:text "sunny in Zürich"}]}}
                  (body (post (call-tool-req {:city "Zürich"})
                              (merge (std-headers "tools/call" (b64 "weather")) {"Mcp-Param-City" (b64 "Zürich")}))))))))

(deftest modern-notification-method-header-test
  (with-server [_ false]
    (let [method "notifications/example"
          req {:jsonrpc "2.0" :method method :params {:_meta (meta*)}}
          status #(-> (post req %) :status)
          mismatch (post req (std-headers "notifications/other"))]
      (is (= [202 202 400 -32020]
             [(status {"MCP-Protocol-Version" version})
              (status (std-headers method))
              (:status mismatch)
              (when (seq (:body mismatch)) (get-in (body mismatch) [:error :code]))])))))

(deftest modern-get-delete-test
  (with-server [_ false]
    (are [f] (= 405 (:status (f *base-url* {:headers {"MCP-Protocol-Version" version "Accept" "text/event-stream"}
                                            :throw-exceptions false})))
      client/get
      client/delete)))

(deftest modern-streaming-error-status-test
  (doseq [async? [false true]]
    (with-server [template async?]
      (server/add-tool template
                       (server/tool "ask" (server/obj-schema nil {} [])
                                    (fn [_ _] (c/input-required {"answer" (c/elicitation-input "Answer?" {:type "object"})}))
                                    :description "Ask"))
      (doseq [[method name params status code]
              [["nope/nope" nil {:_meta (assoc (meta*) :progressToken "t")} 404 -32601]
               ["tools/list" nil {:_meta {:progressToken "t" "io.modelcontextprotocol/protocolVersion" version}} 400 -32602]
               ["notifications/cancelled" nil {:requestId 7} 400 -32600]]]
        (let [req (cond-> {:jsonrpc "2.0" :method method :params params}
                    (not= method "notifications/cancelled") (assoc :id 1))
              resp (post req (std-headers method name))]
          (is (= {:status status :code code}
                 {:status (:status resp) :code (get-in (body resp) [:error :code])}))))
      (testing "request method sent as notification does not invoke handler"
        (let [invoked (atom false)]
          (server/add-tool template
                           (server/tool "side-effect" (server/obj-schema nil {} [])
                                        (fn [_ _] (reset! invoked true) "done")
                                        :description "Side effect"))
          (let [resp (post {:jsonrpc "2.0" :method "tools/call"
                            :params {:name "side-effect" :arguments {} :_meta (meta*)}}
                           (std-headers "tools/call" "side-effect"))]
            (is (= {:status 202 :body "" :invoked? false}
                   {:status (:status resp) :body (:body resp) :invoked? @invoked})))))
      (testing "errors discovered during SSE dispatch are response events"
        (let [resp (post {:jsonrpc "2.0" :id 1 :method "tools/call"
                          :params {:name "ask" :arguments {} :_meta (assoc (meta*) :progressToken "t")}}
                         (std-headers "tools/call" "ask"))
              event (json/read-json (subs (:body resp) 6) :key-fn keyword)]
          (is (= {:status 200 :content-type "text/event-stream" :id 1 :code -32021}
                 {:status (:status resp) :content-type (get-in resp [:headers "Content-Type"])
                  :id (:id event) :code (get-in event [:error :code])})))))))

(deftest modern-sse-progress-test
  (with-server [_ false]
    (let [req (assoc-in (call-tool-req {:city "Oslo"}) [:params :_meta :progressToken] "tok")
          resp (post req (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Oslo"}))
          events (->> (str/split (:body resp) #"\n\n")
                      (remove str/blank?)
                      (mapv #(json/read-json (subs % (count "data: ")) :key-fn keyword)))]
      (is (match? {:status 200 :headers {"Content-Type" "text/event-stream" "X-Accel-Buffering" "no"}} resp))
      (is (match? [{:method "notifications/progress" :params {:progressToken "tok" :progress 1}}
                   {:id 1 :result {:content [{:text "sunny in Oslo"}]}}]
                  events)))))

(defn- slow-tool
  "Tool that waits (up to 5s) for its request to be cancelled, delivering the
  cancellation reason to `seen`."
  ([seen] (slow-tool seen nil))
  ([seen started]
   (server/tool "slow" (server/obj-schema nil {} [])
                (fn [ex _]
                  (when started (deliver started true))
                  (deliver seen (deref (c/cancelled-future ex) 5000 ::not-cancelled))
                  "finished")
                :description "Slow")))

(def ^:private slow-req {:jsonrpc "2.0" :id 7 :method "tools/call" :params {:_meta (meta*) :name "slow" :arguments {}}})

(deftest modern-register-cancel-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (let [registered (promise)
            started (promise)
            seen (promise)]
        (with-server [template {:async? async?
                                :register-cancel (fn [req cancel] (deliver registered [(:request-method req) cancel]))}]
          (server/add-tool template (slow-tool seen started))
          (let [resp (future (post slow-req (std-headers "tools/call" "slow")))
                [method cancel] (deref registered 5000 nil)]
            (is (= :post method))
            (is (= true (deref started 5000 ::timeout)))
            (cancel "Client went away")
            (is (= "Client went away" (deref seen 5000 nil)))
            (testing "response of a cancelled request is suppressed"
              (is (match? {:status 202 :body ""} (deref resp 5000 ::timeout))))
            (testing "cancel after completion is a no-op"
              (is (nil? (cancel))))))))))

(deftest modern-independent-cancellation-test
  (let [template (create-template)
        requests (atom [])
        cancels (atom [])
        results [(CompletableFuture.) (CompletableFuture.)]
        responses [(promise) (promise)]
        handler (http/ring-handler template
                                   {:register-cancel (fn [_ cancel] (swap! cancels conj cancel))})]
    (server/add-tool template
                     (server/tool "pending" (server/obj-schema nil {} [])
                                  (fn [request _]
                                    (let [index (count @requests)]
                                      (swap! requests conj request)
                                      (nth results index)))
                                  :description "Pending"))
    (doseq [[idx response] (map-indexed vector responses)]
      (handler {:request-method :post
                :headers {"content-type" "application/json" "accept" "application/json, text/event-stream"
                          "mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "pending"}
                :body (java.io.StringReader.
                       (json/write-json-str {:jsonrpc "2.0" :id 1 :method "tools/call"
                                             :params {:_meta (meta*) :name "pending" :arguments {}}}))}
               (fn [resp]
                 (when (= idx 1)
                   ((nth @cancels idx) "too late"))
                 (deliver response resp))
               #(deliver response %)))
    ((first @cancels) "cancel first")
    (is (= ["cancel first" ::pending]
           (mapv #(.getNow ^CompletableFuture (c/cancelled-future %) ::pending) @requests)))
    (doseq [[result value] (map vector results ["first" "second"])]
      (.complete ^CompletableFuture result value))
    (is (= {:first-status 202 :second {:id 1 :text "second"} :senders [nil nil]
            :cancellation-outcomes ["cancel first" ::pending]}
           {:first-status (:status (deref (first responses) 1000 nil))
            :second (let [result (body (deref (second responses) 1000 nil))]
                      {:id (:id result) :text (get-in result [:result :content 0 :text])})
            :senders (mapv c/notification-sender @requests)
            :cancellation-outcomes (mapv #(.getNow ^CompletableFuture (c/cancelled-future %) ::pending)
                                         @requests)}))))

(deftest modern-json-without-register-cancel-has-no-cancellation-future-test
  (let [template (create-template)
        seen (atom [])
        handler (http/ring-handler template)]
    (server/add-tool template
                     (server/tool "probe" (server/obj-schema nil {} [])
                                  (fn [request _]
                                    (swap! seen conj (some? (c/cancelled-future request)))
                                    "ok")
                                  :description "Probe"))
    (let [req (fn [accept]
                {:request-method :post
                 :headers {"content-type" "application/json" "accept" accept
                           "mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "probe"}
                 :body (java.io.StringReader.
                        (json/write-json-str {:jsonrpc "2.0" :id 1 :method "tools/call"
                                              :params {:_meta (meta*) :name "probe" :arguments {}}}))})
          json-resp (handler (req "application/json"))
          sse-resp (handler (req "text/event-stream"))
          os (java.io.ByteArrayOutputStream.)]
      (ring.core.protocols/write-body-to-stream (:body sse-resp) nil os)
      (is (= {:json-status 200 :sse-status 200 :has-cancel-future [false true]}
             {:json-status (:status json-resp)
              :sse-status (:status sse-resp)
              :has-cancel-future @seen})))))

(deftest modern-sse-keep-alive-test
  (with-server [template {:sse-keep-alive-ms 20 :async? true}]
    (let [result (CompletableFuture.)
          req (-> slow-req (assoc-in [:params :name] "nap") (assoc-in [:params :_meta :progressToken] "t"))]
      (server/add-tool template (server/tool "nap" (server/obj-schema nil {} []) (fn [_ _] result) :description "Nap"))
      (try
        (let [resp (post req (std-headers "tools/call" "nap") {:as :stream :socket-timeout 5000 :connection-timeout 5000})]
          (with-open [rdr (io/reader (:body resp))]
            (is (match? {:status 200 :headers {"Content-Type" "text/event-stream"}} resp))
            (is (= [":" "" ":"] (mapv (fn [_] (.readLine rdr)) (range 3))))
            (.complete result "rested")
            (let [event (first (filter #(str/starts-with? % "data: ") (line-seq rdr)))]
              (is (match? {:id 7 :result {:content [{:text "rested"}]}}
                          (some-> event (subs (count "data: ")) (json/read-json :key-fn keyword))))
              (is (= ["" nil] [(.readLine rdr) (.readLine rdr)])))))
        (finally (.complete result "rested"))))))

(deftest modern-subscriptions-listen-test
  (with-server [template true]
    (let [resp (post {:jsonrpc "2.0" :id 5 :method "subscriptions/listen"
                      :params {:_meta (meta*) :notifications {:toolsListChanged true}}}
                     (std-headers "subscriptions/listen")
                     {:as :stream})
          ^BufferedReader rdr (io/reader (:body resp))
          next-event (fn [] (loop []
                              (let [line (.readLine rdr)]
                                (if (str/starts-with? line "data: ")
                                  (json/read-json (subs line 6) :key-fn keyword)
                                  (recur)))))]
      (try
        (is (match? {:method "notifications/subscriptions/acknowledged"
                     :params {:notifications {:toolsListChanged true}}}
                    (next-event)))
        (server/add-tool template (server/tool "new" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
        (is (match? {:method "notifications/tools/list_changed"
                     :params {:_meta {(keyword "io.modelcontextprotocol" "subscriptionId") 5}}}
                    (next-event)))
        (server/stop-subscriptions template)
        (is (match? {:id 5 :result {:resultType "complete"}} (next-event)))
        (finally (.close rdr))))))

(deftest era-coexistence-http-test
  (with-server [_ false]
    (let [init (post {:jsonrpc "2.0" :id 1 :method "initialize"
                      :params {:protocolVersion "2025-11-25" :capabilities {}
                               :clientInfo {:name "legacy" :version "1"}}})
          sid (get-in init [:headers "Mcp-Session-Id"])]
      (is (some? sid))
      (is (match? {:result {:protocolVersion "2025-11-25"}} (body init)))
      (testing "legacy request without session id still gets the legacy error"
        (is (match? {:status 400 :body #"Mcp-Session-Id header required"}
                    (post {:jsonrpc "2.0" :id 2 :method "tools/list" :params {}}))))
      (testing "modern request alongside"
        (is (match? {:status 200}
                    (post {:jsonrpc "2.0" :id 3 :method "tools/list" :params {:_meta (meta*)}}
                          (std-headers "tools/list"))))))))

(deftest ring-handler-sessions-test
  (testing "explicit :legacy-sessions nil throws when legacy versions are enabled"
    (is (thrown? clojure.lang.ExceptionInfo (http/ring-handler (atom {}) {:legacy-sessions nil}))))
  (testing "omitting :legacy-sessions defaults to a memory store when legacy enabled, nil when modern-only"
    (is (fn? (http/ring-handler (atom {}))))
    (is (fn? (http/ring-handler (atom {:supported-versions #{"2026-07-28"}}))))
    (is (fn? (http/ring-handler (atom {:supported-versions #{"2026-07-28"}}) {:legacy-sessions nil}))))
  (testing "both Ring arities run legacy cleanup only when a legacy session store is active"
    (are [context opts expected-cleanups]
         (let [cleanups (atom [])
               handler (http/ring-handler (atom context) (merge {:client-req-timeout-ms 1234} opts))
               req {:request-method :get :headers {"mcp-protocol-version" version}}
               async-status (promise)]
           (with-redefs [l.rpc/cleanup-requests #(swap! cleanups conj %)]
             (let [sync-status (:status (handler req))]
               (handler req #(deliver async-status (:status %)) #(deliver async-status %))
               (= [405 405 expected-cleanups] [sync-status (deref async-status 1000 nil) @cleanups]))))
      {:supported-versions #{version}} {} []
      {:supported-versions #{version}} {:legacy-sessions nil} []
      {} {} [1234 1234]
      {} {:legacy-sessions (legacy-http/memory-sessions-store)} [1234 1234]))
  (testing "validates :sse-executor and :sse-buffer-size"
    (are [opts] (thrown? clojure.lang.ExceptionInfo
                         (http/ring-handler (atom {:supported-versions #{"2026-07-28"}}) opts))
      {:sse-executor :not-an-executor}
      {:sse-buffer-size 0}
      {:sse-buffer-size -5}
      {:sse-buffer-size "64"})))

(deftest async-ring-callback-contract-test
  (let [handler (http/ring-handler (atom {}))
        req {:request-method :get :headers {"mcp-protocol-version" version}}]
    (testing "legacy cleanup errors reach raise before routing"
      (let [error (AssertionError. "Legacy cleanup failed")
            calls (atom [])]
        (with-redefs [l.rpc/cleanup-requests (fn [_] (throw error))]
          (handler req #(swap! calls conj [:respond %]) #(swap! calls conj [:raise %])))
        (is (= [[:raise error]] @calls))))
    (testing "future completion selects one callback and unwraps request errors"
      (let [response {:status 200}
            request-error (AssertionError. "Response construction failed")
            callback-error (ex-info "Callback failed" {})]
        (are [failure expected-calls]
             (let [pending (CompletableFuture.)
                   calls (atom [])
                   callback (fn [kind]
                              (fn [value]
                                (swap! calls conj [kind value])
                                (throw callback-error)))
                   ^CompletableFuture completion (with-redefs [http/handle-common (constantly pending)]
                                                   (handler req (callback :respond) (callback :raise)))
                   before-completion @calls]
               (if failure
                 (.completeExceptionally pending failure)
                 (.complete pending response))
               (let [cause (try
                             (.get completion 1 TimeUnit/SECONDS)
                             (catch ExecutionException e (ex-cause e)))]
                 (= [[] expected-calls callback-error]
                    [before-completion @calls cause])))
          nil [[:respond response]]
          (CompletionException. (CompletionException. request-error)) [[:raise request-error]])))))

(deftest modern-subscriptions-with-sse-executor-test
  (let [executor (Executors/newFixedThreadPool 2)]
    (try
      (with-server [template {:async? true :sse-executor executor :sse-buffer-size 16 :sse-keep-alive-ms 25}]
        (let [resp (post {:jsonrpc "2.0" :id 11 :method "subscriptions/listen"
                          :params {:_meta (meta*) :notifications {:toolsListChanged true}}}
                         (std-headers "subscriptions/listen")
                         {:as :stream})
              ^BufferedReader rdr (io/reader (:body resp))
              next-event (fn [] (loop []
                                  (let [line (.readLine rdr)]
                                    (if (str/starts-with? line "data: ")
                                      (json/read-json (subs line 6) :key-fn keyword)
                                      (recur)))))]
          (try
            (is (match? {:method "notifications/subscriptions/acknowledged"
                         :params {:notifications {:toolsListChanged true}}}
                        (next-event)))
            (server/add-tool template (server/tool "async-sub" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
            (is (match? {:method "notifications/tools/list_changed"
                         :params {:_meta {(keyword "io.modelcontextprotocol" "subscriptionId") 11}}}
                        (next-event)))
            (server/stop-subscriptions template)
            (is (match? {:id 11 :result {:resultType "complete"}} (next-event)))
            (finally (.close rdr)))))
      (finally (.shutdownNow executor)))))

(deftest modern-http-validates-meta-and-resolves-method-once-test
  (let [serde (charred/serde {})
        srv (server/create-server {:server-info (server/server-info "Once" "1.0")
                                   :serde serde
                                   :supported-versions #{version}})
        handler (http/ring-handler srv)
        req {:request-method :post
             :headers {"content-type" "application/json"
                       "accept" "application/json"
                       "mcp-protocol-version" version
                       "mcp-method" "tools/list"}
             :body (json/write-json-str {:jsonrpc "2.0" :id 1 :method "tools/list"
                                         :params {:_meta (meta*)}})}
        validate-calls (atom 0)
        resolve-calls (atom 0)
        orig-validate h.modern/validate-meta
        orig-resolve rpc/resolve-method]
    (with-redefs [h.modern/validate-meta (fn [& args]
                                           (swap! validate-calls inc)
                                           (apply orig-validate args))
                  rpc/resolve-method (fn [& args]
                                       (swap! resolve-calls inc)
                                       (apply orig-resolve args))]
      (let [resp (handler req)]
        (is (= {:status 200 :validate-calls 1 :resolve-calls 1}
               {:status (:status resp)
                :validate-calls @validate-calls
                :resolve-calls @resolve-calls})))))
  (testing "middleware replacing params :_meta triggers re-validation"
    (let [replace-meta-mw (fn [h]
                            (fn [context req-meta params]
                              (h context req-meta (assoc params :_meta {}))))
          srv (server/create-server {:server-info (server/server-info "MW" "1.0")
                                     :serde (charred/serde {})
                                     :dispatch (server/make-dispatch [replace-meta-mw])
                                     :supported-versions #{version}})
          handler (http/ring-handler srv)
          resp (handler {:request-method :post
                         :headers {"content-type" "application/json"
                                   "accept" "application/json"
                                   "mcp-protocol-version" version
                                   "mcp-method" "tools/list"}
                         :body (json/write-json-str {:jsonrpc "2.0" :id 2 :method "tools/list"
                                                     :params {:_meta (meta*)}})})]
      (is (= {:status 400 :code -32602}
             {:status (:status resp)
              :code (get-in (json/read-json (:body resp) :key-fn keyword) [:error :code])})))))
