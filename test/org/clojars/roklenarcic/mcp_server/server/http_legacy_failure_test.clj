(ns org.clojars.roklenarcic.mcp-server.server.http-legacy-failure-test
  (:require [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy :as exchange]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.server.sse-fixtures :as fixture]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [org.clojars.roklenarcic.mcp-server.util :as util]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture ExecutionException Executor Executors LinkedBlockingQueue RejectedExecutionException TimeUnit TimeoutException)))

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

(defn- post-request [sid payload]
  {:request-method :post
   :headers (cond-> {"content-type" "application/json" "accept" "application/json, text/event-stream"}
              sid (assoc "mcp-session-id" sid))
   :body (ByteArrayInputStream. (.getBytes (ser/serialize serde (assoc payload :jsonrpc "2.0")) "UTF-8"))})

(defn- init-request
  ([] (post-request nil {:id 7 :method "initialize" :params {}}))
  ([id capabilities]
   (post-request nil {:id id :method "initialize"
                      :params {:protocolVersion "2025-11-25" :capabilities capabilities
                               :clientInfo {:name "c" :version "1"}}})))

(defn- initialize! [handler capabilities]
  (let [resp (handler (init-request 1 capabilities))
        sid (get-in resp [:headers "Mcp-Session-Id"])]
    (handler (post-request sid {:method "notifications/initialized"}))
    {:sid sid :init-status (:status resp)}))

(defn- init-handler
  ([sessions] (init-handler sessions {}))
  ([sessions opts]
   (http/ring-handler (atom {:serde serde :dispatch {"initialize" [(constantly {:ok true}) :request]}})
                      (assoc opts :legacy-sessions sessions))))

(defn- close-tracking-os [closes]
  (proxy [ByteArrayOutputStream] [] (close [] (swap! closes inc))))

(defn- test-session [initialized?]
  (let [ss (legacy/create-session (test-in/test-server {:serde serde}))]
    (swap! (:session ss) assoc ::mcp/initialized? false)
    (when initialized? (runtime/initialized! (:session ss)))
    ss))

(defn- ready-session [] (test-session true))

(deftest legacy-session-owner-test
  (let [store (legacy/memory-sessions-store)
        handler (http/ring-handler (test-in/test-server)
                                   {:legacy-sessions store
                                    :legacy-session-owner #(get-in % [::principal :id])})
        call (fn [id req] (handler (assoc req ::principal {:id id})))]
    (testing "a missing owner cannot initialize a session"
      (is (= [403 nil] [(:status (handler (init-request 1 {}))) (legacy/all-sessions store)])))
    (log-test/with-log
      (let [init (handler (assoc (init-request 1 {}) ::principal {:id "alice" :roles #{:admin}}))
            sid (get-in init [:headers "Mcp-Session-Id"])
            headers {"mcp-session-id" sid "accept" "text/event-stream"}
            get-req {:request-method :get :headers headers}
            delete-req {:request-method :delete :headers headers}
            initialized #(post-request sid {:method "notifications/initialized"})
            alice (legacy/for-owner store "alice")
            ss (legacy/get-session alice sid)
            last-access #(.get ^java.util.concurrent.atomic.AtomicLong (:last-access-ns ss))
            before (last-access)]
        (testing "other owners see a missing session and cannot refresh its idle timer"
          (is (= [200 404 404 404 403 before false]
                 [(:status init)
                  (:status (call "bob" (initialized)))
                  (:status (call "bob" get-req))
                  (:status (call "bob" delete-req))
                  (:status (handler delete-req))
                  (last-access) (::mcp/initialized? @(:session ss))])))
        (testing "the same owner can finish the handshake, reconnect and delete after a role change"
          (is (= [202 200 200 200 nil]
                 [(:status (call "alice" (initialized)))
                  (:status (call "alice" get-req))
                  (:status (call "alice" (assoc-in get-req [:headers "last-event-id"] "0")))
                  (:status (call "alice" delete-req))
                  (legacy/all-sessions store)])))
        (is (not-any? #(.contains ^String (:message %) sid) (log-test/the-log)))))))

(deftest legacy-owner-store-test
  (let [store (legacy/memory-sessions-store {:idle-timeout nil :init-timeout nil :max-sessions 1})
        scoped (legacy/for-owner store "alice")
        ss (legacy/add-session scoped (ready-session))
        sid (::mcp/id @(:session ss))]
    (testing "the shared store lists all sessions but an ID alone cannot open a scoped session"
      (is (= [[ss] [ss] nil nil nil]
             [(legacy/all-sessions store) (legacy/all-sessions scoped)
              (legacy/all-sessions (legacy/for-owner store "bob"))
              (legacy/get-session store sid) (legacy/delete-session store sid)])))
    (testing "owners share capacity and closing a session releases its slot"
      (let [handler (init-handler store {:legacy-session-owner ::user})]
        (is (= 503 (:status (handler (assoc (init-request) ::user "bob")))))
        (legacy/teardown-session! ss "Closed")
        (let [response (handler (assoc (init-request) ::user "bob"))]
          (is (= 200 (:status response)))
          (legacy/delete-session (legacy/for-owner store "bob") (get-in response [:headers "Mcp-Session-Id"])))))))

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
                                          :outbound-executor nil
                                          :executor executor})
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
        (when get? (fixture/attach-get! ss get-os))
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
                          {"ping" [(fn [request _]
                                     (.thenAccept (:signal request) #(deliver cancelled %))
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
                                                  (deref release-scan 10000 nil)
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
        session-id (get-in (handler (init-request)) [:headers "Mcp-Session-Id"])
        {:keys [status headers]} (handler {:request-method :get
                                           :headers {"mcp-session-id" session-id
                                                     "accept" "text/event-stream"}})]
    (is (= {:status 200 :headers {"Content-Type" "text/event-stream" "X-Accel-Buffering" "no"}}
           {:status status
            :headers (select-keys headers ["Content-Type" "X-Accel-Buffering" "Transfer-Encoding"])}))))

(deftest sse-option-defaults-test
  (let [srv (test-in/test-server)
        settings (fn [ss] [(.-buffer-size ^org.clojars.roklenarcic.mcp_server.mailbox.Mailbox (:mailbox ss))
                           (:capacity ss) (:replay-cap ss)])]
    (are [ring-opts direct-opts modern legacy-settings]
         (let [{:keys [sse-opts legacy-session-factory]} (#'http/normalize-ring-opts @srv ring-opts)]
           (= [modern legacy-settings legacy-settings]
              [(:sse-buffer-size sse-opts)
               (settings (legacy-session-factory srv))
               (settings (legacy/create-session srv direct-opts))]))
      {} {} 256 [1024 1024 1024]
      {:sse-queue-capacity 7} {:capacity 7} 256 [1024 7 7]
      {:sse-queue-capacity nil :sse-buffer-size 4}
      {:capacity nil :sse-buffer-size 4} 4 [4 nil nil]
      {:sse-replay-capacity nil :sse-buffer-size nil}
      {:replay-cap nil :sse-buffer-size nil} nil [nil 1024 nil])))

(deftest legacy-session-keeps-only-relevant-http-settings-test
  (let [sessions (legacy/memory-sessions-store)
        handler (init-handler sessions
                              {:sse-retention 3 :prefer-sse? true :max-request-body-bytes 1024
                               :sse-keep-alive 5 :sse-buffer-size 8})
        response (with-redefs [legacy/create-session
                               (fn [& _] (throw (AssertionError. "Ring already validated the session options")))]
                   (handler (init-request)))
        ss (legacy/get-session sessions (get-in response [:headers "Mcp-Session-Id"]))]
    (is (= {:status 200 :retention-ns (.toNanos TimeUnit/SECONDS 3) :atom-settings {}}
           {:status (:status response)
            :retention-ns (:retention-ns ss)
            :atom-settings (some-> (:session ss) deref
                                   (select-keys [::mcp/q ::mcp/sse-retention ::mcp/prefer-sse?
                                                 ::mcp/max-request-body-bytes ::mcp/sse-keep-alive
                                                 ::mcp/sse-buffer-size :outbound-executor]))}))))

(deftest legacy-executor-isolates-sessions-during-fanout-test
  (doseq [stream [:get :post]]
    (testing (name stream)
      (let [executor (Executors/newFixedThreadPool 2)
            sessions (legacy/memory-sessions-store)
            srv (test-in/test-server {:serde serde :outbound-executor executor})
            handler (http/ring-handler srv {:legacy-sessions sessions})
            open! #(legacy/get-session sessions (:sid (initialize! handler {})))
            slow (open!)
            healthy (open!)
            entered (promise)
            release (promise)
            received (promise)
            pending (CompletableFuture.)
            slow-os (proxy [ByteArrayOutputStream] []
                      (write [_] (deliver entered true) (deref release 5000 nil)))
            healthy-os (proxy [ByteArrayOutputStream] []
                         (write [bs]
                           (proxy-super write bs)
                           (when (re-find #"prompts" (str this))
                             (deliver received (str this)))))]
        (try
          (ring/write-body-to-stream (sse/get-resp healthy false nil) nil healthy-os)
          (ring/write-body-to-stream (if (= stream :get)
                                       (sse/get-resp slow false nil)
                                       (sse/reserve-post! slow (constantly pending) serde false {:id 7}))
                                     nil slow-os)
          (let [notify (future
                         (server/notify-list-changed srv :tools)
                         (deref entered 2000 nil)
                         (server/notify-list-changed srv :prompts)
                         :done)]
            (is (= [true :done ["notifications/tools/list_changed" "notifications/prompts/list_changed"]]
                   [(deref entered 2000 :timeout) (deref notify 2000 :blocked)
                    (mapv :method (test-in/parse-sse-body (deref received 2000 "") {:key-fn keyword}))])))
          (finally
            (deliver release true)
            (.complete pending nil)
            (run! #(legacy/teardown-session! % "done") [slow healthy])
            (.shutdown executor)
            (.awaitTermination executor 2 TimeUnit/SECONDS)))))))

(deftest legacy-session-overflow-fails-pending-rpcs-and-removes-session-test
  (let [task (promise)
        executor (reify Executor (execute [_ t] (deliver task t)))
        sessions (legacy/memory-sessions-store)
        srv (test-in/test-server {:serde serde :outbound-executor executor})
        handler (http/ring-handler srv {:legacy-sessions sessions :sse-buffer-size 2})
        sid (:sid (initialize! handler {}))
        ss (legacy/get-session sessions sid)
        pending (CompletableFuture.)
        metadata (atom [])
        closes (atom 0)
        outputs [(close-tracking-os closes) (close-tracking-os closes)]]
    (doseq [[id os] (map-indexed vector outputs)]
      (ring/write-body-to-stream
       (sse/reserve-post! ss (fn [m] (swap! metadata conj m) pending) serde false {:id id}) nil os))
    (let [[a b] (map ::mcp/send-to-client @metadata)
          signals (mapv :signal @metadata)]
      (a "one")
      (b "two")
      (is (not (sse/closed? ss)))
      ;; The RPC that trips the limit must also be failed, even without a timeout.
      (let [rpc (l.rpc/send-request (:session ss) a "roots/list" nil nil)]
        (is (= [true 0 false [false false]]
               [(sse/closed? ss) @closes (.isDone ^CompletableFuture rpc)
                (mapv #(.isDone ^CompletableFuture %) signals)]))
        (.run ^Runnable (deref task 2000 nil))
        (is (= {:cancelled ["Session SSE buffer overflow" "Session SSE buffer overflow"]
                :in-flight {} :posts #{} :closes 2 :pending? false :rpc-failed? true
                :stored nil :registered nil}
               {:cancelled (mapv #(.getNow ^CompletableFuture % nil) signals)
                :in-flight (cancel/in-flight (:cancel-tracker ss)) :posts (fixture/post-outputs ss)
                :closes @closes :pending? (l.rpc/has-pending-requests? (:session ss))
                :rpc-failed? (.isCompletedExceptionally ^CompletableFuture rpc)
                :stored (legacy/get-session sessions sid) :registered (runtime/session-by-id srv sid)})))
      (.complete pending nil)
      (is (= [2 ["" ""]] [@closes (mapv str outputs)])))))

(deftest legacy-retired-streams-close-even-if-mailbox-discards-their-work-test
  (let [task (promise)
        executor (reify Executor (execute [_ t] (deliver task t)))
        ss (legacy/create-session (test-in/test-server {:outbound-executor executor}) {:sse-buffer-size 2})
        pending (CompletableFuture.)
        closes (atom 0)
        attach! #(ring/write-body-to-stream % nil (close-tracking-os closes))]
    (attach! (sse/reserve-post! ss (constantly pending) serde false {:id 1}))
    (attach! (sse/get-resp ss false nil))
    (cancel/cancel-id! (:cancel-tracker ss) 1)
    ;; Replacing the first GET overflows the mailbox and discards both
    ;; its queued attachment and the cancelled POST's queued close.
    (attach! (sse/get-resp ss false nil))
    (is (= [true 0] [(sse/closed? ss) @closes]))
    (.run ^Runnable (deref task 2000 nil))
    (.complete pending nil)
    (is (= [3 nil #{}] [@closes (fixture/get-os ss) (fixture/post-outputs ss)]))))

(deftest cancelled-post-drops-queued-progress-and-leaves-reused-output-alone-test
  (let [tasks (LinkedBlockingQueue.)
        executor (reify Executor (execute [_ t] (.add tasks t)))
        ss (legacy/create-session (test-in/test-server {:outbound-executor executor}))
        pending (CompletableFuture.)
        os (ByteArrayOutputStream.)
        get-os (ByteArrayOutputStream.)
        dispatch (fn [m] ((::mcp/send-to-client m) "progress") pending)]
    (ring/write-body-to-stream (sse/get-resp ss false nil) nil get-os)
    (ring/write-body-to-stream (sse/reserve-post! ss dispatch serde false {:id 1}) nil os)
    ((fixture/session-sender ss) "session")
    (cancel/cancel-id! (:cancel-tracker ss) 1)
    (.run ^Runnable (.remove tasks))
    (let [{:keys [finish!]} (fixture/start-post! ss os)]
      (.complete pending nil)
      (finish! "new response"))
    (.run ^Runnable (.remove tasks))
    (is (= ["id: 1\ndata: session\n\n" "data: new response\n\n"] [(str get-os) (str os)]))))

(deftest legacy-writer-rejection-closes-session-and-releases-sync-get-and-post-test
  (let [attached (promise)
        pending (CompletableFuture.)
        executor (reify Executor (execute [_ _] (throw (RejectedExecutionException.))))
        sessions (legacy/memory-sessions-store)
        ss (legacy/add-session sessions (legacy/create-session (test-in/test-server {:outbound-executor executor})))
        closes (atom 0)
        write! (fn [body]
                 (future
                   (ring/write-body-to-stream body nil (close-tracking-os closes))
                   :done))
        dispatch (fn [_] (deliver attached true) pending)
        post-result (write! (sse/reserve-post! ss dispatch serde true {:id 1}))]
    ;; Rejection of the GET drain must also release the already attached POST.
    (try
      (is (deref attached 2000 false))
      (let [get-result (write! (sse/get-resp ss true nil))]
        (is (= [:done :done true 2 nil #{} nil]
               [(deref get-result 2000 ::timeout) (deref post-result 2000 ::timeout)
                (sse/closed? ss) @closes (fixture/get-os ss) (fixture/post-outputs ss)
                (legacy/get-session sessions (::mcp/id @(:session ss)))])))
      (finally (.complete pending nil)))))

(deftest initialization-publication-test
  (doseq [async? [false true]
          outcome [:success :handler-error :serialization :stack-overflow :fallback-failure]]
    (testing (str {:async async? :outcome outcome})
      (let [sessions (legacy/memory-sessions-store)
            during-serialization (atom [])
            delegate (case outcome :serialization (failing-serde false) :fallback-failure (failing-serde true) serde)
            serializer (reify ser/Serializer
                         (serialize [_ value]
                           (swap! during-serialization conj (count (legacy/all-sessions sessions)))
                           (when (and (= outcome :stack-overflow) (:result value))
                             (throw (StackOverflowError.)))
                           (ser/serialize delegate value))
                         (deserialize [_ text] (ser/deserialize serde text)))
            result (CompletableFuture.)
            handler (http/ring-handler (atom {:serde serializer :dispatch {"initialize" [(fn [& _] result) :request]}})
                                       {:legacy-sessions sessions})
            response (promise)
            run (future
                  (try
                    (if async?
                      (handler (init-request) #(deliver response %) #(deliver response %))
                      (deliver response (handler (init-request))))
                    (catch Throwable e (deliver response e))))]
        (.complete result (if (= outcome :handler-error) (c/invalid-params "Rejected") {:ok true}))
        (let [resp (deref response 2000 ::timeout)]
          (is (= {:serialization-store-counts (if (#{:serialization :stack-overflow :fallback-failure} outcome) [0 0] [0])
                  :stored (if (= :success outcome) 1 0)
                  :session-header? (= :success outcome)
                  :transport-error? (= outcome :fallback-failure)
                  :body (case outcome
                          :success {:jsonrpc "2.0" :id 7 :result {:ok true}}
                          (:serialization :stack-overflow) internal-error
                          :handler-error {:jsonrpc "2.0" :id 7 :error {:code -32602 :message "Rejected"}}
                          :fallback-failure nil)}
                 {:serialization-store-counts @during-serialization
                  :stored (count (legacy/all-sessions sessions))
                  :session-header? (some? (get-in resp [:headers "Mcp-Session-Id"]))
                  :transport-error? (instance? Throwable resp)
                  :body (when (map? resp) (ser/deserialize serde (:body resp)))})))
        (deref run 2000 ::timeout)))))

(deftest post-sse-client-request-cleanup-test
  (doseq [cached? [false true]
          mode [:timeout :cancel-true :cancel-false :client-error]]
    (testing (str {:cached? cached? :mode mode})
      (let [sessions (legacy/memory-sessions-store)
            roots-fut (atom nil)
            srv (server/create-server
                 {:server-info (server/server-info "Test" "1")
                  :executor nil :outbound-executor nil
                  :serde serde
                  :tools [(server/tool "roots" (server/obj-schema nil {} [])
                                       (fn [ex _]
                                         (let [f (exchange/list-roots ex {:timeout (when (= mode :timeout) 30)
                                                                          :progress-callback identity})]
                                           (reset! roots-fut f)
                                           f)))]})
            handler (http/ring-handler srv {:legacy-sessions sessions})
            {:keys [sid]} (initialize! handler {:roots {:listChanged cached?}})
            get-os (ByteArrayOutputStream.)
            get-resp (promise)
            _ (handler {:request-method :get
                        :headers {"mcp-session-id" sid "accept" "text/event-stream"}}
                       #(deliver get-resp %) #(deliver get-resp %))
            _ (ring/write-body-to-stream (:body (deref get-resp 2000 nil)) nil get-os)
            post-os (ByteArrayOutputStream.)
            post-resp (promise)
            expire (atom nil)
            ss (legacy/get-session sessions sid)
            session (:session ss)]
        (with-redefs [l.rpc/schedule-timeout! (fn [_ _ timeout expire!]
                                                (when timeout (reset! expire [timeout expire!])))]
          (handler (post-request sid {:id 7 :method "tools/call" :params {:name "roots" :arguments {}}})
                   #(deliver post-resp %) #(deliver post-resp %))
          (ring/write-body-to-stream (:body (deref post-resp 2000 nil)) nil post-os))
        (case mode
          :timeout ((second @expire) (TimeoutException.))
          :cancel-true (.cancel ^CompletableFuture @roots-fut true)
          :cancel-false (.cancel ^CompletableFuture @roots-fut false)
          :client-error (let [req (first (test-in/parse-sse-body (str post-os) {:key-fn keyword}))]
                          (l.rpc/handle-client-response (request/create session)
                                                        {:id (:id req) :error {:code -32603 :message "Cannot list roots"}})))
        (let [[req & replies] (test-in/parse-sse-body (str post-os) {:key-fn keyword})
              expected-replies (if (#{:timeout :cancel-true} mode)
                                 [{:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId (:id req)}}
                                  internal-error]
                                 [internal-error])]
          (is (= [(when (= mode :timeout) 30) "roots/list" expected-replies false 0 0 ""]
                 [(first @expire) (:method req) replies (l.rpc/has-pending-requests? session)
                  (count (::mcp/client-progress @session)) (count (:q ss)) (str get-os)])))))))

(deftest sync-post-sse-handler-error-waits-for-close-test
  (let [drain (promise)
        executor (reify Executor (execute [_ task] (deliver drain task)))
        ss (legacy/create-session (test-in/test-server {:outbound-executor executor}))
        failure (AssertionError. "Handler invariant")
        closes (atom 0)
        os (close-tracking-os closes)
        body (sse/reserve-post! ss (fn [_] (throw failure)) serde true {:id 7})
        writing (future
                  (try (ring/write-body-to-stream body nil os)
                       (catch AssertionError e [(identical? failure e) @closes])))]
    ;; Hold the writer's queued close until Ring would otherwise regain ownership.
    (let [task (deref drain 2000 nil)
          during (deref writing 100 :waiting)]
      (when task (.run ^Runnable task))
      (is (= [:waiting [true 1] 1]
             [during (deref writing 2000 :timeout) @closes])))))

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
            signal (cancel/cancelled-future (get (cancel/in-flight cancel-tracker) 7))
            cancellation (delay (post! {:item-type :notification :method "notifications/cancelled"
                                        :params {:requestId 7 :reason "stop"}}))
            closes (atom 0)
            os (proxy [ByteArrayOutputStream] []
                 (flush [] (when (= timing :during-flush) @cancellation))
                 (close [] (swap! closes inc)))]
        (when (= timing :before-attachment) @cancellation)
        (ring/write-body-to-stream (:body resp) nil os)
        (is (= {:statuses [200 202] :reason "stop" :calls 0 :bytes 0 :closes 1 :streams #{} :in-flight {}}
               {:statuses [(:status resp) (when (realized? cancellation) (:status @cancellation))]
                :reason (some-> ^CompletableFuture signal (.getNow nil))
                :calls @calls :bytes (.size os) :closes @closes
                :streams (fixture/post-outputs ss) :in-flight (cancel/in-flight cancel-tracker)}))))))

(deftest duplicate-post-id-before-attachment-test
  (doseq [sync? [false true]]
    (let [sessions (legacy/memory-sessions-store)
          {:keys [session cancel-tracker] :as ss} (legacy/add-session sessions (ready-session))
          req {:headers {"mcp-session-id" (::mcp/id @session)}}
          post! #(legacy/route-post req {:item-type :request :method "ping" :id 7}
                                    sessions (runtime/server session) sync?)
          original (post!)
          tracked (get (cancel/in-flight cancel-tracker) 7)
          signal (cancel/cancelled-future tracked)
          duplicate (post!)]
      (is (= {:statuses [200 400]
              :type "application/json"
              :body {:jsonrpc "2.0" :id 7 :error {:code -32600 :message "Request ID already in use"}}
              :tracked {7 tracked} :cancelled? true :reason "stop" :streams #{}}
             {:statuses [(:status original) (:status duplicate)]
              :type (get-in duplicate [:headers "Content-Type"])
              :body (ser/deserialize serde (:body duplicate))
              :tracked (cancel/in-flight cancel-tracker)
              :cancelled? (cancel/cancel-id! cancel-tracker 7 "stop")
              :reason (.getNow ^CompletableFuture signal ::pending)
              :streams (fixture/post-outputs ss)})))))

(deftest post-sse-attachment-deadline-test
  (let [ss (ready-session)
        tracker (:cancel-tracker ss)
        pending (CompletableFuture.)
        calls (atom [])
        reserve (fn [deadline tag]
                  (with-redefs [background/schedule-until! (fn [_ _ _ task] (reset! deadline task))]
                    (sse/reserve-post! ss (fn [_] (swap! calls conj tag) pending) serde false {:id 7})))
        early (atom nil)
        late (atom nil)
        abandoned (reserve early :abandoned)
        expired (cancel/cancelled-future (get (cancel/in-flight tracker) 7))
        _ (@early)
        active (reserve late :active)
        running (get (cancel/in-flight tracker) 7)
        closes (atom 0)]
    (ring/write-body-to-stream active nil (close-tracking-os closes))
    (@early)
    (@late)
    (ring/write-body-to-stream abandoned nil (close-tracking-os closes))
    (is (= [[:active] "POST-SSE attachment timed out" {7 running} 1]
           [@calls (.getNow ^CompletableFuture expired nil) (cancel/in-flight tracker) @closes]))
    (.complete pending nil)
    (is (= [{} 2] [(cancel/in-flight tracker) @closes]))))

(deftest post-sse-completion-test
  (doseq [sync? [false true]
          delayed? [false true]
          outcome [:success :inline :inline-nil :nil :failed-future :throw :throw-io :serialization :fallback-failure :write :initial-flush]]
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
            body (sse/reserve-post!
                  ss (fn [_]
                       (deliver dispatched true)
                       (case outcome
                         :throw (throw (IllegalStateException. "Dispatch failed"))
                         :throw-io (throw (IOException. "Dispatch failed"))
                         :inline response
                         :inline-nil nil
                         result))
                  (case outcome :serialization (failing-serde false) :fallback-failure (failing-serde true) serde)
                  sync? {:id 7})]
        (when-not delayed? (finish-result))
        (let [writing (future (ring/write-body-to-stream body nil os) nil)]
          (when (and delayed? (not (#{:throw :throw-io :inline :inline-nil :initial-flush} outcome)))
            (is (= {:dispatched true :closed? false :registered? true}
                   {:dispatched (deref dispatched 2000 ::timeout)
                    :closed? (realized? closed) :registered? (contains? (fixture/post-outputs ss) os)}))
            (finish-result))
          (is (= {:closed true :finished nil :close-count 1 :streams #{} :in-flight {}
                  :events (cond
                            (#{:failed-future :throw :throw-io :serialization} outcome) [internal-error]
                            (#{:success :inline} outcome) [response]
                            :else [])}
                 {:closed (deref closed 2000 ::timeout) :finished (deref writing 2000 ::timeout)
                  :close-count @close-count :streams (fixture/post-outputs ss)
                  :in-flight (cancel/in-flight (:cancel-tracker ss))
                  :events (test-in/parse-sse-body (.toString os "UTF-8") {:key-fn keyword})})))))))

(deftest sync-post-sse-interrupted-test
  (let [ss (legacy/create-session (atom {}))
        pending (CompletableFuture.)
        dispatched (promise)
        finished (promise)
        closes (atom 0)
        ^ByteArrayOutputStream os (close-tracking-os closes)
        body (sse/reserve-post! ss
                                (fn [request]
                                  (deliver dispatched (:signal request))
                                  pending)
                                serde true {:id 7})
        worker (Thread. (fn []
                          (ring/write-body-to-stream body nil os)
                          (deliver finished (.isInterrupted (Thread/currentThread)))))]
    (.start worker)
    (try
      (let [^CompletableFuture cancelled (deref dispatched 2000 nil)]
        (.interrupt worker)
        (is (= {:interrupted? true
                :reason "POST-SSE stream interrupted"
                :in-flight {}
                :streams #{}
                :closes 1
                :bytes 0}
               {:interrupted? (deref finished 2000 ::timeout)
                :reason (some-> cancelled (.getNow nil))
                :in-flight (cancel/in-flight (:cancel-tracker ss))
                :streams (fixture/post-outputs ss)
                :closes @closes
                :bytes (.size os)}))
        (.complete pending {:jsonrpc "2.0" :id 7 :result {:ok true}})
        (is (= [1 0] [@closes (.size os)])))
      (finally
        (.complete pending nil)
        (.join worker 2000)))))

(deftest direct-routes-check-version-before-session-test
  (let [sessions (legacy/memory-sessions-store)
        {:keys [session] :as ss} (legacy/add-session sessions (ready-session))
        server (runtime/server session)
        sid (::mcp/id @session)
        routes (fn [id version]
                 (let [req {:headers {"mcp-session-id" id "mcp-protocol-version" version "accept" "text/event-stream"}}]
                   (mapv :status [(legacy/route-get req sessions @server false)
                                  (legacy/route-post req {:item-type :request :method "ping" :id 3} sessions server false)
                                  (legacy/route-delete req sessions @server)])))]
    (server/configure! server {:supported-versions ["2025-11-25"]})
    (are [id version] (= [400 400 400] (routes id version))
      "missing" "bogus"
      "missing" "2025-06-18"
      sid "2025-06-18")
    (is (= [ss {}] [(legacy/get-session sessions sid) (cancel/in-flight (:cancel-tracker ss))]))))

(deftest get-ignores-unused-body-close-failure-test
  (let [sessions (legacy/memory-sessions-store)
        {:keys [session]} (legacy/add-session sessions (ready-session))
        closed (atom false)
        req {:headers {"mcp-session-id" (::mcp/id @session) "accept" "text/event-stream"}
             :body (reify java.io.Closeable
                     (close [_] (reset! closed true) (throw (IOException. "close failed"))))}
        resp (legacy/route-get req sessions {:serde serde} true)]
    (is (= [true 200 "text/event-stream"] [@closed (:status resp) (get-in resp [:headers "Content-Type"])]))))

(deftest route-delete-cleanup-test
  (let [sessions (legacy/memory-sessions-store)
        [ss1 ss2] [(ready-session) (ready-session)]
        closed-os (atom 0)
        _ (fixture/attach-get! ss1 (close-tracking-os closed-os))
        _ (run! #(legacy/add-session sessions %) [ss1 ss2])
        pending1 (l.rpc/send-request (:session ss1) "roots/list" nil 30)
        pending2 (l.rpc/send-request (:session ss2) "roots/list" nil 30)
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
               {:status (:status resp) :os (fixture/get-os ss1) :os-closed? (pos? @closed-os)
                :sender-cleared? sender-cleared? :sent-after @sent-after
                :pending1-error (fut-error pending1) :pending2-done? (.isDone ^CompletableFuture pending2)})))
      (finally (.cancel ^CompletableFuture pending2 false)))))

(deftest route-delete-unavailable-session-test
  (testing "DELETE expires idle and uninitialized sessions before a sweep"
    (doseq [initialized? [true false]]
      (let [now (atom 0)]
        (with-redefs [sse/mono-ns (fn ^long [] @now)]
          (let [sessions (legacy/memory-sessions-store (if initialized? {:idle-timeout 1} {:init-timeout 1}))
                {:keys [session] :as ss} (legacy/add-session sessions (test-session initialized?))
                req {:headers {"mcp-session-id" (::mcp/id @session)}}
                pending (l.rpc/send-request session "roots/list" nil nil)]
            (reset! now 1000000000)
            (is (= [404 {:message "Session expired" :type :session-closed} 0]
                   [(:status (legacy/route-delete req sessions {:serde serde}))
                    (fut-error pending) (legacy/cleanup-sessions! sessions)])))))))
  (testing "DELETE sees a closed mailbox even while writer cleanup is queued"
    (let [task (promise)
          server (test-in/test-server {:outbound-executor (reify Executor (execute [_ r] (deliver task r)))})
          sessions (legacy/memory-sessions-store)
          ss (legacy/add-session sessions (legacy/create-session server))
          req {:headers {"mcp-session-id" (::mcp/id @(:session ss))}}]
      (legacy/teardown-session! ss "Disconnected")
      (try
        (is (= 404 (:status (legacy/route-delete req sessions {:serde serde}))))
        (finally (.run ^Runnable (deref task 2000 nil)))))))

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
          signal (cancel/cancelled-future (get (cancel/in-flight (:cancel-tracker ss)) 1))
          get (legacy/route-get session-req sessions context false)
          delete (legacy/route-delete session-req sessions context)
          ^ByteArrayOutputStream post-os (close-tracking-os closed)
          ^ByteArrayOutputStream get-os (close-tracking-os closed)]
      (is (= ["Session deleted" {}]
             [(some-> ^CompletableFuture signal (.getNow nil)) (cancel/in-flight (:cancel-tracker ss))]))
      (ring/write-body-to-stream (:body post) nil post-os)
      (ring/write-body-to-stream (:body get) nil get-os)
      ((::mcp/send-to-client session) "late notification")
      (is (= {:statuses [200 200 200 404 404] :closed 2 :dispatched? false :post-bytes 0 :get-bytes 0
              :get-stream nil :post-streams #{} :queued 0 :in-flight {}}
             {:statuses (mapv :status [post get delete
                                       (legacy/route-post session-req parsed sessions (atom context) false)
                                       (legacy/route-get session-req sessions context false)])
              :closed @closed :dispatched? @called? :post-bytes (.size post-os) :get-bytes (.size get-os)
              :get-stream (fixture/get-os ss) :post-streams (fixture/post-outputs ss)
              :queued (count (:q ss)) :in-flight (cancel/in-flight (:cancel-tracker ss))})))))

(deftest legacy-post-skips-queued-handler-before-cancellation-test
  (doseq [action [:delete-session :detach-post]]
    (testing (name action)
      (let [work (promise)
            drain (promise)
            events (atom [])
            srv (test-in/test-server
                 {:executor (reify Executor (execute [_ task] (deliver work task)))
                  :outbound-executor (reify Executor (execute [_ task] (deliver drain task)))
                  :tools [(server/tool "work" (server/obj-schema nil {} [])
                                       (fn [_ _] (swap! events conj :started) "ok"))]})
            sessions (legacy/memory-sessions-store)
            {:keys [session] :as ss} (legacy/add-session sessions (legacy/create-session srv))
            sid (::mcp/id @session)
            request {:headers {"mcp-session-id" sid}}
            parsed {:item-type :request :id 1 :method "tools/call" :params {:name "work" :arguments {}}}
            run-handler! #(.run ^Runnable (deref work 1000 nil))
            os (proxy [ByteArrayOutputStream] []
                 (write [_] (throw (IOException. "Disconnected")))
                 (close []
                   (swap! events conj :closed)
                   ;; Write failure detaches just this POST before closing it and cancelling.
                   (when (= action :detach-post) (run-handler!))))]
        (runtime/initialize! session {})
        (runtime/initialized! session)
        (ring/write-body-to-stream (:body (legacy/route-post request parsed sessions srv false)) nil os)
        (case action
          :delete-session (do (legacy/delete-session sessions sid) (run-handler!))
          :detach-post ((fixture/session-sender ss) "trigger write failure"))
        (.run ^Runnable (deref drain 1000 nil))
        (is (= [[:closed] (= action :delete-session) {}]
               [@events (sse/closed? ss) (cancel/in-flight (:cancel-tracker ss))]))))))

(deftest cancellation-and-delete-stop-admission-and-close-after-io-test
  (doseq [action [:delete-get :delete-post :cancel-post]
          stall [:write :flush]]
    (testing (str action " during " stall)
      (let [sessions (legacy/memory-sessions-store)
            ss (legacy/add-session sessions (ready-session))
            sid (::mcp/id @(:session ss))
            pending (CompletableFuture.)
            entered (promise)
            release (promise)
            trace (atom [])
            pause! #(when (= stall %)
                      (deliver entered true)
                      (deref release 5000 nil))
            os (proxy [ByteArrayOutputStream] []
                 (write [_] (swap! trace conj :write) (pause! :write))
                 (flush [] (when (seq @trace)
                             (swap! trace conj :flush)
                             (pause! :flush)))
                 (close [] (swap! trace conj :close)))
            body (if (= :delete-get action)
                   (sse/get-resp ss false nil)
                   (sse/reserve-post! ss (constantly pending) serde false {:id 42}))
            _ (ring/write-body-to-stream body nil os)
            send! (fixture/session-sender ss)
            writer (future (send! "blocked") :done)]
        (try
          (is (= true (deref entered 2000 :timeout)))
          (let [stop (future
                       (if (= :cancel-post action)
                         (do (send! "queued")
                             (cancel/cancel-id! (:cancel-tracker ss) 42 "stop"))
                         (= 200 (:status (legacy/route-delete {:headers {"mcp-session-id" sid}}
                                                              sessions {:serde serde})))))]
            (is (= [true (not= action :cancel-post) (= action :delete-post) false false]
                   [(deref stop 2000 :timeout) (sse/closed? ss)
                    (contains? (cancel/in-flight (:cancel-tracker ss)) 42)
                    (realized? writer) (contains? (set @trace) :close)])))
          (finally
            (deliver release true)
            (deref writer 2000 nil)
            (.complete pending nil)))
        (is (= [[:write :flush :close] (if (= action :cancel-post) ["queued"] []) nil #{} {}]
               [@trace (mapv peek (:q ss)) (fixture/get-os ss) (fixture/post-outputs ss)
                (cancel/in-flight (:cancel-tracker ss))]))))))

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
                      :streams (fixture/post-outputs ss) :in-flight (cancel/in-flight (:cancel-tracker ss))})
                   (finally (.complete ^CompletableFuture pending {:late true})))]
    (is (= {:dispatched? true :del-status 200 :cancelled "Session deleted" :writing :done
            :still-pending? true :streams #{} :in-flight {} :bytes 0 :closes 1}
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
        (start-pending-post! os (fn [ss]
                                  (let [lifecycle (cancel/track! (:cancel-tracker ss) 2)]
                                    (.thenAccept (cancel/cancelled-future lifecycle) #(deliver sibling-cancelled %))
                                    (cancel/run-cancellable lifecycle (constantly sibling)))))
        snapshot (try
                   (let [dispatched? (deref dispatched 2000 ::timeout)]
                     ((::mcp/send-to-client session) "notification")
                     {:dispatched? dispatched? :cancelled (deref cancelled 2000 ::timeout)
                      :writing (deref writing 2000 ::timeout)
                      :still-pending? (not (.isDone ^CompletableFuture pending))
                      :sibling-cancelled? (realized? sibling-cancelled)
                      :in-flight (vec (keys (cancel/in-flight (:cancel-tracker ss))))
                      :streams (fixture/post-outputs ss) :queued (mapv peek (:q ss))})
                   (finally
                     (.complete ^CompletableFuture pending {:late true})
                     (.complete sibling {:done true})))]
    (is (= {:dispatched? true :cancelled "POST-SSE stream write failed" :writing :done
            :still-pending? true :sibling-cancelled? false :in-flight [2]
            :streams #{} :queued ["notification"] :writes 1 :closes 1}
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
              a (fixture/start-post! ss (ByteArrayOutputStream.))
              b (fixture/start-post! ss (ByteArrayOutputStream.))]
          (swap! now-ms + 61000)
          ((:finish! a) nil)
          (swap! now-ms + 61000)
          ((:finish! b) nil)
          (swap! now-ms + 59999)
          (let [early (legacy/cleanup-sessions! sessions)]
            (swap! now-ms inc)
            (is (= [0 1] [early (legacy/cleanup-sessions! sessions)]))))))))

(deftest memory-sessions-store-capacity-and-expiry-test
  (testing "capacity limit returns HTTP 503 with -32000 on initialize and keeps store bounded"
    (let [sessions (legacy/memory-sessions-store {:max-sessions 1 :idle-timeout nil})
          handler (init-handler sessions)
          r1 (handler (init-request))
          r2 (handler (init-request))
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
              sid1 (get-in (handler (init-request)) [:headers "Mcp-Session-Id"])
              pending1 (l.rpc/send-request (:session (legacy/get-session sessions sid1)) "roots/list" nil 30)
              _ (reset! now-ms 1000)
              before-sweep (:status (handler (init-request)))
              _ (reset! now-ms 1499)
              just-before-sweep (:status (handler (init-request)))
              _ (reset! now-ms 1500)
              r2 (handler (init-request))
              sid2 (get-in r2 [:headers "Mcp-Session-Id"])
              ss2 (legacy/get-session sessions sid2)
              post (fixture/start-post! ss2 (ByteArrayOutputStream.))
              get-closed (atom 0)]
          ;; An active POST-SSE stream keeps ss2 alive past idle-timeout.
          (swap! now-ms + 1001)
          (let [still-live-during-post? (some? (legacy/get-session sessions sid2))
                evicted-during-post (legacy/cleanup-sessions! sessions)]
            ;; After the POST ends, a passive GET-SSE stream does not prevent expiry.
            ((:finish! post) nil)
            (fixture/attach-get! ss2 (close-tracking-os get-closed))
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

  (testing "invalid memory-sessions-store options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (legacy/memory-sessions-store opts))
      {:max-sessions 0} {:max-sessions -1} {:max-sessions "10"}
      {:idle-timeout 0} {:idle-timeout -5} {:idle-timeout-ms 1000}
      {:init-timeout 0} {:init-timeout -5}
      {:cleanup-interval-ms 0} {:cleanup-interval-ms -1})
    (is (zero? (:cleanup-interval-ns (legacy/memory-sessions-store {:cleanup-interval-ms nil}))))))

(deftest session-init-timeout-test
  (let [now-ms (atom 0)]
    (with-redefs [sse/mono-ns (fn ^long [] (.toNanos TimeUnit/MILLISECONDS @now-ms))]
      (testing "lookups cannot extend the deadline; only a timely acknowledgement ends it"
        (let [sessions (legacy/memory-sessions-store {:idle-timeout 60 :init-timeout 2})
              server (server/create-server {:server-info (server/server-info "Test" "1") :serde serde})
              handler (http/ring-handler server {:legacy-sessions sessions})
              start! #(get-in (handler (init-request 1 {})) [:headers "Mcp-Session-Id"])
              ack! #(:status (handler (post-request % {:method "notifications/initialized"})))
              early (start!)
              late (start!)
              lookups (mapv (fn [ms]
                              (reset! now-ms ms)
                              (some? (legacy/get-session sessions late)))
                            [600 1200 1999])
              accepted (ack! early)]
          (reset! now-ms 2000)
          (is (= [[true true true] 202 404 true]
                 [lookups accepted (ack! late) (some? (legacy/get-session sessions early))]))))
      (testing "a session registered before initialize also expires at the handshake deadline"
        (let [sessions (legacy/memory-sessions-store {:idle-timeout nil :init-timeout 1})
              ss (legacy/add-session sessions (legacy/create-session (test-in/test-server)))
              sid (::mcp/id @(:session ss))]
          (swap! now-ms + 1000)
          (is (= [nil true] [(legacy/get-session sessions sid) (sse/closed? ss)]))))
      (testing "a sweep frees capacity at the deadline even with an active POST and no idle limit"
        (let [sessions (legacy/memory-sessions-store {:max-sessions 1 :idle-timeout nil :init-timeout 1})
              ss (legacy/add-session sessions (test-session false))
              closes (atom 0)
              post (fixture/start-post! ss (close-tracking-os closes))
              _ (swap! now-ms + 999)
              before (legacy/cleanup-sessions! sessions)
              _ (swap! now-ms inc)
              expired (legacy/cleanup-sessions! sessions)
              status (:status ((init-handler sessions) (init-request)))]
          (is (= [0 1 1 200] [before expired @closes status]))
          ((:finish! post) nil))))))

(deftest teardown-continues-when-get-stream-close-throws-illegal-state-test
  (let [sessions (legacy/memory-sessions-store {:idle-timeout 1})
        [ss1 ss2] [(ready-session) (ready-session)]
        os2-closed (atom 0)
        lifecycle (cancel/track! (:cancel-tracker ss1) 1)
        cancelled1 (cancel/cancelled-future lifecycle)]
    (fixture/attach-get! ss1 (proxy [ByteArrayOutputStream] []
                               (close [] (throw (IllegalStateException. "AsyncContext already completed")))))
    (fixture/attach-get! ss2 (close-tracking-os os2-closed))
    (run! #(legacy/add-session sessions %) [ss1 ss2])
    (cancel/run-cancellable lifecycle #(CompletableFuture.))
    (let [pending1 (l.rpc/send-request (:session ss1) "roots/list" nil 30)
          pending2 (l.rpc/send-request (:session ss2) "roots/list" nil 30)
          evicted (with-redefs [sse/mono-ns (fn ^long [] (+ (System/nanoTime) 1000000000))]
                    (legacy/cleanup-sessions! sessions))]
      (is (= {:evicted 2 :os1 nil :os2 nil :os2-closed? true
              :cancelled1 "Session expired" :pending1-err :session-closed :pending2-err :session-closed}
             {:evicted evicted :os1 (fixture/get-os ss1) :os2 (fixture/get-os ss2)
              :os2-closed? (pos? @os2-closed) :cancelled1 (deref cancelled1 1000 ::timeout)
              :pending1-err (:type (fut-error pending1)) :pending2-err (:type (fut-error pending2))})))))

(deftest memory-sessions-store-concurrent-sweep-test
  (testing "add-session below capacity does not block on an in-flight sweep while at capacity awaits it"
    (with-gated-sweep
      (fn [{:keys [sessions set-ms! scan-started release-scan cleanups present]}]
        (let [[e1 e2 live a b c] (repeatedly 6 ready-session)
              pending1 (l.rpc/send-request (:session e1) "roots/list" nil 30)]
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
                {writer-c :future c-waited? :waiting?}
                (test-in/await-waiting-writer! #(legacy/add-session sessions c))]
            (deliver release-scan true)
            ;; Join both writers before taking the session snapshot.
            (let [a-res (deref writer-a 2000 ::timeout)
                  c-res (deref writer-c 2000 ::timeout)]
              (is (= {:scan-started? true :b-completed-during-scan? true :b-visible-during-scan? true
                      :c-waited? true :a-ok? true :c-ok? true :cleanups 1
                      :e1-torn-down? :session-closed :present #{:live :a :b :c}}
                     {:scan-started? scan-started? :b-completed-during-scan? (identical? b b-res)
                      :b-visible-during-scan? b-visible-during-scan? :c-waited? c-waited?
                      :a-ok? (identical? a a-res) :c-ok? (identical? c c-res)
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

(deftest displaced-session-teardown-and-store-error-cleanup-test
  (testing "overwriting an existing session ID tears down the displaced session without disturbing the replacement"
    (doseq [max-sessions [nil 2]]
      (let [store (legacy/memory-sessions-store {:max-sessions max-sessions})
            old (legacy/add-session store (ready-session))
            old-closes (atom 0)
            _ (fixture/attach-get! old (close-tracking-os old-closes))
            old-pending (l.rpc/send-request (:session old) "roots/list" nil nil)
            sid (::mcp/id @(:session old))
            replacement (legacy/create-session (runtime/server (:session old)))
            _ (swap! (:session replacement) assoc ::mcp/id sid)
            _ (runtime/initialized! (:session replacement))
            rep-pending (l.rpc/send-request (:session replacement) "roots/list" nil nil)]
        (try
          (legacy/add-session store replacement)
          (is (= {:visible? true :old-closed? true :old-os-closed? true
                  :old-err {:message "Session replaced" :type :session-closed}
                  :rep-closed? false :rep-pending-done? false}
                 {:visible? (identical? replacement (legacy/get-session store sid))
                  :old-closed? (sse/closed? old)
                  :old-os-closed? (pos? @old-closes)
                  :old-err (fut-error old-pending)
                  :rep-closed? (sse/closed? replacement)
                  :rep-pending-done? (.isDone ^CompletableFuture rep-pending)}))
          (finally
            (.cancel ^CompletableFuture rep-pending false)
            (legacy/delete-session store sid))))))

  (testing "teardown step failure on a displaced session does not fail replacement or skip remaining steps"
    (let [store (legacy/memory-sessions-store)
          old (legacy/add-session store (ready-session))
          old-closes (atom 0)
          _ (fixture/attach-get! old (close-tracking-os old-closes))
          old-pending (l.rpc/send-request (:session old) "roots/list" nil nil)
          sid (::mcp/id @(:session old))
          replacement (legacy/create-session (runtime/server (:session old)))]
      (swap! (:session replacement) assoc ::mcp/id sid)
      (add-watch (:session old) ::boom (fn [_ _ _ _] (throw (ex-info "watch boom" {}))))
      (try
        (let [added (legacy/add-session store replacement)]
          (is (= {:added? true :visible? true :old-os-closed? true
                  :old-err {:message "Session replaced" :type :session-closed}
                  :rep-closed? false}
                 {:added? (identical? replacement added)
                  :visible? (identical? replacement (legacy/get-session store sid))
                  :old-os-closed? (pos? @old-closes)
                  :old-err (fut-error old-pending)
                  :rep-closed? (sse/closed? replacement)})))
        (finally
          (legacy/delete-session store sid)))))

  (testing "unexpected store failure during initialize tears down the speculative session"
    (let [captured (atom nil)
          failing-store (reify legacy/Sessions
                          (get-session [_ _] nil)
                          (delete-session [_ _] nil)
                          (all-sessions [_] nil)
                          (add-session [_ ss]
                            (reset! captured ss)
                            (throw (ex-info "store down" {:type :unexpected}))))
          srv (server/create-server {:server-info (server/server-info "Test" "1") :serde serde})
          handler (http/ring-handler srv {:legacy-sessions failing-store})
          thrown (try
                   (handler (init-request 7 {}))
                   nil
                   (catch clojure.lang.ExceptionInfo e e))]
      (is (= {:thrown-type :unexpected :closed? true :sender nil :server-sessions 0}
             {:thrown-type (:type (ex-data thrown))
              :closed? (sse/closed? @captured)
              :sender (::mcp/send-to-client @(:session @captured))
              :server-sessions (count (:sessions srv))}))))

  (testing "create-session validates :capacity and :replay-cap"
    (let [srv (server/create-server {:server-info (server/server-info "Test" "1") :serde serde})]
      (are [opts] (thrown? clojure.lang.ExceptionInfo (legacy/create-session srv opts))
        {:capacity 0} {:capacity -1} {:capacity "10"} {:capacity (inc (long Integer/MAX_VALUE))}
        {:replay-cap 0} {:replay-cap -1} {:replay-cap "10"}))))

(deftest custom-store-close-cleanup-test
  (let [stored (atom nil)
        calls (atom [])
        store (reify legacy/Sessions
                (add-session [_ ss]
                  (reset! stored ss)
                  (legacy/on-session-closed! ss #(compare-and-set! stored % nil))
                  ss)
                (get-session [_ _]
                  (swap! calls conj :get)
                  (when-let [ss @stored] (when-not (sse/closed? ss) ss)))
                (delete-session [_ _]
                  (swap! calls conj :delete)
                  (first (reset-vals! stored nil)))
                (all-sessions [_] (when-let [ss @stored] [ss])))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"OwnedSessions"
                          (init-handler store {:legacy-session-owner ::user})))
    ((init-handler store) (init-request))
    (mailbox/abort! (:mailbox @stored) :overflow)
    (is (= [true []] [(nil? @stored) @calls]) "Cleanup bypasses lookup and deletion by ID")))

(deftest session-close-hook-test
  (let [ss (ready-session)
        failure (ex-info "Store unavailable" {})
        callbacks (atom [])
        observe! (fn [closed]
                   (swap! callbacks conj [(identical? ss closed) (sse/closed? closed)]))]
    (legacy/on-session-closed! ss observe!)
    (legacy/on-session-closed! ss (fn [_] (throw failure)))
    (log-test/with-log
      (legacy/teardown-session! ss "Session evicted")
      (legacy/teardown-session! ss "Already closed")
      (legacy/on-session-closed! ss observe!)
      (is (= {:callbacks [[true true] [true true]] :errors [failure]}
             {:callbacks @callbacks
              :errors (mapv :throwable (filter #(= :error (:level %)) (log-test/the-log)))})))))

(deftest post-sse-concurrent-session-close-returns-404-test
  (let [sessions (legacy/memory-sessions-store)
        srv (server/create-server {:server-info (server/server-info "Test" "1") :serde serde})
        handler (http/ring-handler srv {:legacy-sessions sessions})
        init-resp (handler (init-request 1 {}))
        sid (get-in init-resp [:headers "Mcp-Session-Id"])
        ss (legacy/get-session sessions sid)
        reserve sse/reserve-post!
        resp (with-redefs [sse/reserve-post!
                           (fn [& args]
                             (legacy/delete-session sessions sid)
                             (apply reserve args))]
               (handler (post-request sid {:id 2 :method "ping"})))]
    (is (= {:status 404
            :content-type "application/json"
            :body {:jsonrpc "2.0" :id 2 :error {:code -32600 :message "Not Found" :data "Session not found"}}
            :in-flight {}}
           {:status (:status resp)
            :content-type (get-in resp [:headers "Content-Type"])
            :body (ser/deserialize serde (:body resp))
            :in-flight (cancel/in-flight (:cancel-tracker ss))}))))

(deftest legacy-ring-handler-post-sse-lifecycle-e2e-test
  (let [sessions (legacy/memory-sessions-store)
        calls (atom [])
        srv (server/create-server
             {:server-info (server/server-info "Test" "1")
              :serde serde
              :tools [(server/tool "echo" (server/obj-schema nil {"v" {:type "string"}} ["v"])
                                   (fn [req {:keys [v]}]
                                     (swap! calls conj v)
                                     (c/report-progress req {:progress 1 :total 1})
                                     (str "ok:" v)))]})
        handler (http/ring-handler srv {:legacy-sessions sessions})
        {:keys [sid init-status]} (initialize! handler {})
        post! #(handler (post-request sid %))
        ;; 1. Request cancelled before Ring streams its response body never invokes the tool handler.
        cancelled-resp (post! {:id 10 :method "tools/call" :params {:name "echo" :arguments {:v "never"}}})
        cancel-notif (post! {:method "notifications/cancelled" :params {:requestId 10 :reason "abort"}})
        cancelled-os (ByteArrayOutputStream.)
        _ (ring/write-body-to-stream (:body cancelled-resp) nil cancelled-os)
        ;; 2. Subsequent request streams progress + final result on its own POST-SSE stream.
        ok-resp (post! {:id 11 :method "tools/call"
                        :params {:name "echo" :arguments {:v "ran"} :_meta {:progressToken "p11"}}})
        ok-os (ByteArrayOutputStream.)
        _ (ring/write-body-to-stream (:body ok-resp) nil ok-os)
        ;; 3. DELETE terminates the session; subsequent POST returns 404.
        del-resp (handler {:request-method :delete :headers {"mcp-session-id" sid}})
        after-del (post! {:id "after-delete" :method "ping"})]
    (is (= {:init-status 200
            :cancel-notif-status 202
            :cancelled-bytes 0
            :calls ["ran"]
            :ok-events [{:jsonrpc "2.0" :method "notifications/progress"
                         :params {:progressToken "p11" :progress 1 :total 1}}
                        {:jsonrpc "2.0" :id 11
                         :result {:content [{:type "text" :text "ok:ran"}] :isError false}}]
            :del-status 200
            :after-del [404 "after-delete"]}
           {:init-status init-status
            :cancel-notif-status (:status cancel-notif)
            :cancelled-bytes (.size cancelled-os)
            :calls @calls
            :ok-events (test-in/parse-sse-body (str ok-os) {:key-fn keyword})
            :del-status (:status del-resp)
            :after-del [(:status after-del) (:id (ser/deserialize serde (:body after-del)))]}))))
