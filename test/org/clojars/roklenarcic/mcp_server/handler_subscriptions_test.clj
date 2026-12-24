(ns org.clojars.roklenarcic.mcp-server.handler-subscriptions-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry :as reg]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture ConcurrentHashMap CountDownLatch Executor Executors TimeUnit)))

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
  ([context sender cancelled]
   (subscriptions/listen context (cond-> {::mcp/request-id 7 ::mcp/send-to-client sender}
                                   cancelled (assoc ::mcp/cancelled-future cancelled))
                         {:notifications {:toolsListChanged true}})))

(defn- stale-registry [snapshot]
  (let [reg (subscriptions/registry)]
    (run! (fn [[i listener]] (reg/index-add-locked! reg i listener))
          (map-indexed vector snapshot))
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
          cancelled (CompletableFuture.)
          done (listen ctx (if (= end :failed-ack) #(throw (ex-info "Disconnected" {})) identity) cancelled)]
      (when (= end :cancel) (.complete cancelled "Disconnected"))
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
        invoke #(subscriptions/listen ctx {::mcp/request-id 7 ::mcp/send-to-client (fn [event] (swap! sent conj event))}
                                      {:notifications %})]
    (is (= {:result (c/invalid-params "Too many resource URIs in subscription" {:limit 2}) :sent []}
           {:result (invoke {:resourceSubscriptions [uri uri uri]}) :sent @sent}))
    (let [done (invoke {"resourceSubscriptions" [uri uri]
                        :other/resourceSubscriptions ["file:///ignored" uri uri]})]
      (is (= {:admitted? true :uris [uri]}
             {:admitted? (instance? CompletableFuture done)
              :uris (get-in (ser/deserialize (:serde @ctx) (first @sent))
                            [:params :notifications :resourceSubscriptions])})))
    (testing "non-sequential or non-string resourceSubscriptions is rejected with -32602"
      (let [before (count @sent)]
        (are [bad-uris] (= (c/invalid-params "Subscription resourceSubscriptions must be an array of strings")
                           (invoke {:resourceSubscriptions bad-uris}))
          "file:///a"
          123
          {:uri "file:///a"}
          false
          ["file:///a" 123]
          [nil])
        (is (= before (count @sent)))))
    (server/stop-subscriptions ctx)))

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
  (doseq [outcome [:delivered :failed :cancelled]]
    (testing (name outcome)
      (let [cancelled (CompletableFuture.)
            ctx (context)
            reg (:subscriptions ctx)
            ack-entered (promise)
            ack-release (CountDownLatch. 1)
            calls (atom 0)
            opening (future
                      (listen ctx (fn [_]
                                    (if (= 1 (swap! calls inc))
                                      (do (deliver ack-entered true)
                                          (.await ack-release 5 TimeUnit/SECONDS))
                                      (when (= outcome :failed)
                                        (throw (ex-info "Disconnected" {})))))
                              cancelled))]
        (try
          (is (= true (deref ack-entered 1000 ::timeout)))
          (let [listener (first (subscriptions/listeners reg))
                ^CompletableFuture done (:done listener)]
            (subscriptions/notify-list-changed reg :tools)
            (subscriptions/close-listener! reg listener {:drop-pending? false})
            (let [pending? (not (.isDone done))]
              (when (= outcome :cancelled)
                (.complete cancelled "Disconnected"))
              (.countDown ack-release)
              (deref opening 1000 ::timeout)
              (is (= {:pending? true
                      :calls (if (= outcome :cancelled) 1 2)
                      :result (case outcome
                                :delivered {:_meta {era/meta-subscription-id 7}}
                                :failed (c/internal-error "Failed to deliver subscription notification")
                                :cancelled nil)
                      :listeners []}
                     {:pending? pending?
                      :calls @calls
                      :result (deref done 1000 ::timeout)
                      :listeners (subscriptions/listeners reg)}))))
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
    (server/notify-list-changed session :resources)
    (server/stop-subscriptions session)
    (is (= {:legacy-registry nil :modern-open? true :sent-count 1}
           {:legacy-registry (::mcp/subscriptions @session)
            :modern-open? (not (.isDone ^CompletableFuture done))
            :sent-count (count @sent)}))
    (subscriptions/close-all reg)))

(deftest cancellation-during-registration-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        cancelled (CompletableFuture.)
        orig-add reg/index-add-locked!
        sent (atom [])]
    (with-redefs-fn {#'reg/index-add-locked!
                     (fn [r k l]
                       (.complete cancelled "Disconnected")
                       (orig-add r k l))}
      (fn []
        (let [done (listen ctx #(swap! sent conj %) cancelled)]
          (is (= {:result nil :listeners [] :sent []}
                 {:result (deref done 1000 ::timeout)
                  :listeners (subscriptions/listeners reg)
                  :sent @sent})))))))

(deftest cancellation-before-registration-never-registers-test
  (testing "request cancelled during on-subscribe never registers or sends an acknowledgement"
    (let [cancelled (CompletableFuture.)
          puts (atom 0)
          orig-add reg/index-add-locked!
          ctx (context {:on-subscribe (fn [_ accepted]
                                        (.complete cancelled "Disconnected")
                                        accepted)})
          reg (:subscriptions ctx)
          sent (atom [])]
      (with-redefs-fn {#'reg/index-add-locked!
                       (fn [r k l]
                         (swap! puts inc)
                         (orig-add r k l))}
        (fn []
          (let [done (listen ctx #(swap! sent conj %) cancelled)]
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
      (let [done (subscriptions/listen ctx {::mcp/request-id 7 ::mcp/outbound-mailbox mb ::mcp/outbound-batch? true}
                                       {:notifications {:toolsListChanged true}})]
        (is (= {:result nil :listeners [] :sent []}
               {:result (deref done 1000 ::timeout)
                :listeners (subscriptions/listeners reg)
                :sent @sent}))))))

(deftest queued-stdio-listener-after-eof-test
  (let [queued (promise)
        executor (reify Executor (execute [_ task] (deliver queued task)))
        ctx (server/create-server {:server-info (server/server-info "S" "1")
                                   :serde (json/serde {})
                                   :dispatch (server/add-async-to-dispatch (server/make-dispatch) executor)})
        sender-removed (promise)
        close! streams/close-connection!
        output (ByteArrayOutputStream.)
        message (str "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"subscriptions/listen\","
                     "\"params\":{\"notifications\":{},\"_meta\":{"
                     "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                     "\"io.modelcontextprotocol/clientCapabilities\":{}}}}\n")]
    (with-redefs [streams/close-connection! (fn [conn] (close! conn) (deliver sender-removed conn))]
      (let [running (future (streams/run ctx (ByteArrayInputStream. (.getBytes message "UTF-8")) output {}))]
        (is (some? (deref sender-removed 2000 nil)))
        (.run ^Runnable (deref queued 2000 nil))
        (is (= {:finished nil :sender nil :listeners [] :response-written? true}
               {:finished (deref running 2000 ::timeout)
                :sender (::mcp/send-to-client @(deref sender-removed 2000 (atom {})))
                :listeners (subscriptions/listeners (:subscriptions ctx))
                :response-written? (pos? (.size output))}))))))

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
    (.whenComplete ^CompletableFuture done
                   (fn [_ _]
                     ;; Running notify on another thread during completion would deadlock
                     ;; if close-all still held the listener lock while calling .complete.
                     (let [other (future (subscriptions/notify-list-changed stale-reg :tools) :ok)]
                       (deliver notify-finished (deref other 1000 ::deadlock)))))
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
    (.whenComplete ^CompletableFuture done
                   (fn [_ _]
                     (let [other (future (subscriptions/notify-list-changed stale-reg :tools) :ok)]
                       (deliver notify-finished (deref other 1000 ::deadlock)))))
    (subscriptions/notify-list-changed reg :tools)
    (is (= {:notify :ok :calls 2 :listeners []}
           {:notify (deref notify-finished 1000 ::timeout)
            :calls @calls
            :listeners (subscriptions/listeners reg)}))))

(deftest registry-capacity-and-close-hook-test
  (let [ctx (context {:max-subscription-listeners 1})
        reg (:subscriptions ctx)
        events (atom [])
        done (listen ctx identity)
        _ (.whenComplete ^CompletableFuture done (fn [_ _] (swap! events conj :completed)))
        rejected (listen ctx identity)]
    (subscriptions/close-all reg #(swap! events conj [:before-snapshot (count (subscriptions/listeners reg))]))
    (is (= {:rejected (c/->JSONRPCError -32000 "Subscription listener capacity reached" {:limit 1})
            :result {:_meta {era/meta-subscription-id 7}}
            :events [[:before-snapshot 1] :completed]
            :listeners []}
           {:rejected rejected
            :result (deref done 1000 ::timeout)
            :events @events
            :listeners (subscriptions/listeners reg)}))))

(defn- modern-listen [ctx req-meta notifications]
  ((h.modern/wrap-modern-request subscriptions/listen)
   ctx req-meta {:notifications notifications :_meta (test-in/modern-meta)}))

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
    (server/notify-list-changed session :tools)
    (server/notify-list-changed session :prompts)
    (server/notify-list-changed session :resources)
    (is (= [] @sent))
    ;; Initialized legacy session receives all three kinds uniformly
    (swap! session assoc ::mcp/initialized? true)
    (server/notify-list-changed session :tools)
    (server/notify-list-changed session :prompts)
    (server/notify-list-changed session :resources)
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
    (doseq [uri [nil " " 1]]
      (are [call] (thrown? clojure.lang.ExceptionInfo call)
        (server/notify-resource-changed ctx uri)
        (server/unsubscribe-resource ctx identity uri)))
    (are [call field] (thrown-with-msg? clojure.lang.ExceptionInfo field call)
      (server/notify-resource-changed ctx "file:///a" {:metadata {}}) #":metadata"
      (server/notify-list-changed ctx :tools {:fan-out-executor nil}) #":fan-out-executor"
      (server/notify-list-changed ctx :tools {:fanout-executor false}) #":fanout-executor"
      (server/close-subscriptions ctx identity {:drop-pending false}) #":drop-pending"
      (server/close-subscriptions ctx identity {:drop-pending? "false"}) #":drop-pending\?")))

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
        (subscriptions/listen ctx {::mcp/request-id id ::mcp/outbound-mailbox mb}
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
               (subscriptions/listen ctx {::mcp/request-id id
                                          ::mcp/outbound-mailbox mb
                                          ::mcp/cancelled-future cancel}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///shared"]}}))
        cancel-1 (CompletableFuture.)
        cancel-2 (CompletableFuture.)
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
    ;; then revoke sub-1 (drop-pending? true) and cancel sub-2: unrelated RPC must survive,
    ;; connection mailbox must remain open.
    (mailbox/offer! mb "{\"rpc\":\"blocker\"}")
    (subscriptions/notify-resource-updated reg "file:///shared")
    (mailbox/offer! mb "{\"rpc\":\"after-revoke\"}")
    (subscriptions/close-where reg #(= "sub-1" (:subscription-id %)) {:drop-pending? true})
    (.complete cancel-2 "client cancelled")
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
                  done (subscriptions/listen ctx {::mcp/request-id sub-id
                                                  ::mcp/outbound-mailbox mb
                                                  ::mcp/outbound-batch? true}
                                             {:notifications {:toolsListChanged true
                                                              :resourceSubscriptions ["file:///a" "file:///b"]}})]
              {:ctx ctx :reg reg :batches written :drain-all! drain-all! :done done}))]
      ;; Drop-pending close while ack is in flight drops queued notifications.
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
        (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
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
               (subscriptions/listen ctx {::mcp/request-id id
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

(deftest close-draining-before-initial-ack-scheduled-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        sent (atom [])
        orig-schedule @#'subscriptions/schedule-initial-ack!]
    (with-redefs [subscriptions/schedule-initial-ack!
                  (fn [r listener]
                    ;; Close with :drop-pending? false after registration but before initial ack is scheduled.
                    (subscriptions/close-listener! r listener {:drop-pending? false})
                    (orig-schedule r listener))]
      (let [done (listen ctx #(swap! sent conj %))]
        (is (= {:result {:_meta {era/meta-subscription-id 7}}
                :methods ["notifications/subscriptions/acknowledged"]
                :listeners []}
               {:result (deref done 1000 ::timeout)
                :methods (mapv :method (decode-methods ctx @sent))
                :listeners (subscriptions/listeners reg)}))))))

(deftest closed-own-mailbox-offer-preserves-graceful-close-result-test
  (let [ctx (context)
        reg (:subscriptions ctx)
        ack-entered (promise)
        ack-release (CountDownLatch. 1)
        opening (future (listen ctx (fn [_]
                                      (deliver ack-entered true)
                                      (.await ack-release 5 TimeUnit/SECONDS))))]
    (try
      (is (= true (deref ack-entered 1000 ::timeout)))
      (let [listener (first (subscriptions/listeners reg))
            ^CompletableFuture done (:done listener)]
        ;; Gracefully close while ack is still in flight; mailbox is aborted but :closed-fut waits on ack.
        (subscriptions/close-listener! reg listener {:drop-pending? true})
        ;; A racing offer-ticket! sees :closed on the own-mailbox and must not overwrite done with nil.
        (let [offer-res (#'subscriptions/offer-ticket! reg listener)]
          (.countDown ack-release)
          (deref opening 1000 ::timeout)
          (is (= {:offer-res :closed
                  :result {:_meta {era/meta-subscription-id 7}}
                  :listeners []}
                 {:offer-res offer-res
                  :result (deref done 1000 ::timeout)
                  :listeners (subscriptions/listeners reg)}))))
      (finally (.countDown ack-release)))))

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
        done (subscriptions/listen ctx {::mcp/request-id "pending"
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

(deftest shared-mailbox-drain-does-not-succeed-when-serialization-throws-test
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
        done (subscriptions/listen ctx {::mcp/request-id "ser-fail"
                                        ::mcp/outbound-mailbox mb
                                        ::mcp/outbound-batch? true}
                                   {:notifications {:toolsListChanged true}})]
    ;; Ack is held in flight; enqueue one notification and begin draining close.
    (subscriptions/notify-list-changed reg :tools)
    (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
    ;; Completing ack triggers pull-from-listener! for the pending notification, where serialization throws.
    (step!)
    (let [failure (deref (:closed-fut mb) 1000 ::timeout)]
      (is (= {:done? false
              :failure-cause :write-error
              :listeners []}
             {:done? (.isDone ^CompletableFuture done)
              :failure-cause (:cause failure)
              :listeners (subscriptions/listeners reg)})))))

(deftest adaptive-bucket-promotion-and-cleanup-test
  (let [{:keys [ctx reg]} (resource-context)
        sent (atom {})
        open (fn [id]
               (subscriptions/listen ctx {::mcp/request-id id
                                          ::mcp/send-to-client #(swap! sent update id (fnil conj []) %)}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///doc"]}}))
        buckets (fn [] [(reg/matching-listeners reg :by-list-kind :tools)
                        (reg/matching-listeners reg :by-uri "file:///doc")])
        reg-counts (fn [] (update-vals (select-keys reg [:entries :by-list-kind :by-uri])
                                       #(.size ^ConcurrentHashMap %)))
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
          reopened-single? (every? #(identical? l3 %) (buckets))]
      (subscriptions/close-all reg)
      (is (= {:single-is-listener? [true true]
              :promoted-ids [#{(:id l1) (:id l2)} #{(:id l1) (:id l2)}]
              :after-l1-sizes [1 1]
              :empty-counts {:entries 0 :by-list-kind 0 :by-uri 0}
              :reopened-single? true
              :after-close-all-counts {:entries 0 :by-list-kind 0 :by-uri 0}
              :done-ids [1 2 3]
              :counts {1 3 2 4 3 1}}
             {:single-is-listener? (mapv #(identical? l1 %) single-buckets)
              :promoted-ids (mapv (comp set keys) multi-buckets)
              :after-l1-sizes after-l1-sizes
              :empty-counts empty-counts
              :reopened-single? reopened-single?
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
        futs (into {}
                   (map (fn [id]
                          [id (subscriptions/listen
                               ctx
                               {::mcp/request-id id
                                ::mcp/send-to-client (fn [msg]
                                                       (when (= "notifications/resources/updated"
                                                                (:method (ser/deserialize serde msg)))
                                                         (swap! received conj id)))}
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
            :remaining-after-close-all {:entries 0 :by-uri 0}}
           {:after-unsub after-unsub
            :after-filter after-filter
            :after-second after-second
            :closed-ids closed-ids
            :remaining-after-close-all {:entries (.size ^ConcurrentHashMap (:entries reg))
                                        :by-uri (.size ^ConcurrentHashMap (:by-uri reg))}}))))

(deftest pull-ticket-reused-across-notifications-and-reschedules-test
  (let [{:keys [ctx reg]} (resource-context)
        {:keys [mb written drain-all!]} (manual-mailbox)
        offered (atom [])
        orig-offer! mailbox/offer!
        done (with-redefs [mailbox/offer! (fn [m item]
                                            (swap! offered conj item)
                                            (orig-offer! m item))]
               (let [done (subscriptions/listen ctx {::mcp/request-id "reuse"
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

(deftest shared-mailbox-draining-completes-done-after-final-write-test
  (testing "async shared mailbox completes done only after the final drained payload succeeds"
    (let [{:keys [ctx reg]} (resource-context)
          events (atom [])
          {:keys [mb written step!]} (manual-mailbox 1)
          done (subscriptions/listen ctx {::mcp/request-id "drain-order"
                                          ::mcp/outbound-mailbox mb}
                                     {:notifications {:toolsListChanged true}})]
      (.thenAccept ^CompletableFuture done
                   (fn [res]
                     (swap! events conj [:done res (count @written)])
                     ;; Re-entrant offer on completion (e.g. final RPC response) must not overflow.
                     (swap! events conj [:final-offer (mailbox/offer! mb "{\"final\":true}")])
                     nil))
      ;; Ack is now in flight on the async mailbox.
      (subscriptions/notify-list-changed reg :tools)
      (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
      ;; Complete ack -> pulls final notification into the async writer, but write has not finished yet.
      (step!)
      (let [mid-write {:done-mid-write? (.isDone ^CompletableFuture done)
                       :written-mid-write (count @written)
                       :events-mid-write @events}]
        ;; Finish the final notification write -> now done completes and final RPC response is queued.
        (step!)
        ;; Drain the final RPC response.
        (step!)
        (is (= {:mid-write {:done-mid-write? false :written-mid-write 2 :events-mid-write []}
                :done {:_meta {era/meta-subscription-id "drain-order"}}
                :events [[:done {:_meta {era/meta-subscription-id "drain-order"}} 2]
                         [:final-offer :ok]]
                :written-count 3
                :last-written "{\"final\":true}"}
               {:mid-write mid-write
                :done (deref done 1000 ::timeout)
                :events @events
                :written-count (count @written)
                :last-written (last @written)})))))

  ;; Without transport cancellation a failed final write must leave done pending.
  (doseq [final-write [:ack :notification]]
    (testing (str "graceful close with a failed " (name final-write))
      (let [{:keys [ctx reg]} (resource-context)
            {:keys [mb step! fail!]} (manual-mailbox 2)
            ^CompletableFuture done (subscriptions/listen ctx {::mcp/request-id "drain-fail"
                                                               ::mcp/outbound-mailbox mb}
                                                          {:notifications {:toolsListChanged true}})]
        (when (= final-write :notification) (subscriptions/notify-list-changed reg :tools))
        (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
        (when (= final-write :notification) (step!))
        (is (not (.isDone done)))
        (fail! (IOException. "Disconnected"))
        (is (= {:done? false :mailbox-open? false}
               {:done? (.isDone done) :mailbox-open? (mailbox/open? mb)})))))

  (testing "graceful close initiated after pull while final write is in flight waits for write acknowledgement"
    (let [{:keys [ctx reg]} (resource-context)
          {:keys [mb written step!]} (manual-mailbox 2)
          done (subscriptions/listen ctx {::mcp/request-id "close-mid-write"
                                          ::mcp/outbound-mailbox mb}
                                     {:notifications {:toolsListChanged true}})]
      ;; The initial ack is already pulled into the async writer and pending is now empty.
      (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
      (let [done-while-in-flight? (.isDone ^CompletableFuture done)]
        (step!)
        (is (= {:done-while-in-flight? false
                :written-count 1
                :done {:_meta {era/meta-subscription-id "close-mid-write"}}}
               {:done-while-in-flight? done-while-in-flight?
                :written-count (count @written)
                :done (deref done 1000 ::timeout)})))))

  (testing "graceful close drains a matched update even when unsubscribe overlaps close"
    (let [{:keys [ctx reg]} (resource-context)
          {:keys [mb written step!]} (manual-mailbox 4)
          done (subscriptions/listen ctx {::mcp/request-id "unsubscribe-drain"
                                          ::mcp/outbound-mailbox mb}
                                     {:notifications {:resourceSubscriptions ["file:///secret"]}})]
      ;; Drain initial ack so the listener is idle.
      (step!)
      ;; Start draining between the unsubscribe lookup and removal, before the pull.
      (mailbox/offer! mb "{\"rpc\":\"blocker\"}")
      (subscriptions/notify-resource-updated reg "file:///secret")
      (server/unsubscribe-resource ctx (fn [_]
                                         (server/close-subscriptions ctx (constantly true) {:drop-pending? false})
                                         true)
                                   "file:///secret")
      (let [done-before-pull? (.isDone ^CompletableFuture done)]
        (step!)
        (let [done-before-write? (.isDone ^CompletableFuture done)]
          (step!)
          (is (= {:done-before-pull? false
                  :done-before-write? false
                  :updates [{:method "notifications/resources/updated" :uri "file:///secret"}]
                  :done {:_meta {era/meta-subscription-id "unsubscribe-drain"}}}
                 {:done-before-pull? done-before-pull?
                  :done-before-write? done-before-write?
                  :updates (decode-methods ctx (drop 2 @written))
                  :done (deref done 1000 ::timeout)})))))))
