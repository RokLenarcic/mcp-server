(ns org.clojars.roklenarcic.mcp-server.server.websocket
  "Container-agnostic WebSocket transport engine for MCP.

   Serves both protocol eras on a single multiplexed bidirectional connection:
   - Modern (2026-07-28): dispatches against the shared server
     without mutating it, attaches handshake `:transport-meta` to every
     message's `req-meta`, and shares the connection's bounded outbound mailbox
     (`::mcp/outbound-mailbox`) across responses, notifications, and all
     active `subscriptions/listen` streams.
   - Legacy (2025-06-18, 2025-11-25): lazily creates a per-connection legacy
     session atom on the first legacy message, supporting `initialize`,
     server-to-client requests, and list change notifications.

   Text frames are parsed on receipt. Each connection uses bounded single-flight
   FIFO mailboxes (`mailbox.clj`):
   - An outbound mailbox serializing all socket writes (blocking `:send-fn` or
     non-blocking `:send-async-fn`), pulling conflated subscription frames one
     at a time for round-robin fairness, and coalescing keep-alive pings.
   - An inbound mailbox bounding queued messages and isolating shared worker
     pools from flooding clients.
   - When an inbound executor is configured, a separate mailbox dispatches
     cancellations and legacy client replies so they can unblock handlers even
     when the inbound executor is saturated."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.server.websocket.dispatch :as dispatch]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [fn-once]])
  (:import (java.util Set)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap ScheduledExecutorService TimeUnit)
           (java.util.concurrent.atomic AtomicBoolean AtomicInteger AtomicReference)))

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
(def default-ping-interval 15)
(def default-ping-timeout 45)

(def ^:private ^ScheduledExecutorService scheduler
  (delay (util/new-daemon-scheduler "mcp-ws-keepalive")))

(def ^:private fast-path-executor
  (delay (util/new-daemon-task-executor "mcp-ws-fast-path-" 16 256)))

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

(defn- mutable-set? [x]
  (and (instance? Set x) (not (set? x))))

(defn- validate-connections! [conns]
  (when (and (some? conns) (not (mutable-set? conns)))
    (throw (ex-info ":connections must be a mutable java.util.Set or nil" {:connections conns})))
  conns)

(def ^:private connection-option-keys
  #{:max-message-bytes :outbound-buffer-size :inbound-buffer-size :max-in-flight
    :max-subscriptions :inbound-executor :outbound-executor
    :ping-interval :ping-timeout :connections})

(defn validate-opts
  "Validates and normalizes WebSocket transport options.
   Follows the universal rule: omitted = library default, nil = disabled/unlimited,
   positive integer (>= 1) = active bound/interval, 0 or negative throws."
  [{:keys [inbound-executor outbound-executor connections] :as opts}]
  (util/check-unknown-keys! opts connection-option-keys "WebSocket" true)
  {:max-message-bytes (bounded/validate-limit-opt opts :max-message-bytes default-max-message-bytes)
   :outbound-buffer-size (bounded/validate-limit-opt opts :outbound-buffer-size mailbox/default-buffer-size)
   :inbound-buffer-size (bounded/validate-limit-opt opts :inbound-buffer-size mailbox/default-buffer-size)
   :max-in-flight (bounded/validate-limit-opt opts :max-in-flight default-max-in-flight)
   :max-subscriptions (bounded/validate-limit-opt opts :max-subscriptions default-max-subscriptions)
   :inbound-executor (util/check-optional-executor! :inbound-executor inbound-executor)
   :outbound-executor (util/check-optional-executor! :outbound-executor outbound-executor)
   :ping-interval (util/seconds-opt opts :ping-interval default-ping-interval)
   :ping-timeout (util/seconds-opt opts :ping-timeout default-ping-timeout)
   :connections (validate-connections! connections)})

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
  [{:keys [ping-async-fn ping-fn]} succeed fail]
  (cond
    ping-async-fn (ping-async-fn succeed fail)
    ping-fn (do (ping-fn) (succeed))
    :else (succeed)))

(defn- send-async-text!
  [{:keys [send-async-fn send-fn]} item succeed fail]
  (cond
    (nil? item) (succeed)
    send-async-fn (send-async-fn item succeed fail)
    :else (do (send-fn item) (succeed))))

(defn- async-outbound-writer [transport]
  (fn [item succeed fail]
    (if (identical? ::ping item)
      (send-async-ping! transport succeed fail)
      (send-async-text! transport item succeed fail))))

(defn- sync-outbound-writer [{:keys [send-fn ping-fn]}]
  (fn [item]
    (if (identical? ::ping item)
      (ping-fn)
      (when-some [text item]
        (send-fn text)))))

(defn- make-outbound-mailbox
  [{:keys [send-async-fn ping-fn ping-async-fn] :as transport}
   {:keys [outbound-executor outbound-buffer-size]}
   on-overflow]
  (let [async-write? (or send-async-fn (and ping-async-fn (not ping-fn)))
        writer-opt (if async-write?
                     {:write-async-fn (async-outbound-writer transport)}
                     {:write-fn (sync-outbound-writer transport)})]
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
  [{:keys [legacy-session session-template send-text!]}]
  (let [cur @legacy-session]
    (cond
      (= :closed cur) nil
      (some? cur) cur
      :else
      (let [candidate (runtime/new-session session-template {::mcp/send-to-client send-text!})]
        (if (compare-and-set! legacy-session nil candidate)
          candidate
          (active-legacy-session legacy-session))))))

(defn- close-legacy-session!
  [{:keys [legacy-session]} reason]
  (let [[prev] (reset-vals! legacy-session :closed)]
    (when (and (some? prev) (not= :closed prev))
      (runtime/disconnect! prev)
      (l.rpc/fail-session-requests! prev (or reason "WebSocket connection closed")))))

(defn- await-mailboxes-closed!
  [mailboxes ^CompletableFuture closed-fut]
  (let [futs (into-array CompletableFuture (keep :closed-fut mailboxes))]
    (.whenComplete (CompletableFuture/allOf futs)
                   (fn [_ _] (.complete closed-fut nil)))))

(defn- teardown!
  [{:keys [^AtomicBoolean closed? keep-alive ^Set connections runtime gate tracker
           close-socket! ^CompletableFuture closed-fut] :as ctx}
   code reason notify-socket?]
  (when (.compareAndSet closed? false true)
    (let [{:keys [out-mb in-mb fast-mb conn]} @runtime]
      (util/cancel-timer-atom! keep-alive "WebSocket keep-alive")
      (when (and connections conn) (.remove connections conn))
      (run! mailbox/abort! (keep identity [in-mb fast-mb]))
      ((:close! gate))
      (cancel/cancel-all! tracker (or reason "Connection closed"))
      (close-legacy-session! ctx reason)
      (when out-mb (mailbox/abort! out-mb nil))
      (when (and notify-socket? close-socket!)
        (close-socket! code reason))
      (await-mailboxes-closed! [out-mb in-mb fast-mb] closed-fut)))
  closed-fut)

(defn- watch-mailbox-failure!
  [{:keys [^AtomicBoolean closed?] :as ctx} mb fail->close]
  (.thenAccept ^CompletableFuture (:closed-fut mb)
               (fn [failure]
                 (when-let [{:keys [cause error]} failure]
                   (let [[code reason] (fail->close cause)]
                     (try
                       ;; A fatal outbound write can also unwind the inbound drain.
                       (when (and (= :write-error cause) (not (.get closed?)))
                         (log/error error "WebSocket:" reason))
                       (finally
                         (teardown! ctx code reason true))))))))

(defn- parse-inbound-frame [ctx item]
  (let [{:keys [serde expose-error-messages?]} @(:session-template ctx)]
    (try
      (rpc/parse-string item serde expose-error-messages?)
      (catch Exception t
        (dispatch/recover-error! ctx serde {:item-type :pre-parse :id nil} t)
        nil))))

(defn- make-inbound-mailbox
  "Creates the single-flight inbound dispatch mailbox. Uses `:write-async-fn`
   not for async I/O, but so `gate` can park `continue!` to suspend draining
   without blocking an executor thread when `max-in-flight` is reached."
  [{:keys [gate inbound-executor inbound-buffer-size] :as ctx}]
  (let [continue-or-pause! (:continue-or-pause! gate)]
    (mailbox/create
     {:write-async-fn (fn [dispatch! continue! _fail]
                        (dispatch!)
                        (continue-or-pause! continue!))
      :executor inbound-executor
      :buffer-size inbound-buffer-size
      :on-overflow #(teardown! ctx close-policy-violation "Inbound buffer overflow" true)})))

(defn- make-fast-path-mailbox
  [{:keys [inbound-executor inbound-buffer-size] :as ctx}]
  (when inbound-executor
    (mailbox/create
     {:write-fn (fn [dispatch!] (dispatch!))
      :executor @fast-path-executor
      :buffer-size inbound-buffer-size
      :on-overflow #(teardown! ctx close-policy-violation "Inbound buffer overflow" true)})))

(defn- mono-ns ^long [] (System/nanoTime))

(defn- check-ping-timeout! [^AtomicReference ping-since-ns timeout-ns]
  ;; Arm on the first tick after inbound activity, even if a previous ping
  ;; is still queued. Later ticks must not extend the deadline.
  (when timeout-ns
    (let [now (mono-ns)]
      (when-some [since (.compareAndExchange ping-since-ns nil now)]
        (>= (unchecked-subtract now (long since)) (long timeout-ns))))))

(defn- make-keep-alive-tick
  [{:keys [^AtomicBoolean closed? ping-since-ns out-mb ping-timeout] :as ctx}]
  (let [timeout-ns (when ping-timeout (.toNanos TimeUnit/SECONDS (long ping-timeout)))
        ;; Inbound activity clears the timeout, not the queued or active write.
        pending? (AtomicBoolean.)
        ticket (mailbox/pull-ticket (constantly ::ping) #(.set pending? false))]
    (fn []
      (cond
        (.get closed?)
        (throw (CancellationException. "WebSocket closed"))

        (check-ping-timeout! ping-since-ns timeout-ns)
        (do (teardown! ctx close-internal-error "WebSocket ping timeout" true)
            (throw (CancellationException. "WebSocket ping timeout")))

        (.compareAndSet pending? false true)
        (when-not (= :ok (mailbox/offer! out-mb ticket))
          (throw (CancellationException. "WebSocket closed")))))))

(defn- start-keep-alive!
  [{:keys [ping-interval ping-capable? ^AtomicBoolean closed?
           keep-alive] :as ctx}]
  (when (and ping-interval ping-capable?)
    (let [sf (.scheduleAtFixedRate
              ^ScheduledExecutorService @scheduler
              (make-keep-alive-tick ctx)
              (long ping-interval)
              (long ping-interval)
              TimeUnit/SECONDS)]
      (reset! keep-alive sf)
      (when (.get closed?)
        (util/cancel-timer-atom! keep-alive "WebSocket keep-alive")))))

(defn- handle-text-frame!
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-since-ns max-message-bytes] :as ctx}
   ^String msg]
  (when (and (string? msg) (not (.get closed?)))
    (.set ping-since-ns nil)
    (if (and max-message-bytes (bounded/exceeds-utf8-limit? msg max-message-bytes))
      (teardown! ctx close-message-too-big "Message exceeds max-message-bytes" true)
      (when-let [parsed (parse-inbound-frame ctx msg)]
        (dispatch/enqueue! ctx parsed))))
  nil)

(defn- make-conn-handle
  [{:keys [^AtomicBoolean closed? ^AtomicReference ping-since-ns closed-fut] :as ctx}]
  {:on-text #(handle-text-frame! ctx %)
   :on-binary (fn [_data]
                (teardown! ctx close-unsupported-data "Binary WebSocket frames are not supported" true)
                nil)
   :on-pong (fn
              ([] (.set ping-since-ns nil) nil)
              ([_data] (.set ping-since-ns nil) nil))
   :on-error (fn [err]
               (log/debug err "WebSocket transport error")
               (teardown! ctx close-internal-error "WebSocket transport error" true)
               nil)
   :on-close (fn
               ([] (teardown! ctx close-normal "Peer closed" false) nil)
               ([code reason] (teardown! ctx (or code close-normal) (or (not-empty reason) "Peer closed") false) nil))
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
               (catch Exception e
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
           :ping-since-ns (AtomicReference.)
           :runtime (atom nil))))

(defn- attach-mailboxes!
  [{:keys [^AtomicBoolean closed?] :as base-ctx} transport opts]
  (let [out-mb (make-outbound-mailbox
                transport opts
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

(defn ^:no-doc connect-validated
  "Opens a connection using transport callbacks and prevalidated options."
  [session-template transport opts]
  (let [base-ctx (make-base-ctx session-template transport opts)
        {:keys [out-mb in-mb fast-mb] :as ctx} (attach-mailboxes! base-ctx transport opts)
        conn (make-conn-handle ctx)]
    (reset! (:runtime ctx) {:out-mb out-mb :in-mb in-mb :fast-mb fast-mb :conn conn})
    (when-let [^Set conns (:connections opts)]
      (.add conns conn))
    (start-keep-alive! ctx)
    (lazy/start-warmup! session-template)
    conn))

(defn connect
  "Creates a live WebSocket MCP connection bound to `session-template`.

   Call `:on-text` in wire order. It checks the size and parses JSON on the
   calling thread, even when `:inbound-executor` handles dispatch.

   Parameters:
   - server: shared server from `server/create-server`
   - transport: map of WebSocket I/O callbacks:
     :send-async-fn (fn [text succeed fail]), :send-fn (fn [text]),
     optional :ping-async-fn / :ping-fn, :close-fn (fn [code reason]),
     and :transport-meta (merged into every message's `req-meta`)
   - opts: optional configuration map (validated by `validate-opts`; omitted =
     library default, nil = disabled/unlimited, positive integer = active bound):
     :max-message-bytes (4 MiB), :outbound-buffer-size / :inbound-buffer-size (256),
     :max-in-flight (8), :max-subscriptions (16),
     :inbound-executor / :outbound-executor, :ping-interval (15 seconds),
     :ping-timeout (45 seconds including queue time; pass nil without :on-pong),
     :connections (`(connections)`)"
  ([session-template transport] (connect session-template transport {}))
  ([session-template {:keys [send-fn send-async-fn] :as transport} opts]
   (when-not (or send-fn send-async-fn)
     (throw (ex-info "WebSocket transport requires :send-fn or :send-async-fn" {})))
   (connect-validated session-template transport (validate-opts opts))))
