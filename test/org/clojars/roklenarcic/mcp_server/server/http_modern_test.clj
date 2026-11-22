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
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.modern :as mo]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.adapter.jetty :as jetty])
  (:import (java.io BufferedReader)
           (java.nio.charset StandardCharsets)
           (java.util Base64)
           (java.util.concurrent CompletableFuture)))

(def test-port 8092)
(def base-url (str "http://localhost:" test-port))
(def version "2026-07-28")

(defn meta*
  ([] (meta* {}))
  ([caps] {"io.modelcontextprotocol/protocolVersion" version
           "io.modelcontextprotocol/clientCapabilities" caps}))

(defn create-template []
  (doto (server/make-session (server/server-info "HTTP Modern" "1.0" "instr" :debug) (charred/serde {}) {})
    (server/add-tool (server/tool "weather" "Weather"
                                  (server/obj-schema nil {:city (server/mcp-header (server/str-schema "City" nil) "City")
                                                          :days (server/mcp-header (server/int-schema "Days") "Days")}
                                                     ["city"])
                                  (fn [ex {:keys [city]}]
                                    (mo/report-progress ex {:progress 1 :total 1})
                                    (str "sunny in " city))))))

(defn- start
  ([template async?] (start template async? {}))
  ([template async? opts]
   (let [handler (http/ring-handler template (http/memory-sessions-store) opts)]
     (jetty/run-jetty handler {:port test-port :join? false :async? async?}))))

(defmacro ^{:clj-kondo/lint-as (quote clojure.core/let)} with-server
  "Second binding form is async? or a map of ring-handler opts plus :async?."
  [[template-sym opts] & body]
  `(let [~template-sym (create-template)
         o# ~opts
         o# (if (map? o#) o# {:async? o#})
         server# (start ~template-sym (:async? o#) (dissoc o# :async?))]
     (try ~@body (finally (.stop server#)))))

(defn post
  ([body] (post body {}))
  ([body headers] (post body headers {}))
  ([body headers opts]
   (client/post base-url (merge {:body (json/write-json-str body)
                                 :headers (merge {"Content-Type" "application/json"
                                                  "Accept" "application/json, text/event-stream"}
                                                 headers)
                                 :throw-exceptions false}
                                opts))))

(defn std-headers [method & [name]]
  (cond-> {"MCP-Protocol-Version" version "Mcp-Method" method}
    name (assoc "Mcp-Name" name)))

(defn body [resp] (json/read-json (:body resp) :key-fn keyword))

(deftest configured-versions-on-http-test
  (let [older "2025-06-18"
        newer "2025-11-25"
        setup (fn [versions sessions]
                (http/ring-handler
                 (server/make-session (server/server-info "Versions" "1" nil)
                                      (charred/serde {}) {::mcp/supported-versions versions})
                 sessions {}))
        call (fn [handler method headers params]
               (handler {:request-method :post
                         :headers (merge {"content-type" "application/json"
                                          "accept" "application/json, text/event-stream"} headers)
                         :body (java.io.StringReader.
                                (json/write-json-str {:jsonrpc "2.0" :id 1 :method method :params params}))}))
        discover #(call % "server/discover" {"mcp-protocol-version" version "mcp-method" "server/discover"}
                        {:_meta (meta*)})
        initialize #(call %1 "initialize" {} {:protocolVersion %2})
        legacy (setup #{older} (http/memory-sessions-store))
        modern (setup #{version} nil)
        accepted (initialize legacy older)
        session-id (get-in accepted [:headers "Mcp-Session-Id"])
        disabled-header (call legacy "ping" {"mcp-session-id" session-id "mcp-protocol-version" newer} {})]
    (is (= {:accepted older :disabled-init -32600 :disabled-header 400
            :legacy-discover 400 :advertised [version] :modern-only-init 400}
           {:accepted (get-in (body accepted) [:result :protocolVersion])
            :disabled-init (get-in (body (initialize legacy newer)) [:error :code])
            :disabled-header (:status disabled-header)
            :legacy-discover (:status (discover legacy))
            :advertised (get-in (body (discover modern)) [:result :supportedVersions])
            :modern-only-init (:status (initialize modern older))}))
    (is (match? {:error {:code -32022 :data {:supported [older] :requested version}}}
                (body (discover legacy))))))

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
                          (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "3.0"}))))))))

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

(deftest modern-shared-context-and-request-isolation-test
  (doseq [async? [false true]]
    (with-server [template async?]
      (let [requests (atom {})
            arrived {"a" (promise) "b" (promise)}
            release (CompletableFuture.)]
        (server/add-tool template
                         (server/tool "context" "Inspect shared context" (server/obj-schema nil {} [])
                                      (fn [request _]
                                        (let [client-name (get-in (mo/client-spec request) [:info :name])]
                                          (swap! requests assoc client-name request)
                                          (deliver (get arrived client-name) true)
                                          (.thenApply release
                                                      (fn [_]
                                                        (str (:counter (swap! (mo/context request) update :counter inc)))))))))
        (swap! template assoc :counter 0)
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
            (is (= {:same-context? true
                    :clients [{:info {:name "a"} :capabilities {:a {}} :protocol-version version}
                              {:info {:name "b"} :capabilities {:b {}} :protocol-version version}]
                    :methods [:post :post]
                    :request-data {}}
                   {:same-context? (every? #(identical? template (mo/context %)) (vals @requests))
                    :clients (mapv #(mo/client-spec (get @requests %)) ["a" "b"])
                    :methods (mapv #(:request-method (mo/transport-meta (get @requests %))) ["a" "b"])
                    :request-data (select-keys @template [::mcp/client-info ::mcp/client-capabilities
                                                          ::mcp/protocol-version ::mcp/log-level
                                                          ::mcp/send-to-client ::mcp/transport])}))
            ;; Existing request objects expose live context, while their client
            ;; information and transport metadata remain request-local.
            (swap! (mo/context (get @requests "a")) assoc :counter 40)
            (finally (.complete release nil)))
          (is (= {:results ["41" "42"] :counter 42}
                 {:results (sort (map #(get-in (body (deref % 5000 nil)) [:result :content 0 :text]) calls))
                  :counter (:counter @template)})))))))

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

      ;; integer compared numerically
      (call-tool-req {:city "Paris" :days 3}) (merge (std-headers "tools/call" "weather") {"Mcp-Param-City" "Paris" "Mcp-Param-Days" "4"})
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

(deftest modern-get-delete-test
  (with-server [_ false]
    (are [f] (= 405 (:status (f base-url {:headers {"MCP-Protocol-Version" version "Accept" "text/event-stream"}
                                          :throw-exceptions false})))
      client/get
      client/delete)))

(deftest modern-streaming-error-status-test
  (doseq [async? [false true]]
    (with-server [template async?]
      (server/add-tool template
                       (server/tool "ask" "Ask" (server/obj-schema nil {} [])
                                    (fn [_ _] (mo/input-required {"answer" (mo/elicitation-input "Answer?" {:type "object"})}))))
      (doseq [[method name params status code]
              [["nope/nope" nil {:_meta (assoc (meta*) :progressToken "t")} 404 -32601]
               ["tools/list" nil {:_meta {:progressToken "t" "io.modelcontextprotocol/protocolVersion" version}} 400 -32602]
               ["notifications/cancelled" nil {:requestId 7} 400 -32600]]]
        (let [req (cond-> {:jsonrpc "2.0" :method method :params params}
                    (not= method "notifications/cancelled") (assoc :id 1))
              resp (post req (std-headers method name))]
          (is (= {:status status :code code}
                 {:status (:status resp) :code (get-in (body resp) [:error :code])}))))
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
   (server/tool "slow" "Slow" (server/obj-schema nil {} [])
                (fn [ex _]
                  (when started (deliver started true))
                  (deliver seen (deref (mo/req-cancelled-future ex) 5000 ::not-cancelled))
                  "finished"))))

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
              (is (match? {:status 202 :body ""} @resp)))
            (testing "cancel after completion is a no-op"
              (is (nil? (cancel))))))))))

(deftest modern-independent-cancellation-test
  (let [template (create-template)
        requests (atom [])
        cancels (atom [])
        results [(CompletableFuture.) (CompletableFuture.)]
        responses [(promise) (promise)]
        handler (http/ring-handler template (http/memory-sessions-store)
                                   {:register-cancel (fn [_ cancel] (swap! cancels conj cancel))})]
    (server/add-tool template
                     (server/tool "pending" "Pending" (server/obj-schema nil {} [])
                                  (fn [request _]
                                    (let [index (count @requests)]
                                      (swap! requests conj request)
                                      (nth results index)))))
    (doseq [response responses]
      (handler {:request-method :post
                :headers {"content-type" "application/json" "accept" "application/json, text/event-stream"
                          "mcp-protocol-version" version "mcp-method" "tools/call" "mcp-name" "pending"}
                :body (java.io.StringReader.
                       (json/write-json-str {:jsonrpc "2.0" :id 1 :method "tools/call"
                                             :params {:_meta (meta*) :name "pending" :arguments {}}}))}
               #(deliver response %) #(deliver response %)))
    ((first @cancels) "cancel first")
    (is (= ["cancel first" ::pending]
           (mapv #(deref (mo/req-cancelled-future %) 10 ::pending) @requests)))
    (doseq [[result value] (map vector results ["first" "second"])]
      (.complete ^CompletableFuture result value))
    (is (= {:first-status 202 :second {:id 1 :text "second"} :inflight {} :senders [nil nil]}
           {:first-status (:status (deref (first responses) 1000 nil))
            :second (let [result (body (deref (second responses) 1000 nil))]
                      {:id (:id result) :text (get-in result [:result :content 0 :text])})
            :inflight (::mcp/in-flight @template)
            :senders (mapv mo/notification-sender @requests)}))))

(deftest modern-sse-keep-alive-test
  (with-server [template {:sse-keep-alive-ms 20}]
    (server/add-tool template (server/tool "nap" "Nap" (server/obj-schema nil {} [])
                                           (fn [_ _] (Thread/sleep 200) "rested")))
    (let [req (-> slow-req (assoc-in [:params :name] "nap") (assoc-in [:params :_meta :progressToken] "t"))
          resp (post req (std-headers "tools/call" "nap"))
          chunks (remove str/blank? (str/split (:body resp) #"\n\n"))]
      (is (match? {:status 200 :headers {"Content-Type" "text/event-stream"}} resp))
      (testing "keep-alive comments precede the final response on a non-listen stream"
        (is (< 1 (count (filter #{":"} chunks))))
        (is (match? {:id 7 :result {:content [{:text "rested"}]}}
                    (json/read-json (subs (last chunks) (count "data: ")) :key-fn keyword)))))))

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
        (server/add-tool template (server/tool "new" "d" (server/obj-schema nil {} []) (fn [_ _] "x")))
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
