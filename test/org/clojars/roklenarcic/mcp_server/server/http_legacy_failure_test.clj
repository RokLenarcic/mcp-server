(ns org.clojars.roklenarcic.mcp-server.server.http-legacy-failure-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy :as exchange]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [org.clojars.roklenarcic.mcp-server.util :as util]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture ExecutionException Executor TimeUnit TimeoutException)))

(def serde (json/serde {}))

(def internal-error
  {:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}})

(defn failing-serde [fail-errors?]
  (reify ser/Serializer
    (serialize [_ value]
      (if (and (:error value) (not fail-errors?))
        (ser/serialize serde value)
        (throw (ex-info "Cannot serialize response" {}))))
    (deserialize [_ text] (ser/deserialize serde text))))

(defn request [method]
  {:request-method :post
   :headers {"content-type" "application/json" "accept" "application/json, text/event-stream"}
   :body (ByteArrayInputStream.
          (.getBytes (ser/serialize serde {:jsonrpc "2.0" :id 7 :method method :params {}}) "UTF-8"))})

(defn- init-handler
  ([sessions] (init-handler sessions {}))
  ([sessions opts]
   (http/ring-handler (atom {:serde serde :dispatch {"initialize" [(constantly {:ok true}) :request]}})
                      (assoc opts :legacy-sessions sessions))))

(defn- close-tracking-os [closes]
  (proxy [ByteArrayOutputStream] [] (close [] (swap! closes inc))))

(defn- set-get-os! [{:keys [send-mutex] :as ss} os]
  (locking send-mutex (sse/set-os! ss os)))

(defn- test-session [initialized?]
  (let [ss (legacy/create-session (server/create-server {:server-info (server/server-info "Test" "1")
                                                         :serde serde}))]
    (swap! (:session ss) assoc ::mcp/initialized? false)
    (when initialized? (runtime/initialized! (:session ss)))
    ss))

(defn- ready-session [] (test-session true))

(deftest async-post-routing-test
  (doseq [get? [true false]]
    (testing (if get? "POST takes priority over GET" "POST takes priority over sibling POSTs")
      (let [tasks (atom [])
            executor (reify Executor (execute [_ task] (swap! tasks conj task)))
            finish (CompletableFuture.)
            serialized-tags (atom {})
            serializer (reify ser/Serializer
                         (serialize [_ value]
                           (when (contains? value :result)
                             (swap! serialized-tags assoc (:id value) test-in/*request-tag*))
                           (ser/serialize serde value))
                         (deserialize [_ text] (ser/deserialize serde text)))
            tool (server/tool "work" (server/obj-schema nil {} [])
                              (fn [request _]
                                (-> (util/papply finish (fn [_] test-in/*request-tag*))
                                    (.thenApply (fn [tag]
                                                  (c/report-progress request {:progress 1})
                                                  ((c/notification-sender request) "notifications/custom" {:tag tag})
                                                  tag)))))
            server (server/create-server {:server-info (server/server-info "Test" "1")
                                          :serde serializer :tools [tool]
                                          :dispatch (server/add-async-to-dispatch (server/make-dispatch) executor)})
            sessions (legacy/memory-sessions-store)
            ss (legacy/add-session sessions (legacy/create-session server))
            req {:headers {"mcp-session-id" (::mcp/id @(:session ss))}}
            get-os (ByteArrayOutputStream.)
            post! (fn [id]
                    (let [msg {:item-type :request :id id :method "tools/call"
                               :params {:name "work" :_meta {:progressToken id}}}
                          resp (binding [test-in/*request-tag* id]
                                 (legacy/route-post req msg sessions server false))
                          os (ByteArrayOutputStream.)]
                      (ring/write-body-to-stream (:body resp) nil os)
                      os))
            events #(test-in/parse-sse-body (str %) {:key-fn keyword})
            expected (fn [id]
                       [{:jsonrpc "2.0" :method "notifications/progress" :params {:progressToken id :progress 1}}
                        {:jsonrpc "2.0" :method "notifications/custom" :params {:tag id}}
                        {:jsonrpc "2.0" :id id :result {:content [{:type "text" :text id}] :isError false}}])]
        (runtime/initialize! (:session ss) {})
        (runtime/initialized! (:session ss))
        (when get? (set-get-os! ss get-os))
        (let [a (post! "a") b (post! "b")]
          ;; Complete both plain callbacks outside the dispatch bindings.
          (binding [test-in/*request-tag* "worker"]
            (run! #(.run ^Runnable %) (reverse @tasks))
            (.complete finish nil)
            (is (= [[] (expected "a") (expected "b") "worker" {"a" "a" "b" "b"}]
                   [(events get-os) (events a) (events b)
                    test-in/*request-tag* @serialized-tags]))))))))

(deftest direct-store-deletion-detaches-session-test
  (let [store (legacy/memory-sessions-store)
        {:keys [session] :as ss} (legacy/add-session store (ready-session))
        server (runtime/server session)
        before (count (:sessions server))
        removed (legacy/delete-session store (::mcp/id @session))]
    (is (= [1 true 0 nil]
           [before (identical? ss removed) (count (:sessions server)) (::mcp/send-to-client @session)]))))

(defn- fut-error [^CompletableFuture fut]
  (try (.get fut 1 TimeUnit/SECONDS)
       (catch ExecutionException e
         (let [cause (.getCause e)]
           {:message (ex-message cause) :type (:type (ex-data cause))}))))

(defn- start-pending-post!
  ([os] (start-pending-post! os nil))
  ([os before-post]
   (let [sessions (legacy/memory-sessions-store)
         context {:serde serde}
         pending (CompletableFuture.)
         dispatched (promise)
         cancelled (promise)
         ss (legacy/create-session
             (atom (assoc context :dispatch
                          {"ping" [(fn [_ req-meta _]
                                     (.thenAccept (rpc/cancelled-future req-meta) #(deliver cancelled %))
                                     (deliver dispatched true)
                                     pending)
                                   :request]})))
         session @(:session ss)
         session-req {:headers {"mcp-session-id" (::mcp/id session)}}]
     (legacy/add-session sessions ss)
     (when before-post (before-post ss))
     (let [resp (legacy/route-post session-req {:item-type :request :method "ping" :id 1} sessions (atom context) true)]
       {:sessions sessions :context context :ss ss :session session :session-req session-req
        :pending pending :dispatched dispatched :cancelled cancelled
        :writing (future (ring/write-body-to-stream (:body resp) nil os) :done)}))))

(defn- with-gated-sweep [f]
  (let [orig-evict @#'legacy/evict-expired-entries!
        mono (atom 0)
        scan-started (promise)
        release-scan (promise)
        cleanups (atom 0)]
    (with-redefs [sse/mono-ns (fn ^long [] @mono)
                  legacy/evict-expired-entries! (fn [storage ^long now-ns idle-ns init-ns]
                                                  (swap! cleanups inc)
                                                  (deliver scan-started true)
                                                  (deref release-scan 2000 nil)
                                                  (orig-evict storage now-ns idle-ns init-ns))]
      (let [sessions (legacy/memory-sessions-store {:max-sessions 4 :idle-timeout 1 :cleanup-interval-ms 1000})]
        (try
          (f {:sessions sessions
              :set-ms! #(reset! mono (.toNanos TimeUnit/MILLISECONDS %))
              :scan-started scan-started :release-scan release-scan :cleanups cleanups
              :present #(into #{} (keep (fn [[k ss]]
                                          (when (legacy/get-session sessions (::mcp/id @(:session ss))) k)))
                              %)})
          (finally (deliver release-scan true)))))))

(deftest legacy-get-accepts-a-missing-body-test
  (let [sessions (legacy/memory-sessions-store)
        handler (init-handler sessions)
        session-id (get-in (handler (request "initialize")) [:headers "Mcp-Session-Id"])
        {:keys [status headers]} (handler {:request-method :get
                                           :headers {"mcp-session-id" session-id
                                                     "accept" "text/event-stream"}})]
    (is (= {:status 200 :headers {"Content-Type" "text/event-stream" "X-Accel-Buffering" "no"}}
           {:status status
            :headers (select-keys headers ["Content-Type" "X-Accel-Buffering" "Transfer-Encoding"])}))))

(deftest legacy-session-keeps-only-relevant-http-settings-test
  (let [sessions (legacy/memory-sessions-store)
        handler (init-handler sessions
                              {:sse-retention 3 :prefer-sse? true :max-request-body-bytes 1024
                               :sse-keep-alive 5 :sse-buffer-size 8
                               :sse-executor (reify Executor (execute [_ task] (.run ^Runnable task)))})
        response (handler (request "initialize"))
        session (:session (legacy/get-session sessions (get-in response [:headers "Mcp-Session-Id"])))]
    (is (= {:status 200 :settings {::mcp/sse-retention-ms 3000}}
           {:status (:status response)
            :settings (some-> session deref
                              (select-keys [::mcp/sse-retention-ms ::mcp/prefer-sse? ::mcp/max-request-body-bytes
                                            ::mcp/sse-keep-alive ::mcp/sse-buffer-size ::mcp/sse-executor]))}))))

(deftest initialization-publication-test
  (doseq [async? [false true]
          outcome [:success :handler-error :serialization :fallback-failure]]
    (testing (str {:async async? :outcome outcome})
      (let [sessions (legacy/memory-sessions-store)
            during-serialization (atom [])
            delegate (case outcome :serialization (failing-serde false) :fallback-failure (failing-serde true) serde)
            serializer (reify ser/Serializer
                         (serialize [_ value]
                           (swap! during-serialization conj (count (legacy/all-sessions sessions)))
                           (ser/serialize delegate value))
                         (deserialize [_ text] (ser/deserialize serde text)))
            result (CompletableFuture.)
            handler (http/ring-handler (atom {:serde serializer :dispatch {"initialize" [(fn [& _] result) :request]}})
                                       {:legacy-sessions sessions})
            response (promise)
            run (future
                  (try
                    (if async?
                      (handler (request "initialize") #(deliver response %) #(deliver response %))
                      (deliver response (handler (request "initialize"))))
                    (catch Throwable e (deliver response e))))]
        (.complete result (if (= outcome :handler-error) (c/invalid-params "Rejected") {:ok true}))
        (let [resp (deref response 2000 ::timeout)]
          (is (= {:serialization-store-counts (if (#{:serialization :fallback-failure} outcome) [0 0] [0])
                  :stored (if (= :success outcome) 1 0)
                  :session-header? (= :success outcome)
                  :transport-error? (= outcome :fallback-failure)
                  :body (case outcome
                          :success {:jsonrpc "2.0" :id 7 :result {:ok true}}
                          :serialization internal-error
                          :handler-error {:jsonrpc "2.0" :id 7 :error {:code -32602 :message "Rejected"}}
                          :fallback-failure nil)}
                 {:serialization-store-counts @during-serialization
                  :stored (count (legacy/all-sessions sessions))
                  :session-header? (some? (get-in resp [:headers "Mcp-Session-Id"]))
                  :transport-error? (instance? Throwable resp)
                  :body (when (map? resp) (ser/deserialize serde (:body resp)))})))
        (deref run 2000 ::timeout)))))

(deftest post-sse-client-timeout-test
  (doseq [cached? [false true]]
    (let [{:keys [session] :as ss} (ready-session)
          _ (swap! session assoc ::mcp/client-capabilities {:roots {:listChanged cached?}})
          get-os (ByteArrayOutputStream.)
          _ (set-get-os! ss get-os)
          body (#'legacy/post-sse-resp ss (fn [meta]
                                            (exchange/list-roots (exchange/create-req-session session meta nil)))
                                       serde false 7)
          os (ByteArrayOutputStream.)
          expire (atom nil)]
      (with-redefs [l.rpc/schedule-timeout! (fn [_ timeout expire!]
                                              (when timeout (reset! expire [timeout expire!])))]
        (ring/write-body-to-stream body nil os))
      (let [[timeout expire!] @expire]
        (expire! (TimeoutException.))
        (let [[req & replies] (test-in/parse-sse-body (str os) {:key-fn keyword})]
          (is (= [30 "roots/list"
                  [{:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId (:id req)}}
                   internal-error]
                  false 0 ""]
                 [timeout (:method req) replies (l.rpc/has-pending-requests? session)
                  (count (::mcp/q @session)) (str get-os)])))))))

(deftest post-sse-cancel-before-dispatch-test
  (doseq [sync? [false true]
          timing [:before-attachment :during-flush]]
    (testing (str {:sync sync? :cancel timing})
      (let [sessions (legacy/memory-sessions-store)
            {:keys [session cancel-tracker] :as ss} (legacy/add-session sessions (ready-session))
            server (runtime/server session)
            calls (atom 0)
            _ (server/add-tool server (server/tool "run" (server/obj-schema nil {} [])
                                                   (fn [_ _] (swap! calls inc) "ok")))
            req {:headers {"mcp-session-id" (::mcp/id @session)}}
            post! #(legacy/route-post req % sessions server sync?)
            resp (post! {:item-type :request :method "tools/call" :id 7 :params {:name "run"}})
            tracked (get (cancel/in-flight cancel-tracker) 7)
            cancellation (delay (post! {:item-type :notification :method "notifications/cancelled"
                                        :params {:requestId 7 :reason "stop"}}))
            closes (atom 0)
            os (proxy [ByteArrayOutputStream] []
                 (flush [] (when (= timing :during-flush) @cancellation))
                 (close [] (swap! closes inc)))]
        (when (= timing :before-attachment) @cancellation)
        (ring/write-body-to-stream (:body resp) nil os)
        (is (= {:statuses [200 202] :reason "stop" :calls 0 :bytes 0 :closes 1 :streams {} :in-flight {}}
               {:statuses [(:status resp) (when (realized? cancellation) (:status @cancellation))]
                :reason (some-> ^CompletableFuture tracked (.getNow nil))
                :calls @calls :bytes (.size os) :closes @closes
                :streams @(:post-streams ss) :in-flight (cancel/in-flight cancel-tracker)}))))))

(deftest post-sse-completion-test
  (doseq [sync? [false true]
          delayed? [false true]
          outcome [:success :inline :inline-nil :nil :failed-future :throw :serialization :fallback-failure :write :initial-flush]]
    (testing (str {:sync sync? :delayed delayed? :outcome outcome})
      (let [ss (legacy/create-session (atom {}))
            closed (promise)
            close-count (atom 0)
            dispatched (promise)
            result (CompletableFuture.)
            response {:jsonrpc "2.0" :id 7 :result {:ok true}}
            os (proxy [ByteArrayOutputStream] []
                 (write [bytes]
                   (if (= outcome :write)
                     (throw (IOException. "Disconnected"))
                     (proxy-super write bytes)))
                 (flush [] (when (= outcome :initial-flush) (throw (IOException. "Disconnected"))))
                 (close [] (swap! close-count inc) (deliver closed true)))
            finish-result (fn []
                            (if (= outcome :failed-future)
                              (.completeExceptionally result (ex-info "Dispatch failed" {}))
                              (.complete result (when-not (= outcome :nil) response))))
            body (#'legacy/post-sse-resp
                  ss (fn [_]
                       (deliver dispatched true)
                       (case outcome :throw (throw (ex-info "Dispatch failed" {})) :inline response :inline-nil nil result))
                  (case outcome :serialization (failing-serde false) :fallback-failure (failing-serde true) serde)
                  sync? 7)]
        (when-not delayed? (finish-result))
        (let [writing (future (ring/write-body-to-stream body nil os) nil)]
          (when (and delayed? (not (#{:throw :inline :inline-nil :initial-flush} outcome)))
            (is (= {:dispatched true :closed? false :registered? true}
                   {:dispatched (deref dispatched 2000 ::timeout)
                    :closed? (realized? closed) :registered? (contains? @(:post-streams ss) os)}))
            (finish-result))
          (is (= {:closed true :finished nil :close-count 1 :streams {} :in-flight {}
                  :events (cond
                            (#{:failed-future :throw :serialization} outcome) [internal-error]
                            (#{:success :inline} outcome) [response]
                            :else [])}
                 {:closed (deref closed 2000 ::timeout) :finished (deref writing 2000 ::timeout)
                  :close-count @close-count :streams @(:post-streams ss)
                  :in-flight (cancel/in-flight (:cancel-tracker ss))
                  :events (test-in/parse-sse-body (.toString os "UTF-8") {:key-fn keyword})})))))))

(deftest route-delete-cleanup-test
  (let [sessions (legacy/memory-sessions-store)
        [ss1 ss2] [(ready-session) (ready-session)]
        closed-os (atom 0)
        _ (set-get-os! ss1 (close-tracking-os closed-os))
        _ (run! #(legacy/add-session sessions %) [ss1 ss2])
        pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil 30)
        pending2 (l.rpc/send-request (:session ss2) "roots/list" nil nil 30)
        sid1 (::mcp/id @(:session ss1))]
    (try
      (let [resp (legacy/route-delete {:headers {"mcp-session-id" sid1}} sessions {:serde serde})
            ;; Removed sessions no longer receive shared definition changes.
            sender-cleared? (not (contains? @(:session ss1) ::mcp/send-to-client))
            sent-after (atom [])]
        (swap! (:session ss1) assoc ::mcp/send-to-client #(swap! sent-after conj %))
        (server/add-tool (runtime/server (:session ss1)) (server/tool "late" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
        (is (= {:status 200 :os nil :os-closed? true :sender-cleared? true :sent-after []
                :pending1-error {:message "Session deleted" :type :session-closed} :pending2-done? false}
               {:status (:status resp) :os @(:os ss1) :os-closed? (pos? @closed-os)
                :sender-cleared? sender-cleared? :sent-after @sent-after
                :pending1-error (fut-error pending1) :pending2-done? (.isDone ^CompletableFuture pending2)})))
      (finally (.cancel ^CompletableFuture pending2 false)))))

(deftest session-delete-rejects-late-ring-bodies-test
  (let [context {:serde serde}
        called? (atom false)
        sessions (legacy/memory-sessions-store)
        ss (legacy/create-session (atom (assoc context :dispatch {"ping" [(fn [& _] (reset! called? true) {}) :request]})))
        session @(:session ss)
        session-req {:headers {"mcp-session-id" (::mcp/id session) "accept" "text/event-stream"}}
        parsed {:jsonrpc "2.0" :item-type :request :method "ping" :id 1}
        closed (atom 0)]
    (legacy/add-session sessions ss)
    (let [post (legacy/route-post session-req parsed sessions (atom context) false)
          tracked (get (cancel/in-flight (:cancel-tracker ss)) 1)
          get (legacy/route-get session-req sessions context false)
          delete (legacy/route-delete session-req sessions context)
          ^ByteArrayOutputStream post-os (close-tracking-os closed)
          ^ByteArrayOutputStream get-os (close-tracking-os closed)]
      (is (= ["Session deleted" {}]
             [(some-> ^CompletableFuture tracked (.getNow nil)) (cancel/in-flight (:cancel-tracker ss))]))
      (ring/write-body-to-stream (:body post) nil post-os)
      (ring/write-body-to-stream (:body get) nil get-os)
      ((::mcp/send-to-client session) "late notification")
      (is (= {:statuses [200 200 200 404 404] :closed 2 :dispatched? false :post-bytes 0 :get-bytes 0
              :get-stream nil :post-streams {} :queued 0 :in-flight {}}
             {:statuses (mapv :status [post get delete
                                       (legacy/route-post session-req parsed sessions (atom context) false)
                                       (legacy/route-get session-req sessions context false)])
              :closed @closed :dispatched? @called? :post-bytes (.size post-os) :get-bytes (.size get-os)
              :get-stream @(:os ss) :post-streams @(:post-streams ss)
              :queued (count (::mcp/q session)) :in-flight (cancel/in-flight (:cancel-tracker ss))})))))

(deftest session-delete-does-not-wait-for-send-mutex-test
  (let [sessions (legacy/memory-sessions-store)
        context {:serde serde}
        ss (legacy/create-session (atom context))
        session @(:session ss)
        release-write (promise)
        writing (promise)
        closed (promise)
        get-os (proxy [ByteArrayOutputStream] []
                 (write [_] (deliver writing true) @release-write)
                 (close [] (deliver closed true)))]
    (legacy/add-session sessions ss)
    (set-get-os! ss get-os)
    (let [sending (future ((::mcp/send-to-client session) "blocked event"))]
      (try
        (let [writing? (deref writing 2000 ::timeout)
              deleting (future (legacy/route-delete {:headers {"mcp-session-id" (::mcp/id session)}} sessions context))]
          (is (= {:writing? true :status 200 :closed? true :blocked? true :get-stream nil}
                 {:writing? writing? :status (:status (deref deleting 2000 nil))
                  :closed? (realized? closed) :blocked? (not (realized? sending)) :get-stream @(:os ss)})))
        (finally
          (deliver release-write true)
          (deref sending 2000 ::timeout))))))

(deftest session-delete-releases-sync-ring-post-wait-test
  (let [close-count (atom 0)
        ^ByteArrayOutputStream os (close-tracking-os close-count)
        {:keys [sessions context ss session-req pending dispatched cancelled writing]} (start-pending-post! os)
        snapshot (try
                   (let [dispatched? (deref dispatched 2000 ::timeout)]
                     {:dispatched? dispatched?
                      :del-status (:status (legacy/route-delete session-req sessions context))
                      :cancelled (deref cancelled 2000 ::timeout) :writing (deref writing 2000 ::timeout)
                      :still-pending? (not (.isDone ^CompletableFuture pending))
                      :streams @(:post-streams ss) :in-flight (cancel/in-flight (:cancel-tracker ss))})
                   (finally (.complete ^CompletableFuture pending {:late true})))]
    (is (= {:dispatched? true :del-status 200 :cancelled "Session deleted" :writing :done
            :still-pending? true :streams {} :in-flight {} :bytes 0 :closes 1}
           (assoc snapshot :bytes (.size os) :closes @close-count)))))

(deftest failed-post-stream-cancels-only-its-own-request-test
  (let [sibling (CompletableFuture.)
        sibling-cancelled (promise)
        close-count (atom 0)
        write-count (atom 0)
        os (proxy [ByteArrayOutputStream] []
             (write [_] (when (= 1 (swap! write-count inc)) (throw (IOException. "Broken pipe"))))
             (close [] (swap! close-count inc)))
        {:keys [ss session pending dispatched cancelled writing]}
        (start-pending-post! os #(cancel/track-dispatch (:cancel-tracker %) 1
                                                        (fn [^CompletableFuture fut]
                                                          (.thenAccept fut (fn [r] (deliver sibling-cancelled r)))
                                                          sibling)))
        snapshot (try
                   (let [dispatched? (deref dispatched 2000 ::timeout)]
                     ((::mcp/send-to-client session) "notification")
                     {:dispatched? dispatched? :cancelled (deref cancelled 2000 ::timeout)
                      :writing (deref writing 2000 ::timeout)
                      :still-pending? (not (.isDone ^CompletableFuture pending))
                      :sibling-cancelled? (realized? sibling-cancelled)
                      :in-flight (vec (keys (cancel/in-flight (:cancel-tracker ss))))
                      :streams @(:post-streams ss) :queued (mapv peek (::mcp/q session))})
                   (finally
                     (.complete ^CompletableFuture pending {:late true})
                     (.complete sibling {:done true})))]
    (is (= {:dispatched? true :cancelled "POST-SSE stream write failed" :writing :done
            :still-pending? true :sibling-cancelled? false :in-flight [1]
            :streams {} :queued ["notification"] :writes 1 :closes 1}
           (assoc snapshot :writes @write-count :closes @close-count)))))

(deftest session-idle-timeout-after-long-post-test
  (let [now-ms (atom 0)]
    (with-redefs [sse/mono-ns (fn ^long [] (.toNanos TimeUnit/MILLISECONDS @now-ms))]
      (testing "a long request can be followed immediately by a ping without intervening store activity"
        (let [sessions (legacy/memory-sessions-store {:idle-timeout 60})
              {:keys [session]} (legacy/add-session sessions (ready-session))
              server (runtime/server session)
              req {:headers {"mcp-session-id" (::mcp/id @session)}}
              finish (CompletableFuture.)
              _ (server/add-tool server (server/tool "work" (server/obj-schema nil {} []) (fn [_ _] finish)))
              post! (fn [msg]
                      (let [{:keys [status body]} (legacy/route-post req msg sessions server false)
                            os (ByteArrayOutputStream.)]
                        (when (= 200 status) (ring/write-body-to-stream body nil os))
                        [status os]))
              [status work] (post! {:item-type :request :id 1 :method "tools/call" :params {:name "work"}})]
          (reset! now-ms 61000)
          (.complete finish "done")
          (let [[ping-status ping] (post! {:item-type :request :id 2 :method "ping"})
                events #(test-in/parse-sse-body (str %) {:key-fn keyword})]
            (is (= [200 [{:jsonrpc "2.0" :id 1 :result {:content [{:type "text" :text "done"}] :isError false}}]
                    200 [{:jsonrpc "2.0" :id 2 :result {}}]]
                   [status (events work) ping-status (events ping)])))))
      (testing "the full idle interval starts when the last overlapping POST ends"
        (let [sessions (legacy/memory-sessions-store {:idle-timeout 60})
              ss (legacy/add-session sessions (ready-session))
              a (ByteArrayOutputStream.)
              b (ByteArrayOutputStream.)]
          (sse/register-post-stream ss a)
          (sse/register-post-stream ss b)
          (swap! now-ms + 61000)
          (sse/deregister-post-stream ss a)
          (swap! now-ms + 61000)
          (sse/deregister-post-stream ss b)
          (swap! now-ms + 59999)
          (let [early (legacy/cleanup-sessions! sessions)]
            (swap! now-ms inc)
            (is (= [0 1] [early (legacy/cleanup-sessions! sessions)]))))))))

(deftest memory-sessions-store-capacity-and-expiry-test
  (testing "capacity limit returns HTTP 503 with -32000 on initialize and keeps store bounded"
    (let [sessions (legacy/memory-sessions-store {:max-sessions 1 :idle-timeout nil})
          handler (init-handler sessions)
          r1 (handler (request "initialize"))
          r2 (handler (request "initialize"))
          sid1 (get-in r1 [:headers "Mcp-Session-Id"])]
      (is (= {:r1-status 200 :r1-has-sid? true :r2-status 503 :r2-has-sid? false
              :r2-body {:jsonrpc "2.0" :id 7 :error {:code -32000 :message "Session capacity reached" :data {:limit 1}}}
              :stored 1 :replace-ok? true}
             {:r1-status (:status r1) :r1-has-sid? (some? sid1)
              :r2-status (:status r2) :r2-has-sid? (some? (get-in r2 [:headers "Mcp-Session-Id"]))
              :r2-body (ser/deserialize serde (:body r2)) :stored (count (legacy/all-sessions sessions))
              ;; Replacing an existing session ID succeeds even at capacity.
              :replace-ok? (some? (legacy/add-session sessions (legacy/get-session sessions sid1)))}))))

  (testing "automatic sweeps respect the interval at capacity; only active POST-SSE prevents expiry"
    (let [now-ms (atom 0)]
      (with-redefs [sse/mono-ns (fn ^long [] (.toNanos TimeUnit/MILLISECONDS @now-ms))]
        (let [sessions (legacy/memory-sessions-store {:max-sessions 1 :idle-timeout 1 :cleanup-interval-ms 1500})
              handler (init-handler sessions)
              sid1 (get-in (handler (request "initialize")) [:headers "Mcp-Session-Id"])
              pending1 (l.rpc/send-request (:session (legacy/get-session sessions sid1)) "roots/list" nil nil 30)
              _ (reset! now-ms 1000)
              before-sweep (:status (handler (request "initialize")))
              _ (reset! now-ms 1499)
              just-before-sweep (:status (handler (request "initialize")))
              _ (reset! now-ms 1500)
              r2 (handler (request "initialize"))
              sid2 (get-in r2 [:headers "Mcp-Session-Id"])
              ss2 (legacy/get-session sessions sid2)
              post-os (ByteArrayOutputStream.)
              get-closed (atom 0)]
          ;; An active POST-SSE stream keeps ss2 alive past idle-timeout.
          (sse/register-post-stream ss2 post-os)
          (swap! now-ms + 1001)
          (let [still-live-during-post? (some? (legacy/get-session sessions sid2))
                evicted-during-post (legacy/cleanup-sessions! sessions)]
            ;; After the POST ends, a passive GET-SSE stream does not prevent expiry.
            (sse/deregister-post-stream ss2 post-os)
            (set-get-os! ss2 (close-tracking-os get-closed))
            (swap! now-ms + 1001)
            (let [evicted-with-passive-get (legacy/cleanup-sessions! sessions)]
              (is (= {:before-sweeps [503 503] :r2-status 200 :sid1-gone? true
                      :pending1-expired? {:message "Session expired" :type :session-closed}
                      :still-live-during-post? true :evicted-during-post 0
                      :evicted-with-passive-get 1 :get-closed? true :remaining 0}
                     {:before-sweeps [before-sweep just-before-sweep] :r2-status (:status r2)
                      :sid1-gone? (nil? (legacy/get-session sessions sid1))
                      :pending1-expired? (fut-error pending1)
                      :still-live-during-post? still-live-during-post? :evicted-during-post evicted-during-post
                      :evicted-with-passive-get evicted-with-passive-get
                      :get-closed? (pos? @get-closed) :remaining (count (legacy/all-sessions sessions))}))))))))

  (testing "only half-initialized sessions have the additional :init-timeout idle limit"
    (let [now-ms (atom 0)]
      (with-redefs [sse/mono-ns (fn ^long [] (.toNanos TimeUnit/MILLISECONDS @now-ms))]
        (let [sessions (legacy/memory-sessions-store {:idle-timeout 60 :init-timeout 2})
              ss-ready (ready-session)]
          (run! #(legacy/add-session sessions %) [(test-session false) ss-ready])
          (reset! now-ms 1999)
          (let [early (legacy/cleanup-sessions! sessions)]
            (reset! now-ms 2000)
            (is (= [0 1 [ss-ready]]
                   [early (legacy/cleanup-sessions! sessions) (legacy/all-sessions sessions)])))))))

  (testing "invalid memory-sessions-store options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (legacy/memory-sessions-store opts))
      {:max-sessions 0} {:max-sessions -1} {:max-sessions "10"}
      {:idle-timeout 0} {:idle-timeout -5} {:idle-timeout-ms 1000}
      {:init-timeout 0} {:init-timeout -5}
      {:cleanup-interval-ms 0} {:cleanup-interval-ms -1})
    (is (zero? (:cleanup-interval-ns (legacy/memory-sessions-store {:cleanup-interval-ms nil}))))))

(deftest teardown-continues-when-get-stream-close-throws-illegal-state-test
  (let [sessions (legacy/memory-sessions-store {:idle-timeout 1})
        [ss1 ss2] [(ready-session) (ready-session)]
        os2-closed (atom 0)
        cancelled1 (promise)]
    (set-get-os! ss1 (proxy [ByteArrayOutputStream] []
                       (close [] (throw (IllegalStateException. "AsyncContext already completed")))))
    (set-get-os! ss2 (close-tracking-os os2-closed))
    (run! #(legacy/add-session sessions %) [ss1 ss2])
    (cancel/track-dispatch (:cancel-tracker ss1) 1
                           (fn [^CompletableFuture fut]
                             (.thenAccept fut #(deliver cancelled1 %))
                             (CompletableFuture.)))
    (let [pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil 30)
          pending2 (l.rpc/send-request (:session ss2) "roots/list" nil nil 30)]
      (let [evicted (with-redefs [sse/mono-ns (fn ^long [] (+ (System/nanoTime) 1000000000))]
                      (legacy/cleanup-sessions! sessions))]
        (is (= {:evicted 2 :os1 nil :os2 nil :os2-closed? true
                :cancelled1 "Session expired" :pending1-err :session-closed :pending2-err :session-closed}
               {:evicted evicted :os1 @(:os ss1) :os2 @(:os ss2)
                :os2-closed? (pos? @os2-closed) :cancelled1 (deref cancelled1 1000 ::timeout)
                :pending1-err (:type (fut-error pending1)) :pending2-err (:type (fut-error pending2))}))))))

(deftest memory-sessions-store-concurrent-sweep-test
  (testing "add-session below capacity does not block on an in-flight sweep while at capacity awaits it"
    (with-gated-sweep
      (fn [{:keys [sessions set-ms! scan-started release-scan cleanups present]}]
        (let [[e1 e2 live a b c] (repeatedly 6 ready-session)
              pending1 (l.rpc/send-request (:session e1) "roots/list" nil nil 30)]
          (legacy/add-session sessions e1)
          (legacy/add-session sessions e2)
          (set-ms! 980)
          (legacy/add-session sessions live)
          (set-ms! 1000)
          (let [writer-a (future (legacy/add-session sessions a))
                scan-started? (deref scan-started 2000 ::timeout)
                writer-b (future (legacy/add-session sessions b))
                b-res (deref writer-b 1000 ::blocked)
                b-visible-during-scan? (some? (legacy/get-session sessions (::mcp/id @(:session b))))
                writer-c-thread (promise)
                writer-c (future (deliver writer-c-thread (Thread/currentThread))
                                 (legacy/add-session sessions c))
                ^Thread t (deref writer-c-thread 2000 nil)
                start (System/nanoTime)
                timeout-ns (.toNanos TimeUnit/MILLISECONDS 2000)]
            (while (and t (not= Thread$State/WAITING (.getState t))
                        (< (unchecked-subtract (System/nanoTime) start) timeout-ns))
              (Thread/yield))
            (let [c-waited? (= Thread$State/WAITING (.getState t))]
              (deliver release-scan true)
              (is (= {:scan-started? true :b-completed-during-scan? true :b-visible-during-scan? true
                      :c-waited? true :a-ok? true :c-ok? true :cleanups 1
                      :e1-torn-down? :session-closed :present #{:live :a :b :c}}
                     {:scan-started? scan-started? :b-completed-during-scan? (identical? b b-res)
                      :b-visible-during-scan? b-visible-during-scan? :c-waited? c-waited?
                      :a-ok? (identical? a (deref writer-a 2000 ::timeout))
                      :c-ok? (identical? c (deref writer-c 2000 ::timeout))
                      :cleanups @cleanups :e1-torn-down? (:type (fut-error pending1))
                      :present (present {:e1 e1 :e2 e2 :live live :a a :b b :c c})}))))))))

  (testing "cleanup-sessions! runs outside insert-lock so concurrent add-session below capacity proceeds"
    (with-gated-sweep
      (fn [{:keys [sessions set-ms! scan-started release-scan cleanups present]}]
        (let [[e1 live b c] (repeatedly 4 ready-session)]
          (legacy/add-session sessions e1)
          (set-ms! 980)
          (legacy/add-session sessions live)
          (set-ms! 1000)
          (let [cleaner (future (legacy/cleanup-sessions! sessions))
                scan-started? (deref scan-started 2000 ::timeout)
                b-res (deref (future (legacy/add-session sessions b)) 1000 ::blocked)]
            (deliver release-scan true)
            (let [evicted-count (deref cleaner 2000 ::timeout)]
              ;; Explicit cleanup updated cleanup-state, so adding c at the same timestamp skips auto-sweep.
              (legacy/add-session sessions c)
              (is (= {:scan-started? true :b-completed-during-scan? true :evicted-count 1
                      :cleanups 1 :present #{:live :b :c}}
                     {:scan-started? scan-started? :b-completed-during-scan? (identical? b b-res)
                      :evicted-count evicted-count :cleanups @cleanups
                      :present (present {:e1 e1 :live live :b b :c c})})))))))))
