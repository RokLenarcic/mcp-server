(ns org.clojars.roklenarcic.mcp-server.handler-subscriptions-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.modern :as h.modern]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util HashMap)
           (java.util.concurrent CompletableFuture CountDownLatch Executor Executors TimeUnit)
           (java.util.concurrent.locks ReentrantLock)))

(defn- context
  ([] (context {}))
  ([opts]
   (server/make-session (server/server-info "S" "1" nil) (json/serde {})
                        (update opts ::mcp/handlers #(merge {:tools {"t" {}}} %)))))

(defn- listen
  ([context sender] (listen context sender nil))
  ([context sender cancelled]
   (subscriptions/listen context (cond-> {::mcp/request-id 7 ::mcp/send-to-client sender}
                                   cancelled (assoc ::mcp/cancelled-future cancelled))
                         {:notifications {:toolsListChanged true}})))

(defn- stale-registry [snapshot]
  (let [reg (subscriptions/registry)]
    (doseq [[i listener] (map-indexed vector snapshot)]
      (#'subscriptions/index-add-locked! reg i listener))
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
        (is (= {:result (c/internal-error nil "Failed to deliver subscription notification")
                :listeners []}
               {:result (deref done 1000 ::timeout) :listeners (subscriptions/listeners reg)}))))))

(deftest listener-admission-test
  (let [ctx (context {::mcp/max-subscription-listeners 1})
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
    (let [ctx (context {::mcp/max-subscription-listeners 1})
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
  (let [ctx (context {::mcp/max-subscription-uris 2})
        sent (atom [])
        uri "file:///a"
        invoke #(subscriptions/listen ctx {::mcp/request-id 7 ::mcp/send-to-client (fn [event] (swap! sent conj event))}
                                      {:notifications %})]
    (server/set-resources-handler ctx (lookup/lookup-map true))
    (is (= {:result (c/invalid-params {:limit 2} "Too many resource URIs in subscription") :sent []}
           {:result (invoke {:resourceSubscriptions [uri uri uri]}) :sent @sent}))
    (let [done (invoke {"resourceSubscriptions" [uri uri]
                        :other/resourceSubscriptions ["file:///ignored" uri uri]})]
      (is (= {:admitted? true :uris [uri uri]}
             {:admitted? (instance? CompletableFuture done)
              :uris (get-in (rpc/json-deserialize (::mcp/serde @ctx) (first @sent))
                            [:params :notifications :resourceSubscriptions])})))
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
            queued (promise)
            executor (reify Executor (execute [_ task] (deliver queued task)))
            calls (atom 0)
            ^CompletableFuture done (listen ctx (fn [_]
                                                  (when (and (= 2 (swap! calls inc)) (= outcome :failed))
                                                    (throw (ex-info "Disconnected" {}))))
                                            cancelled)]
        (subscriptions/notify-list-changed reg :tools {:executor executor})
        (subscriptions/close-listener! reg (first (subscriptions/listeners reg)) {:drop-pending? false})
        (let [pending? (not (.isDone done))]
          (when (= outcome :cancelled)
            (.complete cancelled "Disconnected"))
          (when-let [^Runnable task (deref queued 1000 nil)]
            (.run task))
          (is (= {:pending? true
                  :calls (if (= outcome :cancelled) 1 2)
                  :result (case outcome
                            :delivered {:_meta {era/meta-subscription-id 7}}
                            :failed (c/internal-error nil "Failed to deliver subscription notification")
                            :cancelled nil)
                  :listeners []}
                 {:pending? pending?
                  :calls @calls
                  :result (deref done 1000 ::timeout)
                  :listeners (subscriptions/listeners reg)})))))))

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
    (server/notify-resources-list-changed session)
    (server/stop-subscriptions session)
    (is (= {:legacy-registry nil :modern-open? true :sent-count 1}
           {:legacy-registry (::mcp/subscriptions @session)
            :modern-open? (not (.isDone ^CompletableFuture done))
            :sent-count (count @sent)}))
    (subscriptions/close-all reg)))

(deftest cancellation-during-registration-test
  (let [ctx (context)
        cancelled (CompletableFuture.)
        backing (HashMap.)
        entries (proxy [HashMap] []
                  (put [k v]
                    (.complete cancelled "Disconnected")
                    (.put backing k v))
                  (remove [k] (.remove backing k))
                  (values [] (.values backing))
                  (size [] (.size backing)))
        reg (subscriptions/->Registry (ReentrantLock.) entries (HashMap.) (HashMap.))
        sent (atom [])]
    (swap! ctx assoc ::mcp/subscriptions reg)
    (let [done (listen ctx #(swap! sent conj %) cancelled)]
      (is (= {:result nil :listeners [] :sent []}
             {:result (deref done 1000 ::timeout)
              :listeners (subscriptions/listeners reg)
              :sent @sent})))))

(deftest cancellation-before-registration-never-registers-test
  (testing "request cancelled during on-subscribe never touches registry or mailbox"
    (let [cancelled (CompletableFuture.)
          puts (atom 0)
          backing (HashMap.)
          entries (proxy [HashMap] []
                    (put [k v] (swap! puts inc) (.put backing k v))
                    (remove [k] (.remove backing k))
                    (values [] (.values backing))
                    (size [] (.size backing)))
          reg (subscriptions/->Registry (ReentrantLock.) entries (HashMap.) (HashMap.))
          ctx (context {::mcp/on-subscribe (fn [_ accepted]
                                             (.complete cancelled "Disconnected")
                                             accepted)})
          sent (atom [])]
      (swap! ctx assoc ::mcp/subscriptions reg)
      (let [done (listen ctx #(swap! sent conj %) cancelled)]
        (is (= {:result nil :puts 0 :listeners [] :sent []}
               {:result (deref done 1000 ::timeout)
                :puts @puts
                :listeners (subscriptions/listeners reg)
                :sent @sent})))))

  (testing "already-closed shared mailbox is never registered"
    (let [ctx (context)
          reg (::mcp/subscriptions @ctx)
          sent (atom [])
          mb (mailbox/create {:write-fn #(swap! sent conj %)})]
      (mailbox/abort! mb nil)
      (let [done (subscriptions/listen ctx {::mcp/request-id 7 ::mcp/stream-mailbox mb}
                                       {:notifications {:toolsListChanged true}})]
        (is (= {:result nil :listeners [] :sent []}
               {:result (deref done 1000 ::timeout)
                :listeners (subscriptions/listeners reg)
                :sent @sent}))))))

(deftest queued-stdio-listener-after-eof-test
  (let [queued (promise)
        executor (reify Executor (execute [_ task] (deliver queued task)))
        ctx (server/make-session (server/server-info "S" "1" nil) (json/serde {}) {}
                                 (server/add-async-to-dispatch (server/make-dispatch) executor))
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
  (let [ctx (context {::mcp/max-subscription-listeners 1})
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
            (let [{:keys [method params]} (rpc/json-deserialize serde m)]
              (cond-> {:method method}
                (:uri params) (assoc :uri (:uri params))
                (:notifications params) (assoc :notifications (:notifications params)))))
          messages)))

(deftest on-subscribe-admission-filtering-and-rejection-test
  (let [ctx (context {mcp/on-subscribe
                      (fn [req accepted]
                        (case (:user (modern/transport-meta req))
                          :banned (c/->JSONRPCError -32001 "Forbidden" nil)
                          :alice (update accepted "resourceSubscriptions"
                                         (fn [uris] (filterv #(= "file:///public" %) uris)))))})
        _ (server/set-resources-handler ctx (lookup/lookup-map true))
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
                        (let [user (:user (modern/transport-meta (:request listener)))]
                          (if (= :secret (:visibility (:meta event)))
                            (get @decisions user :skip)
                            :allow)))})
        _ (server/set-resources-handler ctx (lookup/lookup-map true))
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
          remaining (count (subscriptions/listeners (::mcp/subscriptions @ctx)))]
      (server/stop-subscriptions ctx)
      (is (= {:dave-closed? true
              :carol-still-open? true
              :remaining-before-stop 3
              :counts {:alice 3 :bob 2 :carol 1 :dave 1}}
             {:dave-closed? dave-done?
              :carol-still-open? (not carol-done?)
              :remaining-before-stop remaining
              :counts (update-vals sent #(count @%))})))))

(deftest proactive-revocation-and-bus-ingress-test
  (let [ctx (context {mcp/auto-notify-list-changes? false
                      ::mcp/handlers {:tools {"t" {}} :prompts {"p" {}}}})
        _ (server/set-resources-handler ctx (lookup/lookup-map true))
        alice-sent (atom [])
        bob-sent (atom [])
        alice (modern-listen ctx {::mcp/request-id 1 ::mcp/send-to-client #(swap! alice-sent conj %) :user :alice}
                             {:toolsListChanged true :promptsListChanged true :resourcesListChanged true
                              :resourceSubscriptions ["file:///a" "file:///b"]})
        bob (modern-listen ctx {::mcp/request-id 2 ::mcp/send-to-client #(swap! bob-sent conj %) :user :bob}
                           {:toolsListChanged true :resourceSubscriptions ["file:///a"]})]
    ;; auto-notify-list-changes? false suppresses local add-tool notifications
    (server/add-tool ctx (server/tool "t2" "d" (server/obj-schema nil {} []) (fn [_ _] "ok")))
    ;; Explicit bus ingress delivers list changes for all kinds
    (server/notify-tools-list-changed ctx)
    (server/notify-prompts-list-changed ctx)
    (server/notify-resources-list-changed ctx)
    ;; Surgical URI revocation removes file:///a for alice only without closing her stream
    (server/unsubscribe-resource ctx #(= :alice (:user (modern/transport-meta (:request %)))) "file:///a")
    (server/notify-resource-changed ctx "file:///a")
    (server/notify-resource-changed ctx "file:///b")
    ;; Selective stream revocation closes bob only
    (server/close-subscriptions ctx #(= :bob (:user (modern/transport-meta (:request %)))))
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

(deftest per-call-executor-overrides-test
  (let [delivery-exec (Executors/newSingleThreadExecutor)
        fanout-exec (Executors/newSingleThreadExecutor)]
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
        (server/notify-tools-list-changed ctx {:executor delivery-exec
                                               :fanout-executor fanout-exec})
        (is (= {:off-caller-fanout? true :off-caller-delivery? true}
               {:off-caller-fanout? (not (identical? caller-thread (deref fanout-thread 2000 nil)))
                :off-caller-delivery? (not (identical? caller-thread (deref delivery-thread 2000 nil)))}))
        (server/stop-subscriptions ctx)
        (deref done 2000 ::timeout))
      (finally
        (.shutdownNow delivery-exec)
        (.shutdownNow fanout-exec)))))

(deftest subscription-config-validation-test
  (doseq [bad [{mcp/on-subscribe "not-a-fn"}
               {mcp/can-receive-event? 42}]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (context bad)))))
