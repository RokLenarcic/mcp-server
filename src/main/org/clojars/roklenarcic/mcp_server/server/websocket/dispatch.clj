(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.websocket.dispatch
  "Internal message dispatch and fast-path routing for the WebSocket transport."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.util :refer [fn-once]])
  (:import (java.util.concurrent CompletableFuture ConcurrentHashMap)
           (java.util.concurrent.atomic AtomicBoolean AtomicInteger)
           (java.util.function BiConsumer)))

(def ^:private ^:const fast-path-small-frame-chars (* 64 1024))

;; Large frames containing unrelated Unicode escapes should not trigger a parse.
;; Still recognize the actual response keys when their letters are escaped.
(def ^:private escaped-response-key
  #"(?x) \" (?: (?:r|\\u0072)(?:e|\\u0065)(?:s|\\u0073)(?:u|\\u0075)(?:l|\\u006[cC])(?:t|\\u0074)
              | (?:e|\\u0065)(?:r|\\u0072)(?:r|\\u0072)(?:o|\\u006[fF])(?:r|\\u0072) ) \" \s* :")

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

(defn release-permit!
  [^AtomicInteger counter]
  (.decrementAndGet counter))

(defn send-response!
  [{:keys [send-text!]} serde id resp]
  (when resp
    (send-text! (http-util/serialize-response serde resp id))))

(defn recover-error!
  [ctx serde {:keys [item-type id]} e]
  (log/error (rpc/unwrap-exception e) "Error during WebSocket message processing")
  (when (or (= :request item-type) (= :pre-parse item-type))
    (send-response! ctx serde id (rpc/internal-error-response id))))

(defn- supported-modern-version? [template-map version]
  (and (era/modern-versions version)
       (era/version-enabled? template-map version)))

(defn- protocol-version-error
  [template-map modern? {:keys [method params]}]
  (let [version (era/meta-get (:_meta params) era/meta-protocol-version)]
    (cond
      (and modern? (some? version) (not (supported-modern-version? template-map version)))
      (c/unsupported-protocol-version (era/enabled-versions template-map) version)

      (and (not modern?) (not= "initialize" method) (not (era/legacy-enabled? template-map)))
      (c/invalid-request {:supported (era/enabled-versions template-map)}
                         "Legacy protocol versions are disabled"))))

(defn- notification-req-meta
  [{:keys [transport-meta send-text! tracker]} method modern?]
  (cond-> (or transport-meta {})
    modern? (assoc ::mcp/send-to-client send-text!)
    (= "notifications/cancelled" method)
    (assoc ::mcp/cancel-request #(cancel/cancel-id! tracker %1 %2))))

(defn- log-async-notification-error [err]
  (when err
    (log/error (rpc/unwrap-exception err)
               "Async WebSocket notification handler failed")))

(defn- track-async-notification!
  [^CompletableFuture res gate]
  (when gate ((:acquire! gate)))
  (let [release-once! (fn-once [] (when gate ((:release! gate))))]
    (try
      (.whenComplete res
                     (reify BiConsumer
                       (accept [_ _ err]
                         (try
                           (log-async-notification-error err)
                           (finally
                             (release-once!))))))
      (catch Throwable t
        (release-once!)
        (throw t)))))

(defn- resolve-target!
  [{:keys [session-template ensure-legacy-session!]} modern?]
  (if modern? session-template (ensure-legacy-session!)))

(defn- dispatch-notification!
  [ctx {:keys [method] :as parsed} {:keys [table modern? gate]}]
  (when-let [target (resolve-target! ctx modern?)]
    (let [req-meta (notification-req-meta ctx method modern?)
          res (rpc/handle-parsed parsed table target req-meta)]
      (when (instance? CompletableFuture res)
        (track-async-notification! res gate)))))

(defn- complete-request!
  [ctx {:keys [serde id release-once!]} result]
  (if (instance? CompletableFuture result)
    (.whenComplete ^CompletableFuture result
                   (reify BiConsumer
                     (accept [_ resp err]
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
  "Admits a request or sends a subscription disabled/capacity error. Returns a
   zero-arg `release-once!` fn when admitted, or nil when rejected."
  [{:keys [gate sub-counter subscriptions? max-subscriptions] :as ctx} serde id sub?]
  (if sub?
    (cond
      (false? subscriptions?)
      (do (send-response! ctx serde id
                          (rpc/make-response
                           (c/->JSONRPCError -32000
                                             "Subscriptions are disabled"
                                             nil)
                           id))
          nil)

      (try-acquire-permit! sub-counter max-subscriptions)
      (fn-once [] (release-permit! sub-counter))

      :else
      (do (send-response! ctx serde id
                          (rpc/make-response
                           (c/->JSONRPCError -32000
                                             "Subscription listener capacity reached"
                                             {:limit max-subscriptions})
                           id))
          nil))
    (do ((:acquire! gate))
        (fn-once [] ((:release! gate))))))

(defn- invoke-tracked-request!
  [{:keys [transport-meta out-mb send-text! tracker ^AtomicBoolean closed?]}
   {:keys [method id] :as parsed}
   {:keys [table modern?]}
   target]
  (let [req-meta (cond-> (or transport-meta {})
                   modern? (assoc ::mcp/send-to-client send-text!
                                  ::mcp/outbound-mailbox out-mb))
        run-one (fn [cancelled-fut]
                  ;; Recheck after tracking: teardown may have already swept the tracker.
                  (when-not (.get closed?)
                    (rpc/handle-parsed parsed table target
                                       (assoc req-meta ::mcp/cancelled-future cancelled-fut))))]
    (if (and (not= "initialize" method) (some? id))
      (cancel/track-dispatch tracker id run-one)
      (run-one nil))))

(defn- run-admitted-request!
  [ctx {:keys [id] :as parsed} {:keys [serde modern?] :as route} release-once!]
  (if-let [target (resolve-target! ctx modern?)]
    (try
      (let [result (invoke-tracked-request! ctx parsed route target)]
        (complete-request! ctx {:serde serde :id id :release-once! release-once!} result))
      (catch Throwable t
        (try
          (recover-error! ctx serde {:item-type :request :id id} t)
          (finally
            (release-once!)))))
    (release-once!)))

(defn- dispatch-request!
  [ctx {:keys [method id] :as parsed} {:keys [serde modern?] :as route}]
  (let [sub? (and modern? (= "subscriptions/listen" method))]
    (when-let [release-once! (acquire-request-permit! ctx serde id sub?)]
      (run-admitted-request! ctx parsed route release-once!))))

(defn- dispatch-client-resp!
  [{:keys [active-legacy-session transport-meta]} parsed dispatch-table]
  (when-let [ls (active-legacy-session)]
    (rpc/handle-parsed parsed (rpc/dispatch-for dispatch-table false) ls transport-meta)))

(defn- route-valid-message!
  [{:keys [active-legacy-session] :as ctx} template-map parsed notification-gate]
  (let [{:keys [dispatch serde]} template-map
        {:keys [item-type method id]} parsed
        legacy-started? (some? (some-> (active-legacy-session) deref ::mcp/initialized?))
        modern? (era/modern-connection-message? legacy-started? parsed)
        error (protocol-version-error template-map modern? parsed)
        table (rpc/dispatch-for dispatch modern?)]
    (cond
      error
      (when (= :request item-type)
        (send-response! ctx serde id (rpc/make-response error id)))

      (= :client-resp method)
      (dispatch-client-resp! ctx parsed dispatch)

      (= :notification item-type)
      (dispatch-notification! ctx parsed {:table table :modern? modern? :gate notification-gate})

      (= :request item-type)
      (dispatch-request! ctx parsed {:serde serde :table table :modern? modern?}))))

(defn dispatch-parsed!
  [{:keys [session-template ^AtomicBoolean closed?] :as ctx} parsed notification-gate]
  (when-not (.get closed?)
    (let [{:keys [serde] :as template-map} @session-template]
      (try
        (if (= :error (:item-type parsed))
          (send-response! ctx serde (:id parsed)
                          {:jsonrpc "2.0" :error (:error parsed) :id (:id parsed)})
          (route-valid-message! ctx template-map parsed notification-gate))
        (catch Throwable t
          (recover-error! ctx serde parsed t))))))

;; --- fast-path control-plane detection -------------------------------------

(defn- cancel-suffix? [^String msg ^long after]
  (or (.startsWith msg "/cancelled" after)
      (.startsWith msg "\\/cancelled" after)
      (.startsWith msg "\\u002fcancelled" after)
      (.startsWith msg "\\u002Fcancelled" after)))

(defn- maybe-cancel-message?
  [^String msg]
  (loop [idx (.indexOf msg "notifications")]
    (when-not (neg? idx)
      (let [after (+ idx 13)]
        (or (cancel-suffix? msg after)
            (recur (.indexOf msg "notifications" after)))))))

(defn- maybe-client-resp-message?
  [^String msg small?]
  (or (.contains msg "\"result\"")
      (.contains msg "\"error\"")
      (and (.contains msg "\\u")
           (or small? (.find (re-matcher escaped-response-key msg))))))

(defn- fast-path-candidates
  [{:keys [active-legacy-session ^ConcurrentHashMap tracker in-mb]} ^String msg]
  (let [small? (<= (.length msg) fast-path-small-frame-chars)
        cancel? (and small? (not (.isEmpty tracker)) (maybe-cancel-message? msg))
        ls (active-legacy-session)
        client-resp? (boolean
                      (and ls
                           (l.rpc/has-pending-requests? ls)
                           (or small? (mailbox/draining? in-mb))
                           (maybe-client-resp-message? msg small?)))]
    (when (or cancel? client-resp?)
      {:cancel? cancel? :client-resp? client-resp?})))

(defn- tracked-cancel?
  [^ConcurrentHashMap tracker {:keys [item-type method params]}]
  (let [request-id (:requestId params)]
    (and (= :notification item-type)
         (= "notifications/cancelled" method)
         (or (string? request-id) (integer? request-id))
         (.containsKey tracker request-id))))

(defn- fast-path-eligible?
  [tracker {:keys [cancel? client-resp?]} parsed]
  (or (and cancel? (tracked-cancel? tracker parsed))
      (and client-resp? (= :client-resp (:method parsed)))))

(defn- parse-silently [session-template msg]
  (try
    (rpc/parse-string msg (mcp/serde @session-template))
    (catch Throwable _ nil)))

(defn try-fast-path!
  "Inspects an incoming text frame for tracked cancellations or pending legacy
   client replies. Returns ::handled when routed via the fast path, the parsed
   map when parsed but queued normally, or nil when not inspected."
  [{:keys [session-template tracker fast-mb] :as ctx} ^String msg]
  (when-let [candidates (fast-path-candidates ctx msg)]
    (let [parsed (parse-silently session-template msg)]
      (if (and parsed (fast-path-eligible? tracker candidates parsed))
        (do
          (if fast-mb
            (mailbox/offer! fast-mb parsed)
            (dispatch-parsed! ctx parsed nil))
          ::handled)
        ;; Queue cancellations for unknown IDs behind queued requests not yet tracked.
        parsed))))
