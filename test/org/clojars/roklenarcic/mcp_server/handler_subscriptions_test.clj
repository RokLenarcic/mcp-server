(ns org.clojars.roklenarcic.mcp-server.handler-subscriptions-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.notify :as notify]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry :as reg]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture CountDownLatch Executor Executors TimeUnit)))

(defn- context
  ([] (context {}))
  ([opts]
   (server/create-server
    (merge {:server-info (server/server-info "S" "1")
            :serde (json/serde {})
            :tools [(server/tool "t" (server/obj-schema nil {} []) (fn [_ _] "ok"))]}
           opts))))

(defn- resource-context
  ([] (resource-context {}))
  ([opts]
   (let [ctx (context opts)]
     (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
     {:ctx ctx :reg (:subscriptions ctx)})))

(defn- manual-mailbox
  ([] (manual-mailbox 16))
  ([buffer-size]
   (let [written (atom [])
         in-flight (atom nil)
         take-write! #(first (reset-vals! in-flight nil))
         step! (fn []
                 (when-let [{:keys [succeed]} (take-write!)]
                   (succeed)
                   true))
         mb (mailbox/create {:write-async-fn (fn [payload succeed fail]
                                               (if (some? payload)
                                                 (do (swap! written conj payload)
                                                     (reset! in-flight {:succeed succeed :fail fail}))
                                                 (succeed)))
                             :buffer-size buffer-size})]
     {:mb mb
      :written written
      :step! step!
      :fail! (fn [error] ((:fail (take-write!)) error))
      :drain-all! (fn [] (while (step!)))})))

(defn- listen
  ([context sender] (listen context sender nil))
  ([context sender cancellation]
   (subscriptions/listen (request/with-lifecycle
                           {:server context :id 7 ::mcp/stream-connection (streams/connection context sender {})}
                           cancellation)
                         {:notifications {:toolsListChanged true}})))

(defn- stale-registry [snapshot]
  (let [reg (subscriptions/registry)]
    (run! #(reg/index-add-locked! reg %) snapshot)
    reg))

(deftest failed-delivery-test
  (doseq [[stage fail-at] [[:acknowledgement 1] [:notification 2]]]
    (testing (str "failure during " (name stage))
      (let [ctx (context)
            reg (:subscriptions ctx)
            calls (atom 0)
            done (listen ctx (fn [_]
                               (when (= fail-at (swap! calls inc))
                                 (throw (ex-info "Disconnected" {})))))]
        (when (= stage :notification) (subscriptions/notify-list-changed reg :tools))
        (is (= {:result (c/internal-error "Failed to deliver subscription notification")
                :listeners []}
               {:result (deref done 1000 ::timeout) :listeners (subscriptions/listeners reg)}))))))

(deftest stdio-queued-failure-is-local-to-the-listener-test
  (doseq [failure [:serialize :write]]
    (testing (name failure)
      (let [base (json/serde {})
            serde (reify ser/Serializer
                    (serialize [_ msg]
                      (when (and (= failure :serialize)
                                 (= 2 (get-in msg [:params :_meta era/meta-subscription-id])))
                        (throw (ex-info "Cannot serialize" {})))
                      (ser/serialize base msg))
                    (deserialize [_ s] (ser/deserialize base s)))
            ctx (context {:serde serde :executor nil})
            entered (promise)
            release (promise)
            frames (atom [])
            send! (fn [s]
                    (let [{:keys [method params]} (ser/deserialize base s)
                          id (era/meta-get (:_meta params) era/meta-subscription-id)]
                      (when (= 1 id)
                        (deliver entered (Thread/currentThread))
                        (deref release 5000 nil))
                      (when (and (= failure :write) (= 2 id)) (throw (IOException. "Write failed")))
                      (swap! frames conj [id method (Thread/currentThread)])))
            conn (streams/connection ctx send! {})
            open! #(subscriptions/listen {:server ctx :id % ::mcp/stream-connection conn}
                                         {:notifications {:toolsListChanged true}})
            first-open (future (open! 1))]
        (try
          (let [writer (deref entered 2000 nil)
                broken (open! 2)
                healthy (open! 3)]
            ;; Both acks queue behind the first writer. The failed ticket must
            ;; neither fail the drain owner nor discard the following ticket.
            (is (= [true []] [(some? writer) @frames]))
            (deliver release true)
            (let [first-done (deref first-open 2000 ::timeout)
                  ack "notifications/subscriptions/acknowledged"
                  update "notifications/tools/list_changed"]
              (server/notify-list-changed ctx :tools)
              (is (= [[[1 ack writer] [3 ack writer]]
                      #{[1 update (Thread/currentThread)] [3 update (Thread/currentThread)]}]
                     [(take 2 @frames) (set (drop 2 @frames))]))
              (streams/close-connection! conn)
              (is (= [{:_meta {era/meta-subscription-id 1}}
                      (c/internal-error "Failed to deliver subscription notification")
                      {:_meta {era/meta-subscription-id 3}}]
                     (mapv #(deref % 1000 ::timeout) [first-done broken healthy])))))
          (finally
            (deliver release true)
            (streams/close-connection! conn)))))))

(deftest listener-removal-precedes-application-cancellation-test
  (let [ctx (context)
        cancellation (cancel/lifecycle)
        sent (atom [])
        done (listen ctx #(swap! sent conj (:method (ser/deserialize (:serde @ctx) %))) cancellation)
        request (:request (first (server/subscription-listeners ctx)))
        callback (.thenApply (c/cancelled-future request)
                             (fn [_]
                               (server/notify-list-changed ctx :tools)
                               (count (server/subscription-listeners ctx))))]
    (cancel/cancel! cancellation)
    (is (= [0 nil ["notifications/subscriptions/acknowledged"]]
           [(deref callback 1000 ::timeout) (deref done 1000 ::timeout) @sent]))))

(deftest stdio-cancellation-with-stalled-writer-test
  (let [ctx (context {:max-subscription-listeners 2})
        entered (promise)
        release (promise)
        frames (atom [])
        send! (fn [s]
                (deliver entered true)
                (deref release 5000 nil)
                (let [{:keys [method params]} (ser/deserialize (:serde @ctx) s)]
                  (swap! frames conj [(era/meta-get (:_meta params) era/meta-subscription-id) method])))
        conn (streams/connection ctx send! {})
        mb (::mcp/outbound-mailbox @conn)
        open! (fn [id cancellation]
                (subscriptions/listen {:server ctx :id id ::mcp/stream-connection conn
                                       :lifecycle cancellation}
                                      {:notifications {:toolsListChanged true}}))
        opening (future (open! 1 (cancel/lifecycle)))]
    (try
      (is (true? (deref entered 2000 nil)))
      (dotimes [i 20]
        (let [cancellation (cancel/lifecycle)]
          (open! (+ 2 i) cancellation)
          (cancel/cancel! cancellation "Cancelled")))
      ;; The inline drain is still inside send!, so no other thread can pop tickets.
      (is (= [[1] 0]
             [(mapv :subscription-id (subscriptions/listeners (:subscriptions ctx)))
              (.size (.-queue ^org.clojars.roklenarcic.mcp_server.mailbox.Mailbox mb))]))
      (server/notify-list-changed ctx :tools)
      (deliver release true)
      (deref opening 2000 ::timeout)
      (is (= [[1 "notifications/subscriptions/acknowledged"]
              [1 "notifications/tools/list_changed"]] @frames))
      (finally
        (deliver release true)
        (streams/close-connection! conn)))))

(deftest listener-admission-test
  (let [ctx (context {:max-subscription-listeners 1})
        reg (:subscriptions ctx)
        entered (promise)
        release (CountDownLatch. 1)
        sent (atom [])
        opening (future (listen ctx (fn [_]
                                      (deliver entered true)
                                      (.await release 5 TimeUnit/SECONDS))))]
    (try
      (is (= true (deref entered 2000 ::timeout)))
      (testing "a second listener cannot claim the reserved slot, even while the first acknowledgement is blocked"
        (let [rejected (future (listen ctx #(swap! sent conj %)))]
          (is (= {:result (c/->JSONRPCError -32000 "Subscription listener capacity reached" {:limit 1})
                  :active 1 :sent []}
                 {:result (deref rejected 2000 ::timeout)
                  :active (count (subscriptions/listeners reg)) :sent @sent}))))
      (finally (.countDown release)))
    (let [done (deref opening 2000 ::timeout)]
      (server/stop-subscriptions ctx)
      (is (= {:_meta {era/meta-subscription-id 7}} (deref done 2000 ::timeout))))
    (let [replacement (listen ctx #(swap! sent conj %))]
      (is (= {:admitted? true :acknowledged 1}
             {:admitted? (instance? CompletableFuture replacement) :acknowledged (count @sent)}))
      (server/stop-subscriptions ctx))))

(deftest listener-slot-reuse-test
  (doseq [end [:cancel :failed-ack]]
    (let [ctx (context {:max-subscription-listeners 1})
          reg (:subscriptions ctx)
          cancellation (cancel/lifecycle)
          done (listen ctx (if (= end :failed-ack) #(throw (ex-info "Disconnected" {})) identity) cancellation)]
      (when (= end :cancel) (cancel/cancel! cancellation "Disconnected"))
      (deref done 2000 ::timeout)
      (let [replacement (listen ctx identity)]
        (is (= {:admitted? true :active 1}
               {:admitted? (instance? CompletableFuture replacement)
                :active (count (subscriptions/listeners reg))})))
      (server/stop-subscriptions ctx))))

(deftest listener-uri-limit-test
  (let [{:keys [ctx]} (resource-context {:max-subscription-uris 2})
        sent (atom [])
        uri "file:///a"
        mb (mailbox/create {:write-fn #(swap! sent conj %)})
        invoke #(subscriptions/listen {:server ctx :id 7 ::mcp/outbound-mailbox mb}
                                      {:notifications %})]
    (is (= {:result (c/invalid-params "Too many resource URIs in subscription" {:limit 2}) :sent []}
           {:result (invoke {:resourceSubscriptions [uri uri uri]}) :sent @sent}))
    (let [done (invoke {"resourceSubscriptions" [uri uri]
                        :toolsListChanged false
                        :other/resourceSubscriptions ["file:///ignored" uri uri]})]
      (is (= {:admitted? true :uris [uri]}
             {:admitted? (instance? CompletableFuture done)
              :uris (get-in (ser/deserialize (:serde @ctx) (first @sent))
                            [:params :notifications :resourceSubscriptions])})))
    (testing "resourceSubscriptions must contain non-blank strings"
      (let [before (count @sent)]
        (are [bad-uris] (= (c/invalid-params "Subscription resourceSubscriptions must be an array of non-blank strings")
                           (invoke {:resourceSubscriptions bad-uris}))
          "file:///a"
          123
          {:uri "file:///a"}
          false
          ["file:///a" 123]
          [""]
          [uri " \t"]
          [nil])
        (is (= before (count @sent)))))
    (server/stop-subscriptions ctx)))

(deftest listener-list-changed-flags-test
  (let [ctx (context)
        sent (atom [])
        mb (mailbox/create {:write-fn #(swap! sent conj %)})]
    (are [k value] (= (c/invalid-params (str "Subscription " (name k) " must be a boolean"))
                      (subscriptions/listen {:server ctx :id 7 ::mcp/outbound-mailbox mb}
                                            {:notifications {k value}}))
      "toolsListChanged" "true"
      :promptsListChanged 1
      "resourcesListChanged" nil)
    (is (= [[] []] [@sent (subscriptions/listeners (:subscriptions ctx))]))))

(deftest opening-shutdown-race-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        entered (promise)
        release (CountDownLatch. 1)
        opening (future (listen ctx (fn [_]
                                      (deliver entered true)
                                      (.await release 5 TimeUnit/SECONDS))))
        _ (is (= true (deref entered 1000 ::timeout)))
        closing-started (promise)
        closing (future (deliver closing-started true) (subscriptions/close-all reg))]
    (try
      @closing-started
      (.countDown release)
      (let [done (deref opening 1000 ::timeout)]
        (is (= {:closed nil
                :result {:_meta {era/meta-subscription-id 7}}
                :listeners []}
               {:closed (deref closing 1000 ::timeout)
                :result (deref done 1000 ::timeout)
                :listeners (subscriptions/listeners reg)})))
      (finally (.countDown release)))))

(deftest closing-listener-with-pending-delivery-test
  (doseq [outcome [:closed :error :cancelled]]
    (testing (name outcome)
      (let [cancellation (cancel/lifecycle)
            error (c/internal-error "Revoked")
            ctx (context)
            reg (:subscriptions ctx)
            ack-entered (promise)
            ack-release (CountDownLatch. 1)
            calls (atom 0)
            opening (future (listen ctx (fn [_]
                                          (swap! calls inc)
                                          (deliver ack-entered true)
                                          (.await ack-release 5 TimeUnit/SECONDS))
                                    cancellation))]
        (try
          (is (= true (deref ack-entered 1000 ::timeout)))
          (let [listener (first (subscriptions/listeners reg))
                ^CompletableFuture done (:done listener)
                completed (.thenApply done (fn [result]
                                             [result (mailbox/open? (:mailbox listener))
                                              (subscriptions/listeners reg)]))]
            (subscriptions/notify-list-changed reg :tools)
            (if (= outcome :cancelled)
              (cancel/cancel! cancellation "Disconnected")
              (server/close-subscriptions ctx (constantly true) {:error (when (= outcome :error) error)}))
            (let [pending? (not (.isDone done))]
              (.countDown ack-release)
              (deref opening 1000 ::timeout)
              (is (= [(not= outcome :cancelled) 1
                      [(case outcome
                         :closed {:_meta {era/meta-subscription-id 7}}
                         :error error
                         :cancelled nil)
                       true []]]
                     [pending? @calls (deref completed 1000 ::timeout)]))))
          (finally (.countDown ack-release)))))))

(deftest ended-listener-snapshot-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        sent (atom [])
        done (listen ctx #(swap! sent conj %))
        stale-reg (stale-registry (subscriptions/listeners reg))]
    (subscriptions/close-all reg)
    (subscriptions/notify-list-changed stale-reg :tools)
    (is (= {:done? true :sent-count 1 :listeners []}
           {:done? (.isDone ^CompletableFuture done)
            :sent-count (count @sent)
            :listeners (subscriptions/listeners reg)}))))

(deftest legacy-session-isolation-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        sent (atom [])
        done (listen ctx #(swap! sent conj %))
        session (:session (legacy-http/create-session ctx))]
    (notify/list-changed session :resources)
    (server/stop-subscriptions session)
    (is (= {:legacy-registry nil :modern-open? true :sent-count 1}
           {:legacy-registry (::mcp/subscriptions @session)
            :modern-open? (not (.isDone ^CompletableFuture done))
            :sent-count (count @sent)}))
    (subscriptions/close-all reg)))

(deftest cancellation-before-registration-never-registers-test
  (testing "request cancelled during on-subscribe never registers or sends an acknowledgement"
    (let [cancellation (cancel/lifecycle)
          puts (atom 0)
          orig-add reg/index-add-locked!
          ctx (context {:on-subscribe (fn [_ accepted]
                                        (cancel/cancel! cancellation "Disconnected")
                                        accepted)})
          reg (:subscriptions ctx)
          sent (atom [])]
      (with-redefs-fn {#'reg/index-add-locked!
                       (fn [r l]
                         (swap! puts inc)
                         (orig-add r l))}
        (fn []
          (let [done (listen ctx #(swap! sent conj %) cancellation)]
            (is (= {:result nil :puts 0 :listeners [] :sent []}
                   {:result (deref done 1000 ::timeout)
                    :puts @puts
                    :listeners (subscriptions/listeners reg)
                    :sent @sent})))))))

  (testing "already-closed shared mailbox is never registered"
    (let [ctx (context)
          reg (:subscriptions ctx)
          sent (atom [])
          mb (mailbox/create {:write-fn #(swap! sent conj %)})]
      (mailbox/abort! mb nil)
      (let [done (subscriptions/listen {:server ctx :id 7 ::mcp/outbound-mailbox mb ::mcp/outbound-batch? true}
                                       {:notifications {:toolsListChanged true}})]
        (is (= {:result nil :listeners [] :sent []}
               {:result (deref done 1000 ::timeout)
                :listeners (subscriptions/listeners reg)
                :sent @sent}))))))

(deftest pending-stdio-listener-after-eof-test
  (doseq [stage [:queued :on-subscribe]]
    (testing (name stage)
      (let [entered (promise)
            detached (promise)
            pause! (fn [at]
                     (when (= stage at)
                       (deliver entered true)
                       (deref detached 5000 nil)))
            ctx (context {:executor (reify Executor
                                      (execute [_ task]
                                        (future (pause! :queued) (.run ^Runnable task))))
                          :on-subscribe (fn [_ accepted] (pause! :on-subscribe) accepted)})
            close! streams/close-connection!]
        (with-redefs [streams/close-connection! (fn [conn] (close! conn) (deliver detached conn))]
          (let [{:keys [stdin stdout runner]} (test-in/create-server ctx {})]
            (with-open [out stdout]
              (with-open [in stdin]
                (test-in/print-req in "subscriptions/listen" {:_meta (test-in/modern-meta)} 7)
                (is (deref entered 2000 false)))
              (let [finished (deref runner 2000 ::timeout)]
                (is (= {:finished nil :sender nil :listeners []
                        :frames [{:jsonrpc "2.0" :id 7
                                  :result {:resultType "complete"
                                           :_meta {era/meta-subscription-id 7
                                                   era/meta-server-info {:name "S" :version "1"}}}}]}
                       {:finished finished
                        :sender (some-> (deref detached 0 nil) deref ::mcp/send-to-client)
                        :listeners (subscriptions/listeners (:subscriptions ctx))
                        :frames (when (nil? finished)
                                  (mapv #(ser/deserialize (:serde @ctx) %) (line-seq out)))}))))))))))

(deftest stream-without-subscription-support-test
  (is (= (c/internal-error "Subscriptions are not available on this transport")
         (listen (context) nil))))

(deftest notification-mode-listen-rejected-on-stdio-test
  (let [ctx (context)
        output (ByteArrayOutputStream.)
        message (str "{\"jsonrpc\":\"2.0\",\"method\":\"subscriptions/listen\","
                     "\"params\":{\"notifications\":{\"toolsListChanged\":true},"
                     "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                     "\"io.modelcontextprotocol/clientCapabilities\":{}}}}\n")]
    (streams/run ctx (ByteArrayInputStream. (.getBytes message "UTF-8")) output {})
    (is (= {:output "" :listeners []}
           {:output (.toString output "UTF-8")
            :listeners (subscriptions/listeners (:subscriptions ctx))}))))

(deftest close-all-completes-outside-listener-lock-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        sent (atom [])
        notify-finished (promise)
        done (listen ctx #(swap! sent conj %))
        stale-reg (stale-registry (subscriptions/listeners reg))]
    ;; Running notify on another thread during completion would deadlock
    ;; if close-all still held the listener lock while calling .complete.
    (.thenRun ^CompletableFuture done
              #(let [other (future (subscriptions/notify-list-changed stale-reg :tools) :ok)]
                 (deliver notify-finished (deref other 1000 ::deadlock))))
    (subscriptions/close-all reg)
    (is (= {:notify :ok :sent-count 1 :listeners []}
           {:notify (deref notify-finished 1000 ::timeout)
            :sent-count (count @sent)
            :listeners (subscriptions/listeners reg)}))))

(deftest failed-delivery-completes-outside-listener-lock-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        calls (atom 0)
        notify-finished (promise)
        done (listen ctx (fn [_]
                           (when (> (swap! calls inc) 1)
                             (throw (ex-info "Broken" {})))))
        stale-reg (stale-registry (subscriptions/listeners reg))]
    (.thenRun ^CompletableFuture done
              #(let [other (future (subscriptions/notify-list-changed stale-reg :tools) :ok)]
                 (deliver notify-finished (deref other 1000 ::deadlock))))
    (subscriptions/notify-list-changed reg :tools)
    (is (= {:notify :ok :calls 2 :listeners []}
           {:notify (deref notify-finished 1000 ::timeout)
            :calls @calls
            :listeners (subscriptions/listeners reg)}))))

(deftest close-all-releases-capacity-before-completion-test
  (let [ctx (context {:max-subscription-listeners 1})
        reg (:subscriptions ctx)
        done (listen ctx identity)
        sent (atom [])
        replacement (.thenApply ^CompletableFuture done (fn [_] (listen ctx #(swap! sent conj %))))]
    (subscriptions/close-all reg)
    (subscriptions/notify-list-changed reg :tools)
    (subscriptions/close-all reg)
    (is (= [{:_meta {era/meta-subscription-id 7}} 2 []]
           [(deref @replacement 1000 ::timeout) (count @sent) (subscriptions/listeners reg)]))))

(defn- modern-listen [ctx {::mcp/keys [request-id send-to-client] :keys [user]} notifications]
  ((h.modern/wrap-modern-request subscriptions/listen)
   {:server ctx :id request-id :transport-meta {:user user}
    ::mcp/send-to-client send-to-client
    ::mcp/outbound-mailbox (mailbox/create {:write-fn send-to-client})}
   {:notifications notifications :_meta (test-in/modern-meta)}))

(defn- decode-methods [ctx messages]
  (let [serde (mcp/serde @ctx)]
    (mapv (fn [m]
            (let [{:keys [method params]} (ser/deserialize serde m)]
              (cond-> {:method method}
                (:uri params) (assoc :uri (:uri params))
                (:notifications params) (assoc :notifications (:notifications params)))))
          messages)))

(deftest on-subscribe-admission-filtering-and-rejection-test
  (let [{:keys [ctx]} (resource-context
                       {mcp/on-subscribe
                        (fn [req accepted]
                          (case (:user (c/transport-meta req))
                            :banned (c/->JSONRPCError -32001 "Forbidden" nil)
                            :alice (update accepted "resourceSubscriptions"
                                           (fn [uris] (filterv #(= "file:///public" %) uris)))))})
        alice-sent (atom [])
        banned-sent (atom [])
        banned (modern-listen ctx {::mcp/request-id 1 ::mcp/send-to-client #(swap! banned-sent conj %) :user :banned}
                              {:toolsListChanged true :resourceSubscriptions ["file:///public"]})
        alice (modern-listen ctx {::mcp/request-id 2 ::mcp/send-to-client #(swap! alice-sent conj %) :user :alice}
                             {:toolsListChanged true :resourceSubscriptions ["file:///public" "file:///secret"]})]
    (server/notify-resource-changed ctx "file:///public")
    (server/notify-resource-changed ctx "file:///secret")
    (server/stop-subscriptions ctx)
    (is (= {:banned-result (c/->JSONRPCError -32001 "Forbidden" nil)
            :banned-sent []
            :alice-sub-id 2
            :alice-events [{:method "notifications/subscriptions/acknowledged"
                            :notifications {:toolsListChanged true :resourceSubscriptions ["file:///public"]}}
                           {:method "notifications/resources/updated" :uri "file:///public"}]
            :listeners []}
           {:banned-result banned
            :banned-sent @banned-sent
            :alice-sub-id (get-in (deref alice 1000 ::timeout) [:_meta era/meta-subscription-id])
            :alice-events (decode-methods ctx @alice-sent)
            :listeners (subscriptions/listeners (:subscriptions ctx))}))))

(deftest invalid-subscription-hook-results-do-not-register-test
  (let [attempt (fn [filter-uris on-subscribe]
                  (let [provider (reify
                                   resources/Resources
                                   (read-resource [_ _ _] nil)
                                   resources/ResourceSubscriptions
                                   (supports-subscriptions? [_] true)
                                   (filter-subscriptions [_ _ uris] (filter-uris uris)))
                        ctx (context {:resources-provider provider :on-subscribe on-subscribe})
                        sent (atom [])]
                    (try
                      [(modern-listen ctx {::mcp/request-id 1 ::mcp/send-to-client #(swap! sent conj %)}
                                      {:resourceSubscriptions ["file:///public" "file:///private"]})
                       @sent
                       (server/subscription-listeners ctx)]
                      (finally (server/stop-subscriptions ctx)))))
        unexpected-admission (fn [_ _] (throw (AssertionError. "Admission should not run after provider rejection")))
        public-only (constantly ["file:///public"])
        provider-error "filter-subscriptions must return a sequential subset of the requested URI strings or a JSONRPCError"
        admission-type-error ":on-subscribe must return a map or a JSONRPCError"
        admission-uri-error ":on-subscribe must return a sequential subset of the accepted resource URI strings"]
    (are [filter-uris on-subscribe message]
         (= [(c/internal-error message) [] []] (attempt filter-uris on-subscribe))
      (constantly nil) unexpected-admission provider-error
      (constantly #{"file:///public"}) unexpected-admission provider-error
      (constantly [42]) unexpected-admission provider-error
      (constantly ["file:///unrequested"]) unexpected-admission provider-error
      public-only (constantly nil) admission-type-error
      public-only (constantly false) admission-type-error
      public-only (constantly {:resourceSubscriptions #{"file:///public"}}) admission-uri-error
      public-only (constantly {:resourceSubscriptions ["file:///private"]}) admission-uri-error
      public-only (fn [_ accepted] (assoc accepted "toolsListChanged" true))
      ":on-subscribe must return a subset of the accepted notifications")))

(deftest delivery-time-eligibility-and-revocation-actions-test
  (let [decisions (atom {:alice :allow :bob :skip :carol :unsubscribe :dave :close})
        {:keys [ctx]} (resource-context
                       {mcp/can-receive-event?
                        (fn [listener event]
                          (let [user (:user (c/transport-meta (:request listener)))]
                            (if (= :secret (:visibility (:meta event)))
                              (get @decisions user :skip)
                              :allow)))})
        sent {:alice (atom []) :bob (atom []) :carol (atom []) :dave (atom [])}
        open (fn [id user]
               (modern-listen ctx {::mcp/request-id id ::mcp/send-to-client #(swap! (sent user) conj %) :user user}
                              {:resourceSubscriptions ["file:///doc"]}))
        futs {:alice (open 1 :alice) :bob (open 2 :bob) :carol (open 3 :carol) :dave (open 4 :dave)}]
    ;; First event with :visibility :secret exercises :allow, :skip, :unsubscribe, :close
    (server/notify-resource-changed ctx "file:///doc" {:meta {:visibility :secret}})
    ;; Second public event: alice and bob still receive; carol was unsubscribed; dave was closed.
    (server/notify-resource-changed ctx "file:///doc" {:meta {:visibility :public}})
    (let [dave-done? (.isDone ^CompletableFuture (:dave futs))
          carol-done? (.isDone ^CompletableFuture (:carol futs))
          remaining (into {} (map (juxt :subscription-id :accepted)) (server/subscription-listeners ctx))]
      (server/stop-subscriptions ctx)
      (is (= {:dave-closed? true
              :carol-still-open? true
              :remaining-before-stop {1 {"resourceSubscriptions" #{"file:///doc"}}
                                      2 {"resourceSubscriptions" #{"file:///doc"}}
                                      3 {"resourceSubscriptions" #{}}}
              :counts {:alice 3 :bob 2 :carol 1 :dave 1}}
             {:dave-closed? dave-done?
              :carol-still-open? (not carol-done?)
              :remaining-before-stop remaining
              :counts (update-vals sent #(count @%))})))))

(deftest throwing-eligibility-skips-only-one-delivery-test
  (doseq [trigger [:explicit :watch]]
    (testing (name trigger)
      (let [failed-id (atom nil)
            received (atom [])
            watched-tools (atom nil)
            ctx (context {mcp/can-receive-event?
                          (fn [{:keys [subscription-id]} _]
                            ;; Fail the first check regardless of registry iteration order.
                            (when (compare-and-set! failed-id nil subscription-id)
                              (throw (ex-info "Eligibility check unavailable" {})))
                            :allow)})]
        (try
          (run! (fn [id]
                  (modern-listen ctx {::mcp/request-id id ::mcp/send-to-client (fn [_] (swap! received conj id))}
                                 {:toolsListChanged true}))
                [1 2])
          (reset! received []) ; Drop the acknowledgement frames.
          (add-watch (:definition ctx) ::observe-tools (fn [_ _ _ new]
                                                         (reset! watched-tools (set (keys (get-in new [:handlers :tools]))))))
          (case trigger
            :explicit (server/notify-list-changed ctx :tools)
            :watch (server/add-tool ctx (server/tool "new" (server/obj-schema nil {} []) (fn [_ _] "ok") :description "d")))
          (let [first-event (first (reset-vals! received []))]
            (server/notify-list-changed ctx :tools)
            (is (= {:first-event [(if (= @failed-id 1) 2 1)]
                    :next-event [1 2]
                    :watched-tools (when (= trigger :watch) #{"t" "new"})}
                   {:first-event first-event
                    :next-event (sort @received)
                    :watched-tools @watched-tools})))
          (finally
            (remove-watch (:definition ctx) ::observe-tools)
            (server/stop-subscriptions ctx)))))))

(deftest proactive-revocation-and-bus-ingress-test
  (let [{:keys [ctx]} (resource-context {mcp/auto-notify-list-changes? false
                                         :prompts [(server/prompt "p" (fn [_ _] "ok"))]})
        alice-sent (atom [])
        bob-sent (atom [])
        alice (modern-listen ctx {::mcp/request-id 1 ::mcp/send-to-client #(swap! alice-sent conj %) :user :alice}
                             {:toolsListChanged true :promptsListChanged true :resourcesListChanged true
                              :resourceSubscriptions ["file:///a" "file:///b"]})
        bob (modern-listen ctx {::mcp/request-id 2 ::mcp/send-to-client #(swap! bob-sent conj %) :user :bob}
                           {:toolsListChanged true :resourceSubscriptions ["file:///a"]})]
    ;; auto-notify-list-changes? false suppresses local add-tool notifications
    (server/add-tool ctx (server/tool "t2" (server/obj-schema nil {} []) (fn [_ _] "ok") :description "d"))
    ;; Explicit bus ingress delivers list changes for all kinds
    (server/notify-list-changed ctx :tools)
    (server/notify-list-changed ctx :prompts)
    (server/notify-list-changed ctx :resources)
    ;; Surgical URI revocation removes file:///a for alice only without closing her stream
    (server/unsubscribe-resource ctx #(= :alice (:user (c/transport-meta (:request %)))) "file:///a")
    (server/notify-resource-changed ctx "file:///a")
    (server/notify-resource-changed ctx "file:///b")
    ;; Selective stream revocation closes bob only
    (server/close-subscriptions ctx #(= :bob (:user (c/transport-meta (:request %)))))
    (let [state-after-close {:bob-done? (.isDone ^CompletableFuture bob)
                             :alice-done? (.isDone ^CompletableFuture alice)
                             :active (count (subscriptions/listeners (:subscriptions ctx)))}]
      (server/stop-subscriptions ctx)
      (is (= {:state {:bob-done? true :alice-done? false :active 1}
              :alice-methods ["notifications/subscriptions/acknowledged"
                              "notifications/tools/list_changed"
                              "notifications/prompts/list_changed"
                              "notifications/resources/list_changed"
                              "notifications/resources/updated"]
              :bob-methods ["notifications/subscriptions/acknowledged"
                            "notifications/tools/list_changed"
                            "notifications/resources/updated"]}
             {:state state-after-close
              :alice-methods (mapv :method (decode-methods ctx @alice-sent))
              :bob-methods (mapv :method (decode-methods ctx @bob-sent))})))))

(deftest notify-list-changed-legacy-and-validation-test
  (let [sent (atom [])
        ctx (context {:prompts [(server/prompt "p" (fn [_ _] "ok"))]
                      :resources [(server/resource-spec "file:///r" "r" (constantly "x"))]})
        session (:session (legacy-http/create-session ctx))]
    (swap! session assoc ::mcp/send-to-client #(swap! sent conj %) ::mcp/initialized? false)
    ;; Uninitialized legacy session drops list-changed notifications
    (doseq [kind [:tools :prompts :resources]]
      (notify/list-changed session kind))
    (is (= [] @sent))
    ;; Initialized legacy session receives all three kinds uniformly
    (swap! session assoc ::mcp/initialized? true)
    (doseq [kind [:tools :prompts :resources]]
      (notify/list-changed session kind))
    (is (= ["notifications/tools/list_changed"
            "notifications/prompts/list_changed"
            "notifications/resources/list_changed"]
           (mapv :method (decode-methods ctx @sent))))
    ;; Unknown kind throws ex-info
    (are [bad-kind] (thrown? clojure.lang.ExceptionInfo (server/notify-list-changed ctx bad-kind))
      :unknown
      "tools"
      nil)))

(deftest subscription-api-validation-test
  (let [ctx (context)]
    (doseq [target [nil {} (atom {::mcp/server ctx})]]
      (are [call] (thrown-with-msg? clojure.lang.ExceptionInfo #"Notification target" call)
        (server/notify-list-changed target :tools)
        (server/notify-list-changed target :tools {})
        (server/notify-resource-changed target "file:///a")
        (server/notify-resource-changed target "file:///a" {})))
    (testing "predicates are checked even with no listeners"
      (doseq [pred [nil false 42]]
        (are [call] (thrown-with-msg? clojure.lang.ExceptionInfo #":pred must be callable" call)
          (server/close-subscriptions ctx pred)
          (server/unsubscribe-resource ctx pred "file:///a"))))
    (doseq [uri [nil " " 1]]
      (are [call] (thrown? clojure.lang.ExceptionInfo call)
        (server/notify-resource-changed ctx uri)
        (server/unsubscribe-resource ctx identity uri)))
    (are [call field] (thrown-with-msg? clojure.lang.ExceptionInfo field call)
      (server/notify-resource-changed ctx "file:///a" {:metadata {}}) #":metadata"
      (server/notify-list-changed ctx :tools {:fan-out-executor nil}) #":fan-out-executor"
      (server/notify-list-changed ctx :tools {:fanout-executor false}) #":fanout-executor"
      (server/close-subscriptions ctx identity {:drop-pending? false}) #":drop-pending\?")
    (are [error] (thrown-with-msg? clojure.lang.ExceptionInfo #":error must be a JSONRPCError or nil"
                                   (server/close-subscriptions ctx identity {:error error}))
      :scheduled
      false
      {:code -32603 :message "Revoked"})))

(deftest fanout-executor-test
  (let [fanout-exec (Executors/newSingleThreadExecutor)]
    (try
      (let [delivery-thread (promise)
            fanout (promise)
            caller-thread (Thread/currentThread)
            ctx (context {mcp/can-receive-event? (fn [_ _]
                                                   (deliver fanout [(Thread/currentThread) test-in/*request-tag*])
                                                   :allow)})
            done (listen ctx (fn [msg]
                               (when (re-find #"list_changed" msg)
                                 (deliver delivery-thread (Thread/currentThread)))))]
        (binding [test-in/*request-tag* :producer]
          (server/notify-list-changed ctx :tools {:fanout-executor fanout-exec}))
        (let [[fanout-thread tag] (deref fanout 2000 nil)
              delivered (deref delivery-thread 2000 nil)]
          (is (= {:off-caller-fanout? true :delivery-thread fanout-thread :tag :producer}
                 {:off-caller-fanout? (not (identical? caller-thread fanout-thread))
                  :delivery-thread delivered :tag tag})))
        (server/stop-subscriptions ctx)
        (deref done 2000 ::timeout))
      (finally
        (.shutdownNow fanout-exec)))))

(deftest subscription-config-validation-test
  (are [bad] (thrown? clojure.lang.ExceptionInfo (context bad))
    {mcp/on-subscribe "not-a-fn"}
    {mcp/can-receive-event? 42}))

(deftest subscription-serialization-preserves-listener-bindings-test
  (let [seen (atom [])
        serde (reify ser/Serializer
                (serialize [_ msg]
                  (swap! seen conj [(get-in msg [:params :_meta era/meta-subscription-id])
                                    (:method msg) test-in/*request-tag*])
                  "{}"))
        ctx (context {:serde serde})
        {:keys [mb drain-all!]} (manual-mailbox)]
    ;; Hold the writer so even the acknowledgements run outside listen.
    (mailbox/offer! mb "blocker")
    (doseq [[id tag] [[1 :first] [2 :second]]]
      (binding [test-in/*request-tag* tag]
        (subscriptions/listen {:server ctx :id id ::mcp/outbound-mailbox mb}
                              {:notifications {:toolsListChanged true}})))
    (binding [test-in/*request-tag* :producer]
      (subscriptions/notify-list-changed (:subscriptions ctx) :tools))
    (binding [test-in/*request-tag* :worker]
      (drain-all!)
      (is (= [[[1 "notifications/subscriptions/acknowledged" :first]
               [2 "notifications/subscriptions/acknowledged" :second]
               [1 "notifications/tools/list_changed" :first]
               [2 "notifications/tools/list_changed" :second]]
              :worker]
             [@seen test-in/*request-tag*])))
    (subscriptions/close-all (:subscriptions ctx))))

(deftest multiplexed-outbound-mailbox-test
  (let [{:keys [ctx reg]} (resource-context)
        {:keys [mb written drain-all!]} (manual-mailbox)
        open (fn [id cancel]
               (subscriptions/listen {:server ctx :id id
                                      ::mcp/outbound-mailbox mb
                                      :lifecycle cancel}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///shared"]}}))
        cancel-1 (cancel/lifecycle)
        cancel-2 (cancel/lifecycle)
        done-1 (open "sub-1" cancel-1)
        done-2 (open "sub-2" cancel-2)]
    ;; sub-1's ack is currently in flight; enqueue an unrelated RPC response and burst
    ;; updates to the same URI for both listeners — each listener must conflate independently.
    (mailbox/offer! mb "{\"rpc\":\"unrelated\"}")
    (subscriptions/notify-resource-updated reg "file:///shared")
    (subscriptions/notify-resource-updated reg "file:///shared")
    (subscriptions/notify-list-changed reg :tools)
    (drain-all!)
    ;; Hold the connection mailbox on a new frame, enqueue events for both listeners + RPC,
    ;; then revoke sub-1 and cancel sub-2: unrelated RPC must survive,
    ;; connection mailbox must remain open.
    (mailbox/offer! mb "{\"rpc\":\"blocker\"}")
    (subscriptions/notify-resource-updated reg "file:///shared")
    (mailbox/offer! mb "{\"rpc\":\"after-revoke\"}")
    (subscriptions/close-where reg #(= "sub-1" (:subscription-id %)))
    (cancel/cancel! cancel-2 "client cancelled")
    (drain-all!)
    (let [decoded (mapv #(ser/deserialize (:serde @ctx) %) @written)
          sub-events (mapv (fn [m] [(:method m) (era/meta-get (get-in m [:params :_meta]) era/meta-subscription-id)])
                           (filter :method decoded))
          rpc-frames (filterv :rpc decoded)]
      (is (= {:mb-still-open? true
              :active-listeners 0
              :done-1 {:_meta {era/meta-subscription-id "sub-1"}}
              :done-2 nil
              :rpc-frames [{"rpc" "unrelated"} {"rpc" "blocker"} {"rpc" "after-revoke"}]
              :acks [["notifications/subscriptions/acknowledged" "sub-1"]
                     ["notifications/subscriptions/acknowledged" "sub-2"]]
              :notifications #{["notifications/resources/updated" "sub-1"]
                               ["notifications/resources/updated" "sub-2"]
                               ["notifications/tools/list_changed" "sub-1"]
                               ["notifications/tools/list_changed" "sub-2"]}
              :notification-count 4}
             {:mb-still-open? (mailbox/open? mb)
              :active-listeners (count (subscriptions/listeners reg))
              :done-1 (deref done-1 2000 ::timeout)
              :done-2 (deref done-2 2000 ::timeout)
              :rpc-frames (mapv (fn [m] {"rpc" (:rpc m)}) rpc-frames)
              :acks (vec (take 2 sub-events))
              :notifications (set (drop 2 sub-events))
              :notification-count (count (drop 2 sub-events))}))))

  (testing "batch? true pulls conflated events in a single batch write and drops pending on close-all"
    (let [make-batch-harness
          (fn [sub-id]
            (let [{:keys [ctx reg]} (resource-context)
                  {:keys [mb written drain-all!]} (manual-mailbox 8)
                  done (subscriptions/listen {:server ctx :id sub-id
                                              ::mcp/outbound-mailbox mb
                                              ::mcp/outbound-batch? true}
                                             {:notifications {:toolsListChanged true
                                                              :resourceSubscriptions ["file:///a" "file:///b"]}})]
              {:ctx ctx :reg reg :batches written :drain-all! drain-all! :done done}))]
      ;; Closing while the ack is in flight drops queued notifications.
      (let [{:keys [reg batches drain-all! done]} (make-batch-harness "batched-drop")]
        (subscriptions/notify-resource-updated reg "file:///a")
        (subscriptions/notify-resource-updated reg "file:///b")
        (subscriptions/close-all reg)
        (drain-all!)
        (is (= {:batch-count 1 :done {:_meta {era/meta-subscription-id "batched-drop"}}}
               {:batch-count (count @batches)
                :done (deref done 2000 ::timeout)})))
      ;; Burst duplicate + distinct events while ack is in flight -> all 3 conflated events arrive in 1 batch!
      (let [{:keys [ctx reg batches drain-all! done]} (make-batch-harness "batched-flush")]
        (subscriptions/notify-resource-updated reg "file:///a")
        (subscriptions/notify-resource-updated reg "file:///b")
        (subscriptions/notify-resource-updated reg "file:///a")
        (subscriptions/notify-list-changed reg :tools)
        (drain-all!)
        (subscriptions/close-listener! reg (first (subscriptions/listeners reg)))
        (let [decoded-batches (mapv (fn [b] (mapv #(:method (ser/deserialize (:serde @ctx) %)) b))
                                    @batches)]
          (is (= {:batches [["notifications/subscriptions/acknowledged"]
                            ["notifications/resources/updated"
                             "notifications/resources/updated"
                             "notifications/tools/list_changed"]]
                  :done {:_meta {era/meta-subscription-id "batched-flush"}}}
                 {:batches decoded-batches
                  :done (deref done 2000 ::timeout)})))))))

(deftest sync-rethrow-mailbox-failure-does-not-abort-fanout-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        broken-calls (atom 0)
        healthy-sent (atom [])
        broken-mb (mailbox/create {:write-fn (fn [item]
                                               (when-some [_ (if (fn? item) (item) item)]
                                                 (when (> (swap! broken-calls inc) 1)
                                                   (throw (IOException. "Broken pipe")))))
                                   :rethrow-sync-errors? true})
        healthy-mb (mailbox/create {:write-fn (fn [item]
                                                (when-some [payload (if (fn? item) (item) item)]
                                                  (swap! healthy-sent into payload)))
                                    :rethrow-sync-errors? true})
        open (fn [id mb]
               (subscriptions/listen {:server ctx :id id
                                      ::mcp/outbound-mailbox mb
                                      ::mcp/outbound-batch? true}
                                     {:notifications {:toolsListChanged true}}))
        broken-done (open "broken" broken-mb)
        healthy-done (open "healthy" healthy-mb)]
    (server/notify-list-changed ctx :tools)
    (server/add-tool ctx (server/tool "t2" (server/obj-schema nil {} []) (fn [_ _] "ok") :description "d"))
    (is (= {:broken-done (c/internal-error "Failed to deliver subscription notification")
            :healthy-open? true
            :active-listeners 1
            :healthy-methods ["notifications/subscriptions/acknowledged"
                              "notifications/tools/list_changed"
                              "notifications/tools/list_changed"]}
           {:broken-done (deref broken-done 1000 ::timeout)
            :healthy-open? (not (.isDone ^CompletableFuture healthy-done))
            :active-listeners (count (subscriptions/listeners reg))
            :healthy-methods (mapv :method (decode-methods ctx @healthy-sent))}))
    (server/stop-subscriptions ctx)))

(deftest publication-during-registration-test
  (doseq [action [:cancel :close :keep-open]]
    (testing (name action)
      (let [ctx (context {:max-subscription-listeners 1})
            cancellation (cancel/lifecycle)
            sent (atom [])
            add! reg/index-add-locked!
            done (with-redefs [reg/index-add-locked!
                               (fn [r listener]
                                 (add! r listener)
                                 ;; A publisher can see the listener before cancellation is hooked up.
                                 (when (= action :cancel) (cancel/cancel! cancellation "Disconnected"))
                                 (subscriptions/notify-list-changed r :tools)
                                 (when (= action :close) (subscriptions/close-listener! r listener)))]
                   (listen ctx #(swap! sent conj %) cancellation))]
        (try
          (if (= action :keep-open)
            (is (= ["notifications/subscriptions/acknowledged" "notifications/tools/list_changed"]
                   (mapv :method (decode-methods ctx @sent))))
            (let [result (deref done 1000 ::timeout)
                  remaining (server/subscription-listeners ctx)
                  replacement (listen ctx identity)]
              (is (= {:result (when (= action :close) {:_meta {era/meta-subscription-id 7}})
                      :sent [] :listeners [] :slot-reused? true}
                     {:result result :sent @sent :listeners remaining
                      :slot-reused? (instance? CompletableFuture replacement)}))))
          (finally (server/stop-subscriptions ctx)))))))

(deftest subscription-listeners-and-per-user-cap-test
  (let [ctx (context {mcp/on-subscribe
                      (fn [request accepted]
                        (let [user (:user (c/transport-meta request))
                              active (count (filter #(= user (:user (c/transport-meta (:request %))))
                                                    (server/subscription-listeners (c/server request))))]
                          (if (>= active 1)
                            (c/->JSONRPCError -32000 "Per-user subscription limit reached" {:limit 1})
                            accepted)))})
        open (fn [id user]
               (modern-listen ctx {::mcp/request-id id ::mcp/send-to-client identity :user user}
                              {:toolsListChanged true}))
        alice-1 (open "a1" :alice)
        alice-2 (open "a2" :alice)
        bob-1 (open "b1" :bob)
        views (server/subscription-listeners ctx)]
    (server/stop-subscriptions ctx)
    (is (= {:alice-1-open? true
            :alice-2-error (c/->JSONRPCError -32000 "Per-user subscription limit reached" {:limit 1})
            :bob-1-open? true
            :view-keys #{#{:request :subscription-id :accepted}}
            :view-ids #{"a1" "b1"}
            :after-stop []
            :no-reg []}
           {:alice-1-open? (instance? CompletableFuture alice-1)
            :alice-2-error alice-2
            :bob-1-open? (instance? CompletableFuture bob-1)
            :view-keys (set (map #(set (keys %)) views))
            :view-ids (set (map :subscription-id views))
            :after-stop (server/subscription-listeners ctx)
            :no-reg (server/subscription-listeners (atom {}))}))))

(deftest deferred-fanout-keeps-publication-time-matches-test
  (let [{:keys [ctx]} (resource-context)
        queued (atom [])
        opts {:fanout-executor (reify Executor (execute [_ task] (swap! queued conj task)))}
        sent (atom {})
        open! (fn [id]
                (modern-listen ctx {::mcp/request-id id
                                    ::mcp/send-to-client #(swap! sent update id (fnil conj []) %)}
                               {:toolsListChanged true :resourceSubscriptions ["file:///a"]}))]
    (try
      (open! 1)
      (server/notify-list-changed ctx :tools opts)
      (open! 2)
      (server/notify-list-changed ctx :tools opts)
      (server/notify-resource-changed ctx "file:///a" opts)
      (open! 3)
      (server/unsubscribe-resource ctx #(= 1 (:subscription-id %)) "file:///a")
      (doseq [^Runnable task @queued] (.run task))
      (let [ack "notifications/subscriptions/acknowledged"
            tools "notifications/tools/list_changed"
            resource "notifications/resources/updated"]
        (is (= {1 [ack tools tools resource] 2 [ack tools resource] 3 [ack]}
               (update-vals @sent #(mapv :method (decode-methods ctx %))))))
      (finally (server/stop-subscriptions ctx)))))

(deftest deferred-fanout-skips-eligibility-during-graceful-close-test
  (let [checks (atom [])
        ctx (context {:can-receive-event? (fn [listener _] (swap! checks conj (:subscription-id listener)))})
        {:keys [mb written drain-all!]} (manual-mailbox)
        queued (atom nil)
        done (subscriptions/listen {:server ctx :id 7 ::mcp/outbound-mailbox mb}
                                   {:notifications {:toolsListChanged true}})]
    (server/notify-list-changed ctx :tools {:fanout-executor (reify Executor (execute [_ task] (reset! queued task)))})
    ;; The acknowledgement is still in flight, so done is pending and the mailbox is open.
    (server/stop-subscriptions ctx)
    (.run ^Runnable @queued)
    (drain-all!)
    (is (= [[] ["notifications/subscriptions/acknowledged"] {:_meta {era/meta-subscription-id 7}}]
           [@checks (mapv :method (decode-methods ctx @written)) (deref done 1000 ::timeout)]))))

(deftest unsubscribe-only-affects-future-matches-test
  (let [queued (atom [])
        opts {:fanout-executor (reify Executor (execute [_ task] (swap! queued conj task)))}
        {:keys [ctx]} (resource-context
                       {:can-receive-event? (fn [_ event]
                                              (if (:revoke? (:meta event)) :unsubscribe :allow))})
        sent (atom [])
        notifications {:toolsListChanged true :resourceSubscriptions ["file:///a" "file:///b"]}]
    (try
      (modern-listen ctx {::mcp/request-id 7 ::mcp/send-to-client #(swap! sent conj %)} notifications)
      (server/notify-resource-changed ctx "file:///a" opts)
      (server/notify-list-changed ctx :tools opts)
      (server/notify-resource-changed ctx "file:///b" opts)
      ;; The executor holds the original matches. Only new publications miss.
      (server/unsubscribe-resource ctx (constantly true) "file:///a")
      (server/notify-list-changed ctx :tools {:meta {:revoke? true}})
      (server/notify-resource-changed ctx "file:///a" opts)
      (server/notify-list-changed ctx :tools opts)
      (doseq [^Runnable task @queued] (.run task))
      (is (= {:queued 3
              :accepted [{"resourceSubscriptions" #{"file:///b"}}]
              :events [{:method "notifications/subscriptions/acknowledged" :notifications notifications}
                       {:method "notifications/resources/updated" :uri "file:///a"}
                       {:method "notifications/tools/list_changed"}
                       {:method "notifications/resources/updated" :uri "file:///b"}]}
             {:queued (count @queued)
              :accepted (mapv :accepted (server/subscription-listeners ctx))
              :events (decode-methods ctx @sent)}))
      (finally (server/stop-subscriptions ctx)))))

(deftest unsubscribe-preserves-pending-events-test
  (let [{:keys [ctx]} (resource-context)
        {:keys [mb written drain-all!]} (manual-mailbox)
        done (subscriptions/listen {:server ctx :id "pending"
                                    ::mcp/outbound-mailbox mb}
                                   {:notifications {:toolsListChanged true
                                                    :resourceSubscriptions ["file:///secret" "file:///public"]}})]
    ;; An in-flight ack delays writes but does not change subscription semantics.
    (server/notify-resource-changed ctx "file:///secret")
    (server/notify-resource-changed ctx "file:///public")
    (server/unsubscribe-resource ctx (constantly true) "file:///secret")
    (server/notify-list-changed ctx :tools)
    (server/configure! ctx {:can-receive-event? (constantly :unsubscribe)})
    (server/notify-list-changed ctx :tools)
    (let [accepted (mapv :accepted (server/subscription-listeners ctx))]
      (drain-all!)
      (server/stop-subscriptions ctx)
      (is (= {:done {:_meta {era/meta-subscription-id "pending"}}
              :accepted [{"resourceSubscriptions" #{"file:///public"}}]
              :events [{:method "notifications/subscriptions/acknowledged"
                        :notifications {:toolsListChanged true
                                        :resourceSubscriptions ["file:///secret" "file:///public"]}}
                       {:method "notifications/resources/updated" :uri "file:///secret"}
                       {:method "notifications/resources/updated" :uri "file:///public"}
                       {:method "notifications/tools/list_changed"}]}
             {:done (deref done 1000 ::timeout)
              :accepted accepted
              :events (decode-methods ctx @written)})))))

(deftest shared-mailbox-serialization-failure-test
  (let [base-serde (json/serde {})
        serialize-calls (atom 0)
        failing-serde (reify ser/Serializer
                        (serialize [_ v]
                          (if (> (swap! serialize-calls inc) 1)
                            (throw (ex-info "Serialization failed" {}))
                            (ser/serialize base-serde v)))
                        (deserialize [_ s] (ser/deserialize base-serde s)))
        ctx (context {:serde failing-serde})
        reg (:subscriptions ctx)
        {:keys [mb step!]} (manual-mailbox 8)
        cancellation (cancel/lifecycle)
        done (subscriptions/listen {:server ctx :id "ser-fail"
                                    :lifecycle cancellation
                                    ::mcp/outbound-mailbox mb
                                    ::mcp/outbound-batch? true}
                                   {:notifications {:toolsListChanged true}})]
    ;; Ack is held in flight; enqueue one notification.
    (subscriptions/notify-list-changed reg :tools)
    ;; Completing ack triggers pull-from-listener! for the pending notification, where serialization throws.
    (step!)
    (let [failure (deref (:closed-fut mb) 1000 ::timeout)
          before-cancel (.isDone ^CompletableFuture done)]
      (cancel/cancel! cancellation "Transport closed")
      (is (= [:write-error false nil []]
             [(:cause failure) before-cancel (deref done 1000 ::timeout) (subscriptions/listeners reg)])))))

(deftest shared-singleton-buckets-and-cleanup-test
  (let [{:keys [ctx reg]} (resource-context)
        sent (atom {})
        open (fn [id]
               (subscriptions/listen {:server ctx :id id
                                      ::mcp/outbound-mailbox (mailbox/create {:write-fn #(swap! sent update id (fnil conj []) %)})}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///doc"]}}))
        buckets (fn [] [(reg/matching-listeners reg :tools)
                        (reg/matching-listeners reg "file:///doc")])
        reg-counts (fn [] (update-vals (select-keys reg [:entries :index]) count))
        done-1 (open 1)
        l1 (first (subscriptions/listeners reg))
        single-buckets (buckets)
        done-2 (open 2)
        l2 (first (remove #(identical? l1 %) (subscriptions/listeners reg)))
        multi-buckets (buckets)]
    (subscriptions/notify-list-changed reg :tools)
    (subscriptions/notify-resource-updated reg "file:///doc")
    (subscriptions/close-listener! reg l1)
    (let [after-l1-sizes (mapv count (buckets))
          _ (subscriptions/notify-resource-updated reg "file:///doc")
          _ (subscriptions/close-listener! reg l2)
          empty-counts (reg-counts)
          done-3 (open 3)
          l3 (first (subscriptions/listeners reg))
          reopened-ids (mapv (comp set keys) (buckets))]
      (subscriptions/close-all reg)
      (is (= {:shared-singleton? true
              :initial-ids #{(:id l1)}
              :shared-ids [#{(:id l1) (:id l2)} #{(:id l1) (:id l2)}]
              :after-l1-sizes [1 1]
              :empty-counts {:entries 0 :index 0}
              :reopened-ids [#{(:id l3)} #{(:id l3)}]
              :after-close-all-counts {:entries 0 :index 0}
              :done-ids [1 2 3]
              :counts {1 3 2 4 3 1}}
             {:shared-singleton? (apply identical? single-buckets)
              :initial-ids (set (keys (first single-buckets)))
              :shared-ids (mapv (comp set keys) multi-buckets)
              :after-l1-sizes after-l1-sizes
              :empty-counts empty-counts
              :reopened-ids reopened-ids
              :after-close-all-counts (reg-counts)
              :done-ids (mapv #(get-in (deref % 1000 ::timeout) [:_meta era/meta-subscription-id])
                              [done-1 done-2 done-3])
              :counts (update-vals @sent count)})))))

(deftest multi-listener-bucket-mutation-during-traversal-test
  (let [{:keys [ctx reg]} (resource-context)
        serde (:serde @ctx)
        received (atom [])
        capture! #(set (first (reset-vals! received [])))
        ids (range 60)
        mb (mailbox/create {:write-fn (fn [msg]
                                        (let [{:keys [method params]} (ser/deserialize serde msg)]
                                          (when (= "notifications/resources/updated" method)
                                            (swap! received conj (era/meta-get (:_meta params) era/meta-subscription-id)))))})
        futs (into {}
                   (map (fn [id]
                          [id (subscriptions/listen
                               {:server ctx :id id ::mcp/outbound-mailbox mb}
                               {:notifications {:resourceSubscriptions ["file:///shared"]}})]))
                   ids)
        ;; Unsubscribe while traversing the original matches.
        _ (subscriptions/unsubscribe-uri reg #(even? (:subscription-id %)) "file:///shared")
        _ (subscriptions/notify-resource-updated reg "file:///shared")
        after-unsub (capture!)
        ;; Change membership during fan-out via :unsubscribe and :close.
        _ (subscriptions/notify-resource-updated
           reg "file:///shared"
           {:can-receive-event? (fn [{:keys [subscription-id]} _]
                                  (cond
                                    (zero? (mod subscription-id 5)) :close
                                    (zero? (mod subscription-id 3)) :unsubscribe
                                    :else :allow))})
        after-filter (capture!)
        _ (subscriptions/notify-resource-updated reg "file:///shared")
        after-second (capture!)
        closed-ids (set (keep (fn [[id ^CompletableFuture fut]] (when (.isDone fut) id)) futs))
        expected-odd (set (filter odd? ids))
        expected-closed (set (filter #(zero? (mod % 5)) expected-odd))
        expected-remaining (set (remove #(or (zero? (mod % 5)) (zero? (mod % 3))) expected-odd))]
    (subscriptions/close-all reg)
    (is (= {:after-unsub expected-odd
            :after-filter expected-remaining
            :after-second expected-remaining
            :closed-ids expected-closed
            :remaining-after-close-all {:entries 0 :index 0}}
           {:after-unsub after-unsub
            :after-filter after-filter
            :after-second after-second
            :closed-ids closed-ids
            :remaining-after-close-all (update-vals (select-keys reg [:entries :index]) count)}))))

(deftest pull-ticket-reused-across-notifications-and-reschedules-test
  (let [{:keys [ctx reg]} (resource-context)
        {:keys [mb written drain-all!]} (manual-mailbox)
        offered (atom [])
        orig-offer! mailbox/offer!
        done (with-redefs [mailbox/offer! (fn [m item & args]
                                            (swap! offered conj item)
                                            (apply orig-offer! m item args))]
               (let [done (subscriptions/listen {:server ctx :id "reuse"
                                                 ::mcp/outbound-mailbox mb}
                                                {:notifications {:toolsListChanged true
                                                                 :resourceSubscriptions ["file:///a" "file:///b"]}})
                     ticket (:pull-ticket (first (subscriptions/listeners reg)))]
                 ;; Queue multiple distinct events while ack is in flight so :batch? false self-reschedules.
                 (subscriptions/notify-resource-updated reg "file:///a")
                 (subscriptions/notify-resource-updated reg "file:///b")
                 (subscriptions/notify-list-changed reg :tools)
                 (drain-all!)
                 ;; Trigger another notification after going idle.
                 (subscriptions/notify-resource-updated reg "file:///a")
                 (drain-all!)
                 (subscriptions/close-all reg)
                 {:done done :ticket ticket}))]
    (is (= {:done {:_meta {era/meta-subscription-id "reuse"}}
            :ticket-count 5
            :all-identical-ticket? true
            :methods ["notifications/subscriptions/acknowledged"
                      "notifications/resources/updated"
                      "notifications/resources/updated"
                      "notifications/tools/list_changed"
                      "notifications/resources/updated"]}
           {:done (deref (:done done) 1000 ::timeout)
            :ticket-count (count @offered)
            :all-identical-ticket? (every? #(identical? (:ticket done) %) @offered)
            :methods (mapv :method (decode-methods ctx @written))}))))

(deftest cancellation-before-reschedule-into-full-mailbox-test
  (let [ctx (context)
        {:keys [mb written drain-all!]} (manual-mailbox 1)
        cancellation (cancel/lifecycle)
        done (subscriptions/listen {:server ctx :id 1 ::mcp/outbound-mailbox mb
                                    :lifecycle cancellation}
                                   {:notifications {:toolsListChanged true}})
        offer! mailbox/offer!]
    (server/notify-list-changed ctx :tools)
    (mailbox/offer! mb "other")
    ;; Finish the ack, then cancel between reserving the next ticket and admission.
    (with-redefs [mailbox/offer! (fn [& args]
                                   (cancel/cancel! cancellation "Cancelled")
                                   (apply offer! args))]
      (drain-all!))
    (is (= [nil true ["other"]]
           [(deref done 1000 ::timeout) (mailbox/open? mb) (rest @written)]))))

(deftest shared-mailbox-close-during-write-test
  (let [{:keys [ctx reg]} (resource-context)
        {:keys [mb written drain-all!]} (manual-mailbox 1)
        done (subscriptions/listen {:server ctx :id "close"
                                    ::mcp/outbound-mailbox mb}
                                   {:notifications {:toolsListChanged true}})
        final-offer (.thenApply ^CompletableFuture done
                                (fn [_] (mailbox/offer! mb "{\"final\":true}")))]
    ;; The transport queues its final response behind the active acknowledgement.
    (subscriptions/notify-list-changed reg :tools)
    (server/close-subscriptions ctx (constantly true))
    (drain-all!)
    (is (= [{:_meta {era/meta-subscription-id "close"}} :ok true 0
            ["notifications/subscriptions/acknowledged" :final]]
           [(deref done 1000 ::timeout) (deref final-offer 1000 ::timeout) (mailbox/open? mb)
            (.getNumberOfDependents ^CompletableFuture (:closed-fut mb))
            (mapv #(or (:method %) (when (:final %) :final))
                  (map #(ser/deserialize (:serde @ctx) %) @written))]))))

(deftest untracked-failed-write-during-graceful-close-test
  (doseq [stage [:ack :notification]
          order [:close-first :failure-first]]
    (testing (str stage " " order)
      (let [ctx (context)
            reg (:subscriptions ctx)
            {:keys [mb step! fail!]} (manual-mailbox)
            done (subscriptions/listen {:server ctx :id 7 ::mcp/outbound-mailbox mb}
                                       {:notifications {:toolsListChanged true}})
            listener (first (subscriptions/listeners reg))
            error (when (= stage :notification) (c/internal-error "Revoked"))
            close! #(subscriptions/close-listener! reg listener {:error error})
            disconnect! #(fail! (IOException. "Disconnected"))
            [first! second!] (if (= order :close-first) [close! disconnect!] [disconnect! close!])
            results (atom [])]
        (.thenAccept ^CompletableFuture done #(swap! results conj %))
        (when (= stage :notification)
          (subscriptions/notify-list-changed reg :tools)
          (step!))
        (first!)
        (let [before @results]
          (second!)
          (close!)
          (is (= [[] [(or error {:_meta {era/meta-subscription-id 7}})] :closed []]
                 [before @results @(:state listener) (subscriptions/listeners reg)])))))))

(deftest rejected-reschedule-preserves-graceful-close-result-test
  (doseq [outcome [:closed :overflow]]
    (testing (name outcome)
      (let [ctx (context)
            reg (:subscriptions ctx)
            {:keys [mb step!]} (manual-mailbox 1)
            done (subscriptions/listen {:server ctx :id 7 ::mcp/outbound-mailbox mb}
                                       {:notifications {:toolsListChanged true}})
            drain! reg/drain-all!]
        (subscriptions/notify-list-changed reg :tools)
        ;; Finish the ack after close-all detaches the listener but before it
        ;; completes done. The pending update must reschedule into a closed or full mailbox.
        (with-redefs [reg/drain-all! (fn [r]
                                       (let [detached (drain! r)]
                                         (case outcome
                                           :closed (mailbox/abort! mb)
                                           :overflow (mailbox/offer! mb "queued"))
                                         (step!)
                                         detached))]
          (subscriptions/close-all reg))
        (is (= [outcome {:_meta {era/meta-subscription-id 7}}]
               [(get (deref (:closed-fut mb) 1000 {:cause ::timeout}) :cause :closed)
                (deref done 1000 ::timeout)]))))))

(deftest shared-mailbox-failed-write-awaits-transport-cancellation-test
  (doseq [stage [:ack :notification]]
    (let [{:keys [ctx reg]} (resource-context)
          {:keys [mb step! fail!]} (manual-mailbox)
          cancellation (cancel/lifecycle)
          ^CompletableFuture done (subscriptions/listen {:server ctx :id "failure"
                                                         :lifecycle cancellation
                                                         ::mcp/outbound-mailbox mb}
                                                        {:notifications {:toolsListChanged true}})]
      (when (= stage :notification)
        (subscriptions/notify-list-changed reg :tools)
        (step!))
      (fail! (IOException. "Disconnected"))
      (let [before-cancel [(.isDone done) (mailbox/open? mb)]]
        (cancel/cancel! cancellation "Disconnected")
        (is (= [[false false] nil []]
               [before-cancel (deref done 1000 ::timeout) (subscriptions/listeners reg)]))))))
