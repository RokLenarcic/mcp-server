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

   Text frames go directly to the current dispatch table in wire order.
   The outbound mailbox serializes writes, serves subscriptions round-robin
   and coalesces keep-alive pings."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util Set)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap ScheduledExecutorService Semaphore TimeUnit)
           (java.util.concurrent.atomic AtomicBoolean AtomicReference)))

;; --- RFC 6455 close codes --------------------------------------------------

(def ^:const close-normal 1000)
(def ^:const close-going-away 1001)
(def ^:const close-unsupported-data 1003)
(def ^:const close-policy-violation 1008)
(def ^:const close-message-too-big 1009)
(def ^:const close-internal-error 1011)

;; --- defaults & keep-alive scheduler ---------------------------------------

(def default-max-message-bytes (* 4 1024 1024))
(def default-max-subscriptions 16)
(def default-ping-interval 15)
(def default-ping-timeout 45)

(def ^:private ^ScheduledExecutorService scheduler
  (delay (util/new-daemon-scheduler "mcp-ws-keepalive")))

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
  #{:max-message-bytes :outbound-buffer-size :max-subscriptions :outbound-executor
    :ping-interval :ping-timeout :connections})

(defn validate-opts
  "Validates and normalizes WebSocket transport options.
   Follows the universal rule: omitted = library default, nil = disabled/unlimited,
   positive integer (>= 1) = active bound/interval, 0 or negative throws."
  [{:keys [outbound-executor connections] :as opts}]
  (util/check-unknown-keys! opts connection-option-keys "WebSocket" true)
  {:max-message-bytes (bounded/validate-limit-opt opts :max-message-bytes default-max-message-bytes)
   :outbound-buffer-size (bounded/validate-limit-opt opts :outbound-buffer-size mailbox/default-buffer-size)
   :max-subscriptions (bounded/validate-limit-opt opts :max-subscriptions default-max-subscriptions)
   :outbound-executor (util/check-optional-executor! :outbound-executor outbound-executor)
   :ping-interval (util/seconds-opt opts :ping-interval default-ping-interval)
   :ping-timeout (util/seconds-opt opts :ping-timeout default-ping-timeout)
   :connections (validate-connections! connections)})

;; --- connection primitives & lifecycle helpers -----------------------------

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
   on-close]
  (let [async-write? (or send-async-fn (and ping-async-fn (not ping-fn)))
        writer-opt (if async-write?
                     {:write-async-fn (async-outbound-writer transport)}
                     {:write-fn (sync-outbound-writer transport)})]
    (mailbox/create
     (merge {:executor outbound-executor
             :buffer-size outbound-buffer-size
             :on-close on-close}
            writer-opt))))

(defn- start-legacy-session!
  [{:keys [legacy-session session-template send-text!]}]
  ;; Only the serial reader creates sessions. Teardown can close one concurrently.
  (let [session (runtime/new-session session-template {::mcp/send-to-client send-text!})]
    (when (compare-and-set! legacy-session nil session) session)))

(defn- close-legacy-session!
  [{:keys [legacy-session]} reason]
  (let [[prev] (reset-vals! legacy-session :closed)]
    (when (and (some? prev) (not= :closed prev))
      (runtime/disconnect! prev)
      (l.rpc/fail-session-requests! prev (or reason "WebSocket connection closed")))))

(defn- teardown!
  "Request termination. The outbound drain owns socket closure and cancellation."
  [{:keys [out-mb closed-fut]}
   code reason notify-socket?]
  (mailbox/abort! out-mb :connection-close nil [code reason notify-socket?])
  closed-fut)

(defn- finish-connection!
  [{:keys [keep-alive ^Set connections conn tracker close-fn] :as ctx}
   {:keys [cause item error]}]
  (let [[code reason notify-socket?]
        (case cause
          :connection-close item
          :overflow [close-policy-violation "Outbound buffer overflow" true]
          :executor-rejected [close-internal-error "Outbound executor rejected task" true]
          [close-internal-error "Outbound write failed" true])]
    (when (= :write-error cause)
      (log/error error "WebSocket:" reason))
    (util/cancel-timer-atom! keep-alive "WebSocket keep-alive")
    (when connections (.remove connections conn))
    (try
      (cancel/cancel-all! tracker (or reason "Connection closed"))
      (close-legacy-session! ctx reason)
      (finally
        (when (and notify-socket? close-fn)
          (try
            (close-fn code reason)
            (catch Exception e
              (log/debug e "WebSocket close callback failed"))))))))

;; --- keep-alive ------------------------------------------------------------

(defn- mono-ns ^long [] (System/nanoTime))

(defn- check-ping-timeout! [^AtomicReference ping-since-ns timeout-ns]
  ;; Arm on the first tick after inbound activity, even if a previous ping
  ;; is still queued. Later ticks must not extend the deadline.
  (when timeout-ns
    (let [now (mono-ns)]
      (when-some [since (.compareAndExchange ping-since-ns nil now)]
        (>= (unchecked-subtract now (long since)) (long timeout-ns))))))

(defn- make-keep-alive-tick
  [{:keys [open? ping-since-ns out-mb ping-timeout] :as ctx}]
  (let [timeout-ns (when ping-timeout (.toNanos TimeUnit/SECONDS (long ping-timeout)))
        ;; Inbound activity clears the timeout, not the queued or active write.
        pending? (AtomicBoolean.)
        ticket (mailbox/pull-ticket (constantly ::ping) #(.set pending? false))]
    (fn []
      (cond
        (not (open?))
        (throw (CancellationException. "WebSocket closed"))

        (check-ping-timeout! ping-since-ns timeout-ns)
        (do (teardown! ctx close-internal-error "WebSocket ping timeout" true)
            (throw (CancellationException. "WebSocket ping timeout")))

        (.compareAndSet pending? false true)
        (when-not (= :ok (mailbox/offer! out-mb ticket))
          (throw (CancellationException. "WebSocket closed")))))))

(defn- start-keep-alive!
  [{:keys [ping-interval ping-capable? open? keep-alive] :as ctx}]
  (when (and ping-interval ping-capable?)
    (let [sf (.scheduleAtFixedRate
              ^ScheduledExecutorService @scheduler
              (make-keep-alive-tick ctx)
              (long ping-interval)
              (long ping-interval)
              TimeUnit/SECONDS)]
      (util/install-timer! keep-alive sf open? "WebSocket keep-alive"))))

;; --- inbound messages ------------------------------------------------------

(defn- dispatch-subscription
  [{:keys [^Semaphore subscription-permits max-subscriptions]} id invoke]
  (if-not (.tryAcquire subscription-permits)
    (rpc/make-error-response -32000 "Subscription listener capacity reached" {:limit max-subscriptions} id)
    (try
      (let [result (invoke)]
        (if (instance? CompletableFuture result)
          (.whenComplete ^CompletableFuture result (fn [_ _] (.release subscription-permits)))
          (do (.release subscription-permits) result)))
      (catch Throwable t
        (.release subscription-permits)
        (throw t)))))

(defn- dispatch-message
  [{:keys [session-template legacy-session subscription-permits send-text! out-mb] :as ctx}
   {:keys [dispatch] :as definition} {:keys [item-type method id] :as parsed} req-meta]
  (let [state @legacy-session
        session (when-not (= :closed state) state)
        started? (some? (some-> session deref ::mcp/initialized?))
        modern? (era/modern-connection-message? definition started? parsed)]
    (if-let [error (era/protocol-version-error definition modern? parsed)]
      (when (= :request item-type) (rpc/make-response error id))
      (when-let [target (cond
                          modern? session-template
                          session session
                          (not= :client-resp method) (start-legacy-session! ctx))]
        (let [table (rpc/dispatch-for dispatch modern?)
              req-meta (cond-> req-meta
                         modern? (assoc ::mcp/send-to-client send-text! ::mcp/outbound-mailbox out-mb))
              invoke #(rpc/handle-parsed parsed table target req-meta)]
          (if (and subscription-permits (= :request item-type) (= "subscriptions/listen" method))
            (dispatch-subscription ctx id invoke)
            (invoke)))))))

(defn- recover-dispatch [error item-type id]
  (log/error (rpc/recoverable-cause error) "Error during WebSocket message processing")
  (when (= :request item-type)
    (rpc/internal-error-response id)))

(defn- process-frame!
  [{:keys [session-template open? tracker transport-meta send-text!] :as ctx} msg]
  (let [{:keys [serde expose-error-messages?] :as definition} @session-template
        {:keys [item-type id error] :as parsed} (rpc/parse-string msg serde expose-error-messages?)
        dispatch (fn [req-meta]
                    ;; Teardown can race parsing and registration. Check after tracking.
                   (when (open?)
                     (try
                       (dispatch-message ctx definition parsed req-meta)
                       (catch Exception e (recover-dispatch e item-type id)))))
        result (if (= :error item-type)
                 {:jsonrpc "2.0" :error error :id id}
                 (cancel/dispatch-message tracker parsed transport-meta dispatch))]
    (-> result
        (util/pcatch recover-dispatch item-type id)
        (util/papply (fn [response]
                       (when response
                         (send-text! (http-util/serialize-response serde response id))))))))

(defn- handle-text-frame!
  [{:keys [open? ^AtomicReference ping-since-ns max-message-bytes] :as ctx}
   ^String msg]
  (when (and (string? msg) (open?))
    (.set ping-since-ns nil)
    (if (and max-message-bytes (bounded/exceeds-utf8-limit? msg max-message-bytes))
      (teardown! ctx close-message-too-big "Message exceeds max-message-bytes" true)
      (process-frame! ctx msg)))
  nil)

(defn- make-conn-handle
  [{:keys [open? ^AtomicReference ping-since-ns closed-fut] :as ctx}]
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
   :open? open?})

;; --- core connection engine ------------------------------------------------

(defn- make-context
  [session-template {:keys [ping-fn ping-async-fn close-fn transport-meta] :as transport} opts on-close]
  (let [out-mb (make-outbound-mailbox transport opts on-close)]
    (assoc opts
           :session-template session-template
           :transport-meta transport-meta
           :close-fn close-fn
           :ping-capable? (boolean (or ping-fn ping-async-fn))
           :tracker (cancel/make-tracker)
           :subscription-permits (when-let [limit (:max-subscriptions opts)] (Semaphore. limit))
           :legacy-session (atom nil)
           :out-mb out-mb
           :open? #(mailbox/open? out-mb)
           :send-text! (fn [msg] (mailbox/offer! out-mb msg) nil)
           :closed-fut (.thenApply ^CompletableFuture (:closed-fut out-mb) (constantly nil))
           :keep-alive (atom nil)
           ;; nanoTime can be zero or negative, so nil means no unanswered ping.
           :ping-since-ns (AtomicReference.))))

(defn ^:no-doc connect-validated
  "Opens a connection using transport callbacks and prevalidated options."
  [session-template transport opts]
  (let [self (volatile! nil)
        ctx (make-context session-template transport opts #(finish-connection! @self %))
        conn (make-conn-handle ctx)]
    (vreset! self (assoc ctx :conn conn))
    (when-let [^Set conns (:connections opts)]
      (.add conns conn))
    (start-keep-alive! ctx)
    (lazy/start-warmup! session-template)
    conn))

(defn connect
  "Creates a live WebSocket MCP connection bound to `session-template`.

   Call `:on-text` serially in wire order. It checks size, parses JSON and
   dispatches on the calling thread. Use `server/add-async-to-dispatch` to
   offload handlers and bound unfinished work across connections.

   Parameters:
   - server: shared server from `server/create-server`
   - transport: map of WebSocket I/O callbacks:
     :send-async-fn (fn [text succeed fail]), :send-fn (fn [text]),
     optional :ping-async-fn / :ping-fn, :close-fn (fn [code reason]),
     and :transport-meta (merged into every message's `req-meta`)
   - opts: optional configuration map (validated by `validate-opts`; omitted =
     library default, nil = disabled/unlimited, positive integer = active bound):
     :max-message-bytes (4 MiB), :outbound-buffer-size (256),
     :max-subscriptions (16), :outbound-executor, :ping-interval (15 seconds),
     :ping-timeout (45 seconds including queue time; pass nil without :on-pong),
     :connections (`(connections)`)"
  ([session-template transport] (connect session-template transport {}))
  ([session-template {:keys [send-fn send-async-fn] :as transport} opts]
   (when-not (or send-fn send-async-fn)
     (throw (ex-info "WebSocket transport requires :send-fn or :send-async-fn" {})))
   (connect-validated session-template transport (validate-opts opts))))
