(ns org.clojars.roklenarcic.mcp-server.server.websocket-ring-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws]
            [org.clojars.roklenarcic.mcp-server.server.websocket.ring :as ws-ring]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [ring.websocket :as rws]
            [ring.websocket.protocols :as wsp])
  (:import (java.net URI)
           (java.net.http HttpClient WebSocket WebSocket$Listener)
           (java.nio ByteBuffer)
           (java.util.concurrent CancellationException Executors LinkedBlockingQueue ScheduledExecutorService TimeUnit)))

(def ^:private serde (charred/serde {}))

(defn- modern-meta
  ([] (test-in/modern-meta))
  ([extra] (test-in/modern-meta {} extra)))

(defn- make-template [& [opts]]
  (let [ctx (server/create-server (merge {:executor nil :outbound-executor nil
                                          :server-info (server/server-info "Ring WS" "1.0" :logging :debug)
                                          :serde serde} opts))]
    (server/add-resource ctx (server/resource-spec "file:///a" "a" (constantly "x")))
    (server/add-tool ctx (server/tool "greet"
                                      (server/obj-schema nil {:name (server/str-schema "Name" nil)} ["name"])
                                      (fn [ex {:keys [name]}]
                                        (if (legacy/legacy-exchange? ex)
                                          (let [roots @(legacy/list-roots ex)]
                                            (str "legacy:" name ":" (count roots)))
                                          (do (c/report-progress ex {:progress 1 :total 2})
                                              (str "hello " name " (" (:identity (c/transport-meta ex)) ")"))))
                                      :description "Greet"))
    ctx))

(defn- upgrade-req []
  {:request-method :get
   :protocol "HTTP/1.1"
   :server-name "localhost"
   :headers {"host" "localhost:8080"
             "connection" "Upgrade"
             "upgrade" "websocket"
             "origin" "http://localhost"}})

(deftest ring-upgrade-validation-and-subprotocol-test
  (let [ctx (make-template)
        handler (ws-ring/ring-handler ctx {:allowed-hosts ["localhost"]
                                           :allowed-origins ["http://localhost"]
                                           :subprotocols ["mcp"]
                                           :require-subprotocol? true})]
    (are [req expected] (= expected
                           (let [resp (handler req)]
                             (if (rws/websocket-response? resp)
                               [:ws (::rws/protocol resp)]
                               [:http (:status resp)])))
      ;; Host mismatch -> 403
      (assoc (upgrade-req) :server-name "evil.example") [:http 403]
      (assoc-in (upgrade-req) [:headers "host"] "other.example") [:http 403]
      (update (upgrade-req) :headers dissoc "host") [:http 403]
      ;; Origin mismatch (CSWSH) -> 403
      (assoc-in (upgrade-req) [:headers "origin"] "https://evil.example") [:http 403]
      ;; Non-upgrade HTTP request -> 426
      (assoc (upgrade-req) :headers {"host" "localhost"}) [:http 426]
      ;; Missing required subprotocol -> 400
      (upgrade-req) [:http 400]
      ;; Valid upgrade with matching subprotocol
      (assoc-in (upgrade-req) [:headers "sec-websocket-protocol"] "other, mcp")
      [:ws "mcp"])

    (testing "upgrade headers cannot turn a POST into a WebSocket handshake"
      (let [req (assoc-in (upgrade-req) [:headers "sec-websocket-protocol"] "mcp")
            resp (handler (assoc req :request-method :post))]
        (is (= [405 "GET" nil] [(:status resp) (get-in resp [:headers "Allow"]) (::rws/listener resp)]))))

    (testing "3-arity async Ring invocation"
      (let [resp (promise)]
        (handler (assoc-in (upgrade-req) [:headers "sec-websocket-protocol"] "mcp")
                 #(deliver resp %)
                 #(deliver resp %))
        (let [r (deref resp 2000 ::timeout)]
          (is (= {:ws? true :protocol "mcp"}
                 {:ws? (rws/websocket-response? r) :protocol (::rws/protocol r)})))))))

(deftest ring-handler-validates-options-at-creation-test
  (let [ctx (make-template)]
    (are [k call] (= {:unknown [k]}
                     (try call (catch clojure.lang.ExceptionInfo e (ex-data e))))
      :allowed-origin (ws-ring/ring-handler ctx {:allowed-origin []})
      :allowed-host (ws-ring/ring-handler ctx {:allowed-host ["localhost"]})
      :max-inflight (ws-ring/ring-handler ctx {:allowed-hosts ["localhost"] :max-inflight 1})
      :allowed-hosts (ws/validate-opts {:allowed-hosts ["localhost"]}))
    (are [opts] (= opts (try (ws-ring/ring-handler ctx opts)
                             (catch clojure.lang.ExceptionInfo e (ex-data e))))
      {:allowed-hosts [""]}
      {:allowed-origins "http://localhost"}
      {:subprotocols "mcp"}
      {:subprotocols [:mcp]}
      {:subprotocols ["mcp,other"]}
      {:require-subprotocol? true}
      {:require-subprotocol? true :subprotocols []}
      {:require-subprotocol? "true"})
    (testing "opening a socket uses the options validated at handler creation"
      (let [conns (ws/connections)
            handler (ws-ring/ring-handler ctx {:connections conns :ping-interval nil})
            listener (::rws/listener (handler (upgrade-req)))
            socket (Object.)]
        (with-redefs [ws/validate-opts (fn [_] (throw (AssertionError. "Unexpected WebSocket option validation")))]
          (try
            (wsp/on-open listener socket)
            (is (= 1 (count conns)))
            (finally
              (wsp/on-close listener socket 1000 "done"))))))))

(defn- blocking-socket [events]
  (reify wsp/Socket
    (-send [_ text] (swap! events conj [:send (ser/deserialize serde text)]))
    (-ping [_ data] (swap! events conj [:ping (.remaining ^ByteBuffer data)]))
    (-close [_ code reason] (swap! events conj [:close code reason]))))

(deftest ring-blocking-socket-and-keep-alive-test
  (let [events (atom [])
        socket (blocking-socket events)
        now (atom 0)
        tick (atom nil)
        scheduler (reify ScheduledExecutorService
                    (scheduleAtFixedRate [_ task _ _ _]
                      (reset! tick task)
                      nil))
        ctx (assoc (make-template) :scheduled-executor scheduler)
        handler (ws-ring/ring-handler ctx {:ping-interval 1 :ping-timeout 2})
        listener (::rws/listener (handler (upgrade-req)))]
    (with-redefs [ws/mono-ns (fn ^long [] (.toNanos TimeUnit/SECONDS @now))]
      (wsp/on-open listener socket)
      (try
        (wsp/on-message listener socket (ser/serialize serde {:jsonrpc "2.0" :id 1 :method "ping"}))
        (.run ^Runnable @tick)
        (wsp/on-pong listener socket (ByteBuffer/allocate 0))
        ;; The pong clears the first deadline. Only the next unanswered ping expires.
        (reset! now 2)
        (.run ^Runnable @tick)
        (reset! now 4)
        (is (thrown? CancellationException (.run ^Runnable @tick)))
        (is (= [[:send {:jsonrpc "2.0" :id 1 :result {}}]
                [:ping 0] [:ping 0]
                [:close ws/close-internal-error "WebSocket ping timeout"]]
               @events))
        (finally
          (wsp/on-close listener socket 1000 "done"))))))

(deftest ring-binary-and-error-teardown-test
  (doseq [[callback data code reason]
          [[wsp/on-message (ByteBuffer/allocate 1) ws/close-unsupported-data "Binary WebSocket frames are not supported"]
           [wsp/on-error (Exception. "broken transport") ws/close-internal-error "WebSocket transport error"]]]
    (let [events (atom [])
          socket (blocking-socket events)
          conns (ws/connections)
          handler (ws-ring/ring-handler (make-template) {:connections conns :ping-interval nil})
          listener (::rws/listener (handler (upgrade-req)))]
      (wsp/on-open listener socket)
      (callback listener socket data)
      (is (= [[[:close code reason]] 0] [@events (count conns)])))))

(deftest ring-websocket-nil-close-code-test
  (let [events (atom [])
        conns (ws/connections)
        handler (ws-ring/ring-handler (make-template) {:connections conns :ping-interval nil})
        listener (::rws/listener (handler (upgrade-req)))]
    (wsp/on-open listener (blocking-socket events))
    @(ws/close-all! conns nil "Done")
    (is (= [[:close ws/close-normal "Done"]] @events))))

(deftest ring-websocket-close-reason-utf8-limit-test
  (let [ctx (make-template)
        ascii-limit (apply str (repeat 123 "a"))
        emoji-fits (str (subs ascii-limit 0 119) "🙂")
        emoji-does-not-fit (subs ascii-limit 0 120)]
    (are [reason expected] (= [ws/close-going-away expected]
                              (let [conns (ws/connections)
                                    handler (ws-ring/ring-handler ctx {:connections conns :ping-interval nil})
                                    listener (::rws/listener (handler (upgrade-req)))
                                    sent (promise)]
                                (with-redefs [rws/close (fn [_ code text] (deliver sent [code text]))]
                                  (wsp/on-open listener (Object.))
                                  @(ws/close-all! conns ws/close-going-away reason))
                                (deref sent 2000 ::timeout)))
      nil ""
      "Server shutting down" "Server shutting down"
      (str ascii-limit "b") ascii-limit
      (str emoji-fits "b") emoji-fits
      (str emoji-does-not-fit "🙂b") emoji-does-not-fit)))

(deftest async-ring-callback-contract-test
  (let [handler (ws-ring/ring-handler (make-template))
        req (upgrade-req)
        callback-error (ex-info "Callback failed" {})]
    (testing "a throwing respond does not call raise"
      (let [calls (atom [])
            thrown (try
                     (handler req
                              (fn [response]
                                (swap! calls conj [:respond (rws/websocket-response? response)])
                                (throw callback-error))
                              #(swap! calls conj [:raise %]))
                     (catch Exception e e))]
        (is (= [callback-error [[:respond true]]] [thrown @calls]))))
    (testing "an upgrade error reaches raise, whose own error propagates"
      (let [calls (atom [])
            error (AssertionError. "Upgrade validation failed")
            thrown (with-redefs [rws/upgrade-request? (fn [_] (throw error))]
                     (try
                       (handler req
                                #(swap! calls conj [:respond %])
                                (fn [failure]
                                  (swap! calls conj [:raise failure])
                                  (throw callback-error)))
                       (catch Exception e e)))]
        (is (= [callback-error [[:raise error]]] [thrown @calls]))))))

(defn- ws-client-connect
  [uri headers]
  (let [inbox (LinkedBlockingQueue.)
        closed (promise)
        buf (StringBuilder.)
        listener (reify WebSocket$Listener
                   (onOpen [_ web-socket]
                     (.request web-socket 1))
                   (onText [_ web-socket data last?]
                     (.append buf data)
                     (when last?
                       (.offer inbox (ser/deserialize serde (.toString buf)))
                       (.setLength buf 0))
                     (.request web-socket 1)
                     nil)
                   (onClose [_ _ status-code reason]
                     (deliver closed [status-code reason])
                     nil)
                   (onError [_ _ err]
                     (deliver closed [:error err])))
        builder (.newWebSocketBuilder (HttpClient/newHttpClient))]
    (run! (fn [[k v]] (.header builder k v)) headers)
    (let [^WebSocket ws @(.buildAsync builder (URI/create uri) listener)]
      {:ws ws
       :send! (fn [m] @(.sendText ws (ser/serialize serde m) true))
       :recv! (fn [] (.poll inbox 3 TimeUnit/SECONDS))
       :closed closed
       :close! (fn [] @(.sendClose ws WebSocket/NORMAL_CLOSURE "done"))})))

(deftest jetty-end-to-end-modern-legacy-and-shutdown-test
  (let [out-exec (Executors/newFixedThreadPool 2)
        worker (Executors/newFixedThreadPool 2)
        ctx (make-template {:outbound-executor out-exec :executor worker :scheduling {:max-in-flight 2}})
        conns (ws/connections)
        wrap-auth (fn [h]
                    (fn
                      ([req] (h (assoc req :identity (get-in req [:headers "x-user"]))))
                      ([req respond raise] (h (assoc req :identity (get-in req [:headers "x-user"])) respond raise))))
        handler (wrap-auth (ws-ring/ring-handler ctx {:allowed-hosts ["localhost"]
                                                      :allowed-origins ["http://localhost"]
                                                      :ping-interval nil
                                                      :connections conns}))]
    (try
      (test-in/with-jetty [{:keys [port]} handler]
        (let [url (str "ws://localhost:" port "/mcp")]
          (testing "modern tools/call with auth metadata, progress, and subscriptions/listen over real Jetty WebSocket"
            (let [{:keys [send! recv! close!]} (ws-client-connect url {"Origin" "http://localhost" "X-User" "alice"})]
              (send! {:jsonrpc "2.0" :id 1 :method "tools/call"
                      :params {:name "greet" :arguments {:name "world"}
                               :_meta (modern-meta {:progressToken "pt-1"})}})
              (let [m1 (recv!)
                    m2 (recv!)]
                (send! {:jsonrpc "2.0" :id "sub-1" :method "subscriptions/listen"
                        :params {:_meta (modern-meta)
                                 :notifications {:resourceSubscriptions ["file:///live"]}}})
                (let [ack (recv!)]
                  (server/notify-resource-changed ctx "file:///live")
                  (let [upd (recv!)]
                    (send! {:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId "sub-1"}})
                    (close!)
                    (is (= {:progress-method "notifications/progress"
                            :tool-text "hello world (alice)"
                            :ack-method "notifications/subscriptions/acknowledged"
                            :upd-method "notifications/resources/updated"
                            :upd-uri "file:///live"
                            :upd-sub-id "sub-1"}
                           {:progress-method (:method m1)
                            :tool-text (get-in m2 [:result :content 0 :text])
                            :ack-method (:method ack)
                            :upd-method (:method upd)
                            :upd-uri (get-in upd [:params :uri])
                            :upd-sub-id (era/meta-get (get-in upd [:params :_meta]) era/meta-subscription-id)})))))))

          (testing "legacy initialize + server-to-client roots/list + server close-all!"
            (let [{:keys [send! recv! closed]} (ws-client-connect url {"Origin" "http://localhost"})]
              (send! {:jsonrpc "2.0" :id 1 :method "initialize"
                      :params {:protocolVersion era/latest-legacy-version
                               :capabilities {:roots {}}
                               :clientInfo {:name "ws-legacy" :version "1"}}})
              (let [init-resp (recv!)]
                (send! {:jsonrpc "2.0" :method "notifications/initialized"})
                (send! {:jsonrpc "2.0" :id 2 :method "tools/call"
                        :params {:name "greet" :arguments {:name "bob"}}})
                (let [roots-req (recv!)]
                  (send! {:jsonrpc "2.0" :id (:id roots-req)
                          :result {:roots [{:uri "file:///a"} {:uri "file:///b"}]}})
                  (let [tool-resp (recv!)]
                    @(ws/close-all! conns)
                    (is (= {:init-ver era/latest-legacy-version
                            :roots-method "roots/list"
                            :tool-text "legacy:bob:2"
                            :close-code ws/close-going-away}
                           {:init-ver (get-in init-resp [:result :protocolVersion])
                            :roots-method (:method roots-req)
                            :tool-text (get-in tool-resp [:result :content 0 :text])
                            :close-code (first (deref closed 2000 [::timeout]))})))))))))
      (finally
        (.shutdownNow worker)
        (.shutdownNow out-exec)))))
