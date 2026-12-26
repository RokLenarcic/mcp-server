(ns org.clojars.roklenarcic.mcp-server.server.cancel-test
  (:require [charred.api :as json]
            [clojure.test :refer [are deftest is testing]]
            [clojure.tools.logging.test :as log-test]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayOutputStream StringReader)
           (java.util.concurrent CancellationException CompletableFuture CompletionException ConcurrentHashMap TimeUnit)))

(deftest request-lifecycle-test
  (testing "nil is uncancellable"
    (let [ran (atom false)
          pending (CompletableFuture.)]
      (cancel/on-cancel! nil #(reset! ran true))
      (is (= {:fut nil
              :cancel1 false
              :cancel2 false
              :finish true
              :hook-ran? false
              :run-res :ok
              :async-result pending}
             {:fut (cancel/cancelled-future nil)
              :cancel1 (cancel/cancel! nil)
              :cancel2 (cancel/cancel! nil "reason")
              :finish (#'cancel/claim-finish! nil)
              :hook-ran? @ran
              :run-res (cancel/run-cancellable nil (constantly :ok))
              :async-result (cancel/run-cancellable nil (constantly pending))}))))

  (testing "The lifecycle runs on-cancel! hooks before completing future and releases references"
    (let [events (atom [])
          c (cancel/lifecycle "Default reason")
          fut (cancel/cancelled-future c)]
      (.thenAccept fut #(swap! events conj [:fut %]))
      (cancel/on-cancel! c #(swap! events conj :hook-1))
      (cancel/on-cancel! c #(swap! events conj :hook-2))
      (let [first-cancel (cancel/cancel! c)
            second-cancel (cancel/cancel! c "ignored")
            late-finish (#'cancel/claim-finish! c)]
        (cancel/on-cancel! c #(swap! events conj :late-hook))
        (is (= {:first-cancel true
                :second-cancel false
                :late-finish false
                :released-fut nil
                :events [:hook-1 :hook-2 [:fut "Default reason"] :late-hook]}
               {:first-cancel first-cancel
                :second-cancel second-cancel
                :late-finish late-finish
                :released-fut (cancel/cancelled-future c)
                :events @events})))))

  (testing "The lifecycle releases references on finish and ignores later cancel or hooks"
    (let [events (atom [])
          c (cancel/lifecycle "Client disconnected")
          fut (cancel/cancelled-future c)]
      (cancel/on-cancel! c #(swap! events conj :hook))
      (let [finish1 (#'cancel/claim-finish! c)
            finish2 (#'cancel/claim-finish! c)
            late-cancel (cancel/cancel! c "too late")]
        (cancel/on-cancel! c #(swap! events conj :late-hook))
        (is (= {:finish1 true
                :finish2 true
                :late-cancel false
                :released-fut nil
                :fut-outcome ::pending
                :events []}
               {:finish1 finish1
                :finish2 finish2
                :late-cancel late-cancel
                :released-fut (cancel/cancelled-future c)
                :fut-outcome (.getNow fut ::pending)
                :events @events})))))

  (testing "The lifecycle isolates throwing on-cancel! hooks and still completes future"
    (let [events (atom [])
          c (cancel/lifecycle "Client disconnected")
          fut (cancel/cancelled-future c)]
      (.thenAccept fut #(swap! events conj [:fut %]))
      (cancel/on-cancel! c #(do (swap! events conj :hook-1)
                                (throw (ex-info "hook-1 boom" {}))))
      (cancel/on-cancel! c #(swap! events conj :hook-2))
      (let [cancelled? (cancel/cancel! c "abort")]
        (cancel/on-cancel! c #(do (swap! events conj :late-hook)
                                  (throw (ex-info "late-hook boom" {}))))
        (is (= {:cancelled? true
                :fut-outcome "abort"
                :events [:hook-1 :hook-2 [:fut "abort"] :late-hook]}
               {:cancelled? cancelled?
                :fut-outcome (.getNow fut ::pending)
                :events @events}))))))

(deftest cancellation-notification-logging-test
  (let [tracker (cancel/make-tracker)
        id "request\nid"
        reason "client\nreason"
        params {:requestId id :reason reason}
        notify! (fn []
                  (common/handle-request-cancelled
                   {::mcp/cancel-request (cancel/cancel-callback tracker id)} params))]
    (testing "unknown cancellations do not log"
      (log-test/with-log
        (is (= [nil []] [(notify!) (log-test/the-log)]))))
    (testing "successful cancellations log a fixed message and preserve the reason"
      (let [cancellation (cancel/track! tracker id)
            fut (cancel/cancelled-future cancellation)]
        (log-test/with-log
          (is (= {:response nil
                  :reason reason
                  :logs [[:debug "Request cancelled"]]}
                 {:response (notify!)
                  :reason (.getNow fut ::pending)
                  :logs (mapv (juxt :level :message) (log-test/the-log))})))))))

(deftest integer-wire-id-test
  (testing "Reservation and cancellation match integer values across JSON decoders"
    (are [id other]
         (let [tracker (cancel/make-tracker)
               original (cancel/track! tracker id)
               first-fut (cancel/cancelled-future original)
               callback (cancel/cancel-callback tracker other)
               duplicate (cancel/track! tracker other)
               cancelled? (callback id "callback")
               second-fut (cancel/cancelled-future (cancel/track! tracker id))]
           (= [::cancel/duplicate true false true "callback" "single" {}]
              [duplicate cancelled?
               (cancel/cancel! original "late")
               (cancel/cancel-id! tracker other "single")
               (.getNow first-fut ::pending) (.getNow second-fut ::pending)
               (cancel/in-flight tracker)]))
      (int 1) 1
      1 (int 1)
      1N 1
      10000000000000000000N (biginteger 10000000000000000000N))))

(deftest cancellation-hook-error-settles-transport-reply-test
  (let [tracker (cancel/make-tracker)
        request (cancel/track! tracker 1)
        signal (cancel/cancelled-future request)
        pending (CompletableFuture.)
        failure (AssertionError. "Cleanup failed")]
    (cancel/on-cancel! request #(throw failure))
    (let [^CompletableFuture reply (cancel/run-cancellable request (constantly pending))
          observed (.thenApply signal (fn [reason] [reason (.getNow reply ::waiting)]))
          thrown (try (cancel/cancel! request "stop")
                      (catch AssertionError e e))]
      (is (= [true ["stop" nil] {} true nil]
             [(identical? failure thrown) (.getNow observed ::waiting) (cancel/in-flight tracker)
              (.complete pending :late) (.getNow reply ::waiting)])))))

(deftest callback-registration-failure-releases-id-test
  (let [tracker (cancel/make-tracker)
        lifecycle (cancel/track! tracker 1)
        failure (ex-info "Cannot attach callback" {})
        result (proxy [CompletableFuture] []
                 (whenComplete [_] (throw failure)))
        thrown (try (cancel/run-cancellable lifecycle (constantly result))
                    (catch Throwable t t))]
    (is (= [failure {} false true]
           [thrown (cancel/in-flight tracker) (cancel/cancel! lifecycle) (.complete result :late)]))))

(deftest lifecycle-and-arbitration-test
  (testing "a late application observer sees the transport reply settled before its callback"
    (let [cancellation (cancel/lifecycle)
          server (server/create-server {:server-info (server/server-info "Test" "1")
                                        :serde (charred/serde {})})
          request (common/exchange (request/with-lifecycle (request/create server {:id 1} {}) cancellation) {})
          pending (CompletableFuture.)
          reply (cancel/run-cancellable cancellation (constantly pending))
          observed (.thenApply (c/cancelled-future request)
                               (fn [reason] [reason (.getNow ^CompletableFuture reply ::waiting)]))]
      (cancel/cancel! cancellation "stop")
      (is (= [["stop" nil] false]
             [(deref observed 1000 ::timeout) (.isDone pending)]))))

  (testing "repeated finish claims preserve the outcome even after wire ID reuse"
    (let [tracker (cancel/make-tracker)
          finished (cancel/track! tracker 1)
          won? (#'cancel/claim-finish! finished)
          replacement (cancel/track! tracker 1)
          still-won? (#'cancel/claim-finish! finished)
          cancelled? (cancel/cancel-id! tracker 1)]
      (is (= {:original [true true] :cancelled? true :replacement [false false]}
             {:original [won? still-won?] :cancelled? cancelled?
              :replacement [(#'cancel/claim-finish! replacement) (#'cancel/claim-finish! replacement)]}))))

  (testing "Tracked cleanup hooks run before the cancellation future completes"
    (let [^ConcurrentHashMap tracker (cancel/make-tracker)
          pending (CompletableFuture.)
          events (atom [])
          lifecycle (cancel/track! tracker 1)
          signal (cancel/cancelled-future lifecycle)
          reply (cancel/run-cancellable lifecycle (constantly pending))]
      (cancel/on-cancel! lifecycle
                         #(swap! events conj [:hook (cancel/stop-processing? lifecycle)
                                              (.isDone signal) (.isEmpty tracker)]))
      (.thenAccept signal #(swap! events conj [:future %]))
      (cancel/cancel-id! tracker 1 "stop")
      (.complete pending :suppressed)
      (is (= [[[:hook true false true] [:future "stop"]] nil] [@events @reply]))))

  (testing "sync completion cleans up tracker and late cancel is a no-op"
    (let [tracker (cancel/make-tracker)
          lifecycle (cancel/track! tracker 1)
          signal (cancel/cancelled-future lifecycle)
          res (cancel/run-cancellable lifecycle (constantly {:ok true}))
          late-cancel? (cancel/cancel-id! tracker 1 "too late")]
      (is (= {:res {:ok true}
              :in-flight {}
              :late-cancel? false
              :outcome ::pending}
             {:res res
              :in-flight (cancel/in-flight tracker)
              :late-cancel? late-cancel?
              :outcome (.getNow signal ::pending)}))))

  (testing "cancellation before the handler returns its future suppresses the reply immediately"
    (let [tracker (cancel/make-tracker)
          pending (CompletableFuture.)
          reply (cancel/run-cancellable (cancel/track! tracker 1) #(do (cancel/cancel-id! tracker 1) pending))]
      (is (= [nil false {}] [(.getNow ^CompletableFuture reply ::waiting) (.isDone pending) (cancel/in-flight tracker)]))))

  (testing "cancel removes entry before invoking callbacks and suppresses async response and errors"
    (let [tracker (cancel/make-tracker)
          pending-ok (CompletableFuture.)
          pending-err (CompletableFuture.)
          in-flight-during-cb (atom nil)
          ok (cancel/track! tracker 10)
          err (cancel/track! tracker 11)
          ok-signal (cancel/cancelled-future ok)
          err-signal (cancel/cancelled-future err)
          _ (.thenAccept ok-signal (fn [_] (reset! in-flight-during-cb (set (keys (cancel/in-flight tracker))))))
          reply-ok (cancel/run-cancellable ok (constantly pending-ok))
          reply-err (cancel/run-cancellable err (constantly pending-err))
          c1 (cancel/cancel-id! tracker 10 "user aborted")
          c2 (cancel/cancel-id! tracker 10 "duplicate")
          c3 (cancel/cancel-id! tracker 11)]
      (is (= [nil nil true true]
             [(.getNow ^CompletableFuture reply-ok ::waiting)
              (.getNow ^CompletableFuture reply-err ::waiting)
              (.complete pending-ok {:should-be :suppressed})
              (.completeExceptionally pending-err (ex-info "boom" {}))]))
      (is (= {:cancels [true false true]
              :in-flight-during-cb #{11}
              :in-flight {}
              :reply-ok nil
              :reply-err nil
              :reasons ["user aborted" "Client cancelled"]}
             {:cancels [c1 c2 c3]
              :in-flight-during-cb @in-flight-during-cb
              :in-flight (cancel/in-flight tracker)
              :reply-ok @reply-ok
              :reply-err @reply-err
              :reasons [(.getNow ok-signal ::pending) (.getNow err-signal ::pending)]}))))

  (testing "un-cancelled sync and async exceptions clean up tracker and propagate"
    (let [tracker (cancel/make-tracker)
          boom (ex-info "sync boom" {})
          async-boom (ex-info "async boom" {})
          sync-err (try
                     (cancel/run-cancellable (cancel/track! tracker 1) #(throw boom))
                     nil
                     (catch Throwable t t))
          async-fut (cancel/run-cancellable (cancel/track! tracker 2) #(CompletableFuture/failedFuture async-boom))
          async-err (try
                      (.join ^CompletableFuture async-fut)
                      nil
                      (catch CompletionException e (.getCause e)))]
      (is (= {:sync-err boom :async-err async-boom :in-flight {}}
             {:sync-err sync-err :async-err async-err :in-flight (cancel/in-flight tracker)}))))

  (testing "a handler cancelling its own future fails the reply without claiming request cancellation"
    (let [request (cancel/lifecycle)
          pending (CompletableFuture.)
          reply (cancel/run-cancellable request (constantly pending))]
      (.cancel pending false)
      (is (= [false false CancellationException]
             [(cancel/cancellation-claimed? request) (.isCancelled ^CompletableFuture reply)
              (try (.join ^CompletableFuture reply)
                   (catch CompletionException e (class (ex-cause e))))]))))

  (testing "cancel-all! cancels every tracked request and leaves tracker empty"
    (let [tracker (cancel/make-tracker)
          p1 (CompletableFuture.)
          p2 (CompletableFuture.)
          a (cancel/track! tracker "a")
          b (cancel/track! tracker "b")
          signals (mapv cancel/cancelled-future [a b])
          r1 (cancel/run-cancellable a (constantly p1))
          r2 (cancel/run-cancellable b (constantly p2))]
      (cancel/cancel-all! tracker "Session deleted")
      (.complete p1 :v1)
      (.complete p2 :v2)
      (is (= {:in-flight {}
              :replies [nil nil]
              :reasons ["Session deleted" "Session deleted"]}
             {:in-flight (cancel/in-flight tracker)
              :replies [@r1 @r2]
              :reasons (mapv #(.getNow ^CompletableFuture % ::pending) signals)}))))

  (testing "nil tracker or nil id skips reservation"
    (is (= [nil nil] [(cancel/track! nil 1) (cancel/track! (cancel/make-tracker) nil)])))

  (testing "a completion during cancellation cleanup cannot reply or remove a reused ID"
    (let [tracker (cancel/make-tracker)
          original (cancel/track! tracker 1)
          pending (CompletableFuture.)
          ;; Finish the handler during cleanup, before the transport reply settles.
          _ (cancel/on-cancel! original #(do (cancel/track! tracker 1)
                                             (.complete pending :late)))
          reply (cancel/run-cancellable original (constantly pending))]
      (cancel/cancel-id! tracker 1)
      (is (= [nil true {}]
             [(.getNow ^CompletableFuture reply ::waiting)
              (cancel/cancel-id! tracker 1)
              (cancel/in-flight tracker)])))))

(deftest stdio-duplicate-id-test
  (let [tracker (cancel/make-tracker)
        server (server/create-server {:server-info (server/server-info "Test" "1")
                                      :serde (charred/serde {})})
        conn (streams/connection server)
        original (cancel/track! tracker "a")
        signal (cancel/cancelled-future original)
        duplicate (streams/process conn (json/write-json-str {:jsonrpc "2.0" :id "a" :method "ping"}) tracker)]
    (is (= [{:jsonrpc "2.0" :id "a" :error {:code -32600 :message "Request ID already in use"}}
            {"a" original} true "stop" {}]
           [duplicate (cancel/in-flight tracker) (cancel/cancel-id! tracker "a" "stop")
            (.getNow signal ::pending) (cancel/in-flight tracker)]))))

(deftest delayed-cancellation-after-id-reuse-test
  (let [deferred (atom nil)
        capture (fn [request {:keys [requestId reason]}]
                  (reset! deferred #((::mcp/cancel-request request) requestId reason))
                  nil)
        method "notifications/cancelled"
        dispatch (-> (server/make-dispatch)
                     (assoc-in [:modern method] [capture :notification])
                     (assoc-in [:legacy method] [capture :notification]))
        server (server/create-server {:server-info (server/server-info "Test" "1")
                                      :serde (charred/serde {}) :dispatch dispatch})
        msg {:jsonrpc "2.0" :method method :params {:requestId 7 :reason "stop"}}
        check! (fn [tracker notify!]
                 (reset! deferred nil)
                 (let [original (cancel/track! tracker 7)]
                   (notify!)
                   (#'cancel/claim-finish! original))
                 (let [replacement (cancel/track! tracker 7)]
                   (is (= [false true] [(@deferred) (#'cancel/claim-finish! replacement)]))))]
    (testing "stdio"
      (let [tracker (cancel/make-tracker)]
        (check! tracker #(streams/process (streams/connection server) (json/write-json-str msg) tracker))))
    (testing "legacy HTTP"
      (let [sessions (legacy-http/memory-sessions-store)
            ss (legacy-http/add-session sessions (legacy-http/create-session server))
            req {:headers {"mcp-session-id" (::mcp/id @(:session ss))}}]
        (check! (:cancel-tracker ss) #(legacy-http/route-post req (assoc msg :item-type :notification)
                                                              sessions server false))))))

(deftest legacy-http-cancellation-and-delete-test
  (let [serde (charred/serde {})
        template (server/create-server {:server-info (server/server-info "Legacy" "1.0")
                                        :serde serde})
        sessions (legacy-http/memory-sessions-store)
        handler (http/ring-handler template {:legacy-sessions sessions})
        pending {"sync" (CompletableFuture.) "async" (CompletableFuture.) "delete" (CompletableFuture.)}
        reasons (zipmap (keys pending) (repeatedly promise))
        _ (server/add-tool template
                           (server/tool "wait" (server/obj-schema nil {:key (server/str-schema "k" nil)} [:key])
                                        (fn [exchange {:keys [key]}]
                                          (let [p (CompletableFuture.)]
                                            (.thenAccept (c/cancelled-future exchange)
                                                         #(deliver (reasons key) %))
                                            (.complete ^CompletableFuture (pending key) p)
                                            p))
                                        :description "Waits"))
        post-req (fn [sid body]
                   {:request-method :post
                    :headers (cond-> {"content-type" "application/json"
                                      "accept" "application/json, text/event-stream"
                                      "mcp-protocol-version" "2025-11-25"}
                               sid (assoc "mcp-session-id" sid))
                    :body (StringReader. (json/write-json-str (assoc body :jsonrpc "2.0")))})
        init-resp (handler (post-req nil {:id 1 :method "initialize"
                                          :params {:protocolVersion "2025-11-25"
                                                   :capabilities {}
                                                   :clientInfo {:name "c" :version "1"}}}))
        sid (get-in init-resp [:headers "Mcp-Session-Id"])
        _ (handler (post-req sid {:method "notifications/initialized"}))
        ss (legacy-http/get-session sessions sid)
        watches (atom 0)
        _ (add-watch (:session ss) ::watch (fn [_ _ _ _] (swap! watches inc)))
        start-sse (fn [id key sync?]
                    (let [req (post-req sid {:id id :method "tools/call"
                                             :params {:name "wait" :arguments {:key key}}})
                          resp (if sync?
                                 (handler req)
                                 (let [response (CompletableFuture.)]
                                   (handler req #(.complete response %) #(.completeExceptionally response %))
                                   (.get response 2 TimeUnit/SECONDS)))
                          closes (atom 0)
                          closed (promise)
                          os (proxy [ByteArrayOutputStream] [] (close [] (deliver closed (swap! closes inc))))
                          writing (future (ring/write-body-to-stream (:body resp) nil os) :done)]
                      {:writing writing :os os :closes closes :closed closed
                       :result (.get ^CompletableFuture (pending key) 2 TimeUnit/SECONDS)}))]
    (doseq [[id key sync?] [[10 "sync" true] [11 "async" false]]]
      (testing (str "notifications/cancelled releases the " key " POST while the handler is pending")
        (let [{:keys [writing os closes closed result]} (start-sse id key sync?)
              cancel-resp (handler (post-req sid {:method "notifications/cancelled"
                                                  :params {:requestId id :reason "stop"}}))]
          (try
            (is (= {:cancel-status 202 :reason "stop" :writing :done :pending? true
                    :closes 1 :active-post? false :in-flight {} :watches 0}
                   {:cancel-status (:status cancel-resp) :reason (deref (reasons key) 2000 ::timeout)
                    :writing (deref writing 2000 ::timeout) :pending? (not (.isDone ^CompletableFuture result))
                    :closes (deref closed 2000 ::timeout) :active-post? (sse/active-post-stream? ss)
                    :in-flight (cancel/in-flight (:cancel-tracker ss)) :watches @watches}))
            (finally (.complete ^CompletableFuture result "late result")))
          (is (= ["" 1] [(str os) @closes])))))

    (testing "DELETE session cancels remaining in-flight legacy HTTP requests"
      (let [{:keys [writing os result]} (start-sse 20 "delete" true)
            del-resp (handler {:request-method :delete
                               :headers {"mcp-session-id" sid
                                         "mcp-protocol-version" "2025-11-25"}})]
        (is (= "Session deleted" (deref (reasons "delete") 2000 ::timeout)))
        (.complete ^CompletableFuture result "too late")
        (is (= {:delete-status 200
                :writing :done :sse-body ""
                :in-flight {}}
               {:delete-status (:status del-resp)
                :writing (deref writing 2000 ::timeout) :sse-body (str os)
                :in-flight (cancel/in-flight (:cancel-tracker ss))}))))))
