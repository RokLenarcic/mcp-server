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
  (:require [clojure.tools.logging :as log])
  (:import (clojure.lang ILookup)
           (java.util ArrayDeque Objects)
           (java.util.concurrent CompletableFuture Executor)
           (java.util.concurrent.locks ReentrantLock)))

(def ^:const default-buffer-size 256)
(def ^:const default-max-batch 16)

(def idle-item
  "Sentinel value passed to the write callback by `offer-if-idle!`."
  ::idle)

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

(defn- invoke-sync-write!
  [write-fn item]
  (try
    (write-fn item)
    :ok
    (catch Throwable t [:err t])))

(defprotocol ^:private IMailbox
  (-open? [this]
    "Lock-free check for whether `state` is :open.")
  (-draining? [this]
    "Snapshot of whether the drain is scheduled, active, or paused.")
  (-offer-locked! [this item]
    "Locked step for `offer!`. Enqueues `item` (evicting any unpopped idle item)
     or transitions to :closed on overflow. Returns :ok, :drain (claiming
     `draining?`), :closed, or :overflow.")
  (-abort-drain-locked! [this cause error item]
    "Locked abort called by the active drain owner on write/executor failure.
     Releases `draining?`, marks :closed, clears pending items, preserves the
     first failure, and returns it for immediate `closed-fut` completion.
     Executor rejection does not replace an already closed outcome.")
  (-next-step! [this yield?]
    "Locked drain step selection. Returns [:write item], [:yield],
     [:closed failure] (releasing `draining?`), or [:idle] (releasing
     `draining?`).")
  (-invoke-async-write! [this item]
    "Invokes `(write-async-fn item succeed fail)` and arbitrates sync vs. async
     completion. On :async, ownership of `draining?` transfers to `succeed`
     (resumes via `-submit-drain!`) and `fail` (aborts and releases `draining?`).
     Returns :ok, :async, or [:err throwable].")
  (-drain! [this]
    "Single-flight drain loop. Caller must already hold the `draining?` claim.")
  (-submit-drain! [this]
    "Submits `-drain!` to `executor`, or runs inline when nil.
     Aborts via `-abort-drain-locked!` if the executor rejects the task.")
  (-offer! [this item]
    "Enqueues `item` and performs off-lock drain/overflow dispatch.")
  (-offer-if-idle! [this]
    "Locked step for `offer-if-idle!`. Enqueues `idle-item` and claims `draining?`
     only when :open, empty, and idle. Returns :drain, :open, or :closed.")
  (-close! [this final-item]
    "Locked step for `close!`. Moves :open to :closing, evicts any unpopped
     idle item, appends an optional `final-item`, and claims `draining?` if
     idle. Returns true when caller must submit a drain.")
  (-abort! [this cause error item]
    "Locked step for external `abort!`. Marks :closed, clears pending items,
     records first failure, and claims `draining?` if idle. Returns true when
     caller must submit a drain to settle `closed-fut`."))

;; Mailbox `state` lifecycle:
;;   :open    — accepts offer!, offer-if-idle!, close!, and abort!.
;;   :closing — entered via close!; rejects new offers while draining
;;              remaining queued items (including any final item). Still accepts
;;              abort!. Transitions to :closed once empty.
;;   :closed  — terminal state (reached when :closing finishes draining, or
;;              immediately on abort!, overflow, write error, or executor
;;              rejection). `closed-fut` completes once no active write holds
;;              `draining?`.
;;
;;   :open ──(close!)────────────────────────► :closing ──(drained)──► :closed
;;     │                                          │
;;     └──(abort! / overflow / write error)───────┴──(abort! / error)─► :closed
(deftype Mailbox [^ReentrantLock lock
                  ^ArrayDeque queue
                  ^CompletableFuture closed-fut
                  write-fn
                  write-async-fn
                  on-overflow
                  ^Executor executor
                  ^long buffer-size
                  ^long max-batch
                  rethrow-sync-errors?
                  ^:volatile-mutable state
                  ^:unsynchronized-mutable draining?
                  ^:unsynchronized-mutable failure]

  ILookup
  (valAt [this k] (.valAt this k nil))
  (valAt [_ k not-found]
    (case k
      :closed-fut closed-fut
      not-found))

  IMailbox
  (-open? [_]
    (= :open state))

  (-draining? [_]
    (with-lock lock draining?))

  (-offer-locked! [_ item]
    (with-lock lock
      (if (not= :open state)
        :closed
        (do (evict-idle! queue)
            (if (>= (.size queue) buffer-size)
              (do (set! state :closed)
                  (.clear queue)
                  (set! failure {:cause :overflow :error nil :item nil})
                  :overflow)
              (do (.addLast queue item)
                  (if-not draining?
                    (do (set! draining? true) :drain)
                    :ok)))))))

  (-abort-drain-locked! [_ cause error item]
    (with-lock lock
      (when (and (nil? failure) (or (not= cause :executor-rejected) (not= state :closed)))
        (set! failure {:cause cause :error error :item item}))
      (set! draining? false)
      (set! state :closed)
      (.clear queue)
      failure))

  (-next-step! [_ yield?]
    (with-lock lock
      (let [s state]
        (cond
          (= :closed s)
          (do (set! draining? false)
              [:closed failure])

          (and yield? (not (.isEmpty queue)))
          [:yield]

          (not (.isEmpty queue))
          [:write (.pollFirst queue)]

          :else
          (do (set! draining? false)
              (if (= :closing s)
                (do (set! state :closed)
                    [:closed failure])
                [:idle]))))))

  (-submit-drain! [this]
    (if executor
      (try
        (.execute ^Executor executor ^Runnable #(-drain! this))
        (catch Throwable t
          (let [{:keys [cause error] :as failure} (-abort-drain-locked! this :executor-rejected t nil)]
            (when (and (= cause :executor-rejected) (identical? error t))
              (log/error t "Mailbox executor rejected write task"))
            (.complete closed-fut failure))))
      (-drain! this)))

  (-invoke-async-write! [this item]
    ;; Arbitrates synchronous vs. asynchronous completion of `write-async-fn`:
    ;;   :pending -> :ok | [:err e] | :async | :done
    ;;   :async   -> :done
    ;; Returning :async exits `-drain!` while keeping `draining? = true`,
    ;; transferring ownership of the drain claim to `succeed`/`fail`:
    ;;   - `succeed` resumes draining via `-submit-drain!`
    ;;   - `fail` aborts and releases `draining?` via `-abort-drain-locked!`
    (let [completion (atom :pending)
          succeed (fn []
                    (when (= :async (first (swap-vals! completion #(case % :pending :ok :async :done %))))
                      (-submit-drain! this)))
          fail (fn [err]
                 (let [err (or err (ex-info "Mailbox async write failed" {:item item}))]
                   (when (= :async (first (swap-vals! completion #(case % :pending [:err err] :async :done %))))
                     (.complete closed-fut (-abort-drain-locked! this :write-error err item)))))
          sync-throw (try
                       (write-async-fn item succeed fail)
                       nil
                       (catch Throwable t t))]
      (if sync-throw
        (let [[prev] (reset-vals! completion :done)]
          (if (vector? prev) prev [:err sync-throw]))
        (let [[prev] (swap-vals! completion #(if (= :pending %) :async :done))]
          (if (= :pending prev) :async prev)))))

  (-drain! [this]
    (loop [batch 0]
      (let [[action item] (-next-step! this (boolean (and executor (>= batch max-batch))))]
        (case action
          :idle nil

          ;; item is failure
          :closed (.complete closed-fut item)

          :yield (-submit-drain! this)

          :write
          (let [outcome (if write-async-fn
                          (-invoke-async-write! this item)
                          (invoke-sync-write! write-fn item))]
            (cond
              (= :ok outcome) (recur (inc batch))

              ;; Suspended: `draining?` stays true until `succeed` calls
              ;; `-submit-drain!` or `fail` aborts and releases it.
              (= :async outcome) nil

              :else
              (let [[_ err] outcome]
                (.complete closed-fut (-abort-drain-locked! this :write-error err item))
                (when (and (nil? executor) rethrow-sync-errors?)
                  (throw err)))))))))

  (-offer! [this item]
    (let [action (-offer-locked! this item)]
      (case action
        :drain (do (-submit-drain! this) :ok)
        :overflow (do (when on-overflow (on-overflow))
                      :overflow)
        action)))

  (-offer-if-idle! [_]
    (with-lock lock
      (cond
        (not= :open state) :closed
        (and (.isEmpty queue) (not draining?))
        (do (.addLast queue idle-item)
            (set! draining? true)
            :drain)
        :else :open)))

  (-close! [_ final-val]
    (with-lock lock
      (when (= :open state)
        (evict-idle! queue)
        (when (some? final-val)
          (.addLast queue final-val))
        (set! state :closing)
        (when-not draining?
          (set! draining? true)
          true))))

  (-abort! [_ cause error item]
    (with-lock lock
      (when-not (= :closed state)
        (set! state :closed)
        (.clear queue)
        (when (and (or cause error) (nil? failure))
          (set! failure {:cause cause :error error :item item}))
        (when-not draining?
          (set! draining? true)
          true)))))

(defn create
  "Creates a bounded single-flight FIFO mailbox starting in :open state.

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
                           `draining?` stays held so `:closed-fut` waits until
                           `succeed` or `fail` is eventually invoked (including
                           after `close!`/`abort!`). Mutually exclusive with
                           :write-fn.
   - :on-overflow          (optional) (fn []) invoked off-lock immediately when
                           the mailbox overflows (even while an active write is
                           still in flight and :closed-fut is deferred).
   - :executor             (optional) Executor for async draining; nil drains synchronously
   - :buffer-size          positive integer max queued items (default 256)
   - :max-batch            positive integer items drained per async turn before yielding (default 16)
   - :rethrow-sync-errors? boolean (default false); rethrow write errors to sync callers"
  [{:keys [write-fn write-async-fn on-overflow executor
           buffer-size max-batch rethrow-sync-errors?]
    :or {buffer-size default-buffer-size
         max-batch default-max-batch
         rethrow-sync-errors? false}}]
  (when (and write-fn write-async-fn)
    (throw (ex-info "Mailbox accepts either :write-fn or :write-async-fn, not both" {})))
  (when-not (or write-fn write-async-fn)
    (throw (ex-info "Mailbox requires :write-fn or :write-async-fn" {})))
  (when-not (and (integer? buffer-size) (pos? (long buffer-size)))
    (throw (ex-info ":buffer-size must be a positive integer" {:buffer-size buffer-size})))
  (when-not (and (integer? max-batch) (pos? (long max-batch)))
    (throw (ex-info ":max-batch must be a positive integer" {:max-batch max-batch})))
  (let [cap (long buffer-size)]
    (->Mailbox (ReentrantLock.)
               (ArrayDeque. (int (min 16 cap)))
               (CompletableFuture.)
               write-fn
               write-async-fn
               on-overflow
               executor
               cap
               (long max-batch)
               (boolean rethrow-sync-errors?)
               :open
               false
               nil)))

(defn open?
  "Returns true when the mailbox is in :open state."
  [mb]
  (-open? mb))

(defn draining?
  "Returns true if a drain is scheduled, active, or paused for async completion."
  [mb]
  (-draining? mb))

(defn offer!
  "Enqueues non-nil `item` in FIFO order. Evicts any unpopped idle item from
   `offer-if-idle!`. Returns :ok, :closed, or :overflow."
  [mb item]
  (Objects/requireNonNull item "Mailbox item must be non-nil")
  (-offer! mb item))

(defn offer-if-idle!
  "Enqueues `idle-item` (for keep-alive ticks) only when the mailbox is :open,
   empty, and idle. Superseded automatically if a real `offer!` or `close!`
   arrives before it is popped. Returns true when :open, false when
   closing/closed."
  [mb]
  (let [result (-offer-if-idle! mb)]
    (when (= :drain result)
      (-submit-drain! mb))
    (not= :closed result)))

(defn close!
  "Gracefully closes the mailbox: drains remaining queued items (evicting any
   unpopped idle item), then writes an optional non-nil `final-item` (which
   does not count toward the buffer size). Returns the mailbox's closed
   CompletableFuture."
  ([mb] (close! mb nil))
  ([mb final-item]
   (when (-close! mb final-item)
     (-submit-drain! mb))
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
   (when (-abort! mb cause error item)
     (-submit-drain! mb))
   (:closed-fut mb)))
