(ns org.clojars.roklenarcic.mcp-server.mailbox
  "Bounded single-flight FIFO delivery mailbox backed by an ArrayDeque.

   Provides:
   - O(1) FIFO queueing with zero per-item wrapper allocations.
   - Compiler-enforced lock encapsulation via private mutable deftype fields.
   - Single-flight draining: at most one drain loop/task runs per mailbox at a
     time, so bursts to a stalled recipient never claim additional threads.
   - Sync writes (`:write-fn`) or non-blocking async writes (`:write-async-fn`).
   - `:closed-fut` completion waits for the active write, including a final item.
   - Sync mode (executor = nil): drains inline in O(1) stack space.
   - Async mode (executor = Executor): drains up to max-batch items per turn
     and re-submits when more remain so busy recipients share fixed pools fairly.
   - Idle-only offers (`offer-if-idle!`) for coalesced keep-alive ticks.
   - Graceful close (`close!` drains queued items and an optional final item)
     and immediate out-of-band `abort!` (drops pending items)."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (clojure.lang ILookup Volatile)
           (java.util ArrayDeque Objects)
           (java.util.concurrent CompletableFuture Executor)
           (java.util.concurrent.atomic AtomicReference)
           (java.util.concurrent.locks ReentrantLock)))

(def ^:const default-buffer-size 256)
(def ^:const default-max-batch 16)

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

(defn- run-on-written! [on-written]
  (try
    (when on-written (on-written))
    :ok
    (catch Throwable t
      (if (instance? Exception (util/unwrap-exception t))
        (do (log/error t "Mailbox post-write callback failed")
            :ok)
        [:err t]))))

(defn- evict-idle!
  [^ArrayDeque queue]
  (when (identical? idle-item (.peekFirst queue))
    (.pollFirst queue)))

(defmacro ^:private with-lock
  "Evaluates `body` while holding `lock`. Keep critical sections strictly
   in-memory and in tail position of deftype methods; never invoke user
   callbacks or blocking I/O inside `body`."
  [lock & body]
  `(let [^ReentrantLock lock# ~lock]
     (.lock lock#)
     (try ~@body
          (finally (.unlock lock#)))))

(defn- should-record-failure? [failure cause state]
  (and (nil? failure)
       (or (not= cause :executor-rejected)
           (not= state :closed))))

(defn- should-record-abort-failure? [failure cause error]
  (and (nil? failure) (or cause error)))

;; Mailbox `state` lifecycle:
;;   :open    — accepts offer!, offer-if-idle!, close!, and abort!.
;;   :closing — entered via close!; rejects new offers while draining
;;              remaining queued items (including any final item). Still accepts
;;              abort!. Transitions to :closed once empty.
;;   :closed  — terminal state (reached when :closing finishes draining, or
;;              immediately on abort!, overflow, write error, or executor
;;              rejection). `closed-fut` completes once no active write holds
;;              `draining`.
;;
;;   :open ──(close!)────────────────────────► :closing ──(drained)──► :closed
;;     │                                          │
;;     └──(abort! / overflow / write error)───────┴──(abort! / error)─► :closed

(declare drain!)

(def ^:private step-idle (Object.))
(def ^:private step-yield (Object.))
(def ^:private step-closed (Object.))

(deftype Mailbox [^ReentrantLock lock
                  ^ArrayDeque queue
                  ^CompletableFuture closed-fut
                  write-fn
                  write-async-fn
                  on-overflow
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

(defn- offer-locked!
  "Locked step for `offer!`. Enqueues `item` (evicting any unpopped idle item)
   or transitions to :closed on overflow. Returns :ok, :drain (claiming
   `draining`), :closed, or :overflow."
  [^Mailbox mb item]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile state (.-state mb)
        ^Volatile draining (.-draining mb)
        cap (.-buffer-size mb)]
    (with-lock (.-lock mb)
      (cond
        (not= :open (.deref state))
        :closed

        (do (evict-idle! queue)
            (and cap (>= (.size queue) (long cap))))
        (do (.reset state :closed)
            (.clear queue)
            (.reset ^Volatile (.-failure mb) {:cause :overflow :error nil :item nil})
            :overflow)

        :else
        (do (.addLast queue item)
            (if (.deref draining)
              :ok
              (do (.reset draining true) :drain)))))))

(defn- abort-drain-locked!
  "Locked abort called by the active drain owner on write/executor failure.
   Releases `draining`, marks :closed, clears pending items, preserves the
   first failure, and returns it for immediate `closed-fut` completion.
   Executor rejection does not replace an already closed outcome."
  [^Mailbox mb cause error item]
  (let [^Volatile state (.-state mb)
        ^Volatile failure (.-failure mb)]
    (with-lock (.-lock mb)
      (when (should-record-failure? (.deref failure) cause (.deref state))
        (.reset failure {:cause cause :error error :item item}))
      (.reset ^Volatile (.-draining mb) false)
      (.reset state :closed)
      (.clear ^ArrayDeque (.-queue mb))
      (.deref failure))))

(defn- next-step!
  "Locked drain step selection. Returns the dequeued item to write, or one of
   the private sentinels `step-yield`, `step-closed` (releasing `draining`),
   or `step-idle` (releasing `draining`)."
  [^Mailbox mb yield?]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile state (.-state mb)
        ^Volatile draining (.-draining mb)]
    (with-lock (.-lock mb)
      (let [s (.deref state)]
        (cond
          (= :closed s)
          (do (.reset draining false)
              step-closed)

          (and yield? (not (.isEmpty queue)))
          step-yield

          (not (.isEmpty queue))
          (.pollFirst queue)

          (= :closing s)
          (do (.reset draining false)
              (.reset state :closed)
              step-closed)

          :else
          (do (.reset draining false)
              step-idle))))))

(defn- offer-if-idle-locked!
  "Locked step for `offer-if-idle!`. Enqueues `idle-item` and claims `draining`
   only when :open, empty, and idle. Returns :drain, :open, or :closed."
  [^Mailbox mb]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile draining (.-draining mb)]
    (with-lock (.-lock mb)
      (cond
        (not= :open (.deref ^Volatile (.-state mb))) :closed

        (and (.isEmpty queue) (not (.deref draining)))
        (do (.addLast queue idle-item)
            (.reset draining true)
            :drain)

        :else :open))))

(defn- close-locked!
  "Locked step for `close!`. Moves :open to :closing, evicts any unpopped
   idle item, appends an optional `final-val`, and claims `draining` if
   idle. Returns true when caller must submit a drain."
  [^Mailbox mb final-val]
  (let [^ArrayDeque queue (.-queue mb)
        ^Volatile state (.-state mb)
        ^Volatile draining (.-draining mb)]
    (with-lock (.-lock mb)
      (when (= :open (.deref state))
        (evict-idle! queue)
        (when (some? final-val)
          (.addLast queue final-val))
        (.reset state :closing)
        (when-not (.deref draining)
          (.reset draining true)
          true)))))

(defn- abort-locked!
  "Locked step for external `abort!`. Marks :closed, clears pending items,
   records first failure, and claims `draining` if idle. Returns true when
   caller must submit a drain to settle `closed-fut`."
  [^Mailbox mb cause error item]
  (let [^Volatile state (.-state mb)
        ^Volatile draining (.-draining mb)
        ^Volatile failure (.-failure mb)]
    (with-lock (.-lock mb)
      (when-not (= :closed (.deref state))
        (.reset state :closed)
        (.clear ^ArrayDeque (.-queue mb))
        (when (should-record-abort-failure? (.deref failure) cause error)
          (.reset failure {:cause cause :error error :item item}))
        (when-not (.deref draining)
          (.reset draining true)
          true)))))

(defn- submit-drain!
  "Submits `drain!` to `executor`, or runs inline when nil.
   Aborts via `abort-drain-locked!` if the executor rejects the task."
  [^Mailbox mb]
  (if-let [^Executor exec (.-executor mb)]
    (try
      (.execute exec mb)
      (catch Throwable t
        (let [{:keys [cause error] :as failure} (abort-drain-locked! mb :executor-rejected t nil)]
          (when (and (= cause :executor-rejected) (identical? error t))
            (log/error t "Mailbox executor rejected write task"))
          (.complete ^CompletableFuture (.-closed-fut mb) failure)
          (util/recoverable-cause t))))
    (drain! mb)))

(defn- complete-write-failure!
  [^Mailbox mb item err]
  ;; CompletableFuture captures exceptions thrown by its dependents. Rethrow
  ;; here on the drain/callback thread, after releasing ownership and notifying them.
  (.complete ^CompletableFuture (.-closed-fut mb)
             (abort-drain-locked! mb :write-error err item))
  (util/recoverable-cause err))

(defn- advance-completion!
  [^AtomicReference completion pending-result]
  (loop []
    (let [cur (.get completion)]
      (cond
        (identical? :pending cur)
        (if (.compareAndSet completion :pending pending-result)
          false
          (recur))

        (identical? :async cur)
        (if (.compareAndSet completion :async :done)
          true
          (recur))

        :else false))))

(defn- settle-async-call!
  [^AtomicReference completion sync-throw]
  (if sync-throw
    (let [prev (.getAndSet completion :done)]
      ;; Only an ordinary exception can be superseded by a prior fail callback.
      (if (and (vector? prev) (instance? Exception (util/unwrap-exception sync-throw)))
        prev
        [:err sync-throw]))
    (let [cur (.get completion)]
      (cond
        (identical? :ok cur) :ok
        (and (identical? :pending cur)
             (.compareAndSet completion :pending :async)) :async
        :else (.getAndSet completion :done)))))

(defn- invoke-async-write!
  "Invokes `(write-async-fn item succeed fail)` and arbitrates sync vs. async
   completion. On :async, ownership of `draining` transfers to `succeed`
   (resumes via `submit-drain!`) and `fail` (aborts and releases `draining`).
   Returns :ok, :async, or [:err throwable]."
  [^Mailbox mb item on-written]
  ;; State machine for `completion`:
  ;;   :pending -> :ok | [:err e] | :async | :done
  ;;   :async   -> :done
  (let [completion (AtomicReference. :pending)
        succeed #(when (advance-completion! completion :ok)
                   (let [outcome (run-on-written! on-written)]
                     (if (= :ok outcome)
                       (submit-drain! mb)
                       (complete-write-failure! mb item (second outcome)))))
        fail (fn [err]
               (let [err (or err (ex-info "Mailbox async write failed" {:item item}))]
                 (when (advance-completion! completion [:err err])
                   (complete-write-failure! mb item err))))
        sync-throw (try
                     ((.-write-async-fn mb) item succeed fail)
                     nil
                     (catch Throwable t t))
        outcome (settle-async-call! completion sync-throw)]
    (if (= :ok outcome) (run-on-written! on-written) outcome)))

(defn- invoke-resolved-write!
  [^Mailbox mb payload on-written]
  (cond
    (nil? payload)
    (run-on-written! on-written)

    (.-write-async-fn mb)
    (invoke-async-write! mb payload on-written)

    :else
    (do ((.-write-fn mb) payload)
        (run-on-written! on-written))))

(defn- invoke-write!
  [^Mailbox mb item]
  (try
    (if (instance? PullTicket item)
      (invoke-resolved-write! mb ((.-pull-fn ^PullTicket item)) (.-on-written ^PullTicket item))
      (invoke-resolved-write! mb item nil))
    ;; Release the drain and settle closed-fut before propagating a failed write.
    (catch Throwable t [:err t])))

(defn- handle-write-error!
  [^Mailbox mb item err]
  (complete-write-failure! mb item err)
  (when (and (nil? (.-executor mb)) (.-rethrow-sync-errors? mb))
    (throw err)))

(defn- run-write-step!
  "Executes one write step. Returns true when draining should continue in the
   current batch."
  [^Mailbox mb item]
  (let [outcome (invoke-write! mb item)]
    (cond
      (= :ok outcome) true
      ;; Suspended: `draining` stays true until `succeed`/`fail` runs.
      (= :async outcome) false
      :else (do (handle-write-error! mb item (second outcome))
                false))))

(defn- drain!
  "Single-flight drain loop. Caller must already hold the `draining` claim."
  [^Mailbox mb]
  (let [exec (.-executor mb)
        max-batch (.-max-batch mb)]
    (loop [batch 0]
      (let [yield? (boolean (and exec (>= batch max-batch)))
            item (next-step! mb yield?)]
        (cond
          (identical? step-idle item) nil
          (identical? step-closed item) (.complete ^CompletableFuture (.-closed-fut mb) (.deref ^Volatile (.-failure mb)))
          (identical? step-yield item) (submit-drain! mb)
          (run-write-step! mb item) (recur (inc batch)))))))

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

   Attach close and failure cleanup to `(:closed-fut mb)` — a `CompletableFuture`
   completed once all active writes have finished, with `nil` on clean close or
   `{:cause :error :item}` on failure (:overflow, :write-error, or
   :executor-rejected).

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
   - :on-overflow          (optional) (fn []) invoked off-lock immediately when
                           the mailbox overflows (even while an active write is
                           still in flight and :closed-fut is deferred).
   - :executor             (optional) Executor for async draining; nil drains synchronously
   - :buffer-size          max queued items in [1, Long/MAX_VALUE] (default 256), or nil for unlimited
   - :max-batch            items drained per async turn in [1, Long/MAX_VALUE] (default 16)
   - :rethrow-sync-errors? boolean (default false); rethrow write exceptions to sync callers.
     Errors always propagate after mailbox cleanup."
  [{:keys [write-fn write-async-fn on-overflow executor
           max-batch rethrow-sync-errors?]
    :or {max-batch default-max-batch
         rethrow-sync-errors? false}
    :as opts}]
  (validate-writers! write-fn write-async-fn)
  (let [cap (validate-buffer-size! (get opts :buffer-size default-buffer-size))
        batch (validate-positive-int! :max-batch max-batch)]
    (->Mailbox (ReentrantLock.)
               (ArrayDeque. (int (if cap (min 16 cap) 16)))
               (CompletableFuture.)
               write-fn
               write-async-fn
               on-overflow
               executor
               cap
               batch
               (boolean rethrow-sync-errors?)
               (volatile! :open)
               (volatile! false)
               (volatile! nil))))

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
    (case action
      :drain (do (submit-drain! mb) :ok)
      :overflow (do (when-let [on-overflow (.-on-overflow mb)]
                      (on-overflow))
                    :overflow)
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
  ([mb final-item]
   (when (close-locked! mb final-item)
     (submit-drain! mb))
   (:closed-fut mb)))

(defn abort!
  "Immediately closes the mailbox and drops pending items. When `cause` or
   `error` is non-nil, records the first failure so :closed-fut completes with
   `{:cause cause :error error :item item}` (otherwise nil). Completes
   :closed-fut via the mailbox's executor (or inline when sync) once no write
   is active."
  ([mb] (abort! mb nil nil nil))
  ([mb cause] (abort! mb cause nil nil))
  ([mb cause error] (abort! mb cause error nil))
  ([mb cause error item]
   (when (abort-locked! mb cause error item)
     (submit-drain! mb))
   (:closed-fut mb)))
