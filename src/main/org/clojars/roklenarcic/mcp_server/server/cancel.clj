(ns org.clojars.roklenarcic.mcp-server.server.cancel
  "Transport-owned request lifecycle. The tracker indexes active lifecycle
   atoms, never a particular immutable version of a dispatch request.
   Terminal transitions release the tracker, signal, transport and hooks."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.util :refer [wire-id-key]])
  (:import (java.util.concurrent CompletableFuture CompletionException ConcurrentHashMap)))

(defn- new-lifecycle [default-reason unindex!]
  (atom {:signal (CompletableFuture.)
         :default-reason default-reason
         :unindex! unindex!
         :on-cancel []}))

(defn lifecycle
  "Create a standalone request lifecycle."
  ([] (lifecycle nil))
  ([default-reason] (new-lifecycle default-reason nil)))

(defn- update-active! [lifecycle f]
  (when lifecycle
    (swap! lifecycle #(if (map? %) (f %) %))))

(defn observe-transport!
  "Attach a non-blocking availability check. Closure alone does not claim cancellation."
  [lifecycle open?]
  (update-active! lifecycle #(assoc % :open? open?))
  nil)

(defn stop-processing? [lifecycle]
  (boolean
   (when lifecycle
     (let [state @lifecycle]
       (or (not (map? state))
           (when-let [open? (:open? state)] (not (open?))))))))

(defn cancellation-claimed? [lifecycle]
  (and (some? lifecycle) (= :cancelled @lifecycle)))

(defn cancelled-future ^CompletableFuture [lifecycle]
  (when lifecycle (:signal @lifecycle)))

(defn- run-cancel-hook!
  [f]
  (try
    (f)
    (catch Exception t
      (log/warn t "Error in request cancellation hook")))
  nil)

(defn on-cancel!
  "Register cleanup before application notification, or run immediately if
   already cancelled. Finished and untracked requests ignore registration."
  [lifecycle f]
  (when (and f (= :cancelled (update-active! lifecycle #(update % :on-cancel conj f))))
    (run-cancel-hook! f))
  nil)

(defn- claim! [lifecycle outcome]
  ;; Only the winner unindexes this lifecycle, before any callbacks can reuse the ID.
  (let [[previous] (swap-vals! lifecycle #(if (map? %) outcome %))]
    (when-let [unindex! (:unindex! previous)]
      (unindex! lifecycle))
    previous))

(defn- claim-finish! [lifecycle]
  (or (nil? lifecycle) (not= :cancelled (claim! lifecycle :finished))))

(defn cancel!
  "Claim cancellation, clean up, wake the transport and then notify the application."
  ([lifecycle] (cancel! lifecycle nil))
  ([lifecycle reason]
   (let [previous (when lifecycle (claim! lifecycle :cancelled))]
     (if (map? previous)
       (let [{:keys [^CompletableFuture signal ^CompletableFuture reply on-cancel default-reason]} previous]
         (try
           (log/debug "Request cancelled")
           (run! run-cancel-hook! on-cancel)
           (finally
             ;; Even a fatal cleanup error must wake the transport before application callbacks.
             (try
               (when reply (.complete reply nil))
               (finally (.complete signal (or reason default-reason "Client cancelled"))))))
         true)
       false))))

(defn- completion-error [error]
  ;; Preserve dependent-stage semantics: a cancelled handler fails the reply
  ;; with a wrapped CancellationException rather than cancelling it.
  (if (instance? CompletionException error)
    error
    (CompletionException. ^Throwable error)))

(defn- async-response [lifecycle ^CompletableFuture result]
  (let [reply (CompletableFuture.)
        state (update-active! lifecycle #(assoc % :reply reply))]
    (if (= :cancelled state)
      (.complete reply nil)
      (.whenComplete result
                     (fn [value error]
                       (when (claim-finish! lifecycle)
                         (if error
                           (.completeExceptionally reply (completion-error error))
                           (.complete reply value))))))
    reply))

(defn run-cancellable
  "Runs `(dispatch)` arbitrated by `lifecycle`.

   If cancellation wins, suppresses the response (or async error). An async
   reply completes with nil without waiting for or cancelling the application's
   future. A synchronous throw during dispatch or callback registration
   releases the lifecycle before rethrowing. With nil lifecycle, returns
   the dispatch result directly."
  [lifecycle dispatch]
  (if-not lifecycle
    (dispatch)
    (try
      (let [result (dispatch)]
        (if (instance? CompletableFuture result)
          (async-response lifecycle result)
          (when (claim-finish! lifecycle) result)))
      (catch Throwable t
        (claim-finish! lifecycle)
        (throw t)))))

;; --- Map-backed tracker (stdio, WebSocket & legacy HTTP) -------------------

(defn make-tracker
  "Creates a new per-connection / per-session cancellation tracker."
  ^ConcurrentHashMap []
  (ConcurrentHashMap.))

(defn in-flight
  "Returns a snapshot map of wire request IDs to their lifecycles."
  [^ConcurrentHashMap tracker]
  (when tracker (into {} tracker)))

(defn cancel-id!
  "Cancel the request currently indexed by `id`. Returns true if cancellation won."
  ([^ConcurrentHashMap tracker id] (cancel-id! tracker id nil))
  ([^ConcurrentHashMap tracker id reason]
   (cancel! (when (and tracker (some? id)) (.get tracker (wire-id-key id))) reason)))

(defn cancel-all!
  "Cancels and removes every currently tracked request in `tracker`."
  ([^ConcurrentHashMap tracker] (cancel-all! tracker nil))
  ([^ConcurrentHashMap tracker reason]
   (when tracker
     (let [reason (or reason "Connection closed")]
       (run! #(cancel! % reason) (vec (.values tracker)))))
   nil))

(defn track!
  "Reserves a wire ID before queueing. Returns a lifecycle,
   ::duplicate if already in flight, or nil without a tracker or ID."
  [^ConcurrentHashMap tracker id]
  (when (and tracker (some? id))
    (let [key (wire-id-key id)
          lifecycle (new-lifecycle nil #(.remove tracker key %))]
      (if (.putIfAbsent tracker key lifecycle) ::duplicate lifecycle))))

(defn cancel-callback
  "Captures the request matching id now. A delayed cancellation notification
   must not cancel a later request that reuses the same wire ID."
  [^ConcurrentHashMap tracker id]
  (let [lifecycle (when (or (string? id) (integer? id)) (.get tracker (wire-id-key id)))]
    (fn [request-id reason]
      (and (= request-id id) (cancel! lifecycle reason)))))
