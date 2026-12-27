(ns org.clojars.roklenarcic.mcp-server.server.websocket
  "Container-agnostic WebSocket transport engine for MCP.

   Serves both protocol eras on a single multiplexed bidirectional connection:
   - Modern (2026-07-28): dispatches against the shared server
     without mutating it, attaches handshake `:transport-meta` to every
     dispatch request, and shares the connection's bounded outbound mailbox
     across responses, notifications, and all active `subscriptions/listen` streams.
   - Legacy (2025-06-18, 2025-11-25): each connection owns protocol state
     for `initialize`, server-to-client requests and list change notifications.
     Only `initialize` creates application session context.

   Text frames go directly to the current dispatch table in wire order.
   The outbound mailbox serializes writes, serves subscriptions round-robin
   and coalesces keep-alive pings."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util Set)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap Semaphore TimeUnit)
           (java.util.concurrent.atomic AtomicBoolean AtomicReference)))

;; --- RFC 6455 close codes --------------------------------------------------

(def ^:const close-normal 1000)
(def ^:const close-going-away 1001)
(def ^:const close-unsupported-data 1003)
(def ^:const close-policy-violation 1008)
(def ^:const close-message-too-big 1009)
(def ^:const close-internal-error 1011)

;; --- defaults -------------------------------------------------------------

(def default-max-message-bytes (* 4 1024 1024))
(def default-max-subscriptions 16)
(def default-ping-interval 15)
(def default-ping-timeout 45)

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
  #{:max-message-bytes :outbound-buffer-size :max-subscriptions
    :ping-interval :ping-timeout :connections})

(defn- validate-transport! [{:keys [send-fn send-async-fn] :as transport}]
  (util/check-unknown-keys! transport #{:send-fn :send-async-fn :ping-fn :ping-async-fn :close-fn :transport-meta}
                            "WebSocket transport")
  (doseq [k [:send-fn :send-async-fn :ping-fn :ping-async-fn :close-fn]]
    (util/check-optional-fn! k (get transport k)))
  (when (= (some? send-fn) (some? send-async-fn))
    (throw (ex-info "WebSocket transport requires exactly one of :send-fn or :send-async-fn" {}))))

(defn validate-opts
  "Validates and normalizes WebSocket transport options.
   Follows the universal rule: omitted = library default, nil = disabled/unlimited,
   positive integer (>= 1) = active bound/interval, 0 or negative throws."
  [{:keys [connections] :as opts}]
  (util/check-unknown-keys! opts connection-option-keys "WebSocket" true)
  {:max-message-bytes (bounded/validate-limit-opt opts :max-message-bytes default-max-message-bytes)
   :outbound-buffer-size (bounded/validate-limit-opt opts :outbound-buffer-size mailbox/default-buffer-size)
   :max-subscriptions (bounded/validate-limit-opt opts :max-subscriptions default-max-subscriptions)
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
  (if send-async-fn
    (send-async-fn item succeed fail)
    (do (send-fn item) (succeed))))

(defn- async-outbound-writer [transport]
  (fn [item succeed fail]
    (if (identical? ::ping item)
      (send-async-ping! transport succeed fail)
      (send-async-text! transport item succeed fail))))

(defn- sync-outbound-writer [{:keys [send-fn ping-fn]}]
  (fn [item]
    (if (identical? ::ping item)
      (ping-fn)
      (send-fn item))))

(defn- make-outbound-mailbox
  [server {:keys [send-async-fn ping-fn ping-async-fn] :as transport}
   {:keys [outbound-buffer-size]}
   on-close]
  (let [async-write? (or send-async-fn (and ping-async-fn (not ping-fn)))
        writer-opt (if async-write?
                     {:write-async-fn (async-outbound-writer transport)}
                     {:write-fn (sync-outbound-writer transport)})]
    (mailbox/create-outbound server (assoc writer-opt :buffer-size outbound-buffer-size :on-close on-close))))

(defn- teardown!
  "Request termination. The outbound drain owns socket closure and cancellation."
  [{:keys [out-mb]} code reason notify-socket?]
  (mailbox/abort! out-mb :connection-close nil [code reason notify-socket?])
  nil)

(defn- finish-connection!
  [{:keys [^Set connections conn tracker session close-fn]}
   {:keys [cause item error]}]
  (let [[code reason notify-socket?]
        (case cause
          :connection-close item
          :overflow [close-policy-violation "Outbound buffer overflow" true]
          :executor-rejected [close-internal-error "Outbound executor rejected task" true]
          [close-internal-error "Outbound write failed" true])]
    (when (= :write-error cause)
      (log/error error "WebSocket:" reason))
    (try
      (runtime/disconnect! session)
      (cancel/cancel-all! tracker (or reason "Connection closed"))
      (l.rpc/fail-session-requests! session (or reason "WebSocket connection closed"))
      (finally
        (try
          (when (and notify-socket? close-fn)
            (close-fn code reason))
          (catch Exception e
            (log/debug e "WebSocket close callback failed"))
          (finally
            (when connections (.remove connections conn))))))))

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
  [{:keys [session-template ping-interval ping-capable? out-mb] :as ctx}]
  (when (and ping-interval ping-capable?)
    (background/schedule-periodic-until!
     session-template (:closed-fut out-mb) ping-interval TimeUnit/SECONDS
     (make-keep-alive-tick ctx))))

;; --- inbound messages ------------------------------------------------------

(defn- legacy-message-filter []
  ;; Only the serial reader touches this flag. Unsolicited replies must not
  ;; reach legacy middleware before the first legacy request on this socket.
  (let [started? (volatile! false)]
    (fn [method]
      (or @started? (and (not= :client-resp method) (vreset! started? true))))))

(defn- dispatch-subscription [^Semaphore permits limit id invoke]
  (if-not (.tryAcquire permits)
    (rpc/make-error-response -32000 "Subscription listener capacity reached" {:limit limit} id)
    (try
      (let [result (invoke)]
        (if (instance? CompletableFuture result)
          (.whenComplete ^CompletableFuture result (fn [_ _] (.release permits)))
          (do (.release permits) result)))
      (catch Throwable t
        (.release permits)
        (throw t)))))

(defn- frame-error! [error ctx]
  (log/error (util/unwrap-exception error) "WebSocket frame processing failed")
  (teardown! ctx close-internal-error "WebSocket frame processing failed" true))

(defn- process-frame!
  [{:keys [session-template session tracker process-opts send-text!] :as ctx} msg]
  (let [{:keys [serde] :as definition} @session-template]
    (try
      (-> (streams/process session msg tracker definition process-opts)
          (util/papply (fn [response]
                         (when response
                           (send-text! (rpc/serialize-response serde response)))))
          (util/pcatch frame-error! ctx))
      (catch Exception e (frame-error! e ctx)))))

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
  [{:keys [open? ^AtomicReference ping-since-ns ^CompletableFuture closed-fut] :as ctx}]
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
   ;; Keep the shutdown barrier private: orTimeout mutates the caller's future.
   :close! (fn close!
             ([] (close! close-normal "Normal closure"))
             ([code reason]
              (teardown! ctx (or code close-normal) reason true)
              (.copy closed-fut)))
   :closed (.copy closed-fut)
   :open? open?})

;; --- core connection engine ------------------------------------------------

(defn- make-context
  [session-template {:keys [ping-fn ping-async-fn close-fn transport-meta] :as transport} opts on-close]
  (let [out-mb (make-outbound-mailbox session-template transport opts on-close)
        open? #(mailbox/open? out-mb)
        send-text! (fn [msg] (mailbox/offer! out-mb msg) nil)]
    (assoc opts
           :session-template session-template
           :session (streams/connection session-template send-text! {:transport-meta transport-meta} out-mb)
           :process-opts {:open? open?
                          :accept-legacy? (legacy-message-filter)
                          :dispatch-subscription (when-let [limit (:max-subscriptions opts)]
                                                   (partial dispatch-subscription (Semaphore. limit) limit))}
           :close-fn close-fn
           :ping-capable? (boolean (or ping-fn ping-async-fn))
           :tracker (cancel/make-tracker)
           :out-mb out-mb
           :open? open?
           :send-text! send-text!
           :closed-fut (.thenApply ^CompletableFuture (:closed-fut out-mb) (fn [_] nil))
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
    (try
      (start-keep-alive! ctx)
      conn
      (catch Throwable t
        (teardown! ctx close-internal-error "Connection setup failed" true)
        (throw t)))))

(defn connect
  "Creates a live WebSocket MCP connection bound to `session-template`.

   Call `:on-text` serially in wire order. It checks size, parses JSON and
   resolves the method on the caller. The server's `:executor` offloads
   ordinary handlers and bounds unfinished work across connections.
   Text sends and pings use `:outbound-executor`. Set either option to nil
   at server creation to run that work inline.

   Parameters:
   - server: shared server from `server/create-server`
   - transport: map of WebSocket I/O callbacks:
     exactly one of :send-async-fn (fn [text succeed fail]) or :send-fn (fn [text]),
     optional :ping-async-fn / :ping-fn, :close-fn (fn [code reason]),
     and :transport-meta (included on every dispatch request)
   - opts: optional configuration map (validated by `validate-opts`; omitted =
     library default, nil = disabled/unlimited, positive integer = active bound):
     :max-message-bytes (4 MiB), :outbound-buffer-size (256),
     :max-subscriptions (16), :ping-interval (15 seconds),
     :ping-timeout (45 seconds including queue time; pass nil without :on-pong),
     :connections (`(connections)`)"
  ([session-template transport] (connect session-template transport {}))
  ([session-template transport opts]
   (validate-transport! transport)
   (connect-validated session-template transport (validate-opts opts))))
