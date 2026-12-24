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
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayOutputStream StringReader)
           (java.util.concurrent CompletableFuture CompletionException ConcurrentHashMap TimeUnit)))

(deftest request-cancellation-protocol-test
  (testing "nil implements Cancellation as an uncancellable no-op"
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
              :finish (cancel/claim-finish! nil)
              :hook-ran? @ran
              :run-res (cancel/run-cancellable nil (constantly :ok))
              :async-result (cancel/run-cancellable nil (constantly pending))}))))

  (testing "RequestCancellation runs on-cancel! hooks before completing future and releases references"
    (let [events (atom [])
          c (cancel/make-cancellation 1 "Default reason")
          fut (cancel/cancelled-future c)]
      (.thenAccept fut #(swap! events conj [:fut %]))
      (cancel/on-cancel! c #(swap! events conj :hook-1))
      (cancel/on-cancel! c #(swap! events conj :hook-2))
      (let [first-cancel (cancel/cancel! c)
            second-cancel (cancel/cancel! c "ignored")
            late-finish (cancel/claim-finish! c)]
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

  (testing "RequestCancellation releases references on finish and ignores later cancel or hooks"
    (let [events (atom [])
          c (cancel/make-cancellation 2 "Client disconnected")
          fut (cancel/cancelled-future c)]
      (cancel/on-cancel! c #(swap! events conj :hook))
      (let [finish1 (cancel/claim-finish! c)
            finish2 (cancel/claim-finish! c)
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

  (testing "RequestCancellation isolates throwing on-cancel! hooks and still completes future"
    (let [events (atom [])
          c (cancel/make-cancellation 3 "Client disconnected")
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
                   nil {::mcp/cancel-request (cancel/cancel-callback tracker id)} params))]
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
  (testing "Cancellation matches integer values across JSON decoders"
    (are [id other]
         (let [tracker (cancel/make-tracker)
               first-fut (cancel/cancelled-future (cancel/track! tracker id))
               callback (cancel/cancel-callback tracker other)
               second-fut (cancel/cancelled-future (cancel/track! tracker id))
               third-fut (cancel/cancelled-future (cancel/track! tracker id))]
           (callback id "callback")
           (cancel/cancel-request! tracker other second-fut "single")
           (cancel/cancel-id! tracker other "remaining")
           (= [["callback" "single" "remaining"] {}]
              [(mapv #(.getNow ^CompletableFuture % ::pending) [first-fut second-fut third-fut])
               (cancel/in-flight tracker)]))
      (int 1) 1
      1 (int 1)
      1N 1
      10000000000000000000N (biginteger 10000000000000000000N))))

(deftest track-dispatch-lifecycle-and-arbitration-test
  (testing "repeated finish claims preserve the outcome even after wire ID reuse"
    (let [tracker (cancel/make-tracker)
          finished (cancel/track! tracker 1)
          won? (cancel/claim-finish! finished)
          replacement (cancel/track! tracker 1)
          still-won? (cancel/claim-finish! finished)
          cancelled? (cancel/cancel-id! tracker 1)]
      (is (= {:original [true true] :cancelled? true :replacement [false false]}
             {:original [won? still-won?] :cancelled? cancelled?
              :replacement [(cancel/claim-finish! replacement) (cancel/claim-finish! replacement)]}))))

  (testing "Tracked cleanup hooks run before the cancellation future completes"
    (let [^ConcurrentHashMap tracker (cancel/make-tracker)
          pending (CompletableFuture.)
          events (atom [])
          reply (cancel/track-dispatch
                 tracker 1 (fn [^CompletableFuture fut]
                             (cancel/on-cancel! (.get tracker 1)
                                                #(swap! events conj [:hook (.isDone fut)]))
                             (.thenAccept fut #(swap! events conj [:future %]))
                             pending))]
      (cancel/cancel-id! tracker 1 "stop")
      (.complete pending :suppressed)
      (is (= [[[:hook false] [:future "stop"]] nil] [@events @reply]))))

  (testing "sync completion cleans up tracker and late cancel is a no-op"
    (let [tracker (cancel/make-tracker)
          seen-fut (atom nil)
          res (cancel/track-dispatch tracker 1
                                     (fn [fut]
                                       (reset! seen-fut fut)
                                       {:ok true}))
          late-cancel? (cancel/cancel-id! tracker 1 "too late")]
      (is (= {:res {:ok true}
              :in-flight {}
              :late-cancel? false
              :outcome ::pending}
             {:res res
              :in-flight (cancel/in-flight tracker)
              :late-cancel? late-cancel?
              :outcome (.getNow ^CompletableFuture @seen-fut ::pending)}))))

  (testing "cancellation before the handler returns its future suppresses the reply immediately"
    (let [tracker (cancel/make-tracker)
          pending (CompletableFuture.)
          reply (cancel/track-dispatch tracker 1 (fn [_] (cancel/cancel-id! tracker 1) pending))]
      (is (= [nil false {}] [(.getNow ^CompletableFuture reply ::waiting) (.isDone pending) (cancel/in-flight tracker)]))))

  (testing "cancel removes entry before invoking callbacks and suppresses async response and errors"
    (let [tracker (cancel/make-tracker)
          pending-ok (CompletableFuture.)
          pending-err (CompletableFuture.)
          in-flight-during-cb (atom nil)
          futs (atom {})
          reply-ok (cancel/track-dispatch tracker 10
                                          (fn [^CompletableFuture fut]
                                            (swap! futs assoc 10 fut)
                                            (.thenAccept fut (fn [_] (reset! in-flight-during-cb (cancel/in-flight tracker))))
                                            pending-ok))
          reply-err (cancel/track-dispatch tracker 11
                                           (fn [^CompletableFuture fut]
                                             (swap! futs assoc 11 fut)
                                             pending-err))
          c1 (cancel/cancel-id! tracker 10 "user aborted")
          c2 (cancel/cancel-id! tracker 10 "duplicate")
          c3 (cancel/cancel-id! tracker 11)]
      (is (= [nil nil true true]
             [(.getNow ^CompletableFuture reply-ok ::waiting)
              (.getNow ^CompletableFuture reply-err ::waiting)
              (.complete pending-ok {:should-be :suppressed})
              (.completeExceptionally pending-err (ex-info "boom" {}))]))
      (is (= {:cancels [true false true]
              :in-flight-during-cb {11 (@futs 11)}
              :in-flight {}
              :reply-ok nil
              :reply-err nil
              :reasons ["user aborted" "Client cancelled"]}
             {:cancels [c1 c2 c3]
              :in-flight-during-cb @in-flight-during-cb
              :in-flight (cancel/in-flight tracker)
              :reply-ok @reply-ok
              :reply-err @reply-err
              :reasons [(.getNow ^CompletableFuture (@futs 10) ::pending)
                        (.getNow ^CompletableFuture (@futs 11) ::pending)]}))))

  (testing "un-cancelled sync and async exceptions clean up tracker and propagate"
    (let [tracker (cancel/make-tracker)
          boom (ex-info "sync boom" {})
          async-boom (ex-info "async boom" {})
          sync-err (try
                     (cancel/track-dispatch tracker 1 (fn [_] (throw boom)))
                     nil
                     (catch Throwable t t))
          async-fut (cancel/track-dispatch tracker 2 (fn [_] (CompletableFuture/failedFuture async-boom)))
          async-err (try
                      (.join ^CompletableFuture async-fut)
                      nil
                      (catch CompletionException e (.getCause e)))]
      (is (= {:sync-err boom :async-err async-boom :in-flight {}}
             {:sync-err sync-err :async-err async-err :in-flight (cancel/in-flight tracker)}))))

  (testing "cancel-all! cancels every tracked request and leaves tracker empty"
    (let [tracker (cancel/make-tracker)
          p1 (CompletableFuture.)
          p2 (CompletableFuture.)
          futs (atom [])
          r1 (cancel/track-dispatch tracker "a" (fn [fut] (swap! futs conj fut) p1))
          r2 (cancel/track-dispatch tracker "b" (fn [fut] (swap! futs conj fut) p2))]
      (cancel/cancel-all! tracker "Session deleted")
      (.complete p1 :v1)
      (.complete p2 :v2)
      (is (= {:in-flight {}
              :replies [nil nil]
              :reasons ["Session deleted" "Session deleted"]}
             {:in-flight (cancel/in-flight tracker)
              :replies [@r1 @r2]
              :reasons (mapv #(.getNow ^CompletableFuture % ::pending) @futs)}))))

  (testing "nil tracker or nil id runs dispatch directly with nil future"
    (let [seen (atom [])]
      (is (= {:r1 :a :r2 :b :seen [nil nil]}
             {:r1 (cancel/track-dispatch nil 1 #(do (swap! seen conj %) :a))
              :r2 (cancel/track-dispatch (cancel/make-tracker) nil #(do (swap! seen conj %) :b))
              :seen @seen}))))

  (testing "duplicate wire IDs stay independently tracked until each finishes or is cancelled"
    (let [tracker (cancel/make-tracker)
          p1 (CompletableFuture.)
          p2 (CompletableFuture.)
          p3 (CompletableFuture.)
          futs (atom [])
          r1 (cancel/track-dispatch tracker 1 (fn [fut] (swap! futs conj fut) p1))
          r2 (cancel/track-dispatch tracker 1 (fn [fut] (swap! futs conj fut) p2))
          r3 (cancel/track-dispatch tracker 1 (fn [fut] (swap! futs conj fut) p3))
          [f1 f2 f3] @futs
          during-all (cancel/in-flight tracker)]
      ;; Middle request completes normally: only f2 is removed; f1 and f3 stay tracked.
      (.complete p2 :ok2)
      (let [after-p2 (cancel/in-flight tracker)]
        ;; First request completes normally: only f1 is removed; f3 stays tracked as single entry.
        (.complete p1 :ok1)
        (let [after-p1 (cancel/in-flight tracker)
              cancelled? (cancel/cancel-id! tracker 1 "stop remaining")]
          (.complete p3 :suppressed)
          (is (= {:during-all {1 [f1 f2 f3]}
                  :after-p2 {1 [f1 f3]}
                  :after-p1 {1 f3}
                  :cancelled? true
                  :in-flight {}
                  :replies [:ok1 :ok2 nil]
                  :outcomes [::pending ::pending "stop remaining"]}
                 {:during-all during-all
                  :after-p2 after-p2
                  :after-p1 after-p1
                  :cancelled? cancelled?
                  :in-flight (cancel/in-flight tracker)
                  :replies [@r1 @r2 @r3]
                  :outcomes (mapv #(.getNow ^CompletableFuture % ::pending) [f1 f2 f3])}))))))

  (testing "cancel-id! cancels every concurrent request sharing a duplicate wire ID"
    (let [tracker (cancel/make-tracker)
          p1 (CompletableFuture.)
          p2 (CompletableFuture.)
          futs (atom [])
          r1 (cancel/track-dispatch tracker 9 (fn [fut] (swap! futs conj fut) p1))
          r2 (cancel/track-dispatch tracker 9 (fn [fut] (swap! futs conj fut) p2))
          cancelled? (cancel/cancel-id! tracker 9 "abort both")]
      (.complete p1 :v1)
      (.complete p2 :v2)
      (is (= {:cancelled? true
              :in-flight {}
              :replies [nil nil]
              :reasons ["abort both" "abort both"]}
             {:cancelled? cancelled?
              :in-flight (cancel/in-flight tracker)
              :replies [@r1 @r2]
              :reasons (mapv #(.getNow ^CompletableFuture % ::pending) @futs)})))))

(deftest delayed-cancellation-after-id-reuse-test
  (let [deferred (atom nil)
        capture (fn [_ req-meta {:keys [requestId reason]}]
                  (reset! deferred #((::mcp/cancel-request req-meta) requestId reason))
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
                   (cancel/claim-finish! original))
                 (let [replacement (cancel/track! tracker 7)]
                   (is (= [false true] [(@deferred) (cancel/claim-finish! replacement)]))))]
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
