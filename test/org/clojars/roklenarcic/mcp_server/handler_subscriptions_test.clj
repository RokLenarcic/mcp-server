(ns org.clojars.roklenarcic.mcp-server.handler-subscriptions-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.resource.lookup :as lookup]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util.concurrent CompletableFuture CountDownLatch TimeUnit Executor)))

(defn- context
  ([] (context {}))
  ([opts]
   (server/make-session (server/server-info "S" "1" nil) (json/serde {})
                        (assoc opts ::mcp/handlers {:tools {"t" {}}}))))

(defn- listen [context sender]
  (subscriptions/listen context {::mcp/request-id 7 ::mcp/send-to-client sender}
                        {:notifications {:toolsListChanged true}}))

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
               {:result (deref done 1000 ::timeout) :listeners (subscriptions/-listeners reg)}))))))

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
                  :active (count (subscriptions/-listeners reg)) :sent @sent}))))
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
          _ (swap! ctx assoc ::mcp/in-flight {7 cancelled})
          done (listen ctx (if (= end :failed-ack) #(throw (ex-info "Disconnected" {})) identity))]
      (when (= end :cancel) (.complete cancelled "Disconnected"))
      (deref done 2000 ::timeout)
      (swap! ctx dissoc ::mcp/in-flight)
      (let [replacement (listen ctx identity)]
        (is (= {:admitted? true :active 1}
               {:admitted? (instance? CompletableFuture replacement)
                :active (count (subscriptions/-listeners reg))})))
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
                :listeners (subscriptions/-listeners reg)})))
      (finally (.countDown release)))))

(deftest ended-listener-snapshot-test
  (let [ctx (context)
        reg (::mcp/subscriptions @ctx)
        sent (atom [])
        done (listen ctx #(swap! sent conj %))
        snapshot (subscriptions/-listeners reg)
        stale-reg (reify subscriptions/SubscriptionRegistry
                    (-add [_ _ _])
                    (-remove [_ _])
                    (-listeners [_] snapshot))]
    (subscriptions/close-all reg)
    (subscriptions/notify-list-changed stale-reg :tools)
    (is (= {:done? true :sent-count 1 :listeners []}
           {:done? (.isDone ^CompletableFuture done)
            :sent-count (count @sent)
            :listeners (subscriptions/-listeners reg)}))))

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
        entries (atom {})
        reg (reify subscriptions/SubscriptionRegistry
              (-add [_ key listener]
                (.complete cancelled "Disconnected")
                (swap! entries assoc key listener))
              (-remove [_ key] (swap! entries dissoc key))
              (-listeners [_] (vals @entries)))
        sent (atom [])]
    (swap! ctx assoc ::mcp/subscriptions reg ::mcp/in-flight {7 cancelled})
    (let [done (listen ctx #(swap! sent conj %))]
      (is (= {:result nil :listeners {} :sent []}
             {:result (deref done 1000 ::timeout) :listeners @entries :sent @sent})))))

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
              :listeners (subscriptions/-listeners (::mcp/subscriptions @ctx))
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
            :listeners (subscriptions/-listeners (::mcp/subscriptions @ctx))}))))
