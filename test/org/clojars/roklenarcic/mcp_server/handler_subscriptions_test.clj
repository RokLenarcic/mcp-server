(ns org.clojars.roklenarcic.mcp-server.handler-subscriptions-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams])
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

(defn- listen
  ([context sender] (listen context sender nil))
  ([context sender cancelled]
   (subscriptions/listen context (cond-> {::mcp/request-id 7 ::mcp/send-to-client sender}
                                   cancelled (assoc ::mcp/cancelled-future cancelled))
                         {:notifications {:toolsListChanged true}})))

(defn- stale-registry [snapshot]
  (let [reg (subscriptions/registry)]
    (run! (fn [[i listener]] (#'subscriptions/index-add-locked! reg i listener))
          (map-indexed vector snapshot))
    reg))

(deftest failed-delivery-test
  (doseq [fail [#(throw (ex-info "Disconnected" {}))]
          fail-ack? [true false]]
    (testing (str "failure during " (if fail-ack? "acknowledgement" "notification"))
      (let [ctx (context)
            reg (::mcp/subscriptions @ctx)
            calls (atom 0)
            done (listen ctx (fn [_]
                               (if (or fail-ack? (> (swap! calls inc) 1))
                                 (fail)
                                 nil)))]
        (when-not fail-ack? (subscriptions/notify-list-changed reg :tools))
        (is (= {:result (c/internal-error "Failed to deliver subscription notification")
                :listeners []}
               {:result (deref done 1000 ::timeout) :listeners (subscriptions/listeners reg)}))))))

(deftest listener-admission-test
  (let [ctx (context {:max-subscription-listeners 1})
        reg (::mcp/subscriptions @ctx)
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
          reg (::mcp/subscriptions @ctx)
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
  (let [ctx (context {:max-subscription-uris 2})
        sent (atom [])
        uri "file:///a"
        invoke #(subscriptions/listen ctx {::mcp/request-id 7 ::mcp/send-to-client (fn [event] (swap! sent conj event))}
                                      {:notifications %})]
    (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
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
        reg (::mcp/subscriptions @ctx)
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
            reg (::mcp/subscriptions @ctx)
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
        reg (::mcp/subscriptions @ctx)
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
        reg (::mcp/subscriptions @ctx)
        sent (atom [])
        done (listen ctx #(swap! sent conj %))
        session (:session (legacy-http/create-session @ctx))]
    (server/notify-list-changed session :resources)
    (server/stop-subscriptions session)
    (is (= {:legacy-registry nil :modern-open? true :sent-count 1}
           {:legacy-registry (::mcp/subscriptions @session)
            :modern-open? (not (.isDone ^CompletableFuture done))
            :sent-count (count @sent)}))
    (subscriptions/close-all reg)))

(deftest cancellation-during-registration-test
  (let [ctx (context)
        reg (::mcp/subscriptions @ctx)
        cancelled (CompletableFuture.)
        orig-add @#'subscriptions/index-add-locked!
        sent (atom [])]
    (with-redefs-fn {#'subscriptions/index-add-locked!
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
  (testing "request cancelled during on-subscribe never touches registry or mailbox"
    (let [cancelled (CompletableFuture.)
          puts (atom 0)
          orig-add @#'subscriptions/index-add-locked!
          ctx (context {:on-subscribe (fn [_ accepted]
                                        (.complete cancelled "Disconnected")
                                        accepted)})
          reg (::mcp/subscriptions @ctx)
          sent (atom [])]
      (with-redefs-fn {#'subscriptions/index-add-locked!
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
          reg (::mcp/subscriptions @ctx)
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
        output (ByteArrayOutputStream.)
        message (str "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"subscriptions/listen\","
                     "\"params\":{\"notifications\":{},\"_meta\":{"
                     "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                     "\"io.modelcontextprotocol/clientCapabilities\":{}}}}\n")]
    (add-watch ctx ::shutdown (fn [_ _ old new]
                                (when (and (::mcp/send-to-client old) (not (::mcp/send-to-client new)))
                                  (deliver sender-removed true))))
    (let [running (future (streams/run ctx (ByteArrayInputStream. (.getBytes message "UTF-8")) output {}))]
      (is (= true (deref sender-removed 2000 ::timeout)))
      (.run ^Runnable (deref queued 2000 nil))
      (is (= {:finished nil :sender nil :listeners [] :response-written? true}
             {:finished (deref running 2000 ::timeout)
              :sender (::mcp/send-to-client @ctx)
              :listeners (subscriptions/listeners (::mcp/subscriptions @ctx))
              :response-written? (pos? (.size output))})))))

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
            :listeners (subscriptions/listeners (::mcp/subscriptions @ctx))}))))

(deftest close-all-completes-outside-listener-lock-test
  (let [ctx (context)
        reg (::mcp/subscriptions @ctx)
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
        reg (::mcp/subscriptions @ctx)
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
        reg (::mcp/subscriptions @ctx)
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
  (let [handler (h.modern/wrap-modern-request subscriptions/listen)]
    (handler ctx req-meta
             {:notifications notifications
              :_meta {era/meta-protocol-version "2026-07-28"
                      era/meta-client-capabilities {}}})))

(defn- decode-methods [ctx messages]
  (let [serde (mcp/serde @ctx)]
    (mapv (fn [m]
            (let [{:keys [method params]} (ser/deserialize serde m)]
              (cond-> {:method method}
                (:uri params) (assoc :uri (:uri params))
                (:notifications params) (assoc :notifications (:notifications params)))))
          messages)))

(deftest on-subscribe-admission-filtering-and-rejection-test
  (let [ctx (context {mcp/on-subscribe
                      (fn [req accepted]
                        (case (:user (c/transport-meta req))
                          :banned (c/->JSONRPCError -32001 "Forbidden" nil)
                          :alice (update accepted "resourceSubscriptions"
                                         (fn [uris] (filterv #(= "file:///public" %) uris)))))})
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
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
            :alice-events [{:method "notifications/subscriptions/acknowledged"
                            :notifications {:toolsListChanged true :resourceSubscriptions ["file:///public"]}}
                           {:method "notifications/resources/updated" :uri "file:///public"}]
            :listeners []}
           {:banned-result banned
            :banned-sent @banned-sent
            :alice-events (decode-methods ctx @alice-sent)
            :listeners (subscriptions/listeners (::mcp/subscriptions @ctx))}))))

(deftest delivery-time-eligibility-and-revocation-actions-test
  (let [decisions (atom {:alice :allow :bob :skip :carol :unsubscribe :dave :close})
        ctx (context {mcp/can-receive-event?
                      (fn [listener event]
                        (let [user (:user (c/transport-meta (:request listener)))]
                          (if (= :secret (:visibility (:meta event)))
                            (get @decisions user :skip)
                            :allow)))})
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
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
              :remaining-before-stop {1 {"resourceSubscriptions" ["file:///doc"]}
                                      2 {"resourceSubscriptions" ["file:///doc"]}
                                      3 {"resourceSubscriptions" []}}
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
          (add-watch ctx ::observe-tools (fn [_ _ _ new]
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
            (remove-watch ctx ::observe-tools)
            (server/stop-subscriptions ctx)))))))

(deftest proactive-revocation-and-bus-ingress-test
  (let [ctx (context {mcp/auto-notify-list-changes? false
                      :prompts [(server/prompt "p" (fn [_ _] "ok"))]})
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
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
                             :active (count (subscriptions/listeners (::mcp/subscriptions @ctx)))}]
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
        session (:session (legacy-http/create-session @ctx))]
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

(deftest fanout-executor-test
  (let [fanout-exec (Executors/newSingleThreadExecutor)]
    (try
      (let [delivery-thread (promise)
            fanout-thread (promise)
            caller-thread (Thread/currentThread)
            ctx (context {mcp/can-receive-event? (fn [_ _]
                                                   (deliver fanout-thread (Thread/currentThread))
                                                   :allow)})
            done (listen ctx (fn [msg]
                               (when (re-find #"list_changed" msg)
                                 (deliver delivery-thread (Thread/currentThread)))))]
        (server/notify-list-changed ctx :tools {:fanout-executor fanout-exec})
        (is (= {:off-caller-fanout? true :off-caller-delivery? true}
               {:off-caller-fanout? (not (identical? caller-thread (deref fanout-thread 2000 nil)))
                :off-caller-delivery? (not (identical? caller-thread (deref delivery-thread 2000 nil)))}))
        (server/stop-subscriptions ctx)
        (deref done 2000 ::timeout))
      (finally
        (.shutdownNow fanout-exec)))))

(deftest subscription-config-validation-test
  (doseq [bad [{mcp/on-subscribe "not-a-fn"}
               {mcp/can-receive-event? 42}]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (context bad)))))

(deftest multiplexed-outbound-mailbox-test
  (let [ctx (context)
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
        reg (::mcp/subscriptions @ctx)
        written (atom [])
        in-flight-cb (atom nil)
        mb (mailbox/create {:write-async-fn (fn [item succeed _]
                                              (let [payload (if (fn? item) (item) item)]
                                                (if (some? payload)
                                                  (do (swap! written conj payload)
                                                      (reset! in-flight-cb succeed))
                                                  (succeed))))
                            :buffer-size 16})
        drain-all! (fn []
                     (while @in-flight-cb
                       (let [cb (first (reset-vals! in-flight-cb nil))]
                         (cb))))
        cancel-1 (CompletableFuture.)
        cancel-2 (CompletableFuture.)
        done-1 (subscriptions/listen ctx {::mcp/request-id "sub-1"
                                          ::mcp/outbound-mailbox mb
                                          ::mcp/cancelled-future cancel-1}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///shared"]}})
        done-2 (subscriptions/listen ctx {::mcp/request-id "sub-2"
                                          ::mcp/outbound-mailbox mb
                                          ::mcp/cancelled-future cancel-2}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///shared"]}})]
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
            (let [ctx (context)
                  _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
                  reg (::mcp/subscriptions @ctx)
                  batches (atom [])
                  in-flight-cb (atom nil)
                  mb (mailbox/create {:write-async-fn (fn [item succeed _]
                                                        (let [payload (if (fn? item) (item) item)]
                                                          (if (some? payload)
                                                            (do (swap! batches conj payload)
                                                                (reset! in-flight-cb succeed))
                                                            (succeed))))
                                      :buffer-size 8})
                  drain-all! (fn []
                               (while @in-flight-cb
                                 (let [cb (first (reset-vals! in-flight-cb nil))]
                                   (cb))))
                  done (subscriptions/listen ctx {::mcp/request-id sub-id
                                                  ::mcp/outbound-mailbox mb
                                                  ::mcp/outbound-batch? true}
                                             {:notifications {:toolsListChanged true
                                                              :resourceSubscriptions ["file:///a" "file:///b"]}})]
              {:ctx ctx :reg reg :batches batches :drain-all! drain-all! :done done}))]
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
        reg (::mcp/subscriptions @ctx)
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
        broken-done (subscriptions/listen ctx {::mcp/request-id "broken"
                                               ::mcp/outbound-mailbox broken-mb
                                               ::mcp/outbound-batch? true}
                                          {:notifications {:toolsListChanged true}})
        healthy-done (subscriptions/listen ctx {::mcp/request-id "healthy"
                                                ::mcp/outbound-mailbox healthy-mb
                                                ::mcp/outbound-batch? true}
                                           {:notifications {:toolsListChanged true}})]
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
        reg (::mcp/subscriptions @ctx)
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
        reg (::mcp/subscriptions @ctx)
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

(deftest unsubscribe-evicts-queued-pending-events-test
  (let [ctx (context)
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
        reg (::mcp/subscriptions @ctx)
        written (atom [])
        in-flight-cb (atom nil)
        mb (mailbox/create {:write-async-fn (fn [item succeed _]
                                              (let [payload (if (fn? item) (item) item)]
                                                (if (some? payload)
                                                  (do (swap! written conj payload)
                                                      (reset! in-flight-cb succeed))
                                                  (succeed))))
                            :buffer-size 16})
        drain-all! (fn []
                     (while @in-flight-cb
                       (let [cb (first (reset-vals! in-flight-cb nil))]
                         (cb))))
        done (subscriptions/listen ctx {::mcp/request-id "evict"
                                        ::mcp/outbound-mailbox mb}
                                   {:notifications {:toolsListChanged true
                                                    :resourceSubscriptions ["file:///secret" "file:///public"]}})]
    ;; Ack is held in flight; queue events then revoke before they are pulled.
    (server/notify-resource-changed ctx "file:///secret")
    (server/notify-resource-changed ctx "file:///public")
    (server/unsubscribe-resource ctx (constantly true) "file:///secret")
    (server/notify-list-changed ctx :tools)
    (server/configure! ctx {:can-receive-event? (constantly :unsubscribe)})
    (server/notify-list-changed ctx :tools)
    (let [accepted (mapv :accepted (server/subscription-listeners ctx))]
      (drain-all!)
      (server/stop-subscriptions ctx)
      (is (= {:done {:_meta {era/meta-subscription-id "evict"}}
              :accepted [{"resourceSubscriptions" ["file:///public"]}]
              :events [{:method "notifications/subscriptions/acknowledged"
                        :notifications {:toolsListChanged true
                                        :resourceSubscriptions ["file:///secret" "file:///public"]}}
                       {:method "notifications/resources/updated"
                        :uri "file:///public"}]}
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
        ctx (server/create-server {:server-info (server/server-info "S" "1")
                                   :serde failing-serde
                                   :tools [(server/tool "t" (server/obj-schema nil {} []) (fn [_ _] "ok"))]})
        reg (::mcp/subscriptions @ctx)
        in-flight-cb (atom nil)
        mb (mailbox/create {:write-async-fn (fn [item succeed _]
                                              (let [payload (if (fn? item) (item) item)]
                                                (if (some? payload)
                                                  (reset! in-flight-cb succeed)
                                                  (succeed))))
                            :buffer-size 8})
        done (subscriptions/listen ctx {::mcp/request-id "ser-fail"
                                        ::mcp/outbound-mailbox mb
                                        ::mcp/outbound-batch? true}
                                   {:notifications {:toolsListChanged true}})]
    ;; Ack is held in flight; enqueue one notification and begin draining close.
    (subscriptions/notify-list-changed reg :tools)
    (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
    ;; Completing ack triggers pull-from-listener! for the pending notification, where serialization throws.
    (let [cb (first (reset-vals! in-flight-cb nil))]
      (cb))
    (let [failure (deref (:closed-fut mb) 1000 ::timeout)]
      (is (= {:done? false
              :failure-cause :write-error
              :listeners []}
             {:done? (.isDone ^CompletableFuture done)
              :failure-cause (:cause failure)
              :listeners (subscriptions/listeners reg)})))))

(deftest adaptive-bucket-promotion-and-cleanup-test
  (let [ctx (context)
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
        reg (::mcp/subscriptions @ctx)
        sent (atom {})
        open (fn [id]
               (subscriptions/listen ctx {::mcp/request-id id
                                          ::mcp/send-to-client #(swap! sent update id (fnil conj []) %)}
                                     {:notifications {:toolsListChanged true
                                                      :resourceSubscriptions ["file:///doc"]}}))
        done-1 (open 1)
        l1 (first (subscriptions/listeners reg))
        single-list-bucket (.get ^ConcurrentHashMap (:by-list-kind reg) :tools)
        single-uri-bucket (.get ^ConcurrentHashMap (:by-uri reg) "file:///doc")
        done-2 (open 2)
        l2 (first (remove #(identical? l1 %) (subscriptions/listeners reg)))
        multi-list-bucket (.get ^ConcurrentHashMap (:by-list-kind reg) :tools)
        multi-uri-bucket (.get ^ConcurrentHashMap (:by-uri reg) "file:///doc")
        promoted-sizes [(.size ^ConcurrentHashMap multi-list-bucket)
                        (.size ^ConcurrentHashMap multi-uri-bucket)]]
    (subscriptions/notify-list-changed reg :tools)
    (subscriptions/notify-resource-updated reg "file:///doc")
    (subscriptions/close-listener! reg l1)
    (let [after-l1-list-size (.size ^ConcurrentHashMap (.get ^ConcurrentHashMap (:by-list-kind reg) :tools))
          after-l1-uri-size (.size ^ConcurrentHashMap (.get ^ConcurrentHashMap (:by-uri reg) "file:///doc"))]
      (subscriptions/notify-resource-updated reg "file:///doc")
      (subscriptions/close-listener! reg l2)
      (let [empty-counts {:entries (.size ^ConcurrentHashMap (:entries reg))
                          :by-list-kind (.size ^ConcurrentHashMap (:by-list-kind reg))
                          :by-uri (.size ^ConcurrentHashMap (:by-uri reg))}
            done-3 (open 3)
            reopened-single? (not (instance? ConcurrentHashMap
                                             (.get ^ConcurrentHashMap (:by-uri reg) "file:///doc")))]
        (subscriptions/close-all reg)
        (is (= {:single-is-listener? [true true]
                :promoted-to-chm? [true true]
                :promoted-sizes [2 2]
                :after-l1-sizes [1 1]
                :empty-counts {:entries 0 :by-list-kind 0 :by-uri 0}
                :reopened-single? true
                :after-close-all-counts {:entries 0 :by-list-kind 0 :by-uri 0}
                :done-ids [1 2 3]
                :counts {1 3 2 4 3 1}}
               {:single-is-listener? [(identical? l1 single-list-bucket)
                                      (identical? l1 single-uri-bucket)]
                :promoted-to-chm? [(instance? ConcurrentHashMap multi-list-bucket)
                                   (instance? ConcurrentHashMap multi-uri-bucket)]
                :promoted-sizes promoted-sizes
                :after-l1-sizes [after-l1-list-size after-l1-uri-size]
                :empty-counts empty-counts
                :reopened-single? reopened-single?
                :after-close-all-counts {:entries (.size ^ConcurrentHashMap (:entries reg))
                                         :by-list-kind (.size ^ConcurrentHashMap (:by-list-kind reg))
                                         :by-uri (.size ^ConcurrentHashMap (:by-uri reg))}
                :done-ids (mapv #(get-in (deref % 1000 ::timeout) [:_meta era/meta-subscription-id])
                                [done-1 done-2 done-3])
                :counts (update-vals @sent count)}))))))

(deftest multi-listener-bucket-mutation-during-traversal-test
  (let [ctx (context)
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
        serde (:serde @ctx)
        reg (::mcp/subscriptions @ctx)
        received (atom [])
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
                   ids)]
    ;; Mutate the ConcurrentHashMap bucket while iterating via unsubscribe-uri.
    (subscriptions/unsubscribe-uri reg #(even? (:subscription-id %)) "file:///shared")
    (subscriptions/notify-resource-updated reg "file:///shared")
    (let [after-unsub (set @received)
          _ (reset! received [])]
      ;; Mutate the ConcurrentHashMap bucket during fan-out via :unsubscribe and :close.
      (subscriptions/notify-resource-updated
       reg "file:///shared"
       {:can-receive-event? (fn [{:keys [subscription-id]} _]
                              (cond
                                (zero? (mod subscription-id 5)) :close
                                (zero? (mod subscription-id 3)) :unsubscribe
                                :else :allow))})
      (let [after-filter (set @received)
            _ (reset! received [])]
        (subscriptions/notify-resource-updated reg "file:///shared")
        (let [after-second (set @received)
              closed-ids (set (keep (fn [[id ^CompletableFuture fut]]
                                      (when (.isDone fut) id))
                                    futs))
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
                                              :by-uri (.size ^ConcurrentHashMap (:by-uri reg))}})))))))

(deftest pull-fn-reused-across-notifications-and-reschedules-test
  (let [ctx (context)
        _ (server/add-resource ctx (server/resource-spec "file:///r" "r" (constantly "x")))
        reg (::mcp/subscriptions @ctx)
        offered (atom [])
        written (atom [])
        in-flight-cb (atom nil)
        mb (mailbox/create {:write-async-fn (fn [item succeed _]
                                              (swap! offered conj item)
                                              (let [payload (if (fn? item) (item) item)]
                                                (if (some? payload)
                                                  (do (swap! written conj payload)
                                                      (reset! in-flight-cb succeed))
                                                  (succeed))))
                            :buffer-size 16})
        drain-all! (fn []
                     (while @in-flight-cb
                       (let [cb (first (reset-vals! in-flight-cb nil))]
                         (cb))))
        done (subscriptions/listen ctx {::mcp/request-id "reuse"
                                        ::mcp/outbound-mailbox mb}
                                   {:notifications {:toolsListChanged true
                                                    :resourceSubscriptions ["file:///a" "file:///b"]}})
        listener (first (subscriptions/listeners reg))
        pull-fn (:pull-fn listener)]
    ;; Queue multiple distinct events while ack is in flight so :batch? false self-reschedules.
    (subscriptions/notify-resource-updated reg "file:///a")
    (subscriptions/notify-resource-updated reg "file:///b")
    (subscriptions/notify-list-changed reg :tools)
    (drain-all!)
    ;; Trigger another notification after going idle.
    (subscriptions/notify-resource-updated reg "file:///a")
    (drain-all!)
    (subscriptions/close-all reg)
    (is (= {:done {:_meta {era/meta-subscription-id "reuse"}}
            :ticket-count 5
            :all-identical-pull-fn? true
            :methods ["notifications/subscriptions/acknowledged"
                      "notifications/resources/updated"
                      "notifications/resources/updated"
                      "notifications/tools/list_changed"
                      "notifications/resources/updated"]}
           {:done (deref done 1000 ::timeout)
            :ticket-count (count @offered)
            :all-identical-pull-fn? (every? #(identical? pull-fn %) @offered)
            :methods (mapv :method (decode-methods ctx @written))}))))
