(ns org.clojars.roklenarcic.mcp-server.server.cancel
  "Transport-owned request cancellation primitives.

   Provides:
   - `Cancellation` protocol (extended to `nil` for uncancellable requests) and
     `RequestCancellation` for per-request cancellation (modern HTTP).
   - `make-tracker` / `track-dispatch` / `cancel-id!` / `cancel-all!` backed by
     a ConcurrentHashMap for transports that receive `notifications/cancelled`
     (stdio and legacy HTTP), without mutating the session atom or firing
     session watchers.
   - `run-cancellable` to arbitrate sync/async dispatch completion against
     cancellation uniformly across all transports."
  (:require [clojure.tools.logging :as log])
  (:import (java.util.concurrent CompletableFuture CompletionException ConcurrentHashMap)))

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
     Returns true if dispatch won (response should be sent), false if already
     cancelled (response should be suppressed).")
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
          (f))))
    nil)
  (claim-finish! [_]
    (= :finished (swap! state #(if (map? %) :finished %))))
  (cancel! [this] (cancel! this nil))
  (cancel! [_ reason]
    (let [[previous] (swap-vals! state #(if (map? %) :cancelled %))]
      (if (map? previous)
        (let [{:keys [^CompletableFuture fut on-cancel]} previous
              reason (or reason default-reason "Client cancelled")]
          (log/debugf "Request %s cancelled: %s" id reason)
          (doseq [f on-cancel]
            (f))
          (.complete fut reason)
          true)
        false))))

(defn make-cancellation
  "Creates a standalone per-request `Cancellation` handle backed by an atom.
   Once cancelled or finished, internal references to the future and any
   `on-cancel!` hooks are released."
  ([id] (make-cancellation id "Client cancelled"))
  ([id default-reason]
   (->RequestCancellation id default-reason (atom {:fut (CompletableFuture.)}))))

(defn run-cancellable
  "Runs `(dispatch-fn)` arbitrated by `cancellation`.

   If cancellation wins before dispatch completes (sync or async), suppresses
   the response (or async error) and returns nil. Synchronous Throwables always
   release the cancellation state before rethrowing."
  [cancellation dispatch-fn]
  (let [result (try
                 (dispatch-fn)
                 (catch Throwable t
                   (claim-finish! cancellation)
                   (throw t)))]
    (if (instance? CompletableFuture result)
      (.handle ^CompletableFuture result
               (fn [resp error]
                 (let [finished? (claim-finish! cancellation)]
                   (cond
                     (not finished?) nil
                     error (throw (if (instance? CompletionException error)
                                    error
                                    (CompletionException. ^Throwable error)))
                     :else resp))))
      (when (claim-finish! cancellation)
        result))))

;; --- Map-backed tracker (stdio & legacy HTTP) ------------------------------

(defn make-tracker
  "Creates a new per-connection / per-session cancellation tracker."
  ^ConcurrentHashMap []
  (ConcurrentHashMap.))

(defn in-flight
  "Returns a snapshot map of currently tracked wire request IDs to cancellation futures."
  [^ConcurrentHashMap tracker]
  (when tracker
    (into {} tracker)))

(defn cancel-id!
  "Atomically removes `id` from `tracker` and completes its cancellation future
   with `reason` (defaulting to \"Client cancelled\"). Returns true if an
   in-flight request was cancelled, false otherwise."
  ([^ConcurrentHashMap tracker id] (cancel-id! tracker id nil))
  ([^ConcurrentHashMap tracker id reason]
   (if-let [^CompletableFuture fut (when (and tracker (some? id))
                                     (.remove tracker id))]
     (do (.complete fut (or reason "Client cancelled"))
         true)
     false)))

(defn cancel-all!
  "Cancels and removes every currently tracked request in `tracker`."
  ([^ConcurrentHashMap tracker] (cancel-all! tracker nil))
  ([^ConcurrentHashMap tracker reason]
   (when tracker
     (let [reason (or reason "Connection closed")]
       (doseq [id (vec (.keySet tracker))]
         (cancel-id! tracker id reason))))
   nil))

(defrecord TrackedCancellation [^ConcurrentHashMap tracker id ^CompletableFuture fut owned?]
  Cancellation
  (cancelled-future [_] fut)
  (on-cancel! [_ f]
    (when f
      (.thenAccept fut (fn [_] (f))))
    nil)
  (claim-finish! [_]
    (if owned?
      (.remove tracker id fut)
      (not (.isDone fut))))
  (cancel! [this] (cancel! this nil))
  (cancel! [_ reason] (cancel-id! tracker id reason)))

(defn track-dispatch
  "Runs `(dispatch-fn cancelled-future)` while tracking `id` in `tracker`.

   Atomically arbitrates dispatch completion against `cancel-id!`: if
   `cancel-id!` removed the entry first, the response (or async error) is
   suppressed and nil is returned; otherwise the entry is removed on completion
   so late cancels are no-ops. When `tracker` or `id` is nil, invokes
   `(dispatch-fn nil)` directly without tracking."
  [^ConcurrentHashMap tracker id dispatch-fn]
  (if (or (nil? tracker) (nil? id))
    (dispatch-fn nil)
    (let [fut (CompletableFuture.)
          existing (.putIfAbsent tracker id fut)
          ^CompletableFuture active (or existing fut)
          cancellation (->TrackedCancellation tracker id active (nil? existing))]
      (run-cancellable cancellation #(dispatch-fn active)))))
