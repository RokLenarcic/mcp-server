(ns org.clojars.roklenarcic.mcp-server.server.cancel
  "Transport-owned request cancellation primitives.

   Provides:
   - `Cancellation` protocol (extended to `nil` for uncancellable requests) and
     `RequestCancellation` for per-request cancellation (modern HTTP).
   - `make-tracker` / `track-dispatch` / `cancel-id!` / `cancel-all!` backed by
     a ConcurrentHashMap for transports that receive `notifications/cancelled`
      (stdio, WebSocket and legacy HTTP), without mutating the session atom or firing
     session watchers.
   - `run-cancellable` to arbitrate sync/async dispatch completion against
     cancellation uniformly across all transports."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.util :refer [wire-id-key]])
  (:import (java.util.concurrent CompletableFuture CompletionException ConcurrentHashMap)
           (java.util.function BiFunction)))

(defprotocol Cancellation
  "Per-request cancellation handle owned by a transport."
  (cancelled-future [this]
    "Returns the CompletableFuture completed on cancellation while active, or nil
     when cancellation is unavailable or references have been released.")
  (on-cancel! [this f]
    "Registers a zero-arg cleanup callback to run before completing the future
     when cancelled. Runs `f` immediately if already cancelled; no-op if nil or
     already finished.")
  (claim-finish! [this]
    "Atomically marks dispatch finished and releases active references.
     Returns true if dispatch won, including on subsequent calls during error
     recovery, or false if cancellation won (suppress the response).")
  (cancel! [this] [this reason]
    "Atomically cancels the request, running any registered `on-cancel!` hooks
     and completing the cancellation future with `reason`. Returns true if this
     call triggered cancellation, false otherwise."))

(extend-protocol Cancellation
  nil
  (cancelled-future [_] nil)
  (on-cancel! [_ _] nil)
  (claim-finish! [_] true)
  (cancel!
    ([_] false)
    ([_ _] false)))

(defn- run-cancel-hook!
  [f]
  (try
    (f)
    (catch Exception t
      (log/warn t "Error in request cancellation hook")))
  nil)

;; Holds {:fut CompletableFuture :on-cancel [fn ...]} while active, then :cancelled or :finished.
(defrecord RequestCancellation [id default-reason state]
  Cancellation
  (cancelled-future [_]
    (let [s @state]
      (when (map? s) (:fut s))))
  (on-cancel! [_ f]
    (when f
      (let [s (swap! state #(if (map? %) (update % :on-cancel (fnil conj []) f) %))]
        (when (= :cancelled s)
          (run-cancel-hook! f))))
    nil)
  (claim-finish! [_]
    (= :finished (swap! state #(if (map? %) :finished %))))
  (cancel! [this] (cancel! this nil))
  (cancel! [_ reason]
    (let [[previous] (swap-vals! state #(if (map? %) :cancelled %))]
      (if (map? previous)
        (let [{:keys [^CompletableFuture fut on-cancel]} previous
              reason (or reason default-reason "Client cancelled")]
          (log/debug "Request cancelled")
          (try
            (run! run-cancel-hook! on-cancel)
            (finally
              (.complete fut reason)))
          true)
        false))))

(defn make-cancellation
  "Creates a standalone per-request `Cancellation` handle backed by an atom.
   Once cancelled or finished, internal references to the future and any
   `on-cancel!` hooks are released."
  ([id] (make-cancellation id "Client cancelled"))
  ([id default-reason]
   (->RequestCancellation id default-reason (atom {:fut (CompletableFuture.)}))))

(defn- wrap-completion-error [error]
  (if (instance? CompletionException error)
    error
    (CompletionException. ^Throwable error)))

(defn- async-response [cancellation result]
  ;; Either completion wakes the transport. Only the atomic claim decides
  ;; whether it may send a response, even if cancellation is still running hooks.
  (if-let [signal (cancelled-future cancellation)]
    (.handle (CompletableFuture/anyOf (into-array CompletableFuture [result signal]))
             (reify BiFunction
               (apply [_ resp error]
                 (when (claim-finish! cancellation)
                   (if error (throw (wrap-completion-error error)) resp)))))
    ;; Cancelled while dispatch-fn was returning the application future.
    (CompletableFuture/completedFuture nil)))

(defn run-cancellable
  "Runs `(dispatch-fn)` arbitrated by `cancellation`.

   If cancellation wins, suppresses the response (or async error). An async
   reply completes with nil without waiting for or cancelling the application's
   future. A synchronous throw releases the cancellation state before
   rethrowing. With nil cancellation, returns the dispatch result directly."
  [cancellation dispatch-fn]
  (if (nil? cancellation)
    (dispatch-fn)
    (let [result (try
                   (dispatch-fn)
                   (catch Throwable t
                     (claim-finish! cancellation)
                     (throw t)))]
      (if (instance? CompletableFuture result)
        (async-response cancellation result)
        (when (claim-finish! cancellation)
          result)))))

;; --- Map-backed tracker (stdio, WebSocket & legacy HTTP) -------------------

(defn make-tracker
  "Creates a new per-connection / per-session cancellation tracker."
  ^ConcurrentHashMap []
  (ConcurrentHashMap.))

(defn in-flight
  "Returns a snapshot map of currently tracked wire request IDs to cancellation futures
   (a single CompletableFuture, or a vector of CompletableFutures when duplicate wire IDs
   are concurrently in flight)."
  [^ConcurrentHashMap tracker]
  (when tracker
    (into {} (map (fn [[id tracked]]
                    [id (if (vector? tracked) (mapv :fut tracked) (:fut tracked))])) tracker)))

(defn- add-tracked!
  [^ConcurrentHashMap tracker id tracked]
  (.compute tracker (wire-id-key id)
            (reify BiFunction
              (apply [_ _ existing]
                (cond
                  (nil? existing) tracked
                  (vector? existing) (conj existing tracked)
                  :else [existing tracked]))))
  nil)

(defn- remove-tracked!
  [^ConcurrentHashMap tracker id ^CompletableFuture fut]
  (let [removed (volatile! nil)
        matching (fn [tracked] (when (identical? (:fut tracked) fut) tracked))]
    (.computeIfPresent tracker (wire-id-key id)
                       (reify BiFunction
                         (apply [_ _ existing]
                           (let [duplicate? (vector? existing)
                                 tracked (if duplicate? (some matching existing) (matching existing))]
                             (vreset! removed tracked)
                             (cond
                               (nil? tracked) existing
                               duplicate? (let [remaining (filterv #(not (identical? tracked %)) existing)]
                                            (if (= 1 (count remaining)) (first remaining) remaining))
                               :else nil)))))
    @removed))

(defn cancel-id!
  "Atomically removes `id` from `tracker` and completes its cancellation future(s)
   with `reason` (defaulting to \"Client cancelled\"). Returns true if one or more
   in-flight requests were cancelled, false otherwise."
  ([^ConcurrentHashMap tracker id] (cancel-id! tracker id nil))
  ([^ConcurrentHashMap tracker id reason]
   (if-let [entry (when (and tracker (some? id))
                    (.remove tracker (wire-id-key id)))]
     (do
       (if (vector? entry)
         (run! #(cancel! (:cancellation %) reason) entry)
         (cancel! (:cancellation entry) reason))
       true)
     false)))

(defn cancel-all!
  "Cancels and removes every currently tracked request in `tracker`."
  ([^ConcurrentHashMap tracker] (cancel-all! tracker nil))
  ([^ConcurrentHashMap tracker reason]
   (when tracker
     (let [reason (or reason "Connection closed")]
       (run! #(cancel-id! tracker % reason) (vec (.keySet tracker)))))
   nil))

(defn cancel-request!
  "Cancels only the tracked request with this ID and cancellation future."
  [tracker id ^CompletableFuture fut reason]
  (if-let [tracked (when (and tracker (some? id) fut)
                     (remove-tracked! tracker id fut))]
    (cancel! (:cancellation tracked) reason)
    false))

(defrecord TrackedCancellation [^ConcurrentHashMap tracker id ^CompletableFuture fut cancellation]
  Cancellation
  (cancelled-future [_] (cancelled-future cancellation))
  (on-cancel! [_ f]
    (on-cancel! cancellation f))
  (claim-finish! [_]
    (if (remove-tracked! tracker id fut)
      (claim-finish! cancellation)
      ;; A synchronous throw may have already claimed completion. Only :finished
      ;; proves it won: cancellation removes the entry before updating state.
      (= :finished @(:state cancellation))))
  (cancel! [this] (cancel! this nil))
  (cancel! [_ reason]
    (cancel-request! tracker id fut reason)))

(defn track!
  "Registers a request before queueing it. Use the returned handle with
   `run-cancellable` on dispatch, or `cancel!` if the request is discarded."
  [tracker id]
  (when (and tracker (some? id))
    (let [cancellation (make-cancellation id)
          tracked (->TrackedCancellation tracker id (cancelled-future cancellation) cancellation)]
      (add-tracked! tracker id tracked)
      tracked)))

(defn cancel-callback
  "Captures the requests matching id now. A delayed cancellation notification
   must not cancel a later request that reuses the same wire ID."
  [^ConcurrentHashMap tracker id]
  (let [entry (when (or (string? id) (integer? id)) (.get tracker (wire-id-key id)))]
    (fn [request-id reason]
      (boolean
       (when (and entry (= request-id id))
         (if (vector? entry)
           (reduce (fn [cancelled? tracked] (or (cancel! tracked reason) cancelled?)) false entry)
           (cancel! entry reason)))))))

(defn track-dispatch
  "Runs `(dispatch-fn cancelled-future)` while tracking `id` in `tracker`.

   Each invocation gets its own cancellation future, even if duplicate wire IDs
   are concurrently in flight. Atomically arbitrates dispatch completion against
   `cancel-id!`: if `cancel-id!` removed the entry first, the response (or async
   error) is suppressed and nil is returned; otherwise only this request's future
   is removed on completion so late cancels are no-ops and sibling requests with
   the same ID stay tracked. When `tracker` or `id` is nil, invokes
   `(dispatch-fn nil)` directly without tracking."
  [^ConcurrentHashMap tracker id dispatch-fn]
  (if-let [tracked (track! tracker id)]
    (run-cancellable tracked #(dispatch-fn (:fut tracked)))
    (dispatch-fn nil)))

(defn notification-meta
  "Capture the cancellation target before notification middleware can defer dispatch."
  [tracker {:keys [item-type method params]} req-meta]
  (cond-> req-meta
    (and tracker (= :notification item-type) (= "notifications/cancelled" method))
    (assoc ::mcp/cancel-request (cancel-callback tracker (:requestId params)))))

(defn dispatch-message
  "Dispatch a stdio or WebSocket message with connection-local cancellation
   metadata. Register before invoking dispatch-fn; initialize is untracked."
  [tracker {:keys [item-type method id] :as parsed} req-meta dispatch-fn]
  (if (and tracker (= :request item-type) (not= "initialize" method))
    (track-dispatch tracker id #(dispatch-fn (assoc req-meta ::mcp/cancelled-future %)))
    (dispatch-fn (notification-meta tracker parsed req-meta))))
