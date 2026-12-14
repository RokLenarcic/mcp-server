(ns org.clojars.roklenarcic.mcp-server.server.http-legacy-failure-test
  (:require [clojure.string :as str]
            [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture ExecutionException Executor TimeUnit)))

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

(deftest legacy-get-accepts-a-missing-body-test
  (let [sessions (legacy/memory-sessions-store)
        context (atom {:serde serde
                       :dispatch {"initialize" [(constantly {:ok true}) :request]}})
        handler (http/ring-handler context {:legacy-sessions sessions})
        session-id (get-in (handler (request "initialize")) [:headers "Mcp-Session-Id"])
        {:keys [status headers]} (handler {:request-method :get
                                           :headers {"mcp-session-id" session-id
                                                     "accept" "text/event-stream"}})]
    (is (= {:status 200
            :headers {"Content-Type" "text/event-stream"
                      "X-Accel-Buffering" "no"}}
           {:status status
            :headers (select-keys headers ["Content-Type" "X-Accel-Buffering" "Transfer-Encoding"])}))))

(deftest legacy-session-keeps-only-relevant-http-settings-test
  (let [sessions (legacy/memory-sessions-store)
        context (atom {:serde serde
                       :dispatch {"initialize" [(constantly {:ok true}) :request]}})
        handler (http/ring-handler context
                                   {:legacy-sessions sessions
                                    :client-req-timeout-ms 3000
                                    :prefer-sse? true
                                    :max-request-body-bytes 1024
                                    :sse-keep-alive-ms 50
                                    :sse-buffer-size 8
                                    :sse-executor (reify Executor (execute [_ task] (.run ^Runnable task)))})
        response (handler (request "initialize"))
        session-id (get-in response [:headers "Mcp-Session-Id"])
        session (:session (legacy/get-session sessions session-id))]
    (is (= {:status 200 :settings {::mcp/timeout-ms 3000}}
           {:status (:status response)
            :settings (some-> session deref
                              (select-keys [::mcp/timeout-ms ::mcp/prefer-sse? ::mcp/max-request-body-bytes
                                            ::mcp/sse-keep-alive-ms ::mcp/sse-buffer-size ::mcp/sse-executor]))}))))

(deftest initialization-publication-test
  (doseq [async? [false true]
          outcome [:success :handler-error :serialization :fallback-failure]]
    (testing (str {:async async? :outcome outcome})
      (let [sessions (legacy/memory-sessions-store)
            during-serialization (atom [])
            delegate (case outcome
                       :serialization (failing-serde false)
                       :fallback-failure (failing-serde true)
                       serde)
            serializer (reify ser/Serializer
                         (serialize [_ value]
                           (swap! during-serialization conj (count (legacy/all-sessions sessions)))
                           (ser/serialize delegate value))
                         (deserialize [_ text] (ser/deserialize serde text)))
            result (CompletableFuture.)
            context (atom {:serde serializer
                           :dispatch {"initialize" [(fn [& _] result) :request]}})
            handler (http/ring-handler context {:legacy-sessions sessions})
            response (promise)
            run (future
                  (try
                    (if async?
                      (handler (request "initialize") #(deliver response %) #(deliver response %))
                      (deliver response (handler (request "initialize"))))
                    (catch Throwable e (deliver response e))))]
        (.complete result (if (= outcome :handler-error)
                            (c/invalid-params "Rejected")
                            {:ok true}))
        (let [resp (deref response 2000 ::timeout)]
          (is (= {:serialization-store-counts (if (#{:serialization :fallback-failure} outcome) [0 0] [0])
                  :stored (if (= :success outcome) 1 0)
                  :session-header? (= :success outcome)
                  :transport-error? (= outcome :fallback-failure)}
                 {:serialization-store-counts @during-serialization
                  :stored (count (legacy/all-sessions sessions))
                  :session-header? (some? (get-in resp [:headers "Mcp-Session-Id"]))
                  :transport-error? (instance? Throwable resp)}))
          (when (= outcome :serialization)
            (is (= internal-error (ser/deserialize serde (:body resp)))))
          (when (= outcome :handler-error)
            (is (= {:jsonrpc "2.0" :id 7
                    :error {:code -32602 :message "Rejected"}}
                   (ser/deserialize serde (:body resp))))))
        (deref run 2000 ::timeout)))))

(deftest post-sse-completion-test
  (doseq [sync? [false true]
          delayed? [false true]
          outcome [:success :inline :inline-nil :nil :failed-future :throw :serialization :fallback-failure :write :initial-flush]]
    (testing (str {:sync sync? :delayed delayed? :outcome outcome})
      (let [ss (legacy/create-session {})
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
                 (flush []
                   (when (= outcome :initial-flush) (throw (IOException. "Disconnected"))))
                 (close []
                   (swap! close-count inc)
                   (deliver closed true)))
            finish-result (fn []
                            (if (= outcome :failed-future)
                              (.completeExceptionally result (ex-info "Dispatch failed" {}))
                              (.complete result (when-not (= outcome :nil) response))))
            body (#'legacy/post-sse-resp
                  ss (fn [_]
                       (deliver dispatched true)
                       (case outcome
                         :throw (throw (ex-info "Dispatch failed" {}))
                         :inline response
                         :inline-nil nil
                         result))
                  (case outcome
                    :serialization (failing-serde false)
                    :fallback-failure (failing-serde true)
                    serde)
                  sync? 7)]
        (when-not delayed? (finish-result))
        (let [writing (future (ring/write-body-to-stream body nil os) nil)]
          (when (and delayed? (not (#{:throw :inline :inline-nil :initial-flush} outcome)))
            (is (= true (deref dispatched 2000 ::timeout)))
            (is (= {:closed? false :registered? true}
                   {:closed? (realized? closed) :registered? (contains? @(:post-streams ss) os)}))
            (finish-result))
          (is (= {:closed true :finished nil :close-count 1 :streams {}
                  :events (cond
                            (#{:failed-future :throw :serialization} outcome) [internal-error]
                            (#{:success :inline} outcome) [response]
                            :else [])}
                 {:closed (deref closed 2000 ::timeout)
                  :finished (deref writing 2000 ::timeout)
                  :close-count @close-count :streams @(:post-streams ss)
                  :events (->> (str/split-lines (.toString os "UTF-8"))
                               (filter #(str/starts-with? % "data: "))
                               (mapv #(ser/deserialize serde (subs % 6))))})))))))

(deftest route-delete-cleanup-test
  (let [sessions (legacy/memory-sessions-store)
        ss1 (legacy/create-session {:serde serde ::mcp/initialized? true})
        ss2 (legacy/create-session {:serde serde ::mcp/initialized? true})
        closed-os (atom false)
        get-os (proxy [ByteArrayOutputStream] []
                 (close [] (reset! closed-os true)))
        _ (locking (:send-mutex ss1) (sse/set-os! ss1 get-os))
        _ (legacy/add-session sessions ss1)
        _ (legacy/add-session sessions ss2)
        pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil)
        pending2 (l.rpc/send-request (:session ss2) "roots/list" nil nil)
        sid1 (::mcp/id @(:session ss1))]
    (try
      (let [resp (legacy/route-delete {:headers {"mcp-session-id" sid1}} sessions {:serde serde})]
         ;; Mutating tools on deleted session should no longer trigger the watcher
        (let [sender-cleared? (not (contains? @(:session ss1) ::mcp/send-to-client))
              sent-after (atom [])]
          (swap! (:session ss1) assoc ::mcp/send-to-client #(swap! sent-after conj %))
          (server/add-tool (:session ss1) (server/tool "late" (server/obj-schema nil {} []) (fn [_ _] "x") :description "d"))
          (is (= {:status 200
                  :os nil
                  :os-closed? true
                  :sender-cleared? true
                  :sent-after []
                  :pending1-error {:message "Session deleted" :type :session-closed}
                  :pending2-done? false}
                 {:status (:status resp)
                  :os @(:os ss1)
                  :os-closed? @closed-os
                  :sender-cleared? sender-cleared?
                  :sent-after @sent-after
                  :pending1-error (try (.get ^CompletableFuture pending1 1 TimeUnit/SECONDS)
                                       (catch ExecutionException e
                                         {:message (ex-message (.getCause e))
                                          :type (:type (ex-data (.getCause e)))}))
                  :pending2-done? (.isDone ^CompletableFuture pending2)}))))
      (finally
        (.cancel ^CompletableFuture pending2 false)))))

(deftest session-delete-rejects-late-ring-bodies-test
  (let [context {:serde serde}
        called? (atom false)
        sessions (legacy/memory-sessions-store)
        ss (legacy/create-session
            (assoc context :dispatch
                   {"ping" [(fn [& _] (reset! called? true) {}) :request]}))
        session @(:session ss)
        sender (::mcp/send-to-client session)
        session-req {:headers {"mcp-session-id" (::mcp/id session) "accept" "text/event-stream"}}
        parsed {:jsonrpc "2.0" :item-type :request :method "ping" :id 1}
        closed (atom 0)
        out #(proxy [ByteArrayOutputStream] []
               (close [] (swap! closed inc)))]
    (legacy/add-session sessions ss)
    (let [post (legacy/route-post session-req parsed sessions context false)
          get (legacy/route-get session-req sessions context false)
          delete (legacy/route-delete session-req sessions context)
          post-os (out)
          get-os (out)]
      (ring/write-body-to-stream (:body post) nil post-os)
      (ring/write-body-to-stream (:body get) nil get-os)
      (sender "late notification")
      (is (= {:statuses [200 200 200 404 404]
              :closed 2 :dispatched? false :post-bytes 0 :get-bytes 0
              :get-stream nil :post-streams {} :queued 0 :in-flight {}}
             {:statuses (mapv :status [post get delete
                                       (legacy/route-post session-req parsed sessions context false)
                                       (legacy/route-get session-req sessions context false)])
              :closed @closed :dispatched? @called?
              :post-bytes (.size ^ByteArrayOutputStream post-os)
              :get-bytes (.size ^ByteArrayOutputStream get-os)
              :get-stream @(:os ss) :post-streams @(:post-streams ss)
              :queued (count (::mcp/q session)) :in-flight (cancel/in-flight (:cancel-tracker ss))})))))

(deftest session-delete-does-not-wait-for-send-mutex-test
  (let [sessions (legacy/memory-sessions-store)
        context {:serde serde}
        ss (legacy/create-session context)
        session @(:session ss)
        release-write (promise)
        writing (promise)
        closed (promise)
        get-os (proxy [ByteArrayOutputStream] []
                 (write [_]
                   (deliver writing true)
                   @release-write)
                 (close [] (deliver closed true)))]
    (legacy/add-session sessions ss)
    (locking (:send-mutex ss) (sse/set-os! ss get-os))
    (let [sending (future ((::mcp/send-to-client session) "blocked event"))]
      (try
        (is (= true (deref writing 2000 ::timeout)))
        (let [deleting (future (legacy/route-delete {:headers {"mcp-session-id" (::mcp/id session)}}
                                                    sessions context))]
          (is (= {:status 200 :closed? true :blocked? true :get-stream nil}
                 {:status (:status (deref deleting 2000 nil))
                  :closed? (realized? closed) :blocked? (not (realized? sending))
                  :get-stream @(:os ss)})))
        (finally
          (deliver release-write true)
          (deref sending 2000 ::timeout))))))

(deftest session-delete-releases-sync-ring-post-wait-test
  (let [sessions (legacy/memory-sessions-store)
        context {:serde serde}
        pending (CompletableFuture.)
        dispatched (promise)
        cancelled (promise)
        ss (legacy/create-session
            (assoc context :dispatch
                   {"ping" [(fn [_ req-meta _]
                              (.thenAccept (rpc/cancelled-future req-meta) #(deliver cancelled %))
                              (deliver dispatched true)
                              pending)
                            :request]}))
        session-req {:headers {"mcp-session-id" (::mcp/id @(:session ss))}}
        close-count (atom 0)
        os (proxy [ByteArrayOutputStream] []
             (close [] (swap! close-count inc)))]
    (legacy/add-session sessions ss)
    (let [resp (legacy/route-post session-req {:item-type :request :method "ping" :id 1} sessions context true)
          writing (future (ring/write-body-to-stream (:body resp) nil os) :done)]
      (try
        (is (= true (deref dispatched 2000 ::timeout)))
        (is (= 200 (:status (legacy/route-delete session-req sessions context))))
        (is (= {:cancelled "Session deleted" :writing :done :still-pending? true :streams {} :in-flight {}}
               {:cancelled (deref cancelled 2000 ::timeout) :writing (deref writing 2000 ::timeout)
                :still-pending? (not (.isDone pending)) :streams @(:post-streams ss)
                :in-flight (cancel/in-flight (:cancel-tracker ss))}))
        (finally
          (.complete pending {:late true})))
      (is (= [0 1] [(.size os) @close-count])))))

(deftest failed-post-stream-cancels-only-its-own-request-test
  (let [sessions (legacy/memory-sessions-store)
        context {:serde serde}
        pending (CompletableFuture.)
        sibling (CompletableFuture.)
        sibling-cancelled (promise)
        dispatched (promise)
        cancelled (promise)
        ss (legacy/create-session
            (assoc context :dispatch
                   {"ping" [(fn [_ req-meta _]
                              (.thenAccept (rpc/cancelled-future req-meta) #(deliver cancelled %))
                              (deliver dispatched true)
                              pending)
                            :request]}))
        session @(:session ss)
        session-req {:headers {"mcp-session-id" (::mcp/id session)}}
        close-count (atom 0)
        write-count (atom 0)
        os (proxy [ByteArrayOutputStream] []
             (write [_]
               (when (= 1 (swap! write-count inc))
                 (throw (IOException. "Broken pipe"))))
             (close [] (swap! close-count inc)))]
    (legacy/add-session sessions ss)
    (cancel/track-dispatch (:cancel-tracker ss) 1
                           (fn [^CompletableFuture fut]
                             (.thenAccept fut #(deliver sibling-cancelled %))
                             sibling))
    (let [resp (legacy/route-post session-req {:item-type :request :method "ping" :id 1} sessions context true)
          writing (future (ring/write-body-to-stream (:body resp) nil os) :done)]
      (try
        (is (= true (deref dispatched 2000 ::timeout)))
        ((::mcp/send-to-client session) "notification")
        (is (= {:cancelled "POST-SSE stream write failed" :writing :done
                :still-pending? true :sibling-cancelled? false :in-flight [1]
                :streams {} :queued ["notification"]}
               {:cancelled (deref cancelled 2000 ::timeout) :writing (deref writing 2000 ::timeout)
                :still-pending? (not (.isDone pending)) :sibling-cancelled? (realized? sibling-cancelled)
                :in-flight (vec (keys (cancel/in-flight (:cancel-tracker ss))))
                :streams @(:post-streams ss) :queued (mapv peek (::mcp/q session))}))
        (finally
          (.complete pending {:late true})
          (.complete sibling {:done true})))
      (is (= [1 1] [@write-count @close-count])))))

(deftest memory-sessions-store-capacity-and-expiry-test
  (testing "capacity limit returns HTTP 503 with -32000 on initialize and keeps store bounded"
    (let [sessions (legacy/memory-sessions-store {:max-sessions 1 :idle-timeout-ms nil})
          context (atom {:serde serde
                         :dispatch {"initialize" [(constantly {:ok true}) :request]}})
          handler (http/ring-handler context {:legacy-sessions sessions})
          r1 (handler (request "initialize"))
          r2 (handler (request "initialize"))
          sid1 (get-in r1 [:headers "Mcp-Session-Id"])]
      (is (= {:r1-status 200
              :r1-has-sid? true
              :r2-status 503
              :r2-has-sid? false
              :r2-body {:jsonrpc "2.0" :id 7
                        :error {:code -32000 :message "Session capacity reached" :data {:limit 1}}}
              :stored 1}
             {:r1-status (:status r1)
              :r1-has-sid? (some? sid1)
              :r2-status (:status r2)
              :r2-has-sid? (some? (get-in r2 [:headers "Mcp-Session-Id"]))
              :r2-body (ser/deserialize serde (:body r2))
              :stored (count (legacy/all-sessions sessions))}))
      ;; Replacing an existing session ID succeeds even at capacity.
      (is (some? (legacy/add-session sessions (legacy/get-session sessions sid1))))))

  (testing "automatic sweeps respect the interval at capacity; only active POST-SSE prevents expiry"
    (let [now-ms (atom 0)]
      (with-redefs [legacy/mono-ns (fn ^long [] (.toNanos TimeUnit/MILLISECONDS @now-ms))]
        (let [sessions (legacy/memory-sessions-store {:max-sessions 1 :idle-timeout-ms 25 :cleanup-interval-ms 1000})
              context (atom {:serde serde
                             :dispatch {"initialize" [(constantly {:ok true}) :request]}})
              handler (http/ring-handler context {:legacy-sessions sessions})
              r1 (handler (request "initialize"))
              sid1 (get-in r1 [:headers "Mcp-Session-Id"])
              ss1 (legacy/get-session sessions sid1)
              pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil)]
          (reset! now-ms 40)
          (let [before-sweep (handler (request "initialize"))
                _ (reset! now-ms 999)
                just-before-sweep (handler (request "initialize"))]
            (is (= [503 503] (mapv :status [before-sweep just-before-sweep]))))
          (reset! now-ms 1000)
          (let [r2 (handler (request "initialize"))
                sid2 (get-in r2 [:headers "Mcp-Session-Id"])
                ss2 (legacy/get-session sessions sid2)
                post-os (ByteArrayOutputStream.)
                get-closed? (atom false)
                get-os (proxy [ByteArrayOutputStream] []
                         (close [] (reset! get-closed? true)))]
            ;; An active POST-SSE stream keeps ss2 alive past idle-timeout-ms.
            (sse/register-post-stream ss2 post-os)
            (swap! now-ms + 40)
            (let [still-live-during-post? (some? (legacy/get-session sessions sid2))
                  evicted-during-post (legacy/cleanup-sessions! sessions)]
              ;; After the POST ends, a passive GET-SSE stream does not prevent expiry.
              (sse/deregister-post-stream ss2 post-os)
              (locking (:send-mutex ss2) (sse/set-os! ss2 get-os))
              (swap! now-ms + 40)
              (let [evicted-with-passive-get (legacy/cleanup-sessions! sessions)]
                (is (= {:r2-status 200
                        :sid1-gone? true
                        :pending1-expired? {:message "Session expired" :type :session-closed}
                        :still-live-during-post? true
                        :evicted-during-post 0
                        :evicted-with-passive-get 1
                        :get-closed? true
                        :remaining 0}
                       {:r2-status (:status r2)
                        :sid1-gone? (nil? (legacy/get-session sessions sid1))
                        :pending1-expired? (try (.get ^CompletableFuture pending1 1 TimeUnit/SECONDS)
                                                (catch ExecutionException e
                                                  {:message (ex-message (.getCause e))
                                                   :type (:type (ex-data (.getCause e)))}))
                        :still-live-during-post? still-live-during-post?
                        :evicted-during-post evicted-during-post
                        :evicted-with-passive-get evicted-with-passive-get
                        :get-closed? @get-closed?
                        :remaining (count (legacy/all-sessions sessions))})))))))))

  (testing "half-initialized sessions expire after :init-timeout-ms while initialized sessions use :idle-timeout-ms"
    (let [sessions (legacy/memory-sessions-store {:idle-timeout-ms 60000 :init-timeout-ms 25})
          ss-half (legacy/create-session {:serde serde ::mcp/initialized? false})
          ss-ready (legacy/create-session {:serde serde ::mcp/initialized? true})
          sid-half (::mcp/id @(:session ss-half))
          sid-ready (::mcp/id @(:session ss-ready))]
      (legacy/add-session sessions ss-half)
      (legacy/add-session sessions ss-ready)
      (Thread/sleep 40)
      (is (= {:evicted 1 :half-gone? true :ready-alive? true}
             {:evicted (legacy/cleanup-sessions! sessions)
              :half-gone? (nil? (legacy/get-session sessions sid-half))
              :ready-alive? (some? (legacy/get-session sessions sid-ready))}))))

  (testing "invalid memory-sessions-store options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (legacy/memory-sessions-store opts))
      {:max-sessions 0}
      {:max-sessions -1}
      {:max-sessions "10"}
      {:idle-timeout-ms 0}
      {:idle-timeout-ms -5}
      {:init-timeout-ms 0}
      {:init-timeout-ms -5}
      {:cleanup-interval-ms 0}
      {:cleanup-interval-ms -1})
    (is (zero? (:cleanup-interval-ns (legacy/memory-sessions-store {:cleanup-interval-ms nil}))))))

(deftest teardown-continues-when-get-stream-close-throws-illegal-state-test
  (let [sessions (legacy/memory-sessions-store {:idle-timeout-ms 25})
        ss1 (legacy/create-session {:serde serde ::mcp/initialized? true})
        ss2 (legacy/create-session {:serde serde ::mcp/initialized? true})
        timed-out-os (proxy [ByteArrayOutputStream] []
                       (close [] (throw (IllegalStateException. "AsyncContext already completed"))))
        os2-closed? (atom false)
        os2 (proxy [ByteArrayOutputStream] []
              (close [] (reset! os2-closed? true)))
        _ (locking (:send-mutex ss1) (sse/set-os! ss1 timed-out-os))
        _ (locking (:send-mutex ss2) (sse/set-os! ss2 os2))
        _ (legacy/add-session sessions ss1)
        _ (legacy/add-session sessions ss2)
        cancelled1 (promise)
        _ (cancel/track-dispatch (:cancel-tracker ss1) 1
                                 (fn [^CompletableFuture fut]
                                   (.thenAccept fut #(deliver cancelled1 %))
                                   (CompletableFuture.)))
        pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil)
        pending2 (l.rpc/send-request (:session ss2) "roots/list" nil nil)]
    (Thread/sleep 40)
    (let [evicted (legacy/cleanup-sessions! sessions)
          err-type (fn [^CompletableFuture fut]
                     (try (.get fut 1 TimeUnit/SECONDS)
                          (catch ExecutionException e
                            (:type (ex-data (.getCause e))))))]
      (is (= {:evicted 2
              :os1 nil
              :os2 nil
              :os2-closed? true
              :cancelled1 "Session expired"
              :pending1-err :session-closed
              :pending2-err :session-closed}
             {:evicted evicted
              :os1 @(:os ss1)
              :os2 @(:os ss2)
              :os2-closed? @os2-closed?
              :cancelled1 (deref cancelled1 1000 ::timeout)
              :pending1-err (err-type pending1)
              :pending2-err (err-type pending2)})))))

(deftest memory-sessions-store-concurrent-sweep-test
  (let [orig-evict @#'legacy/evict-expired-entries!
        ms->ns #(.toNanos TimeUnit/MILLISECONDS %)
        make-ss #(legacy/create-session {:serde serde ::mcp/initialized? true})
        sid #(::mcp/id @(:session %))
        err-type (fn [^CompletableFuture fut]
                   (try (.get fut 1 TimeUnit/SECONDS)
                        (catch ExecutionException e
                          (:type (ex-data (.getCause e))))))]
    (testing "add-session below capacity does not block on an in-flight sweep while at capacity awaits it"
      (let [mono (atom 0)
            scan-started (promise)
            release-scan (promise)
            cleanups (atom 0)]
        (with-redefs [legacy/mono-ns (fn ^long [] @mono)
                      legacy/evict-expired-entries! (fn [storage ^long now-ns idle-ns init-ns]
                                                      (swap! cleanups inc)
                                                      (deliver scan-started true)
                                                      (deref release-scan 2000 nil)
                                                      (orig-evict storage now-ns idle-ns init-ns))]
          (let [sessions (legacy/memory-sessions-store {:max-sessions 4 :idle-timeout-ms 50 :cleanup-interval-ms 1000})
                [e1 e2 live a b c] (repeatedly 6 make-ss)
                pending1 (l.rpc/send-request (:session e1) "roots/list" nil nil)]
            (legacy/add-session sessions e1)
            (legacy/add-session sessions e2)
            (reset! mono (ms->ns 980))
            (legacy/add-session sessions live)
            (reset! mono (ms->ns 1000))
            (let [writer-a (future (legacy/add-session sessions a))
                  _ (is (true? (deref scan-started 2000 ::timeout)))
                  writer-b (future (legacy/add-session sessions b))
                  b-res (deref writer-b 1000 ::blocked)
                  b-visible-during-scan? (some? (legacy/get-session sessions (sid b)))
                  writer-c-thread (promise)
                  writer-c (future
                             (deliver writer-c-thread (Thread/currentThread))
                             (legacy/add-session sessions c))
                  ^Thread t (deref writer-c-thread 2000 nil)
                  start (System/nanoTime)
                  timeout-ns (ms->ns 2000)]
              (while (and t
                          (not= Thread$State/WAITING (.getState t))
                          (< (unchecked-subtract (System/nanoTime) start) timeout-ns))
                (Thread/yield))
              (let [c-waited? (= Thread$State/WAITING (.getState t))]
                (deliver release-scan true)
                (let [a-res (deref writer-a 2000 ::timeout)
                      c-res (deref writer-c 2000 ::timeout)]
                  (is (= {:b-completed-during-scan? true
                          :b-visible-during-scan? true
                          :c-waited? true
                          :a-ok? true
                          :c-ok? true
                          :cleanups 1
                          :e1-evicted? true
                          :e1-torn-down? :session-closed
                          :e2-evicted? true
                          :live-present? true
                          :a-present? true
                          :b-present? true
                          :c-present? true}
                         {:b-completed-during-scan? (identical? b b-res)
                          :b-visible-during-scan? b-visible-during-scan?
                          :c-waited? c-waited?
                          :a-ok? (identical? a a-res)
                          :c-ok? (identical? c c-res)
                          :cleanups @cleanups
                          :e1-evicted? (nil? (legacy/get-session sessions (sid e1)))
                          :e1-torn-down? (err-type pending1)
                          :e2-evicted? (nil? (legacy/get-session sessions (sid e2)))
                          :live-present? (some? (legacy/get-session sessions (sid live)))
                          :a-present? (some? (legacy/get-session sessions (sid a)))
                          :b-present? (some? (legacy/get-session sessions (sid b)))
                          :c-present? (some? (legacy/get-session sessions (sid c)))})))))))))

    (testing "cleanup-sessions! runs outside insert-lock so concurrent add-session below capacity proceeds"
      (let [mono (atom 0)
            scan-started (promise)
            release-scan (promise)
            cleanups (atom 0)]
        (with-redefs [legacy/mono-ns (fn ^long [] @mono)
                      legacy/evict-expired-entries! (fn [storage ^long now-ns idle-ns init-ns]
                                                      (swap! cleanups inc)
                                                      (deliver scan-started true)
                                                      (deref release-scan 2000 nil)
                                                      (orig-evict storage now-ns idle-ns init-ns))]
          (let [sessions (legacy/memory-sessions-store {:max-sessions 4 :idle-timeout-ms 50 :cleanup-interval-ms 1000})
                [e1 live b c] (repeatedly 4 make-ss)]
            (legacy/add-session sessions e1)
            (reset! mono (ms->ns 980))
            (legacy/add-session sessions live)
            (reset! mono (ms->ns 1000))
            (let [cleaner (future (legacy/cleanup-sessions! sessions))
                  _ (is (true? (deref scan-started 2000 ::timeout)))
                  writer-b (future (legacy/add-session sessions b))
                  b-res (deref writer-b 1000 ::blocked)]
              (deliver release-scan true)
              (let [evicted-count (deref cleaner 2000 ::timeout)]
                ;; Explicit cleanup updated cleanup-state, so adding c at the same timestamp skips auto-sweep.
                (legacy/add-session sessions c)
                (is (= {:b-completed-during-scan? true
                        :evicted-count 1
                        :cleanups 1
                        :e1-evicted? true
                        :live-present? true
                        :b-present? true
                        :c-present? true}
                       {:b-completed-during-scan? (identical? b b-res)
                        :evicted-count evicted-count
                        :cleanups @cleanups
                        :e1-evicted? (nil? (legacy/get-session sessions (sid e1)))
                        :live-present? (some? (legacy/get-session sessions (sid live)))
                        :b-present? (some? (legacy/get-session sessions (sid b)))
                        :c-present? (some? (legacy/get-session sessions (sid c)))}))))))))))
