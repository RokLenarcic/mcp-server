(ns org.clojars.roklenarcic.mcp-server.server.http-modern-test
  "Integration tests for the MCP 2026-07-28 Streamable HTTP transport."
  (:require [charred.api :as json]
            [clj-http.client :as client]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.core.protocols :as ring])
  (:import (java.io BufferedReader StringReader)
           (java.nio.charset StandardCharsets)
           (java.util Base64)
           (java.util.concurrent CompletableFuture CompletionException ExecutionException Executors TimeUnit)))

(def ^:dynamic *base-url* nil)
(def version "2026-07-28")
(def meta* test-in/modern-meta)

(defn create-template [& [outbound-executor]]
  (doto (server/create-server {:server-info (server/server-info "HTTP Modern" "1.0"
                                                                :instructions "instr"
                                                                :logging :debug)
                               :context (atom {})
                               :executor nil
                               :outbound-executor outbound-executor
                               :serde (charred/serde {})})
    (server/add-tool (server/tool "weather"
                                  (server/obj-schema nil {:city (server/mcp-header (server/str-schema "City" nil) "City")
                                                          :days (server/mcp-header (server/int-schema "Days") "Days")}
                                                     ["city"])
                                  (fn [ex {:keys [city]}]
                                    (c/report-progress ex {:progress 1 :total 1})
                                    (str "sunny in " city))
                                  :description "Weather"))))

(defmacro ^{:clj-kondo/lint-as (quote clojure.core/let)} with-server
  "Second binding form is async? or a map of ring-handler opts plus :async?."
  [[template-sym opts outbound-executor] & body]
  `(let [~template-sym (create-template ~outbound-executor)
         o# ~opts
         o# (if (map? o#) o# {:async? o#})
         handler# (http/ring-handler ~template-sym (dissoc o# :async?))]
     (test-in/with-jetty [{:keys [~'base-url]} {:handler handler# :async? (boolean (:async? o#))}]
       (binding [*base-url* ~'base-url]
         ~@body))))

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

(defn- ring-post
  ([method params headers] (ring-post method params headers 1))
  ([method params headers id]
   {:request-method :post
    :headers (merge {"content-type" "application/json"
                     "accept" "application/json, text/event-stream"}
                    headers)
    :body (StringReader. (json/write-json-str {:jsonrpc "2.0" :id id :method method :params params}))}))

(defn std-headers [method & [name]]
  (cond-> {"MCP-Protocol-Version" version "Mcp-Method" method}
    name (assoc "Mcp-Name" name)))

(defn body [resp] (json/read-json (:body resp) :key-fn keyword))

(deftest handler-error-exposure-on-http-test
  (let [dispatch (server/assoc-method (server/make-dispatch) "test/fail"
                                      (fn [& _] (throw (ex-info "Diagnostic detail" {:private true})))
                                      :modern)
        call (fn [context]
               (let [handler (http/ring-handler
                              (server/create-server (merge {:server-info (server/server-info "Test" "1")
                                                            :serde (charred/serde {}) :dispatch dispatch}
                                                           context)))
                     resp (handler (ring-post "test/fail" {:_meta (meta*)}
                                              {"accept" "application/json" "mcp-protocol-version" version
                                               "mcp-method" "test/fail"}))]
                 [(:status resp) (body resp)]))]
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
                                        :serde (charred/serde {}) :supported-versions versions})
                 {:legacy-sessions sessions}))
        discover #(% (ring-post "server/discover" {:_meta (meta*)}
                                {"mcp-protocol-version" version "mcp-method" "server/discover"}))
        initialize #(%1 (ring-post "initialize" {:protocolVersion %2 :capabilities {}
                                                 :clientInfo {:name "c" :version "1"}} {}))
        legacy (setup #{older} (legacy-http/memory-sessions-store))
        modern (setup #{version} nil)
        dual (setup #{older newer version} (legacy-http/memory-sessions-store))
        accepted (initialize legacy older)
        session-id (get-in accepted [:headers "Mcp-Session-Id"])
        legacy-disc (discover legacy)
        legacy-post-on-modern (modern (ring-post "ping" {} {"accept" "text/plain"}))
        notif-post (fn [h headers]
                     (h {:request-method :post
                         :headers (merge {"content-type" "application/json"
                                          "accept" "application/json, text/event-stream"}
                                         headers)
                         :body (StringReader. (json/write-json-str {:jsonrpc "2.0" :method "notifications/initialized"}))}))
        client-resp-post (fn [h headers]
                           (h {:request-method :post
                               :headers (merge {"content-type" "application/json"
                                                "accept" "application/json, text/event-stream"}
                                               headers)
                               :body (StringReader. (json/write-json-str {:jsonrpc "2.0" :id 1 :result {}}))}))
        init-with-hdr (fn [h hdr]
                        (h (ring-post "initialize" {:protocolVersion older :capabilities {}
                                                    :clientInfo {:name "c" :version "1"}}
                                      {"mcp-protocol-version" hdr})))
        modern-init (init-with-hdr dual version)]
    (is (match? {:accepted older :negotiated older :disabled-header 400
                 :legacy-discover {:status 400 :error {:code -32022 :data {:supported [older] :requested version}}}
                 :advertised [version] :modern-only-init 400
                 :legacy-post-on-modern [400 "Legacy protocol versions are disabled"]
                 :init-bogus-hdr 400 :init-modern-hdr [400 #"initialize requires a legacy protocol version"]
                 :modern-notif-rejected 400 :modern-client-resp-rejected 400
                 :disabled-version-notif-rejected 400
                 :legacy-only-modern-get 400 :legacy-only-modern-delete 400}
                {:accepted (get-in (body accepted) [:result :protocolVersion])
                 :negotiated (get-in (body (initialize legacy newer)) [:result :protocolVersion])
                 :disabled-header (:status (legacy (ring-post "ping" {} {"mcp-session-id" session-id
                                                                         "mcp-protocol-version" newer})))
                 :legacy-discover {:status (:status legacy-disc) :error (:error (body legacy-disc))}
                 :advertised (get-in (body (discover modern)) [:result :supportedVersions])
                 :modern-only-init (:status (initialize modern older))
                 :legacy-post-on-modern [(:status legacy-post-on-modern)
                                         (get-in (body legacy-post-on-modern) [:error :message])]
                 :init-bogus-hdr (:status (init-with-hdr dual "bogus"))
                 :init-modern-hdr [(:status modern-init) (get-in (body modern-init) [:error :message])]
                 :modern-notif-rejected (:status (notif-post modern {}))
                 :modern-client-resp-rejected (:status (client-resp-post modern {}))
                 :disabled-version-notif-rejected (:status (notif-post legacy {"mcp-session-id" session-id
                                                                               "mcp-protocol-version" newer}))
                 :legacy-only-modern-get (:status (legacy {:request-method :get
                                                           :headers {"mcp-protocol-version" version
                                                                     "accept" "text/event-stream"}}))
                 :legacy-only-modern-delete (:status (legacy {:request-method :delete
                                                              :headers {"mcp-protocol-version" version}}))}))
    (testing "A stale session header does not override modern routing or version validation"
      (doseq [handler [modern dual
                       (http/ring-handler (test-in/test-server)
                                          {:legacy-session-owner (fn [_] (throw (AssertionError. "Modern request")))})]]
        (let [call #(handler (ring-post "tools/list" {:_meta (meta*)}
                                        (merge {"mcp-method" "tools/list" "mcp-session-id" "stale"} %)))
              resp (call {"mcp-protocol-version" version})]
          (is (match? [{:status 200 :headers {"Mcp-Session-Id" m/absent}}
                       {:result {:resultType "complete" :tools []}}
                       {:error {:code -32020 :message #"Header mismatch"}}
                       {:error {:code -32020 :message #"Missing MCP-Protocol-Version"}}]
                      [resp (body resp) (body (call {"mcp-protocol-version" older})) (body (call {}))])))))
    (testing "A modern-only endpoint allows only POST"
      (are [method] (match? {:status 405 :headers {"Allow" "POST"}}
                            (modern {:request-method method}))
        :get :delete :put))))

(defn- b64 [s] (str "=?base64?" (.encodeToString (Base64/getEncoder) (.getBytes ^String s StandardCharsets/UTF_8)) "?="))

(defn call-tool-req [args]
  {:jsonrpc "2.0" :id 1 :method "tools/call" :params {:_meta (meta*) :name "weather" :arguments args}})

(deftest modern-basic-request-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (with-server [_ async?]
        (let [list-resp (post {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta (meta*)}}
                              (std-headers "tools/list"))
              call-resp (post (call-tool-req {:city "Paris" :days 3})
                              (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "3"}))]
          (is (match? {:list {:status 200
                              :headers {"Content-Type" #"application/json" "Mcp-Session-Id" m/absent}
                              :parsed {:id 1 :result {:resultType "complete" :tools [{:name "weather"}]
                                                      :ttlMs 0 :cacheScope "private"}}}
                       :call {:status 200 :body #"sunny in Paris"}}
                      {:list (assoc list-resp :parsed (body list-resp)) :call call-resp})))))))

(deftest http-host-and-origin-allowlists-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (with-server [_ {:async? async? :allowed-hosts ["LOCALHOST"] :allowed-origins ["https://app.example"]}]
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
        request {:request-method :get :protocol "HTTP/2" :headers {"mcp-protocol-version" version}}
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

(deftest ring-handler-host-header-test
  (let [handler (http/ring-handler (atom {:supported-versions #{version}})
                                   {:allowed-hosts ["localhost" "::1" "mcp_server"]})
        status (fn [protocol server-name headers]
                 (:status (handler {:request-method :get :protocol protocol
                                    :server-name server-name :headers headers})))]
    (testing "a listener address cannot substitute for a missing or invalid HTTP/1.x Host"
      (are [protocol headers] (= 403 (status protocol "localhost" headers))
        "HTTP/1.0" {}
        "HTTP/1.1" {"x-forwarded-host" "localhost"}
        nil {}
        "HTTP/1.1" {"host" ""}
        "HTTP/1.1" {"host" "other.example"}
        "HTTP/1.1" {"host" "localhost,localhost"}
        "HTTP/1.1" {"host" "user@localhost"}
        "HTTP/1.1" {"host" "localhost/path"}
        "HTTP/1.1" {"host" "localhost:"}
        "HTTP/1.1" {"host" "localhost:65536"}))
    (testing "405 means the host checks passed and the method router ran"
      (are [protocol server-name headers expected] (= expected (status protocol server-name headers))
        "HTTP/1.0" "localhost" {"host" "LOCALHOST:8080"} 405
        "HTTP/1.1" "::1" {"host" "[::1]:8080"} 405
        "HTTP/1.1" "[::1]" {"host" "[::1]"} 405
        "HTTP/2.0" "localhost" {} 405
        "HTTP/3" "localhost" {} 405
        "HTTP/2" "localhost" {"host" "other.example"} 403
        "HTTP/2" "other.example" {"host" "localhost"} 403))
    (testing "underscore hostnames use the original name and require a valid authority"
      (are [server-name host expected] (= expected (status "HTTP/1.1" server-name {"host" host}))
        "mcp_server" "mcp_server" 405
        "MCP_SERVER" "MCP_SERVER:8080" 405
        "mcp_server" "other_server" 403
        "mcp_server" "mcpaserver" 403
        "other_server" "mcp_server" 403
        "mcp_server" "mcp_server:65536" 403
        "mcp_server" "mcp_server:abc" 403))))

(deftest ring-handler-validates-options-at-creation-test
  (let [template (create-template)]
    (are [opts] (= opts (try (http/ring-handler template opts)
                             (catch clojure.lang.ExceptionInfo e (ex-data e))))
      {:allowed-hosts "localhost"} {:allowed-origins [false]}
      {:sse-retention 0} {:sse-retention (inc (bigint Long/MAX_VALUE))}
      {:sse-queue-capacity 0} {:sse-queue-capacity (inc (long Integer/MAX_VALUE))}
      {:sse-replay-capacity 0} {:sse-replay-capacity -1}
      {:sse-keep-alive 0} {:sse-keep-alive -1} {:sse-keep-alive 1.5}
      {:sse-keep-alive-ms 15000}
      {:sse-buffer-size 0} {:sse-buffer-size -5} {:sse-buffer-size "64"}
      {:prefer-sse? "true"} {:register-cancel true}
      {:legacy-sessions :not-a-store} {:legacy-session-owner true})
    (are [opts] (thrown? clojure.lang.ExceptionInfo (http/ring-handler template opts))
      {:sse-executor nil} {:outbound-executor nil})
    (are [opts] (fn? (http/ring-handler template opts))
      {:sse-retention nil :sse-queue-capacity nil :sse-replay-capacity nil}
      {:sse-keep-alive nil}
      {:sse-buffer-size nil})))

(deftest modern-prefer-sse-test
  (doseq [async? [false true]]
    (testing (str "async? " async?)
      (with-server [_ {:async? async? :prefer-sse? true}]
        (let [resp (post {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta (meta*)}}
                         (std-headers "tools/list"))
              event (first (test-in/parse-sse-body (:body resp) {:key-fn keyword}))]
          (is (= {:content-type "text/event-stream" :id 1 :tools ["weather"]}
                 {:content-type (get-in resp [:headers "Content-Type"])
                  :id (:id event)
                  :tools (mapv :name (get-in event [:result :tools]))})))))))

(deftest modern-accept-negotiation-test
  (let [make-handler #(http/ring-handler (create-template) %)
        ordinary (make-handler {})
        prefer-sse (make-handler {:prefer-sse? true})
        string-token-serde (charred/serde {:key-fn (fn [key] (if (= "progressToken" key) key (keyword key)))})
        string-token (http/ring-handler (doto (create-template) (server/configure! {:serde string-token-serde})))
        call (fn [handler accept method metadata]
               (handler (ring-post method {:_meta (merge (meta*) metadata)}
                                   {"content-type" "Application/JSON; charset=utf-8"
                                    "accept" accept "mcp-protocol-version" version "mcp-method" method})))]
    (testing "ordinary requests honor supported formats, even with a server preference"
      (are [handler accept expected] (let [resp (call handler accept "tools/list" nil)]
                                       (= expected [(:status resp) (get-in resp [:headers "Content-Type"])]))
        ordinary "application/json" [200 "application/json"]
        ordinary "application/*, text/event-stream;q=0" [200 "application/json"]
        ordinary "application/json, text/event-stream" [200 "application/json"]
        ordinary "application/json;q=0.1, text/event-stream" [200 "application/json"]
        ordinary "text/*" [200 "text/event-stream"]
        ordinary "*/*, application/json;q=0" [200 "text/event-stream"]
        ordinary "text/plain" [406 "application/json"]
        prefer-sse "application/json, text/event-stream" [200 "text/event-stream"]
        prefer-sse "application/json, text/event-stream;q=0.1" [200 "text/event-stream"]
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
                                                        (str (:counter (swap! (c/context request) update :counter inc)))))))
                                      :description "Inspect shared context"))
        (swap! (server/context template) assoc :counter 0)
        (let [calls (mapv (fn [client-name]
                            (future
                              (post {:jsonrpc "2.0" :id 1 :method "tools/call"
                                     :params {:name "context" :arguments {}
                                              :_meta (assoc (meta* {(keyword client-name) {}})
                                                            "io.modelcontextprotocol/clientInfo" {:name client-name :version "1"})}}
                                    (std-headers "tools/call" "context"))))
                          ["a" "b"])]
          (try
            (is (= {:arrived [true true] :same-server? true :same-state? true
                    :clients [{:clientInfo {:name "a" :version "1"} :capabilities {:a {}} :protocolVersion version}
                              {:clientInfo {:name "b" :version "1"} :capabilities {:b {}} :protocolVersion version}]
                    :methods [:post :post] :request-data {}}
                   {:arrived (mapv #(deref % 5000 ::timeout) (map arrived ["a" "b"]))
                    :same-server? (every? #(identical? template (c/server %)) (vals @requests))
                    :same-state? (every? #(identical? (server/context template) (c/context %)) (vals @requests))
                    :clients (mapv #(c/client-spec (get @requests %)) ["a" "b"])
                    :methods (mapv #(:request-method (c/transport-meta (get @requests %))) ["a" "b"])
                    :request-data (select-keys @template [::mcp/client-info ::mcp/client-capabilities
                                                          ::mcp/protocol-version ::mcp/log-level
                                                          ::mcp/send-to-client ::mcp/transport])}))
            ;; Existing request objects expose live state, while their client
            ;; information and transport metadata remain request-local.
            (swap! (c/context (get @requests "a")) assoc :counter 40)
            (finally (.complete release nil)))
          (is (= {:results ["41" "42"] :counter 42}
                 {:results (sort (map #(get-in (body (deref % 5000 nil)) [:result :content 0 :text]) calls))
                  :counter (:counter @(server/context template))})))))))

(deftest modern-tool-call-uses-header-validation-snapshot-test
  (let [srv (create-template)
        strict-weather (get-in @srv [:handlers :tools "weather"])
        handler (http/ring-handler srv)
        post! #(handler (ring-post "tools/call" (:params (call-tool-req {:city "Paris"}))
                                   {"accept" "text/event-stream" "mcp-protocol-version" version
                                    "mcp-method" "tools/call" "mcp-name" "weather"}))
        consume! (fn [resp]
                   (let [out (java.io.ByteArrayOutputStream.)]
                     (ring/write-body-to-stream (:body resp) nil out)
                     (first (test-in/parse-sse-body (.toString out StandardCharsets/UTF_8) {:key-fn keyword}))))]
    (server/add-tool srv (server/tool "weather" (server/obj-schema nil {:city (server/str-schema "City" nil)} ["city"])
                                      (fn [_ _] "original") :description "Original weather"))
    ;; Ring has returned the SSE responses, but neither tool call has run yet.
    (let [before-removal (post!)
          before-replacement (post!)]
      (server/remove-tool srv "weather")
      (let [removed (consume! before-removal)
            before-registration (post!)]
        (server/add-tool srv strict-weather)
        (let [replaced (consume! before-replacement)
              registered (consume! before-registration)
              retry (post!)]
          (is (match? {:removed {:result {:content [{:text "original"}]}}
                       :replaced {:result {:content [{:text "original"}]}}
                       :registered {:error {:code -32602 :message "Tool weather not found"}}
                       :retry [400 {:code -32020 :message "Missing Mcp-Param-City header"}]}
                      {:removed removed :replaced replaced :registered registered
                       :retry [(:status retry) (:error (body retry))]})))))))

(deftest modern-header-validation-test
  (with-server [_ false]
    (let [paris (call-tool-req {:city "Paris"})
          weather-hdrs (fn [& [extra]]
                         (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris"} extra))]
      (are [req headers status error]
           (match? {:status status :body {:error error}}
                   (let [resp (post req headers)]
                     {:status (:status resp) :body (body resp)}))
        ;; missing protocol version header while body has modern _meta
        paris {"Mcp-Method" "tools/call" "Mcp-Name" "weather" "Mcp-Param-City" "Paris"} 400 {:code -32020}
        ;; header / body version mismatch
        (assoc-in paris [:params :_meta "io.modelcontextprotocol/protocolVersion"] "2099-01-01")
        (weather-hdrs) 400 {:code -32020}
        ;; unsupported version
        (assoc-in paris [:params :_meta "io.modelcontextprotocol/protocolVersion"] "2099-01-01")
        (weather-hdrs {"MCP-Protocol-Version" "2099-01-01"}) 400 {:code -32022 :data {:requested "2099-01-01"}}
        ;; Mcp-Method mismatch
        paris (merge (std-headers "tools/list" "weather") {"Mcp-Param-City" "Paris"}) 400 {:code -32020 :message #"Mcp-Method"}
        ;; Mcp-Name missing / mismatch
        paris (merge (std-headers "tools/call") {"Mcp-Param-City" "Paris"}) 400 {:code -32020 :message #"Mcp-Name"}
        paris (merge (std-headers "tools/call" "other") {"Mcp-Param-City" "Paris"}) 400 {:code -32020 :message #"Mcp-Name"}
        ;; Mcp-Param missing / mismatch
        paris (std-headers "tools/call" "weather") 400 {:code -32020 :message #"Mcp-Param-City"}
        paris (weather-hdrs {"Mcp-Param-City" "Rome"}) 400 {:code -32020 :message #"Mcp-Param-City"}
         ;; integer header must match numerically; string body never matches; extra header rejected
        (call-tool-req {:city "Paris" :days 3}) (weather-hdrs {"Mcp-Param-Days" "4"}) 400 {:code -32020 :message #"Mcp-Param-Days"}
        (call-tool-req {:city "Paris" :days 3.5}) (weather-hdrs {"Mcp-Param-Days" "3.5"}) 400 {:code -32020 :message #"Mcp-Param-Days"}
        (call-tool-req {:city "Paris" :days "3"}) (weather-hdrs {"Mcp-Param-Days" "3"}) 400 {:code -32020 :message #"Mcp-Param-Days"}
        paris (weather-hdrs {"Mcp-Param-Days" "3"}) 400 {:code -32020 :message #"Mcp-Param-Days"}
        ;; missing required _meta
        {:jsonrpc "2.0" :id 1 :method "tools/list" :params {:_meta {"io.modelcontextprotocol/protocolVersion" version}}}
        (std-headers "tools/list") 400 {:code -32602}
        ;; unknown / legacy-only method
        {:jsonrpc "2.0" :id 1 :method "nope/nope" :params {:_meta (meta*)}} (std-headers "nope/nope") 404 {:code -32601}
        {:jsonrpc "2.0" :id 1 :method "ping" :params {:_meta (meta*)}} (std-headers "ping") 404 {:code -32601})

      (testing "equivalent integer and decimal spellings match in either direction"
        (are [days header] (match? {:result {:content [{:text "sunny in Paris"}]}}
                                   (body (post (call-tool-req {:city "Paris" :days days})
                                               (weather-hdrs {"Mcp-Param-Days" header}))))
          3 "3.0"
          3.0 "3"))

      (testing "base64 encoded Mcp-Name and Mcp-Param values"
        (is (match? {:result {:content [{:text "sunny in Zürich"}]}}
                    (body (post (call-tool-req {:city "Zürich"})
                                (merge (std-headers "tools/call" (b64 "weather")) {"Mcp-Param-City" (b64 "Zürich")}))))))

      (testing "notification header validation"
        (let [method "notifications/example"
              req {:jsonrpc "2.0" :method method :params {:_meta (meta*)}}
              mismatch (post req (std-headers "notifications/other"))
              bad-version (post (assoc-in req [:params :_meta "io.modelcontextprotocol/protocolVersion"] false)
                                (std-headers method))]
          (is (= [202 202 400 -32020 400 -32020]
                 [(:status (post req {"MCP-Protocol-Version" version}))
                  (:status (post req (std-headers method)))
                  (:status mismatch)
                  (get-in (body mismatch) [:error :code])
                  (:status bad-version)
                  (get-in (body bad-version) [:error :code])]))))

      (testing "GET and DELETE return 405 on modern requests"
        (are [f] (= 405 (:status (f *base-url* {:headers {"MCP-Protocol-Version" version "Accept" "text/event-stream"}
                                                :throw-exceptions false})))
          client/get client/delete)))))

(deftest modern-array-params-test
  (let [modern (http/ring-handler (create-template))
        legacy-only (http/ring-handler
                     (server/create-server {:server-info (server/server-info "Legacy" "1")
                                            :serde (charred/serde {})
                                            :supported-versions #{"2025-11-25"}})
                     {:legacy-sessions (legacy-http/memory-sessions-store)})]
    (testing "valid envelope headers with array params return -32602"
      (are [method headers params]
           (= [200 {:jsonrpc "2.0" :id 1 :error {:code -32602 :message "Params must be an object"}}]
              (let [resp (modern (ring-post method params headers))]
                [(:status resp) (body resp)]))
        "server/discover" {"mcp-protocol-version" version "mcp-method" "server/discover"} []
        "server/discover" {"mcp-protocol-version" version "mcp-method" "server/discover"} [1 2]
        "tools/call" {"mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "weather"} []
        "tools/call" {"mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "weather"} [1 2]))

    (testing "array params still validate protocol-version and method headers first"
      (are [handler method headers params expected-status expected-code]
           (= [expected-status expected-code]
              (let [resp (handler (ring-post method params headers))]
                [(:status resp) (get-in (body resp) [:error :code])]))
        legacy-only "server/discover" {"mcp-protocol-version" version "mcp-method" "server/discover"} {} 400 -32022
        legacy-only "server/discover" {"mcp-protocol-version" version "mcp-method" "server/discover"} [] 400 -32022
        legacy-only "tools/call" {"mcp-protocol-version" version "mcp-method" "tools/call"} [] 400 -32022
        modern "tools/call" {"mcp-protocol-version" version} [] 400 -32020
        modern "tools/call" {"mcp-protocol-version" version "mcp-method" "tools/list"} [] 400 -32020))))

(deftest modern-invalid-params-status-test
  (let [template (create-template)
        prompt (server/prompt "weather"
                              (fn [_ _] (c/invalid-params "Invalid location" {:invalid ["location"]}))
                              :arguments [(server/prompt-arg "location" :required true)])
        _ (server/add-prompt template prompt)
        handler (http/ring-handler template)
        headers {"mcp-protocol-version" version "mcp-method" "prompts/get" "mcp-name" "weather"}
        call (fn [metadata args]
               (let [params {:_meta metadata :name "weather" :arguments args}
                     resp (handler (ring-post "prompts/get" params headers))
                     error (:error (body resp))]
                 [(:status resp) (:code error) (:data error)]))]
    (are [metadata args status data]
         (= [status -32602 data] (call metadata args))
      (dissoc (meta*) "io.modelcontextprotocol/clientCapabilities") {}
      400 {:missingMeta ["io.modelcontextprotocol/clientCapabilities"]}

      (assoc (meta*) "io.modelcontextprotocol/logLevel" "loud") {}
      400 {:invalidMeta ["io.modelcontextprotocol/logLevel"]}

      (meta*) {} 200 {:missing ["location"]}
      (meta*) {:location "unknown"} 200 {:invalid ["location"]})))

(deftest metadata-errors-before-response-negotiation-test
  (let [handler (http/ring-handler (create-template))
        headers {"mcp-protocol-version" version "mcp-method" "tools/list" "accept" "application/json"}
        call #(handler (ring-post "tools/list" {:_meta (meta* {} %)} headers))]
    (are [field value] (= [400 -32602 {:invalidMeta [field]}]
                          (let [resp (call {field value})
                                error (:error (body resp))]
                            [(:status resp) (:code error) (:data error)]))
      "progressToken" false
      "progressToken" 1.5
      "progressToken" nil
      "io.modelcontextprotocol/clientInfo" {:name "c"}
      "io.modelcontextprotocol/logLevel" nil
      "io.modelcontextprotocol/protocolVersion" nil)
    (is (= 406 (:status (call {"progressToken" 0}))))))

(deftest modern-streaming-error-status-test
  (doseq [async? [false true]]
    (with-server [template async?]
      (server/add-tool template
                       (server/tool "ask" (server/obj-schema nil {} [])
                                    (fn [_ _] (c/input-required {"answer" (c/elicitation-input "Answer?" {:type "object"})}))
                                    :description "Ask"))
      (are [method name params status code]
           (let [req (cond-> {:jsonrpc "2.0" :method method :params params}
                       (not= method "notifications/cancelled") (assoc :id 1))
                 resp (post req (std-headers method name))]
             (= {:status status :code code}
                {:status (:status resp) :code (get-in (body resp) [:error :code])}))
        "nope/nope" nil {:_meta (assoc (meta*) :progressToken "t")} 404 -32601
        "tools/list" nil {:_meta {:progressToken "t" "io.modelcontextprotocol/protocolVersion" version}} 400 -32602
        "notifications/cancelled" nil {:requestId 7} 400 -32600)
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
              event (first (test-in/parse-sse-body (:body resp) {:key-fn keyword}))]
          (is (= {:status 200 :content-type "text/event-stream" :id 1 :code -32021}
                 {:status (:status resp) :content-type (get-in resp [:headers "Content-Type"])
                  :id (:id event) :code (get-in event [:error :code])})))))))

(deftest modern-sse-progress-test
  (with-server [_ false]
    (let [req (assoc-in (call-tool-req {:city "Oslo"}) [:params :_meta :progressToken] "tok")
          resp (post req (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Oslo"}))]
      (is (match? {:status 200
                   :headers {"Content-Type" "text/event-stream" "X-Accel-Buffering" "no"}
                   :events [{:method "notifications/progress" :params {:progressToken "tok" :progress 1}}
                            {:id 1 :result {:content [{:text "sunny in Oslo"}]}}]}
                  (assoc resp :events (test-in/parse-sse-body (:body resp) {:key-fn keyword})))))))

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
                [method cancel] (deref registered 5000 nil)
                started? (deref started 5000 ::timeout)
                _ (cancel "Client went away")]
            (is (match? {:method :post :started? true :reason "Client went away"
                         :response {:status 202 :body ""} :second-cancel nil}
                        {:method method :started? started? :reason (deref seen 5000 nil)
                         :response (deref resp 5000 ::timeout) :second-cancel (cancel)}))))))))

(deftest modern-independent-cancellation-test
  (let [template (create-template)
        requests (atom [])
        cancels (atom [])
        results [(CompletableFuture.) (CompletableFuture.)]
        responses [(promise) (promise)]
        handler (http/ring-handler template {:register-cancel (fn [_ cancel] (swap! cancels conj cancel))})]
    (server/add-tool template
                     (server/tool "pending" (server/obj-schema nil {} [])
                                  (fn [request _]
                                    (let [index (count @requests)]
                                      (swap! requests conj request)
                                      (nth results index)))
                                  :description "Pending"))
    (doseq [[idx response] (map-indexed vector responses)]
      (handler (ring-post "tools/call" {:_meta (meta*) :name "pending" :arguments {}}
                          {"mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "pending"})
               (fn [resp]
                 (when (= idx 1) ((nth @cancels idx) "too late"))
                 (deliver response resp))
               #(deliver response %)))
    ((first @cancels) "cancel first")
    (let [before-complete (mapv #(.getNow ^CompletableFuture (c/cancelled-future %) ::pending) @requests)
          cancelled-response (deref (first responses) 1000 ::timeout)]
      (doseq [[result value] (map vector results ["first" "second"])]
        (.complete ^CompletableFuture result value))
      (is (= {:before-complete ["cancel first" ::pending] :first-status 202 :second {:id 1 :text "second"}
              :senders [nil nil] :cancellation-outcomes ["cancel first" ::pending]}
             {:before-complete before-complete
              :first-status (:status cancelled-response)
              :second (let [result (body (deref (second responses) 1000 nil))]
                        {:id (:id result) :text (get-in result [:result :content 0 :text])})
              :senders (mapv c/notification-sender @requests)
              :cancellation-outcomes (mapv #(.getNow ^CompletableFuture (c/cancelled-future %) ::pending)
                                           @requests)})))))

(deftest modern-json-without-register-cancel-has-no-cancellation-future-test
  (let [template (create-template)
        seen (atom [])
        handler (http/ring-handler template)]
    (server/add-tool template
                     (server/tool "probe" (server/obj-schema nil {} [])
                                  (fn [request _] (swap! seen conj (some? (c/cancelled-future request))) "ok")
                                  :description "Probe"))
    (let [req #(ring-post "tools/call" {:_meta (meta*) :name "probe" :arguments {}}
                          {"accept" % "mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "probe"})
          json-resp (handler (req "application/json"))
          sse-resp (handler (req "text/event-stream"))]
      (ring/write-body-to-stream (:body sse-resp) nil (java.io.ByteArrayOutputStream.))
      (is (= {:json-status 200 :sse-status 200 :has-cancel-future [false true]}
             {:json-status (:status json-resp) :sse-status (:status sse-resp) :has-cancel-future @seen})))))

(deftest modern-sse-keep-alive-test
  (let [start! @#'sse/start-keep-alive!
        interval (atom nil)]
    (with-redefs [sse/start-keep-alive! (fn [srv mb ms] (reset! interval ms) (start! srv mb 20))]
      (with-server [template {:sse-keep-alive 2 :async? true}]
        (let [result (CompletableFuture.)
              req (-> slow-req (assoc-in [:params :name] "nap") (assoc-in [:params :_meta :progressToken] "t"))]
          (server/add-tool template (server/tool "nap" (server/obj-schema nil {} []) (fn [_ _] result) :description "Nap"))
          (try
            (let [resp (post req (std-headers "tools/call" "nap") {:as :stream :socket-timeout 5000 :connection-timeout 5000})]
              (with-open [rdr (io/reader (:body resp))]
                (let [keep-alives (mapv (fn [_] (.readLine rdr)) (range 3))
                      _ (.complete result "rested")
                      event (first (filter #(str/starts-with? % "data: ") (line-seq rdr)))]
                  (is (match? {:status 200 :content-type "text/event-stream" :interval-ms 2000 :keep-alives [":" "" ":"]
                               :event {:id 7 :result {:content [{:text "rested"}]}} :trailing ["" nil]}
                              {:status (:status resp) :content-type (get-in resp [:headers "Content-Type"])
                               :interval-ms @interval :keep-alives keep-alives
                               :event (some-> event (subs (count "data: ")) (json/read-json :key-fn keyword))
                               :trailing [(.readLine rdr) (.readLine rdr)]})))))
            (finally (.complete result "rested"))))))))

(deftest modern-subscriptions-listen-test
  (doseq [with-executor? [false true]]
    (testing (if with-executor? "with outbound executor" "default SSE writer")
      (let [executor (when with-executor? (Executors/newFixedThreadPool 2))
            opts (if executor
                   {:async? true :sse-buffer-size 16 :sse-keep-alive 1}
                   {:async? true})
            sub-id (if with-executor? 11 5)]
        (try
          (with-server [template opts executor]
            (let [resp (post {:jsonrpc "2.0" :id sub-id :method "subscriptions/listen"
                              :params {:_meta (meta*) :notifications {:toolsListChanged true}}}
                             (std-headers "subscriptions/listen") {:as :stream})]
              (with-open [^BufferedReader rdr (io/reader (:body resp))]
                (let [next-event #(:data (test-in/read-sse-event rdr {:key-fn keyword}))
                      ack (next-event)
                      _ (server/add-tool template (server/tool "new" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
                      changed (next-event)
                      _ (server/stop-subscriptions template)]
                  (is (match? [{:method "notifications/subscriptions/acknowledged"
                                :params {:notifications {:toolsListChanged true}}}
                               {:method "notifications/tools/list_changed"
                                :params {:_meta {(keyword "io.modelcontextprotocol" "subscriptionId") sub-id}}}
                               {:id sub-id :result {:resultType "complete"}}]
                              [ack changed (next-event)]))))))
          (finally (when executor (.shutdownNow executor))))))))

(deftest era-coexistence-http-test
  (with-server [_ false]
    (let [init (post {:jsonrpc "2.0" :id 1 :method "initialize"
                      :params {:protocolVersion "2025-11-25" :capabilities {}
                               :clientInfo {:name "legacy" :version "1"}}})]
      (is (match? {:sid some? :init-version "2025-11-25"
                   :legacy-no-sid {:status 400 :body #"Mcp-Session-Id header required"}
                   :modern-status 200}
                  {:sid (get-in init [:headers "Mcp-Session-Id"])
                   :init-version (get-in (body init) [:result :protocolVersion])
                   :legacy-no-sid (post {:jsonrpc "2.0" :id 2 :method "tools/list" :params {}})
                   :modern-status (:status (post {:jsonrpc "2.0" :id 3 :method "tools/list" :params {:_meta (meta*)}}
                                                 (std-headers "tools/list")))})))))

(deftest enable-legacy-on-live-handler-test
  (let [server (create-template)
        modern {:supported-versions #{version}}
        mixed {:supported-versions #{version "2025-11-25"}}
        handler (http/ring-handler (server/configure! server modern))
        initialize #(handler (ring-post "initialize" {:protocolVersion "2025-11-25" :capabilities {}
                                                      :clientInfo {:name "client" :version "1"}} {}))
        before (initialize)
        _ (server/configure! server mixed)
        accepted (initialize)
        sid (get-in accepted [:headers "Mcp-Session-Id"])
        delete #(handler {:request-method :delete :headers {"mcp-session-id" sid}})]
    (server/configure! server modern)
    (let [disabled (delete)]
      (server/configure! server mixed)
      (is (= [400 200 405 200 404]
             (mapv :status [before accepted disabled (delete) (delete)]))))))

(deftest ring-handler-sessions-test
  (testing "explicit :legacy-sessions nil throws when legacy versions are enabled"
    (is (thrown? clojure.lang.ExceptionInfo (http/ring-handler (atom {}) {:legacy-sessions nil}))))
  (testing "omitting :legacy-sessions defaults to a memory store when legacy enabled, nil when modern-only"
    (are [context opts] (fn? (http/ring-handler (atom context) opts))
      {} {}
      {:supported-versions #{version}} {}
      {:supported-versions #{version}} {:legacy-sessions nil})))

(deftest ring-handler-unwraps-failures-test
  (let [handler (http/ring-handler (atom {}))
        cause (ex-info "Response failed" {})
        wrapped (CompletionException. (ExecutionException. cause))]
    (are [produce] (with-redefs [http/handle-common produce]
                     (let [thrown (try (handler {}) (catch Exception e e))
                           raised (atom nil)]
                       (handler {} identity #(reset! raised %))
                       (= [cause cause] [thrown @raised])))
      (fn [& _] (throw wrapped))
      (constantly (CompletableFuture/failedFuture wrapped)))))

(deftest async-ring-callback-contract-test
  (let [handler (http/ring-handler (atom {}))
        req {:request-method :get :headers {"mcp-protocol-version" version}}]
    (testing "synchronous routing errors reach raise"
      (let [error (AssertionError. "Routing failed")
            calls (atom [])]
        (with-redefs [http/handle-common (fn [& _] (throw error))]
          (handler req #(swap! calls conj [:respond %]) #(swap! calls conj [:raise %])))
        (is (= [[:raise error]] @calls))))
    (testing "future completion selects one callback and unwraps request errors"
      (let [response {:status 200}
            request-error (AssertionError. "Response construction failed")
            prep-error (ex-info "Response preparation failed" {})
            callback-error (java.io.IOException. "Callback failed")]
        (are [already-done? failure expected-calls]
             (let [pending (CompletableFuture.)
                   finish! #(if failure (.completeExceptionally pending failure) (.complete pending response))
                   _ (when already-done? (finish!))
                   calls (atom [])
                   callback (fn [kind] (fn [value] (swap! calls conj [kind value test-in/*request-tag*]) (throw callback-error)))
                   ^CompletableFuture completion (with-redefs [http/handle-common (constantly pending)]
                                                   (binding [test-in/*request-tag* :request]
                                                     (handler req (callback :respond) (callback :raise))))
                   before-completion @calls]
               (when-not already-done? (finish!))
               (let [cause (try (.get completion 1 TimeUnit/SECONDS)
                                (catch ExecutionException e (ex-cause e)))]
                 (= [(if already-done? expected-calls []) expected-calls callback-error]
                    [before-completion @calls cause])))
          false nil [[:respond response :request]]
          false (CompletionException. (CompletionException. request-error)) [[:raise request-error :request]]
          true prep-error [[:raise prep-error :request]])))))

(deftest modern-http-validates-meta-and-resolves-method-once-test
  (let [hdrs {"accept" "application/json" "mcp-protocol-version" version "mcp-method" "tools/list"}
        handler (http/ring-handler (server/create-server {:server-info (server/server-info "Once" "1.0")
                                                          :serde (charred/serde {}) :supported-versions #{version}}))
        validate-calls (atom 0)
        resolve-calls (atom 0)
        orig-validate h.modern/validate-meta
        orig-resolve rpc/resolve-method]
    (with-redefs [h.modern/validate-meta (fn [& args] (swap! validate-calls inc) (apply orig-validate args))
                  rpc/resolve-method (fn [& args] (swap! resolve-calls inc) (apply orig-resolve args))]
      (let [resp (handler (ring-post "tools/list" {:_meta (meta*)} hdrs))]
        (is (= {:status 200 :validate-calls 1 :resolve-calls 1}
               {:status (:status resp) :validate-calls @validate-calls :resolve-calls @resolve-calls}))))
    (testing "middleware replacing params :_meta triggers re-validation"
      (let [mw (fn [h] (fn [request params] (h request (assoc params :_meta {}))))
            mw-handler (http/ring-handler
                        (server/create-server {:server-info (server/server-info "MW" "1.0")
                                               :serde (charred/serde {}) :dispatch (server/make-dispatch [mw])
                                               :supported-versions #{version}}))
            resp (mw-handler (ring-post "tools/list" {:_meta (meta*)} hdrs 2))]
        (is (match? {:status 400 :error {:code -32602 :data {:missingMeta ["io.modelcontextprotocol/protocolVersion"]}}}
                    {:status (:status resp) :error (:error (body resp))}))))))
