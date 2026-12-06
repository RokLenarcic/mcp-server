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
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture ExecutionException Executor TimeUnit)))

(def serde (json/serde {}))

(def internal-error
  {:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}})

(defn failing-serde [fail-errors?]
  (reify rpc/JSONSerialization
    (json-serialize [_ value]
      (if (and (:error value) (not fail-errors?))
        (rpc/json-serialize serde value)
        (throw (ex-info "Cannot serialize response" {}))))
    (json-deserialize [_ text] (rpc/json-deserialize serde text))))

(defn request [method]
  {:request-method :post
   :headers {"content-type" "application/json" "accept" "application/json, text/event-stream"}
   :body (ByteArrayInputStream.
          (.getBytes (rpc/json-serialize serde {:jsonrpc "2.0" :id 7 :method method :params {}}) "UTF-8"))})

(deftest legacy-session-keeps-only-relevant-http-settings-test
  (let [sessions (http/memory-sessions-store)
        context (atom {::mcp/serde serde
                       ::mcp/dispatch-table {"initialize" [(constantly {:ok true}) :request]}})
        handler (http/ring-handler context sessions
                                   {:client-req-timeout-ms 3000
                                    :prefer-sse? true
                                    :max-request-body-bytes 1024
                                    :sse-keep-alive-ms 50
                                    :sse-buffer-size 8
                                    :sse-executor (reify Executor (execute [_ task] (.run ^Runnable task)))})
        response (handler (request "initialize"))
        session-id (get-in response [:headers "Mcp-Session-Id"])
        session (:session (http/get-session sessions session-id))]
    (is (= {:status 200 :settings {::mcp/timeout-ms 3000}}
           {:status (:status response)
            :settings (some-> session deref
                              (select-keys [::mcp/timeout-ms ::mcp/prefer-sse? ::mcp/max-request-body-bytes
                                            ::mcp/sse-keep-alive-ms ::mcp/sse-buffer-size ::mcp/sse-executor]))}))))

(deftest initialization-publication-test
  (doseq [async? [false true]
          outcome [:success :handler-error :serialization :fallback-failure]]
    (testing (str {:async async? :outcome outcome})
      (let [sessions (http/memory-sessions-store)
            during-serialization (atom [])
            delegate (case outcome
                       :serialization (failing-serde false)
                       :fallback-failure (failing-serde true)
                       serde)
            serializer (reify rpc/JSONSerialization
                         (json-serialize [_ value]
                           (swap! during-serialization conj (count (http/all-sessions sessions)))
                           (rpc/json-serialize delegate value))
                         (json-deserialize [_ text] (rpc/json-deserialize serde text)))
            result (CompletableFuture.)
            context (atom {::mcp/serde serializer
                           ::mcp/dispatch-table {"initialize" [(fn [& _] result) :request]}})
            handler (http/ring-handler context sessions {})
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
                  :stored (count (http/all-sessions sessions))
                  :session-header? (some? (get-in resp [:headers "Mcp-Session-Id"]))
                  :transport-error? (instance? Throwable resp)}))
          (when (= outcome :serialization)
            (is (= internal-error (rpc/json-deserialize serde (:body resp)))))
          (when (= outcome :handler-error)
            (is (= {:jsonrpc "2.0" :id 7
                    :error {:code -32602 :message "Invalid Params" :data "Rejected"}}
                   (rpc/json-deserialize serde (:body resp))))))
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
                  ss (fn []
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
          (is (= {:closed true :finished nil :close-count 1 :streams #{}
                  :events (cond
                            (#{:failed-future :throw :serialization} outcome) [internal-error]
                            (#{:success :inline} outcome) [response]
                            :else [])}
                 {:closed (deref closed 2000 ::timeout)
                  :finished (deref writing 2000 ::timeout)
                  :close-count @close-count :streams @(:post-streams ss)
                  :events (->> (str/split-lines (.toString os "UTF-8"))
                               (filter #(str/starts-with? % "data: "))
                               (mapv #(rpc/json-deserialize serde (subs % 6))))})))))))

(deftest route-delete-cleanup-test
  (let [sessions (http/memory-sessions-store)
        ss1 (legacy/create-session {::mcp/serde serde ::mcp/initialized? true})
        ss2 (legacy/create-session {::mcp/serde serde ::mcp/initialized? true})
        closed-os (atom false)
        get-os (proxy [ByteArrayOutputStream] []
                 (close [] (reset! closed-os true)))
        _ (locking (:send-mutex ss1) (sse/set-os! ss1 get-os))
        _ (http/add-session sessions ss1)
        _ (http/add-session sessions ss2)
        pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil)
        pending2 (l.rpc/send-request (:session ss2) "roots/list" nil nil)
        sid1 (::mcp/id @(:session ss1))]
    (try
      (let [resp (legacy/route-delete {:headers {"mcp-session-id" sid1}} sessions {::mcp/serde serde})]
        ;; Mutating tools on deleted session should no longer trigger the watcher
        (let [sent-after (atom [])]
          (swap! (:session ss1) assoc ::mcp/send-to-client #(swap! sent-after conj %))
          (server/add-tool (:session ss1) (server/tool "late" "d" (server/obj-schema nil {} []) (fn [_ _] "x")))
          (is (= {:status 200
                  :os nil
                  :os-closed? true
                  :sent-after []
                  :pending1-error {:message "Session deleted" :type :session-closed}
                  :pending2-done? false}
                 {:status (:status resp)
                  :os @(:os ss1)
                  :os-closed? @closed-os
                  :sent-after @sent-after
                  :pending1-error (try (.get ^CompletableFuture pending1 1 TimeUnit/SECONDS)
                                       (catch ExecutionException e
                                         {:message (ex-message (.getCause e))
                                          :type (:type (ex-data (.getCause e)))}))
                  :pending2-done? (.isDone ^CompletableFuture pending2)}))))
      (finally
        (.cancel ^CompletableFuture pending2 false)))))

(deftest memory-sessions-store-capacity-and-expiry-test
  (testing "capacity limit returns HTTP 503 with -32000 on initialize and keeps store bounded"
    (let [sessions (http/memory-sessions-store {:max-sessions 1 :idle-timeout-ms nil})
          context (atom {::mcp/serde serde
                         ::mcp/dispatch-table {"initialize" [(constantly {:ok true}) :request]}})
          handler (http/ring-handler context sessions {})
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
              :r2-body (rpc/json-deserialize serde (:body r2))
              :stored (count (http/all-sessions sessions))}))
      ;; Replacing an existing session ID succeeds even at capacity.
      (is (some? (http/add-session sessions (http/get-session sessions sid1))))))

  (testing "idle sessions expire lazily, during capacity sweeps, and via cleanup-sessions!; only active POST-SSE keeps them alive"
    (let [sessions (http/memory-sessions-store {:max-sessions 1 :idle-timeout-ms 25 :cleanup-interval-ms 10000})
          context (atom {::mcp/serde serde
                         ::mcp/dispatch-table {"initialize" [(constantly {:ok true}) :request]}})
          handler (http/ring-handler context sessions {})
          r1 (handler (request "initialize"))
          sid1 (get-in r1 [:headers "Mcp-Session-Id"])
          ss1 (http/get-session sessions sid1)
          pending1 (l.rpc/send-request (:session ss1) "roots/list" nil nil)]
      (Thread/sleep 40)
      ;; Even with a long cleanup-interval-ms, hitting max-sessions forces a sweep and admits r2.
      (let [r2 (handler (request "initialize"))
            sid2 (get-in r2 [:headers "Mcp-Session-Id"])
            ss2 (http/get-session sessions sid2)
            post-os (ByteArrayOutputStream.)
            get-closed? (atom false)
            get-os (proxy [ByteArrayOutputStream] []
                     (close [] (reset! get-closed? true)))]
        ;; Attach an active in-flight POST-SSE stream to ss2: keeps it alive past idle-timeout-ms.
        (sse/register-post-stream ss2 post-os)
        (Thread/sleep 40)
        (let [still-live-during-post? (some? (http/get-session sessions sid2))
              evicted-during-post (http/cleanup-sessions! sessions)]
          ;; Finish the POST stream, attach a passive GET-SSE stream, and let idle-timeout-ms elapse.
          (sse/deregister-post-stream ss2 post-os)
          (locking (:send-mutex ss2) (sse/set-os! ss2 get-os))
          (Thread/sleep 40)
          (let [evicted-with-passive-get (http/cleanup-sessions! sessions)]
            (is (= {:r2-status 200
                    :sid1-gone? true
                    :pending1-expired? {:message "Session expired" :type :session-closed}
                    :still-live-during-post? true
                    :evicted-during-post 0
                    :evicted-with-passive-get 1
                    :get-closed? true
                    :remaining 0}
                   {:r2-status (:status r2)
                    :sid1-gone? (nil? (http/get-session sessions sid1))
                    :pending1-expired? (try (.get ^CompletableFuture pending1 1 TimeUnit/SECONDS)
                                            (catch ExecutionException e
                                              {:message (ex-message (.getCause e))
                                               :type (:type (ex-data (.getCause e)))}))
                    :still-live-during-post? still-live-during-post?
                    :evicted-during-post evicted-during-post
                    :evicted-with-passive-get evicted-with-passive-get
                    :get-closed? @get-closed?
                    :remaining (count (http/all-sessions sessions))})))))))

  (testing "half-initialized sessions expire after :init-timeout-ms while initialized sessions use :idle-timeout-ms"
    (let [sessions (http/memory-sessions-store {:idle-timeout-ms 60000 :init-timeout-ms 25})
          ss-half (legacy/create-session {::mcp/serde serde ::mcp/initialized? false})
          ss-ready (legacy/create-session {::mcp/serde serde ::mcp/initialized? true})
          sid-half (::mcp/id @(:session ss-half))
          sid-ready (::mcp/id @(:session ss-ready))]
      (http/add-session sessions ss-half)
      (http/add-session sessions ss-ready)
      (Thread/sleep 40)
      (is (= {:evicted 1 :half-gone? true :ready-alive? true}
             {:evicted (http/cleanup-sessions! sessions)
              :half-gone? (nil? (http/get-session sessions sid-half))
              :ready-alive? (some? (http/get-session sessions sid-ready))}))))

  (testing "invalid memory-sessions-store options fail fast"
    (are [opts] (thrown? clojure.lang.ExceptionInfo (http/memory-sessions-store opts))
      {:max-sessions 0}
      {:max-sessions -1}
      {:max-sessions "10"}
      {:idle-timeout-ms 0}
      {:idle-timeout-ms -5}
      {:init-timeout-ms 0}
      {:init-timeout-ms -5}
      {:cleanup-interval-ms -1})))
