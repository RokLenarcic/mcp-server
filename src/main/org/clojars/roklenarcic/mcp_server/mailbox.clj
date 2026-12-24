(ns org.clojars.roklenarcic.mcp-server.mailbox
  "Bounded single-flight FIFO delivery mailbox backed by an ArrayDeque.

   Provides:
   - O(1) FIFO queueing with zero per-item wrapper allocations.
   - Single-flight draining: at most one drain loop/task runs per mailbox at a
     time, so bursts to a stalled recipient never claim additional threads.
   - Sync writes (`:write-fn`) or non-blocking async writes (`:write-async-fn`).
   - Terminal cleanup is the last drain step, after any active write. It never
     needs mailbox capacity, and `:closed-fut` waits for it.
   - Sync mode (executor = nil): drains inline in O(1) stack space.
   - Async mode (executor = Executor): drains up to max-batch items per turn
     and re-submits when more remain so busy recipients share fixed pools fairly.
   - Idle-only offers (`offer-if-idle!`) for coalesced keep-alive ticks.
   - Graceful close (`close!` drains queued items and an optional final item)
     and `abort!` (immediately drops pending items)."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (clojure.lang ILookup Volatile)
           (java.util ArrayDeque Objects)
           (java.util.concurrent ArrayBlockingQueue CompletableFuture Executor RejectedExecutionException
                                 ThreadFactory ThreadPoolExecutor ThreadPoolExecutor$AbortPolicy TimeUnit)
           (java.util.concurrent.atomic AtomicReference)
           (java.util.concurrent.locks ReentrantLock)))

(def ^:const default-buffer-size 256)
(def ^:const default-max-batch 16)

(defn- cleanup-pool [capacity]
  (ThreadPoolExecutor.
   1 1 0 TimeUnit/MILLISECONDS (ArrayBlockingQueue. capacity)
   (reify ThreadFactory
     (newThread [_ task]
       (doto (Thread. ^Runnable task "mcp-emergency-cleanup")
         (.setDaemon true))))
   (ThreadPoolExecutor$AbortPolicy.)))

;; Only a rejected writer needs this worker. Never run transport cleanup on
;; the submitting thread (which may be the shared timer or a different writer).
(defonce ^:private emergency-cleanup (delay (cleanup-pool 4096)))

(def idle-item
  "Sentinel value passed to the write callback by `offer-if-idle!`."
  ::idle)

(deftype PullTicket [pull-fn on-written])

(defn pull-ticket
  "Wraps a zero-arg `pull-fn` so the mailbox resolves its payload right before
   writing. `pull-fn` may return nil (skip write) or a payload. Optional
   zero-arg `on-written` runs only after the pull-and-write step completes
   successfully (including when `pull-fn` returns nil, and not when pulling
   or writing fails)."
  ([pull-fn] (pull-ticket pull-fn nil))
  ([pull-fn on-written] (PullTicket. pull-fn on-written)))

(defn- evict-idle!
  [^ArrayDeque queue]
  (when (identical? idle-item (.peekFirst queue))
    (.pollFirst queue)))

;; Mailbox `state` lifecycle:
;;   :open    — accepts offer!, offer-if-idle!, close!, and abort!.
;;   :closing — entered via close!; rejects new offers while draining
;;              remaining queued items (including any final item). Still accepts
;;              abort!. Transitions to :closed once empty.
;;   :terminating — pending writes discarded. The drain owner (possibly parked
;;                  on an async write) still owns the terminal step.
;;   :closed — terminal step claimed. No further work can be scheduled.
;;
;;   :open ──(close!)──► :closing ──────(drained)────► :closed
;;     │                    │                             ▲
;;     └──(abort / failure)─┴──► :terminating ────────────┘

(declare drain!)

(def ^:private step-idle (Object.))
(def ^:private step-yield (Object.))
(def ^:private step-closed (Object.))

(deftype Mailbox [^ReentrantLock lock
                  ^ArrayDeque queue
                  ^CompletableFuture closed-fut
                  write-fn
                  write-async-fn
                  on-close
                  ^Executor executor
                  buffer-size
                  ^long max-batch
                  rethrow-sync-errors?
                  ^Volatile state
                  ^Volatile draining
                  ^Volatile failure]
  Runnable
  (run [this] (drain! this))
  ILookup
  (valAt [this k] (.valAt this k nil))
  (valAt [_ k not-found]
    (case k
      :closed-fut closed-fut
      not-found)))

(defn- claim-drain!
  "Under the lock, return :drain if the caller must schedule, :ok otherwise."
  [^Mailbox mb]
  (let [^Volatile draining (.-draining mb)]
    (if (.deref draining)
      :ok
      (do (.reset draining true) :drain))))

(defn- request-close-locked!
  "The only upgrade is graceful close -> abort. Preserve the first abort
   outcome, including a clean abort. Caller holds the mailbox lock."
  [^Mailbox mb mode final-item failure]
  (let [^Volatile state (.-state mb)
        ^ArrayDeque queue (.-queue mb)
        current (.deref state)]
    (cond
      (= :closed current) :closed
      (or (= :terminating current) (= current mode)) :ok
      :else
      (do
        (case mode
          :closing (do (evict-idle! queue)
                       (when (some? final-item) (.addLast queue final-item)))
          :terminating (do (.clear queue)
                           (.reset ^Volatile (.-failure mb) failure)))
        (.reset state mode)
        (claim-drain! mb)))))

(defn- request-abort! [^Mailbox mb cause error item]
  (util/with-lock (.-lock mb)
    (request-close-locked! mb :terminating nil
                           (when (or cause error) {:cause cause :error error :item item}))))

(defn- offer-locked!
  "Locked step for `offer!`. Enqueues `item` (evicting any unpopped idle item)
   or transitions to :terminating on overflow. Returns :ok, :drain (claiming
   `draining`), :closed, or :overflow."
  [^Mailbox mb item]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile state (.-state mb)
        cap (.-buffer-size mb)]
    (util/with-lock (.-lock mb)
      (cond
        (not= :open (.deref state))
        :closed

        (do (evict-idle! queue)
            (and cap (>= (.size queue) (long cap))))
        ;; A full queue always has a drain owner. It will see :terminating.
        (do (request-close-locked! mb :terminating nil {:cause :overflow :error nil :item nil})
            :overflow)

        :else
        (do (.addLast queue item)
            (claim-drain! mb))))))

(defn- mark-closed! [^Mailbox mb]
  (vreset! (.-state mb) :closed)
  (vreset! (.-draining mb) false))

(defn- next-step!
  "Locked drain step selection. Returns the dequeued item to write, or one of
   the private sentinels `step-yield`, `step-closed` (releasing `draining`),
   or `step-idle` (releasing `draining`)."
  [^Mailbox mb yield?]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile state (.-state mb)
        ^Volatile draining (.-draining mb)]
    (util/with-lock (.-lock mb)
      (let [s (.deref state)]
        (cond
          (or (= :terminating s) (and (= :closing s) (.isEmpty queue)))
          (do (mark-closed! mb) step-closed)

          (and yield? (not (.isEmpty queue)))
          step-yield

          (not (.isEmpty queue))
          (.pollFirst queue)

          :else
          (do (.reset draining false)
              step-idle))))))

(defn- offer-if-idle-locked!
  "Locked step for `offer-if-idle!`. Enqueues `idle-item` and claims `draining`
   only when :open, empty, and idle. Returns :drain, :open, or :closed."
  [^Mailbox mb]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile draining (.-draining mb)]
    (util/with-lock (.-lock mb)
      (cond
        (not= :open (.deref ^Volatile (.-state mb))) :closed

        (and (.isEmpty queue) (not (.deref draining)))
        (do (.addLast queue idle-item)
            (.reset draining true)
            :drain)

        :else :open))))

(defn- submit-cleanup! [^Mailbox mb]
  (try
    (.execute ^Executor @emergency-cleanup mb)
    (catch RejectedExecutionException e
      ;; No drain owner remains. Fail waiters rather than report a clean close
      ;; or retry potentially blocking I/O on the caller.
      (util/with-lock (.-lock mb) (mark-closed! mb))
      (log/error e "Emergency mailbox cleanup queue full; transport cleanup could not run")
      (.completeExceptionally ^CompletableFuture (.-closed-fut mb) e)
      (throw e))))

(defn- submit-drain!
  ([mb] (submit-drain! mb mb))
  ([^Mailbox mb ^Runnable task]
   (if-let [^Executor exec (.-executor mb)]
     (try
       (.execute exec task)
       (catch Throwable t
          ;; A direct executor may propagate an Error after the drain closed.
         (when-not (= :closed (request-abort! mb :executor-rejected t nil))
            ;; Only run terminal cleanup, never retry a rejected write.
           (submit-cleanup! mb))
         (util/recoverable-cause t)))
     (.run task))))

(defn- finish-drain! [^Mailbox mb result]
  (let [failure (.deref ^Volatile (.-failure mb))]
    (try
      (when (= :executor-rejected (:cause failure))
        (log/error (:error failure) "Mailbox executor rejected write task"))
      (when-let [on-close (.-on-close mb)]
        (on-close failure))
      (catch Exception e
        (log/error e "Mailbox cleanup failed"))
      (finally
        (.complete ^CompletableFuture (.-closed-fut mb) failure))))
  ;; Propagate the current write's error only after cleanup. An earlier abort
  ;; may have won the terminal outcome, so it need not contain this error.
  (when-not (= :ok result)
    (let [err (second result)]
      (util/recoverable-cause err)
      (when (and (nil? (.-executor mb)) (.-rethrow-sync-errors? mb))
        (throw err)))))

(defn- claim-resume!
  "Publish an inline result for the caller, or claim the suspended drain once."
  [^AtomicReference completion result]
  (and (identical? :pending (.compareAndExchange completion :calling result))
       (.compareAndSet completion :pending :done)))

(defn- settle-async-call!
  [^AtomicReference completion sync-throw]
  (if sync-throw
    (let [prev (.getAndSet completion :done)]
      ;; Only an ordinary exception can be superseded by a prior fail callback.
      (if (and (vector? prev) (instance? Exception (util/unwrap-exception sync-throw)))
        prev
        [:error sync-throw]))
    (let [prev (.compareAndExchange completion :calling :pending)]
      (if (identical? :calling prev) :pending prev))))

(defn- invoke-async-write!
  "Return :ok or [:error t] inline, or :pending and pass the result to
   resume! exactly once after the writer returns."
  [writer payload resume!]
  (let [completion (AtomicReference. :calling)
        succeed #(when (claim-resume! completion :ok)
                   (resume! :ok))
        fail (fn [err]
               (let [result [:error (or err (ex-info "Mailbox async write failed" {:item payload}))]]
                 (when (claim-resume! completion result)
                   (resume! result))))
        sync-throw (try
                     (writer payload succeed fail)
                     nil
                     (catch Throwable t t))]
    (settle-async-call! completion sync-throw)))

(defn- notify-written! [on-written]
  (try
    (on-written)
    :ok
    (catch Throwable t
      (if (instance? Exception (util/unwrap-exception t))
        (do (log/error t "Mailbox post-write callback failed") :ok)
        [:error t]))))

(defn- complete-write! [mb payload on-written result]
  (let [outcome (if (and on-written (= :ok result)) (notify-written! on-written) result)]
    (when (vector? outcome)
      (request-abort! mb :write-error (second outcome) payload))
    outcome))

(defn- continue-drain! [mb payload on-written result]
  (cond
    ;; Stop admission before resubmission. Even rejection must preserve the
    ;; original write failure, and fatal errors must escape the callback.
    (vector? result) (do (complete-write! mb payload nil result)
                         (submit-drain! mb)
                         (util/recoverable-cause (second result)))
    on-written (submit-drain! mb #(drain! mb (complete-write! mb payload on-written result)))
    :else (submit-drain! mb)))

(defn- write-step!
  "Resolve once. Complete inline or leave the drain claim with the callback."
  [^Mailbox mb item]
  (try
    (let [^PullTicket ticket (when (instance? PullTicket item) item)
          payload (if ticket ((.-pull-fn ticket)) item)
          on-written (when ticket (.-on-written ticket))
          result (cond
                   (nil? payload) :ok
                   (.-write-async-fn mb)
                   (invoke-async-write! (.-write-async-fn mb) payload
                                        #(continue-drain! mb payload on-written %))
                   :else
                   (try ((.-write-fn mb) payload) :ok
                        (catch Throwable t [:error t])))]
      (if (= :pending result) :pending (complete-write! mb payload on-written result)))
    ;; A failed pull has no resolved payload.
    (catch Throwable t (complete-write! mb item nil [:error t]))))

(defn- drain!
  "Single-flight drain loop. Caller must already hold the `draining` claim."
  ([mb] (drain! mb :ok))
  ([^Mailbox mb previous]
   (let [exec (.-executor mb)
         max-batch (.-max-batch mb)]
     (loop [batch 0 result previous]
       (when-not (= :pending result)
         (let [item (next-step! mb (and exec (>= batch max-batch)))]
           (cond
             (identical? step-idle item) nil
             (identical? step-yield item) (submit-drain! mb)
             (identical? step-closed item) (finish-drain! mb result)
             :else (recur (inc batch) (write-step! mb item)))))))))

(defn- validate-positive-int! [k v]
  (when-not (and (integer? v) (<= 1 v Long/MAX_VALUE))
    (throw (ex-info (str k " must be a positive integer no greater than Long/MAX_VALUE") {k v})))
  (long v))

(defn- validate-buffer-size! [v]
  (when (some? v)
    (validate-positive-int! :buffer-size v)))

(defn- validate-writers! [write-fn write-async-fn]
  (cond
    (and write-fn write-async-fn)
    (throw (ex-info "Mailbox accepts either :write-fn or :write-async-fn, not both" {}))

    (not (or write-fn write-async-fn))
    (throw (ex-info "Mailbox requires :write-fn or :write-async-fn" {}))))

(defn create
  "Creates a bounded (or unbounded when `:buffer-size nil`) single-flight FIFO
   mailbox starting in :open state.

   `(:closed-fut mb)` is a CompletableFuture completed after cleanup, with
   `nil` on clean close or `{:cause :error :item}` on failure (:overflow,
   :write-error, :executor-rejected or a cause supplied to `abort!`). For
   :write-error, :item is the resolved payload, or the ticket if pulling failed.
   If both the writer and emergency cleanup reject submission, cleanup cannot
   run: `:closed-fut` fails exceptionally and the submitter throws.

   Options:
   - :write-fn             (fn [item]) writes one dequeued item synchronously
   - :write-async-fn       (fn [item succeed fail]) writes one dequeued item
                           asynchronously; invoke `(succeed)` or `(fail err)` on
                           completion. Calling `(succeed)` before returning
                           continues draining in the current batch; returning
                           without calling it suspends draining without blocking
                           a thread until the stored `succeed` (or `fail`) is
                           called later from any thread. While suspended,
                           `:closed-fut` waits until `succeed` or `fail` is
                           invoked, even after `close!`/`abort!`. Mutually
                           exclusive with :write-fn.
   - :on-close             (optional) (fn [failure]) last drain step, off-lock
                           after any active write, before :closed-fut completes.
   - :executor             (optional) Executor for async draining; nil drains synchronously
   - :buffer-size          max queued items in [1, Long/MAX_VALUE] (default 256), or nil for unlimited
   - :max-batch            items drained per async turn in [1, Long/MAX_VALUE] (default 16)
   - :rethrow-sync-errors? boolean (default false); rethrow write exceptions to sync callers.
     Errors propagate after the terminal step has been run or scheduled."
  [{:keys [write-fn write-async-fn on-close executor max-batch rethrow-sync-errors?]
    :or {max-batch default-max-batch
         rethrow-sync-errors? false}
    :as opts}]
  (validate-writers! write-fn write-async-fn)
  (util/check-optional-fn! :on-close on-close)
  (when (contains? opts :on-overflow)
    (throw (ex-info "Use :on-close and check for :cause :overflow" {:option :on-overflow})))
  (let [cap (validate-buffer-size! (get opts :buffer-size default-buffer-size))
        batch (validate-positive-int! :max-batch max-batch)]
    (->Mailbox (ReentrantLock.)
               (ArrayDeque. (int (if cap (min 16 cap) 16)))
               (CompletableFuture.)
               write-fn
               write-async-fn
               on-close
               executor
               cap
               batch
               (boolean rethrow-sync-errors?)
               (volatile! :open)
               (volatile! false)
               (volatile! nil))))

(defn create-outbound
  "Create a transport writer using the server's outbound executor."
  [server opts]
  (create (assoc opts :executor (:outbound-executor server))))

(defn open?
  "Returns true when the mailbox is in :open state."
  [^Mailbox mb]
  (= :open (.deref ^Volatile (.-state mb))))

(defn offer!
  "Enqueues non-nil `item` in FIFO order. Evicts any unpopped idle item from
   `offer-if-idle!`. Returns :ok, :closed, or :overflow."
  [^Mailbox mb item]
  (Objects/requireNonNull item "Mailbox item must be non-nil")
  (let [action (offer-locked! mb item)]
    (if (= :drain action)
      (do (submit-drain! mb) :ok)
      action)))

(defn offer-if-idle!
  "Enqueues `idle-item` (for keep-alive ticks) only when the mailbox is :open,
   empty, and idle. Superseded automatically if a real `offer!` or `close!`
   arrives before it is popped. Returns true when :open, false when
   closing/closed."
  [mb]
  (let [result (offer-if-idle-locked! mb)]
    (when (= :drain result)
      (submit-drain! mb))
    (not= :closed result)))

(defn close!
  "Gracefully closes the mailbox: drains remaining queued items (evicting any
   unpopped idle item), then writes an optional non-nil `final-item` (which
   does not count toward the buffer size). Returns the mailbox's closed
   CompletableFuture."
  ([mb] (close! mb nil))
  ([^Mailbox mb final-item]
   (when (= :drain (util/with-lock (.-lock mb)
                     (request-close-locked! mb :closing final-item nil)))
     (submit-drain! mb))
   (:closed-fut mb)))

(defn abort!
  "Immediately rejects new items and drops pending ones. When `cause` or
   `error` is non-nil, records the first failure so :closed-fut completes with
   `{:cause cause :error error :item item}` (otherwise nil). Completes
   :closed-fut via the mailbox's executor (or inline when sync) once no write
   is active."
  ([mb] (abort! mb nil nil nil))
  ([mb cause] (abort! mb cause nil nil))
  ([mb cause error] (abort! mb cause error nil))
  ([mb cause error item]
   (when (= :drain (request-abort! mb cause error item))
     (submit-drain! mb))
   (:closed-fut mb)))
