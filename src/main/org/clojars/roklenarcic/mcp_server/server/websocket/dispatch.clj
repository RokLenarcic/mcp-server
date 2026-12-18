(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.websocket.dispatch
  "Internal message dispatch and fast-path routing for the WebSocket transport."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.util :refer [bound-bi-consumer fn-once]])
  (:import (java.util.concurrent CompletableFuture)
           (java.util.concurrent.atomic AtomicBoolean AtomicInteger)))

(defn try-acquire-permit!
  [^AtomicInteger counter limit]
  (if (nil? limit)
    (do (.incrementAndGet counter) true)
    (let [cap (int limit)]
      (loop []
        (let [n (.get counter)]
          (cond
            (>= n cap) false
            (.compareAndSet counter n (inc n)) true
            :else (recur)))))))

(defn send-response!
  [{:keys [send-text!]} serde id resp]
  (when resp
    (send-text! (http-util/serialize-response serde resp id))))

(defn recover-error!
  [ctx serde {:keys [item-type id]} e]
  (log/error (rpc/unwrap-exception e) "Error during WebSocket message processing")
  (when (or (= :request item-type) (= :pre-parse item-type))
    (send-response! ctx serde id (rpc/internal-error-response id))))

(defn- track-async-notification!
  [^CompletableFuture res gate]
  (when gate ((:acquire! gate)))
  (let [release-once! (fn-once [] (when gate ((:release! gate))))]
    (try
      (.whenComplete res
                     (fn [_ err]
                       (try
                         (when err
                           (log/error (rpc/unwrap-exception err)
                                      "Async WebSocket notification handler failed"))
                         (finally
                           (release-once!)))))
      (catch Throwable t
        (release-once!)
        (throw t)))))

(defn- resolve-target!
  [{:keys [session-template ensure-legacy-session!]} modern?]
  (if modern? session-template (ensure-legacy-session!)))

(defn- dispatch-notification!
  [{:keys [transport-meta send-text!] :as ctx} parsed {:keys [table modern? gate]}]
  (when-let [target (resolve-target! ctx modern?)]
    (let [req-meta (cond-> (or transport-meta {})
                     modern? (assoc ::mcp/send-to-client send-text!))
          res (rpc/handle-parsed parsed table target req-meta)]
      (when (instance? CompletableFuture res)
        (track-async-notification! res gate)))))

(defn- complete-request!
  [ctx {:keys [serde id release-once!]} result]
  (if (instance? CompletableFuture result)
    (.whenComplete ^CompletableFuture result
                   (bound-bi-consumer
                    (fn [resp err]
                      (try
                        (if err
                          (recover-error! ctx serde {:item-type :request :id id} err)
                          (send-response! ctx serde id resp))
                        (finally
                          (release-once!))))))
    (try
      (send-response! ctx serde id result)
      (finally
        (release-once!)))))

(defn- acquire-request-permit!
  "Returns a zero-arg release function, or nil for a rejected subscription."
  [{:keys [gate ^AtomicInteger sub-counter max-subscriptions]} sub?]
  (if sub?
    (when (try-acquire-permit! sub-counter max-subscriptions)
      (fn-once [] (.decrementAndGet sub-counter)))
    (do ((:acquire! gate))
        (fn-once [] ((:release! gate))))))

(defn- invoke-request!
  [{:keys [transport-meta out-mb send-text! ^AtomicBoolean closed?] :as ctx}
   parsed {:keys [table modern? tracked]}]
  (when-not (.get closed?)
    (when-let [target (resolve-target! ctx modern?)]
      (let [req-meta (cond-> (assoc transport-meta ::mcp/cancelled-future (:fut tracked))
                       modern? (assoc ::mcp/send-to-client send-text!
                                      ::mcp/outbound-mailbox out-mb))]
        (rpc/handle-parsed parsed table target req-meta)))))

(defn- dispatch-request!
  [ctx {:keys [method id] :as parsed} {:keys [serde modern? tracked] :as route}]
  (let [sub? (and modern? (= "subscriptions/listen" method))]
    (if-let [release! (acquire-request-permit! ctx sub?)]
      (try
        (let [result (cancel/run-cancellable tracked #(invoke-request! ctx parsed route))]
          (complete-request! ctx {:serde serde :id id :release-once! release!} result))
        (catch Throwable t
          (release!)
          (throw t)))
      (when (cancel/claim-finish! tracked)
        (send-response! ctx serde id
                        (rpc/make-error-response -32000 "Subscription listener capacity reached"
                                                 {:limit (:max-subscriptions ctx)} id))))))

(defn- dispatch-client-resp!
  [{:keys [active-legacy-session transport-meta]} parsed dispatch-table]
  (when-let [ls (active-legacy-session)]
    (rpc/handle-parsed parsed (rpc/dispatch-for dispatch-table false) ls transport-meta)))

(defn- route-valid-message!
  [{:keys [active-legacy-session] :as ctx} template-map parsed notification-gate tracked]
  (let [{:keys [dispatch serde]} template-map
        {:keys [item-type method id]} parsed
        legacy-started? (some? (some-> (active-legacy-session) deref ::mcp/initialized?))
        modern? (era/modern-connection-message? legacy-started? parsed)
        error (era/protocol-version-error template-map modern? parsed)
        table (rpc/dispatch-for dispatch modern?)]
    (cond
      error
      (when (and (= :request item-type) (cancel/claim-finish! tracked))
        (send-response! ctx serde id (rpc/make-response error id)))

      (= :client-resp method)
      (dispatch-client-resp! ctx parsed dispatch)

      (= :notification item-type)
      (dispatch-notification! ctx parsed {:table table :modern? modern? :gate notification-gate})

      (= :request item-type)
      (dispatch-request! ctx parsed {:serde serde :table table :modern? modern? :tracked tracked}))))

(defn- dispatch-parsed!
  [{:keys [session-template ^AtomicBoolean closed?] :as ctx} parsed notification-gate tracked]
  (when-not (or (.get closed?) (rpc/cancelled? (:fut tracked)))
    (let [{:keys [serde] :as template-map} @session-template]
      (try
        (if (= :error (:item-type parsed))
          (send-response! ctx serde (:id parsed)
                          {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)})
          (route-valid-message! ctx template-map parsed notification-gate tracked))
        (catch Throwable t
          (cancel/claim-finish! tracked)
          (when-not (rpc/cancelled? (:fut tracked))
            (recover-error! ctx serde parsed t)))))))

(defn enqueue!
  "Register requests before the inbound gate. Replies and cancellations bypass
   that gate so they can unblock both queued and running requests."
  [{:keys [tracker fast-mb in-mb gate] :as ctx} {:keys [id item-type method params] :as parsed}]
  (if (and (= :notification item-type) (#{:client-resp "notifications/cancelled"} method))
    (let [ctx (cond-> ctx
                (= "notifications/cancelled" method)
                (assoc-in [:transport-meta ::mcp/cancel-request]
                          (cancel/cancel-callback tracker (:requestId params))))]
      (if fast-mb
        (mailbox/offer! fast-mb (bound-fn [] (dispatch-parsed! ctx parsed nil nil)))
        (dispatch-parsed! ctx parsed nil nil)))
    (let [tracked (when (and (= :request item-type) (not= "initialize" method))
                    (cancel/track! tracker id))]
      ;; A concurrent close may have swept the tracker before registration.
      (when-not (= :ok (mailbox/offer! in-mb (bound-fn [] (dispatch-parsed! ctx parsed gate tracked))))
        (cancel/cancel! tracked "Connection closed")))))
