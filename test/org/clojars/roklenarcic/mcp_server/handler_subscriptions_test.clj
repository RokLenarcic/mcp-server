(ns org.clojars.roklenarcic.mcp-server.handler-subscriptions-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as legacy-http]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream)
           (java.util.concurrent CompletableFuture CountDownLatch TimeUnit Executor)))

(defn- context []
  (server/make-session (server/server-info "S" "1" nil) (json/serde {})
                       {::mcp/handlers {:tools {"t" {}}}}))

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
