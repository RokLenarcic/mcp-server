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
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.websocket.dispatch :as dispatch]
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

(defn- mutable-set? [x]
  (and (instance? Set x) (not (set? x))))

(defn- validate-connections! [conns]
  (when (and (some? conns) (not (mutable-set? conns)))
    (throw (ex-info ":connections must be a mutable java.util.Set or nil" {:connections conns})))
  conns)

(defn- validate-boolean! [option v]
  (when-not (boolean? v)
    (throw (ex-info (str option " must be a boolean") {option v})))
  v)

(defn validate-opts
  "Validates and normalizes WebSocket transport options.
   Follows the universal rule: omitted = library default, nil = disabled/unlimited,
   positive integer (>= 1) = active bound/interval, 0 or negative throws."
  [{:keys [inbound-executor outbound-executor connections] :as opts}]
  (let [opts (or opts {})]
    {:max-message-bytes (bounded/validate-limit :max-message-bytes
                                                (get opts :max-message-bytes default-max-message-bytes))
     :outbound-buffer-size (bounded/validate-limit :outbound-buffer-size
                                                   (get opts :outbound-buffer-size mailbox/default-buffer-size))
     :inbound-buffer-size (bounded/validate-limit :inbound-buffer-size
                                                  (get opts :inbound-buffer-size mailbox/default-buffer-size))
     :max-in-flight (bounded/validate-limit :max-in-flight
                                            (get opts :max-in-flight default-max-in-flight))
     :subscriptions? (validate-boolean! :subscriptions? (get opts :subscriptions? true))
     :max-subscriptions (bounded/validate-limit :max-subscriptions
                                                (get opts :max-subscriptions default-max-subscriptions))
     :inbound-executor (validate-executor! :inbound-executor inbound-executor)
     :outbound-executor (validate-executor! :outbound-executor outbound-executor)
     :ping-interval-ms (http-util/validate-ms :ping-interval-ms
                                              (get opts :ping-interval-ms default-ping-interval-ms) 1)
     :ping-timeout-ms (http-util/validate-ms :ping-timeout-ms
                                             (get opts :ping-timeout-ms default-ping-timeout-ms) 1)
     :client-req-timeout-ms (http-util/validate-ms :client-req-timeout-ms
                                                   (get opts :client-req-timeout-ms default-client-req-timeout-ms) 1)
     :connections (validate-connections! connections)}))

(defn- exceeds-utf8-limit?
  [^String s ^long limit]
  (let [len (.length s)]
    (cond
      (> len limit) true
      (<= (* 3 (long len)) limit) false
      :else (> (alength (.getBytes s StandardCharsets/UTF_8)) limit))))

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

(defn- send-async-ping!
  [{:keys [ping-async-fn ping-fn]} on-ping succeed fail]
  (on-ping)
  (cond
    ping-async-fn (ping-async-fn succeed fail)
    ping-fn (try (ping-fn) (succeed) (catch Throwable t (fail t)))
    :else (succeed)))

(defn- send-async-text!
  [{:keys [send-async-fn send-fn]} item succeed fail]
  (let [text (if (fn? item) (item) item)]
    (cond
      (nil? text) (succeed)
      send-async-fn (send-async-fn text succeed fail)
      :else (do (send-fn text) (succeed)))))

(defn- async-outbound-writer [transport on-ping]
  (fn [item succeed fail]
    (if (identical? mailbox/idle-item item)
      (send-async-ping! transport on-ping succeed fail)
      (send-async-text! transport item succeed fail))))

(defn- sync-outbound-writer [{:keys [send-fn ping-fn]} on-ping]
  (fn [item]
    (if (identical? mailbox/idle-item item)
      (do (on-ping)
          (when ping-fn (ping-fn)))
      (when-some [text (if (fn? item) (item) item)]
        (send-fn text)))))

(defn- make-outbound-mailbox
  [{:keys [send-async-fn ping-fn ping-async-fn] :as transport}
   {:keys [outbound-executor outbound-buffer-size]}
   on-ping on-overflow]
  (let [async-write? (or send-async-fn (and ping-async-fn (not ping-fn)))
        writer-opt (if async-write?
                     {:write-async-fn (async-outbound-writer transport on-ping)}
                     {:write-fn (sync-outbound-writer transport on-ping)})]
    (mailbox/create
     (merge {:executor outbound-executor
             :buffer-size outbound-buffer-size
             :on-overflow on-overflow}
            writer-opt))))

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
                                rpc/clone-session-state
                                (assoc ::mcp/id (str (UUID/randomUUID))
                                       ::mcp/timeout-ms client-req-timeout-ms
                                       ::mcp/send-to-client send-text!)
                                (dissoc ::mcp/subscriptions
                                        ::mcp/warmup
                                        :subscriptions?
                                        :max-subscription-listeners
                                        :max-subscription-uris
                                        :on-subscribe
                                        :can-receive-event?
                                        :auto-notify-list-changes?)))]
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

(defn- await-mailboxes-closed!
  [mailboxes ^CompletableFuture closed-fut]
  (let [futs (into-array CompletableFuture (keep :closed-fut mailboxes))]
    (.whenComplete (CompletableFuture/allOf futs)
                   (reify BiConsumer
                     (accept [_ _ _]
                       (.complete closed-fut nil))))))

(defn- deregister-connection! [connections conn]
  (when (and connections conn)
    (.remove ^Set connections conn)))

(defn- abort-outbound! [out-mb]
  (when out-mb (mailbox/abort! out-mb nil)))

(defn- teardown!
  [{:keys [^AtomicBoolean closed? keep-alive connections runtime gate tracker
           close-socket! ^CompletableFuture closed-fut] :as ctx}
   code reason notify-socket?]
  (when (.compareAndSet closed? false true)
    (let [{:keys [out-mb in-mb fast-mb conn]} @runtime]
      (cancel-timer! (first (reset-vals! keep-alive nil)))
      (deregister-connection! connections conn)
      (run! mailbox/abort! (keep identity [in-mb fast-mb]))
      ((:close! gate))
      (cancel/cancel-all! tracker (or reason "Connection closed"))
      (close-legacy-session! ctx reason)
      (abort-outbound! out-mb)
      (when (and notify-socket? close-socket!)
        (close-socket! code reason))
      (await-mailboxes-closed! [out-mb in-mb fast-mb] closed-fut)))
  closed-fut)

(defn- watch-mailbox-failure!
  [ctx mb fail->close]
  (.thenAccept ^CompletableFuture (:closed-fut mb)
               (fn [failure]
                 (when failure
                   (let [[code reason] (fail->close (:cause failure))]
                     (teardown! ctx code reason true))))))

(defn- parse-inbound-frame [ctx item]
  (let [serde (mcp/serde @(:session-template ctx))]
    (try
      (rpc/parse-string item serde)
      (catch Throwable t
        (dispatch/recover-error! ctx serde {:item-type :pre-parse :id nil} t)
        nil))))

(defn- make-inbound-mailbox
  "Creates the single-flight inbound dispatch mailbox. Uses `:write-async-fn`
   not for async I/O, but so `gate` can park `continue!` to suspend draining
   without blocking an executor thread when `max-in-flight` is reached."
  [{:keys [gate inbound-executor inbound-buffer-size] :as ctx}]
  (let [continue-or-pause! (:continue-or-pause! gate)]
    (mailbox/create
     {:write-async-fn (fn [item continue! _fail]
                        (when-let [parsed (if (map? item) item (parse-inbound-frame ctx item))]
                          (dispatch/dispatch-parsed! ctx parsed gate))
                        (continue-or-pause! continue!))
      :executor inbound-executor
      :buffer-size inbound-buffer-size
      :on-overflow #(teardown! ctx close-policy-violation "Inbound buffer overflow" true)})))

(defn- make-fast-path-mailbox
  [{:keys [inbound-executor inbound-buffer-size] :as ctx}]
  (when inbound-executor
    (mailbox/create
     {:write-fn #(dispatch/dispatch-parsed! ctx % nil)
      :executor @fast-path-executor
      :buffer-size inbound-buffer-size
      :on-overflow #(teardown! ctx close-policy-violation "Inbound buffer overflow" true)})))

(defn- ping-timed-out? [timeout-ns sent-at]
  (and timeout-ns
       (some? sent-at)
       (>= (unchecked-subtract (System/nanoTime) (long sent-at)) (long timeout-ns))))

(defn- keep-alive-tick!
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-sent-ns out-mb] :as ctx} timeout-ns]
  (cond
    (.get closed?)
    (throw (CancellationException. "WebSocket closed"))

    (ping-timed-out? timeout-ns (.get ping-sent-ns))
    (do (teardown! ctx close-internal-error "WebSocket ping timeout" true)
        (throw (CancellationException. "WebSocket ping timeout")))

    (false? (mailbox/offer-if-idle! out-mb))
    (throw (CancellationException. "WebSocket closed"))))

(defn- start-keep-alive!
  [{:keys [ping-interval-ms ping-timeout-ms ping-capable? ^AtomicBoolean closed?
           keep-alive] :as ctx}]
  (when (and ping-interval-ms ping-capable?)
    (let [timeout-ns (when ping-timeout-ms (.toNanos TimeUnit/MILLISECONDS (long ping-timeout-ms)))
          sf (.scheduleAtFixedRate
              ^ScheduledExecutorService @scheduler
              #(keep-alive-tick! ctx timeout-ns)
              (long ping-interval-ms)
              (long ping-interval-ms)
              TimeUnit/MILLISECONDS)]
      (reset! keep-alive sf)
      (when (.get closed?)
        (cancel-timer! (first (reset-vals! keep-alive nil)))))))

(defn- handle-text-frame!
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-sent-ns max-message-bytes in-mb] :as ctx}
   ^String msg]
  (when (and (string? msg) (not (.get closed?)))
    (.set ping-sent-ns nil)
    (if (and max-message-bytes (exceeds-utf8-limit? msg max-message-bytes))
      (teardown! ctx close-message-too-big "Message exceeds max-message-bytes" true)
      (let [fast (dispatch/try-fast-path! ctx msg)]
        (when-not (identical? ::dispatch/handled fast)
          (mailbox/offer! in-mb (or fast msg))))))
  nil)

(defn- make-conn-handle
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-sent-ns closed-fut] :as ctx}]
  {:on-text #(handle-text-frame! ctx %)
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

(defn- wrap-close-socket [close-fn]
  (when close-fn
    (fn-once [code reason]
             (try
               (close-fn code reason)
               (catch Throwable e
                 (log/debug e "WebSocket close callback failed"))))))

(defn- make-base-ctx
  [session-template {:keys [ping-fn ping-async-fn close-fn transport-meta]} opts]
  (let [legacy-session (atom nil)]
    (assoc opts
           :session-template session-template
           :transport-meta transport-meta
           :close-socket! (wrap-close-socket close-fn)
           :ping-capable? (boolean (or ping-fn ping-async-fn))
           :closed? (AtomicBoolean. false)
           :closed-fut (CompletableFuture.)
           :tracker (cancel/make-tracker)
           :gate (make-in-flight-gate (:max-in-flight opts))
           :sub-counter (AtomicInteger. 0)
           ;; nil -> legacy session atom -> :closed
           :legacy-session legacy-session
           :active-legacy-session #(active-legacy-session legacy-session)
           :keep-alive (atom nil)
           ;; nanoTime can be zero or negative, so nil means no unanswered ping.
           :ping-sent-ns (AtomicReference.)
           :runtime (atom nil))))

(defn- attach-mailboxes!
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-sent-ns] :as base-ctx} transport opts]
  (let [record-ping-sent! #(when (:ping-timeout-ms opts)
                             (.compareAndSet ping-sent-ns nil (System/nanoTime)))
        out-mb (make-outbound-mailbox
                transport opts record-ping-sent!
                #(teardown! base-ctx close-policy-violation "Outbound buffer overflow" true))
        send-text! (fn [msg]
                     (when-not (.get closed?)
                       (mailbox/offer! out-mb msg))
                     nil)
        ctx-with-out (assoc base-ctx :out-mb out-mb :send-text! send-text!)
        ctx-with-legacy (assoc ctx-with-out :ensure-legacy-session! #(ensure-legacy-session! ctx-with-out))
        in-mb (make-inbound-mailbox ctx-with-legacy)
        fast-mb (make-fast-path-mailbox ctx-with-legacy)
        ctx (assoc ctx-with-legacy :in-mb in-mb :fast-mb fast-mb)]
    (watch-mailbox-failure! ctx out-mb outbound-fail-close)
    (watch-mailbox-failure! ctx in-mb inbound-fail-close)
    (when fast-mb (watch-mailbox-failure! ctx fast-mb inbound-fail-close))
    ctx))

(defn connect
  "Creates a live WebSocket MCP connection bound to `session-template`.

   Parameters:
   - server: server context atom from `server/create-server`
   - transport: map of WebSocket I/O callbacks:
     :send-async-fn (fn [text succeed fail]), :send-fn (fn [text]),
     optional :ping-async-fn / :ping-fn, :close-fn (fn [code reason]),
     and :transport-meta (merged into every message's `req-meta`)
   - opts: optional configuration map (validated by `validate-opts`; omitted =
     library default, nil = disabled/unlimited, positive integer = active bound):
     :max-message-bytes (4 MiB), :outbound-buffer-size / :inbound-buffer-size (256),
     :max-in-flight (8), :subscriptions? (true), :max-subscriptions (16),
     :inbound-executor / :outbound-executor, :ping-interval-ms (15000),
     :ping-timeout-ms (45000; pass nil when pings are wired without :on-pong),
     :client-req-timeout-ms (120000), :connections (`(connections)`)"
  ([session-template transport] (connect session-template transport {}))
  ([session-template {:keys [send-fn send-async-fn] :as transport} opts]
   (when-not (or send-fn send-async-fn)
     (throw (ex-info "WebSocket transport requires :send-fn or :send-async-fn" {})))
   (let [opts (validate-opts opts)
         base-ctx (make-base-ctx session-template transport opts)
         {:keys [out-mb in-mb fast-mb] :as ctx} (attach-mailboxes! base-ctx transport opts)
         conn (make-conn-handle ctx)]
     (reset! (:runtime ctx) {:out-mb out-mb :in-mb in-mb :fast-mb fast-mb :conn conn})
     (when-let [^Set conns (:connections opts)]
       (.add conns conn))
     (start-keep-alive! ctx)
     (lazy/start-warmup! session-template)
     conn)))
