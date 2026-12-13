(ns org.clojars.roklenarcic.mcp-server.server.websocket
  "Container-agnostic WebSocket transport engine for MCP.

   Serves both protocol eras on a single multiplexed bidirectional connection:
   - Modern (2026-07-28): dispatches against the shared server context atom
     without mutating it, attaches handshake `:transport-meta` to every
     message's `req-meta`, and shares the connection's bounded outbound mailbox
     (`::mcp/outbound-mailbox`) across responses, notifications, and all
     active `subscriptions/listen` streams.
   - Legacy (2025-06-18, 2025-11-25): lazily clones a per-connection legacy
     session atom on the first legacy message, supporting `initialize`,
     server-to-client requests, and session change watchers.

    Each connection uses bounded single-flight FIFO mailboxes (`mailbox.clj`):
   - An outbound mailbox serializing all socket writes (blocking `:send-fn` or
     non-blocking `:send-async-fn`), pulling conflated subscription frames one
     at a time for round-robin fairness, and coalescing idle keep-alive pings.
   - An inbound mailbox bounding queued incoming frames and isolating shared
      worker pools from flooding clients.
    - When an inbound executor is configured, a separate mailbox dispatches
      fast-path cancellations and legacy client replies so they can unblock
      handlers even when the inbound executor is saturated."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [fn-once]])
  (:import (java.nio.charset StandardCharsets)
           (java.util Set UUID)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap Executor ScheduledExecutorService ScheduledFuture ScheduledThreadPoolExecutor ThreadFactory TimeUnit)
           (java.util.concurrent.atomic AtomicBoolean AtomicInteger AtomicReference)
           (java.util.function BiConsumer)))

;; --- RFC 6455 close codes --------------------------------------------------

(def ^:const close-normal 1000)
(def ^:const close-going-away 1001)
(def ^:const close-unsupported-data 1003)
(def ^:const close-policy-violation 1008)
(def ^:const close-message-too-big 1009)
(def ^:const close-internal-error 1011)

;; --- defaults & keep-alive scheduler ---------------------------------------

(def default-max-message-bytes (* 4 1024 1024))
(def default-max-in-flight 8)
(def default-max-subscriptions 16)
(def default-ping-interval-ms 15000)
(def default-ping-timeout-ms 45000)
(def default-client-req-timeout-ms 120000)

(def ^:private ^ScheduledExecutorService scheduler
  (delay
    (doto (ScheduledThreadPoolExecutor.
           1
           (reify ThreadFactory
             (newThread [_ r]
               (doto (Thread. ^Runnable r "mcp-ws-keepalive") (.setDaemon true)))))
      (.setRemoveOnCancelPolicy true))))

(def ^:private fast-path-executor
  (delay (util/new-daemon-task-executor "mcp-ws-fast-path-")))

(defn- cancel-timer!
  [^ScheduledFuture sf]
  (when sf
    (try (.cancel sf false)
         (catch Throwable e (log/error e "WebSocket keep-alive timer cancellation failed")))))

;; --- connection set for server shutdown ------------------------------------

(defn connections
  "Creates a thread-safe connection set for tracking active WebSocket
   connections. Pass it as `:connections` to `connect` or `ring-handler`, then
   call `close-all!` during server shutdown."
  ^Set []
  (ConcurrentHashMap/newKeySet))

(defn close-all!
  "Closes every connection currently tracked in `conns` (defaulting to RFC 6455
   1001 Going Away). Returns a CompletableFuture that completes once all
   connections have finished tearing down."
  ([conns] (close-all! conns close-going-away "Server shutting down"))
  ([^Set conns code reason]
   (if-not conns
     (CompletableFuture/completedFuture nil)
     (let [snapshot (vec conns)
           futs (into-array CompletableFuture
                            (map (fn [conn]
                                   ((:close! conn) code reason))
                                 snapshot))]
       (CompletableFuture/allOf futs)))))

;; --- option validation & helpers -------------------------------------------

(defn- validate-executor! [option exec]
  (when (and (some? exec) (not (instance? Executor exec)))
    (throw (ex-info (str option " must be a java.util.concurrent.Executor or nil")
                    {option exec})))
  exec)

(defn validate-opts
  "Validates and normalizes WebSocket transport options."
  [{:keys [max-message-bytes outbound-buffer-size inbound-buffer-size
           max-in-flight max-subscriptions inbound-executor outbound-executor
           ping-interval-ms ping-timeout-ms client-req-timeout-ms connections]
    :or {max-message-bytes default-max-message-bytes
         outbound-buffer-size mailbox/default-buffer-size
         inbound-buffer-size mailbox/default-buffer-size
         max-in-flight default-max-in-flight
         max-subscriptions default-max-subscriptions
         ping-interval-ms default-ping-interval-ms
         ping-timeout-ms default-ping-timeout-ms
         client-req-timeout-ms default-client-req-timeout-ms}}]
  (when (and (some? connections) (or (not (instance? Set connections)) (set? connections)))
    (throw (ex-info ":connections must be a mutable java.util.Set or nil" {:connections connections})))
  {:max-message-bytes (bounded/validate-limit :max-message-bytes max-message-bytes)
   :outbound-buffer-size (or (bounded/validate-limit :outbound-buffer-size outbound-buffer-size)
                             mailbox/default-buffer-size)
   :inbound-buffer-size (or (bounded/validate-limit :inbound-buffer-size inbound-buffer-size)
                            mailbox/default-buffer-size)
   :max-in-flight (bounded/validate-limit :max-in-flight max-in-flight)
   :max-subscriptions (bounded/validate-limit :max-subscriptions max-subscriptions 0)
   :inbound-executor (validate-executor! :inbound-executor inbound-executor)
   :outbound-executor (validate-executor! :outbound-executor outbound-executor)
   :ping-interval-ms (when-let [interval (http-util/validate-ms :ping-interval-ms ping-interval-ms Long/MIN_VALUE)]
                       (when (pos? interval) interval))
   :ping-timeout-ms (http-util/validate-ms :ping-timeout-ms ping-timeout-ms 1)
   :client-req-timeout-ms (or (http-util/validate-ms :client-req-timeout-ms client-req-timeout-ms 1)
                              default-client-req-timeout-ms)
   :connections connections})

(defn- exceeds-utf8-limit?
  [^String s ^long limit]
  (let [len (.length s)]
    (cond
      (> len limit) true
      (<= (* 3 (long len)) limit) false
      :else (> (alength (.getBytes s StandardCharsets/UTF_8)) limit))))

(defn- try-acquire-permit!
  [^AtomicInteger counter limit]
  (if (nil? limit)
    (do (.incrementAndGet counter) true)
    (let [cap (int limit)]
      (loop []
        (let [n (.get counter)]
          (if (>= n cap)
            false
            (if (.compareAndSet counter n (inc n))
              true
              (recur))))))))

(defn- release-permit!
  [^AtomicInteger counter]
  (.decrementAndGet counter))

(defn- outbound-fail-close
  [cause]
  (case cause
    :overflow [close-policy-violation "Outbound buffer overflow"]
    :executor-rejected [close-internal-error "Outbound executor rejected task"]
    [close-internal-error "Outbound write failed"]))

(defn- inbound-fail-close
  [cause]
  (if (= :overflow cause)
    [close-policy-violation "Inbound buffer overflow"]
    [close-internal-error "Inbound dispatch failed"]))

;; --- connection primitives & lifecycle helpers -----------------------------

(defn- make-in-flight-gate
  "Gates inbound draining when unfinished non-subscription requests and async
   notifications reach `max-in-flight`. Works with the inbound mailbox's
   `:write-async-fn` contract: returning without calling `continue!` suspends
   draining non-blockingly until `:release!` or `:close!` invokes the parked
   callback. Closing the gate immediately resumes any paused callback so the
   mailbox can settle `:closed-fut`."
  [max-in-flight]
  (let [state (atom {:in-flight 0 :resume nil :closed? false})]
    {:acquire! #(swap! state update :in-flight inc)
     :release! (fn []
                 (let [[prev] (swap-vals! state
                                          #(-> % (update :in-flight dec) (assoc :resume nil)))]
                   (when-let [resume (:resume prev)]
                     (resume))))
     :continue-or-pause! (fn [continue!]
                           (if-not max-in-flight
                             (continue!)
                             (let [res (swap! state
                                              (fn [{:keys [in-flight closed?] :as s}]
                                                (if (and (not closed?) (>= in-flight max-in-flight))
                                                  (assoc s :resume continue!)
                                                  s)))]
                               (when-not (identical? continue! (:resume res))
                                 (continue!)))))
     :close! (fn []
               (let [[prev] (swap-vals! state #(assoc % :closed? true :resume nil))]
                 (when-let [resume (:resume prev)]
                   (resume))))}))

(defn- make-outbound-mailbox
  [{:keys [send-fn send-async-fn ping-fn ping-async-fn]}
   {:keys [outbound-executor outbound-buffer-size]}
   on-ping on-overflow]
  (let [async-write? (or send-async-fn (and ping-async-fn (not ping-fn)))]
    (mailbox/create
     (cond-> {:executor outbound-executor
              :buffer-size outbound-buffer-size
              :on-overflow on-overflow}
       async-write?
       (assoc :write-async-fn
              (fn [item succeed fail]
                (if (identical? mailbox/idle-item item)
                  (do (on-ping)
                      (cond
                        ping-async-fn (ping-async-fn succeed fail)
                        ping-fn (try (ping-fn) (succeed) (catch Throwable t (fail t)))
                        :else (succeed)))
                  (let [text (if (fn? item) (item) item)]
                    (cond
                      (nil? text) (succeed)
                      send-async-fn (send-async-fn text succeed fail)
                      :else (do (send-fn text) (succeed)))))))

       (not async-write?)
       (assoc :write-fn
              (fn [item]
                (if (identical? mailbox/idle-item item)
                  (do (on-ping)
                      (when ping-fn (ping-fn)))
                  (when-some [text (if (fn? item) (item) item)]
                    (send-fn text)))))))))

(defn- active-legacy-session
  "Returns the live legacy session atom, or nil if uncreated or closed."
  [legacy-session]
  (let [v @legacy-session]
    (when (and (some? v) (not= :closed v))
      v)))

(defn- ensure-legacy-session!
  [{:keys [legacy-session session-template client-req-timeout-ms send-text!]}]
  (let [cur @legacy-session]
    (cond
      (= :closed cur) nil
      (some? cur) cur
      :else
      (let [candidate (atom (-> @session-template
                                (assoc ::mcp/id (str (UUID/randomUUID))
                                       ::mcp/timeout-ms client-req-timeout-ms
                                       ::mcp/send-to-client send-text!)
                                (dissoc ::mcp/subscriptions
                                        ::mcp/on-subscribe
                                        ::mcp/can-receive-event?
                                        ::mcp/auto-notify-list-changes?)))]
        (add-watch candidate ::watcher l.client/change-watcher)
        (if (compare-and-set! legacy-session nil candidate)
          candidate
          (do (remove-watch candidate ::watcher)
              (active-legacy-session legacy-session)))))))

(defn- close-legacy-session!
  [{:keys [legacy-session]} reason]
  (let [[prev] (reset-vals! legacy-session :closed)]
    (when (and (some? prev) (not= :closed prev))
      (remove-watch prev ::watcher)
      (swap! prev dissoc ::mcp/send-to-client)
      (l.rpc/fail-session-requests! prev (or reason "WebSocket connection closed")))))

(defn- teardown!
  [{:keys [^AtomicBoolean closed? keep-alive connections runtime gate tracker
           close-socket! ^CompletableFuture closed-fut] :as ctx}
   code reason notify-socket?]
  (when (.compareAndSet closed? false true)
    (let [{:keys [out-mb in-mb fast-mb conn]} @runtime]
      (cancel-timer! (first (reset-vals! keep-alive nil)))
      (when (and connections conn)
        (.remove ^Set connections conn))
      (run! mailbox/abort! (keep identity [in-mb fast-mb]))
      ((:close! gate))
      (cancel/cancel-all! tracker (or reason "Connection closed"))
      (close-legacy-session! ctx reason)
      (when out-mb
        (mailbox/abort! out-mb nil))
      (when (and notify-socket? close-socket!)
        (close-socket! code reason))
      (.whenComplete (CompletableFuture/allOf (into-array CompletableFuture (keep :closed-fut [out-mb in-mb fast-mb])))
                     (reify BiConsumer
                       (accept [_ _ _]
                         (.complete closed-fut nil))))))
  closed-fut)

(defn- watch-mailbox-failure!
  [ctx mb fail->close]
  (.thenAccept ^CompletableFuture (:closed-fut mb)
               (fn [failure]
                 (when failure
                   (let [[code reason] (fail->close (:cause failure))]
                     (teardown! ctx code reason true))))))

;; --- message dispatch ------------------------------------------------------

(defn- send-response!
  [{:keys [send-text!]} serde id resp]
  (when resp
    (send-text! (http-util/serialize-response serde resp id))))

(defn- recover-error!
  [ctx serde item-type id e]
  (log/error (rpc/unwrap-exception e) "Error during WebSocket message processing")
  (when (or (= :request item-type) (= :pre-parse item-type))
    (send-response! ctx serde id (rpc/internal-error-response id))))

(defn- protocol-version-error
  [template-map modern? {:keys [method params]}]
  (let [version (era/meta-get (:_meta params) era/meta-protocol-version)]
    (cond
      (and modern? (some? version)
           (not (and (era/modern-versions version)
                     (era/version-enabled? template-map version))))
      (c/unsupported-protocol-version (era/enabled-versions template-map) version)

      (and (not modern?) (not= "initialize" method)
           (not (era/legacy-enabled? template-map)))
      (c/invalid-request {:supported (era/enabled-versions template-map)}
                         "Legacy protocol versions are disabled"))))

(defn- dispatch-notification!
  [{:keys [session-template transport-meta send-text! tracker] :as ctx}
   {:keys [method] :as parsed} table modern? gate]
  (when-let [target (if modern? session-template (ensure-legacy-session! ctx))]
    (let [req-meta (cond-> (or transport-meta {})
                     modern? (assoc ::mcp/send-to-client send-text!)
                     (= "notifications/cancelled" method)
                     (assoc ::mcp/cancel-request #(cancel/cancel-id! tracker %1 %2)))
          res (rpc/handle-parsed parsed table target req-meta)]
      (when (instance? CompletableFuture res)
        (when gate ((:acquire! gate)))
        (let [release-once! (fn-once [] (when gate ((:release! gate))))]
          (try
            (.whenComplete ^CompletableFuture res
                           (reify BiConsumer
                             (accept [_ _ err]
                               (try
                                 (when err
                                   (log/error (rpc/unwrap-exception err)
                                              "Async WebSocket notification handler failed"))
                                 (finally
                                   (release-once!))))))
            (catch Throwable t
              (release-once!)
              (throw t))))))))

(defn- complete-request!
  [ctx serde id result release-once!]
  (if (instance? CompletableFuture result)
    (.whenComplete ^CompletableFuture result
                   (reify BiConsumer
                     (accept [_ resp err]
                       (try
                         (if err
                           (recover-error! ctx serde :request id err)
                           (send-response! ctx serde id resp))
                         (finally
                           (release-once!))))))
    (try
      (send-response! ctx serde id result)
      (finally
        (release-once!)))))

(defn- dispatch-request!
  [{:keys [session-template transport-meta out-mb send-text! tracker gate
           sub-counter max-subscriptions ^AtomicBoolean closed?] :as ctx}
   {:keys [method id] :as parsed} serde table modern?]
  (let [sub? (and modern? (= "subscriptions/listen" method))
        acquired? (if sub?
                    (try-acquire-permit! sub-counter max-subscriptions)
                    (do ((:acquire! gate)) true))]
    (if-not acquired?
      (send-response! ctx serde id
                      (rpc/make-response
                       (c/->JSONRPCError -32000
                                         "Subscription listener capacity reached"
                                         {:limit max-subscriptions})
                       id))
      (let [release-once! (fn-once []
                                   (if sub?
                                     (release-permit! sub-counter)
                                     ((:release! gate))))
            target (if modern? session-template (ensure-legacy-session! ctx))]
        (if-not target
          (release-once!)
          (try
            (let [req-meta (cond-> (or transport-meta {})
                             modern? (assoc ::mcp/send-to-client send-text!
                                            ::mcp/outbound-mailbox out-mb))
                  run-one (fn [cancelled-fut]
                            ;; Recheck after tracking: teardown may have already swept the tracker.
                            (when-not (.get closed?)
                              (rpc/handle-parsed parsed table target
                                                 (assoc req-meta ::mcp/cancelled-future cancelled-fut))))
                  result (if (and (not= "initialize" method) (some? id))
                           (cancel/track-dispatch tracker id run-one)
                           (run-one nil))]
              (complete-request! ctx serde id result release-once!))
            (catch Throwable t
              (try
                (recover-error! ctx serde :request id t)
                (finally
                  (release-once!))))))))))

(defn- dispatch-parsed!
  [{:keys [session-template legacy-session transport-meta ^AtomicBoolean closed?] :as ctx}
   parsed notification-gate]
  (when-not (.get closed?)
    (let [{::mcp/keys [dispatch-table serde] :as template-map} @session-template
          {:keys [item-type method id]} parsed]
      (try
        (if (= :error item-type)
          (send-response! ctx serde id {:jsonrpc "2.0" :error (:error parsed) :id id})
          (let [legacy-started? (some? (some-> (active-legacy-session legacy-session) deref ::mcp/initialized?))
                modern? (era/modern-connection-message? legacy-started? parsed)
                error (protocol-version-error template-map modern? parsed)]
            (cond
              error
              (when (= :request item-type)
                (send-response! ctx serde id (rpc/make-response error id)))

              (= :client-resp method)
              (when-let [ls (active-legacy-session legacy-session)]
                (rpc/handle-parsed parsed (rpc/dispatch-for dispatch-table false) ls transport-meta))

              (= :notification item-type)
              (dispatch-notification! ctx parsed (rpc/dispatch-for dispatch-table modern?) modern? notification-gate)

              (= :request item-type)
              (dispatch-request! ctx parsed serde (rpc/dispatch-for dispatch-table modern?) modern?))))
        (catch Throwable t
          (recover-error! ctx serde item-type id t))))))

(defn- make-inbound-mailbox
  "Creates the single-flight inbound dispatch mailbox. Uses `:write-async-fn`
   not for async I/O, but so `gate` can park `continue!` to suspend draining
   without blocking an executor thread when `max-in-flight` is reached."
  [{:keys [session-template gate inbound-executor inbound-buffer-size] :as ctx}]
  (let [continue-or-pause! (:continue-or-pause! gate)]
    (mailbox/create
     {:write-async-fn (fn [item continue! _fail]
                        (if (map? item)
                          (dispatch-parsed! ctx item gate)
                          (let [serde (mcp/serde @session-template)
                                parsed (try
                                         (rpc/parse-string item serde)
                                         (catch Throwable t
                                           (recover-error! ctx serde :pre-parse nil t)
                                           nil))]
                            (when parsed
                              (dispatch-parsed! ctx parsed gate))))
                        (continue-or-pause! continue!))
      :executor inbound-executor
      :buffer-size inbound-buffer-size
      :on-overflow #(teardown! ctx close-policy-violation "Inbound buffer overflow" true)})))

(def ^:private ^:const fast-path-small-frame-chars (* 64 1024))

(defn- maybe-cancel-message?
  [^String msg]
  (loop [idx (.indexOf msg "notifications")]
    (when-not (neg? idx)
      (let [after (+ idx 13)]
        (if (or (.startsWith msg "/cancelled" after)
                (.startsWith msg "\\/cancelled" after)
                (.startsWith msg "\\u002fcancelled" after)
                (.startsWith msg "\\u002Fcancelled" after))
          true
          (recur (.indexOf msg "notifications" after)))))))

;; Large frames containing unrelated Unicode escapes should not trigger a parse.
;; Still recognize the actual response keys when their letters are escaped.
(def ^:private escaped-response-key
  #"(?x) \" (?: (?:r|\\u0072)(?:e|\\u0065)(?:s|\\u0073)(?:u|\\u0075)(?:l|\\u006[cC])(?:t|\\u0074)
              | (?:e|\\u0065)(?:r|\\u0072)(?:r|\\u0072)(?:o|\\u006[fF])(?:r|\\u0072) ) \" \s* :")

(defn- maybe-client-resp-message?
  [^String msg small?]
  (or (.contains msg "\"result\"")
      (.contains msg "\"error\"")
      (and (.contains msg "\\u")
           (or small? (.find (re-matcher escaped-response-key msg))))))

(defn- try-fast-path!
  [{:keys [session-template legacy-session ^ConcurrentHashMap tracker in-mb fast-mb] :as ctx} ^String msg]
  (let [small? (<= (.length msg) fast-path-small-frame-chars)
        maybe-cancel? (and small? (not (.isEmpty tracker))
                           (maybe-cancel-message? msg))
        maybe-client-resp? (when-let [ls (active-legacy-session legacy-session)]
                             (and (l.rpc/has-pending-requests? ls)
                                  (or small? (mailbox/draining? in-mb))
                                  (maybe-client-resp-message? msg small?)))]
    (when (or maybe-cancel? maybe-client-resp?)
      (let [{:keys [method item-type params] :as parsed}
            (try
              (rpc/parse-string msg (mcp/serde @session-template))
              (catch Throwable _ nil))
            request-id (:requestId params)]
        (if (or (and maybe-cancel? (= :notification item-type) (= "notifications/cancelled" method)
                     (or (string? request-id) (integer? request-id)) (.containsKey tracker request-id))
                (and maybe-client-resp? (= :client-resp method)))
          (do
            (if fast-mb
              (mailbox/offer! fast-mb parsed)
              (dispatch-parsed! ctx parsed nil))
            ::handled)
          ;; In particular, queue cancellations for unknown IDs behind any
          ;; requests that have been queued but have not been tracked yet.
          parsed)))))

(defn- make-fast-path-mailbox
  [{:keys [inbound-executor inbound-buffer-size] :as ctx}]
  (when inbound-executor
    (mailbox/create
     {:write-fn #(dispatch-parsed! ctx % nil)
      :executor @fast-path-executor
      :buffer-size inbound-buffer-size
      :on-overflow #(teardown! ctx close-policy-violation "Inbound buffer overflow" true)})))

(defn- start-keep-alive!
  [{:keys [ping-interval-ms ping-timeout-ms ping-capable? ^AtomicBoolean closed?
           ^AtomicReference ping-sent-ns out-mb keep-alive] :as ctx}]
  (when (and ping-interval-ms ping-capable?)
    (let [timeout-ns (when ping-timeout-ms (.toNanos TimeUnit/MILLISECONDS (long ping-timeout-ms)))
          sf (.scheduleAtFixedRate
              ^ScheduledExecutorService @scheduler
              (fn []
                (when (.get closed?)
                  (throw (CancellationException. "WebSocket closed")))
                (let [sent-at (.get ping-sent-ns)]
                  (if (and timeout-ns (some? sent-at)
                           (>= (unchecked-subtract (System/nanoTime) (long sent-at)) (long timeout-ns)))
                    (do (teardown! ctx close-internal-error "WebSocket ping timeout" true)
                        (throw (CancellationException. "WebSocket ping timeout")))
                    (when (false? (mailbox/offer-if-idle! out-mb))
                      (throw (CancellationException. "WebSocket closed"))))))
              (long ping-interval-ms)
              (long ping-interval-ms)
              TimeUnit/MILLISECONDS)]
      (reset! keep-alive sf)
      (when (.get closed?)
        (cancel-timer! (first (reset-vals! keep-alive nil)))))))

(defn- make-conn-handle
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-sent-ns max-message-bytes in-mb closed-fut] :as ctx}]
  {:on-text (fn [^String msg]
              (when (and (string? msg) (not (.get closed?)))
                (.set ping-sent-ns nil)
                (if (and max-message-bytes (exceeds-utf8-limit? msg max-message-bytes))
                  (teardown! ctx close-message-too-big "Message exceeds max-message-bytes" true)
                  (let [fast (try-fast-path! ctx msg)]
                    (when-not (identical? ::handled fast)
                      (mailbox/offer! in-mb (or fast msg))))))
              nil)
   :on-binary (fn [_data]
                (teardown! ctx close-unsupported-data "Binary WebSocket frames are not supported" true)
                nil)
   :on-pong (fn
              ([] (.set ping-sent-ns nil) nil)
              ([_data] (.set ping-sent-ns nil) nil))
   :on-error (fn [err]
               (log/debug err "WebSocket transport error")
               (teardown! ctx close-internal-error "WebSocket transport error" true)
               nil)
   :on-close (fn
               ([] (teardown! ctx close-normal "Peer closed" false) nil)
               ([code reason] (teardown! ctx (or code close-normal) (or reason "Peer closed") false) nil))
   :close! (fn
             ([] (teardown! ctx close-normal "Normal closure" true))
             ([code reason] (teardown! ctx code reason true)))
   :closed closed-fut
   :open? #(not (.get closed?))})

;; --- core connection engine ------------------------------------------------

(defn connect
  "Creates a live WebSocket MCP connection bound to `session-template`.

   Parameters:
   - session-template: server context atom from `server/make-session`
   - transport: map of underlying WebSocket I/O callbacks:
     - :send-async-fn  (fn [text succeed fail]) non-blocking text frame send
     - :send-fn        (fn [text]) blocking text frame send (used when :send-async-fn is absent)
     - :ping-async-fn  (optional) (fn [succeed fail]) non-blocking WS ping
     - :ping-fn        (optional) (fn []) blocking WS ping
     - :close-fn       (optional) (fn [code reason]) closes the underlying socket
     - :transport-meta (optional) map merged into every message's `req-meta`
                       (e.g. Ring upgrade request/auth identity for `modern/transport-meta`)
   - opts: optional configuration map (see `validate-opts`):
     - :max-message-bytes    max UTF-8 bytes per incoming text frame (default 4 MiB, nil = unlimited)
     - :outbound-buffer-size max queued outbound frames/events (default 256)
     - :inbound-buffer-size  max queued incoming frames waiting to dispatch (default 256)
     - :max-in-flight        max concurrent non-subscription requests and async notifications per connection (default 8, nil = unlimited);
                             when reached, inbound draining pauses and further frames queue in the inbound mailbox
     - :max-subscriptions    max concurrent `subscriptions/listen` streams per connection (default 16, 0 disables, nil = unlimited)
      - :inbound-executor     optional Executor for draining incoming frames. Fast-path cancellations and
                              legacy replies then dispatch on a separate internal executor, with their
                              own queue of :inbound-buffer-size and without consuming :max-in-flight slots.
     - :outbound-executor    optional Executor for draining outbound frames
     - :ping-interval-ms     keep-alive ping interval in ms (default 15000, <= 0 or nil disables)
     - :ping-timeout-ms      dead-peer timeout in ms waiting for pong/activity after a ping
                             (default 45000; nil disables). Ignored when keep-alive is disabled.
                             Custom `connect` transports that wire `:ping-fn`/`:ping-async-fn`
                             without wiring `:on-pong` must pass `:ping-timeout-ms nil` (accepting
                             that half-open peers will not be evicted by ping timeout)
     - :client-req-timeout-ms legacy server-to-client request timeout in ms (default 120000)
     - :connections          optional Set from `(connections)` for server-wide `close-all!`

   Returns a connection handle map:
   - :on-text    (fn [text]) invoke when a text WebSocket message arrives
   - :on-binary  (fn [_data]) invoke when a binary WebSocket message arrives (closes with 1003)
   - :on-pong    (fn ([]) ([_data])) invoke when a pong frame arrives
   - :on-error   (fn [throwable]) invoke on transport error
   - :on-close   (fn ([]) ([code reason])) invoke when the peer/socket closes
   - :close!     (fn ([]) ([code reason])) initiates server-side close; returns `:closed` future
   - :closed     CompletableFuture completed when teardown and mailboxes finish
   - :open?      (fn []) returns true while the connection is active"
  ([session-template transport] (connect session-template transport {}))
  ([session-template {:keys [send-fn send-async-fn ping-fn ping-async-fn close-fn transport-meta] :as transport} opts]
   (when-not (or send-fn send-async-fn)
     (throw (ex-info "WebSocket transport requires :send-fn or :send-async-fn" {})))
   (let [opts (validate-opts opts)
         closed? (AtomicBoolean. false)
         ;; nanoTime can be zero or negative, so nil means no unanswered ping.
         ping-sent-ns (AtomicReference.)
         base-ctx (assoc opts
                         :session-template session-template
                         :transport-meta transport-meta
                         :close-socket! (when close-fn
                                          (fn-once [code reason]
                                                   (try
                                                     (close-fn code reason)
                                                     (catch Throwable e
                                                       (log/debug e "WebSocket close callback failed")))))
                         :ping-capable? (boolean (or ping-fn ping-async-fn))
                         :closed? closed?
                         :closed-fut (CompletableFuture.)
                         :tracker (cancel/make-tracker)
                         :gate (make-in-flight-gate (:max-in-flight opts))
                         :sub-counter (AtomicInteger. 0)
                         ;; nil -> legacy session atom -> :closed
                         :legacy-session (atom nil)
                         :keep-alive (atom nil)
                         :ping-sent-ns ping-sent-ns
                         :runtime (atom nil))
         record-ping-sent! (fn []
                             (when (:ping-timeout-ms opts)
                               (.compareAndSet ping-sent-ns nil (System/nanoTime))))
         out-mb (make-outbound-mailbox
                 transport opts record-ping-sent!
                 #(teardown! base-ctx close-policy-violation "Outbound buffer overflow" true))
         ctx (assoc base-ctx
                    :out-mb out-mb
                    :send-text! (fn [msg]
                                  (when-not (.get closed?)
                                    (mailbox/offer! out-mb msg))
                                  nil))
         in-mb (make-inbound-mailbox ctx)
         fast-mb (make-fast-path-mailbox ctx)
         ctx (assoc ctx :in-mb in-mb :fast-mb fast-mb)
         conn (make-conn-handle ctx)]
     (reset! (:runtime ctx) {:out-mb out-mb :in-mb in-mb :fast-mb fast-mb :conn conn})
     (watch-mailbox-failure! ctx out-mb outbound-fail-close)
     (watch-mailbox-failure! ctx in-mb inbound-fail-close)
     (when fast-mb (watch-mailbox-failure! ctx fast-mb inbound-fail-close))
     (when-let [^Set conns (:connections opts)]
       (.add conns conn))
     (start-keep-alive! ctx)
     (lazy/warm-up!)
     conn)))
