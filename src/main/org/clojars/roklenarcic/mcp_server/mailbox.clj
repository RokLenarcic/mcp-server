(ns org.clojars.roklenarcic.mcp-server.mailbox
  "Conflating single-flight delivery mailbox backed by a bounded LinkedHashMap.

   Provides:
   - O(1) FIFO queueing with optional conflation by key (semantic keys merge
     in place without growing the queue; nil keys use unique identity tokens).
   - Single-flight draining: at most one drain loop/task runs per mailbox at a
     time, so bursts to a stalled recipient never claim additional threads.
   - `:closed-fut` completion waits for the active write, including a final item.
   - Sync mode (executor = nil): drains inline in O(1) stack space.
   - Async mode (executor = Executor): drains up to max-batch items per turn
     and re-submits when more remain so busy recipients share fixed pools fairly.
   - Idle-only offers (`offer-if-idle!`) for coalesced keep-alive ticks.
   - Graceful close (:drop-pending? false drains queued items before :final-item;
     :drop-pending? true clears queued items immediately) and out-of-band abort."
  (:require [clojure.tools.logging :as log])
  (:import (java.util LinkedHashMap Map$Entry)
           (java.util.concurrent CompletableFuture Executor)
           (java.util.concurrent.locks ReentrantLock)))

(def ^:const default-buffer-size 64)
(def ^:const default-max-batch 16)
(def ^:private final-item-key (Object.))

(defmacro ^:private with-lock
  "Evaluates `body` while holding the mailbox's ReentrantLock. Keep critical
   sections strictly in-memory; never invoke user callbacks or blocking I/O
   inside `body`."
  [mb & body]
  `(let [^java.util.concurrent.locks.ReentrantLock lock# (:lock ~mb)]
     (.lock lock#)
     (try ~@body
          (finally (.unlock lock#)))))

(defn- abort-locked!
  "Closes the mailbox, clears the queue, and records the first failure while
   holding the mailbox lock."
  [mb cause error item]
  (vreset! (:state mb) :closed)
  (.clear ^LinkedHashMap (:queue mb))
  (when (and (or cause error) (nil? @(:failure mb)))
    (vreset! (:failure mb) {:cause cause :error error :item item})))

(defn- abort-from-drain!
  "Releases :draining?, closes the mailbox, records the first failure under
   one lock acquisition, and completes :closed-fut outside the lock."
  [mb cause error item]
  (let [failure (with-lock mb
                  (vreset! (:draining? mb) false)
                  (abort-locked! mb cause error item)
                  @(:failure mb))]
    (.complete ^CompletableFuture (:closed-fut mb) failure)))

(declare submit-drain!)

(defn- release-drain-locked!
  "Releases the drain claim under the mailbox lock and returns the idle or
   closed step. A closing mailbox reaches this step once its queue is empty."
  [mb state]
  (vreset! (:draining? mb) false)
  (when (= :closing state)
    (vreset! (:state mb) :closed))
  (case state
    (:closing :closed) [:closed @(:failure mb)]
    [:idle]))

(defn- next-drain-step!
  "Selects the next `[action item]` under the mailbox lock when the drain can
   still write or finish in this turn."
  [mb]
  (with-lock mb
    (let [{:keys [state ^LinkedHashMap queue]} mb
          s @state]
      (if (and (or (= :open s) (= :closing s)) (not (.isEmpty queue)))
        (let [it (.iterator (.entrySet queue))
              ^Map$Entry entry (.next it)
              item (.getValue entry)]
          (.remove it)
          [:write item])

        (release-drain-locked! mb s)))))

(defn- next-drain-step-after-batch!
  "Under the mailbox lock, keeps the drain claim and yields if there is
   runnable work left; otherwise releases the claim."
  [mb]
  (with-lock mb
    (let [{:keys [state ^LinkedHashMap queue]} mb
          s @state]
      (if (and (or (= :open s) (= :closing s)) (not (.isEmpty queue)))
        [:yield]
        (release-drain-locked! mb s)))))

(defn- drain!
  "Single-flight drain loop for `mb`. Caller must have already claimed
   :draining? (false -> true) under the mailbox lock.

   Each iteration locks briefly to decide the next action:
    - :closed - aborted or drained during graceful close; clears :draining?
                and completes :closed-fut.
   - :yield  - async batch limit (:max-batch) reached with more work pending;
               keeps :draining? true and re-submits to `active-exec` for
               fairness across mailboxes sharing a fixed pool.
   - :write  - pops the head entry from the LinkedHashMap BEFORE unlocking so
               concurrent updates to the same conflation key arriving mid-write
                re-enqueue instead of being lost. The optional final item runs
                through this same step.
   - :idle   - nothing left to do (or held in :opening); releases :draining?
               and exits.

   Runs in O(1) stack space via `recur`. In sync mode (`active-exec` nil) with
   :rethrow-sync-errors? true, write errors are rethrown after aborting."
  [mb ^Executor active-exec]
  (let [^CompletableFuture closed-fut (:closed-fut mb)
        max-batch (long (:max-batch mb))
        write-fn (:write-fn mb)]
    (loop [batch 0]
      (let [[action item] (if (and active-exec (>= batch max-batch))
                            (next-drain-step-after-batch! mb)
                            (next-drain-step! mb))]
        (case action
          :idle nil

          :closed (.complete closed-fut item)

          :yield (submit-drain! mb active-exec)

          :write
          (let [err (try
                      (write-fn item)
                      nil
                      (catch Throwable t t))]
            (if err
              (do (abort-from-drain! mb :write-error err item)
                  (when (and (nil? active-exec) (:rethrow-sync-errors? mb))
                    (throw err)))
              (recur (inc batch)))))))))

(defn- submit-drain!
  "Dispatches `drain!` on `exec` when non-nil, or runs it inline synchronously
   when `exec` is nil. If `exec` rejects the task, releases :draining? and
   aborts the mailbox so it cannot wedge."
  [mb ^Executor exec]
  (if exec
    (try
      (.execute exec ^Runnable #(drain! mb exec))
      (catch Throwable t
        (log/error t "Mailbox executor rejected write task")
        (abort-from-drain! mb :executor-rejected t nil)))
    (drain! mb nil)))

(defn create
  "Creates a conflating single-flight mailbox starting in :open state.

   Attach close and failure cleanup to `(:closed-fut mb)` — a `CompletableFuture`
   completed once all active writes have finished,
   with `nil` on clean close or `{:cause :error :item}` on failure (:overflow,
   :write-error, or :executor-rejected).

   Options:
   - :write-fn             (required) (fn [item]) writes one dequeued item
   - :executor             (optional) Executor for async draining; nil drains synchronously
   - :buffer-size          positive integer max queued items (default 64)
   - :max-batch            positive integer items drained per async turn before yielding (default 16)
   - :rethrow-sync-errors? boolean (default false); rethrow write errors to sync callers"
  [{:keys [write-fn executor
           buffer-size max-batch rethrow-sync-errors?]
    :or {buffer-size default-buffer-size
         max-batch default-max-batch
         rethrow-sync-errors? false}}]
  {:lock (ReentrantLock.)
   :queue (LinkedHashMap.)
   :state (volatile! :open)
   :draining? (volatile! false)
   :failure (volatile! nil)
   :closed-fut (CompletableFuture.)
   :write-fn write-fn
   :executor executor
   :buffer-size (long buffer-size)
   :max-batch (long max-batch)
   :rethrow-sync-errors? (boolean rethrow-sync-errors?)})

(defn open?
  "Returns true when the mailbox is in :opening or :open state."
  [mb]
  (with-lock mb
    (let [s @(:state mb)]
      (or (= :open s) (= :opening s)))))

(defn hold!
  "Moves an :open mailbox to :opening so pre-enqueued items (such as
   subscription acknowledgements) stay ordered ahead of concurrent offers until
   `start!` or `close!` is called. Returns true if held."
  [mb]
  (with-lock mb
    (when (= :open @(:state mb))
      (vreset! (:state mb) :opening)
      true)))

(defn start!
  "Transitions an :opening mailbox to :open and starts draining any queued items."
  ([mb] (start! mb (:executor mb)))
  ([mb exec]
   (let [run? (with-lock mb
                (when (= :opening @(:state mb))
                  (vreset! (:state mb) :open)
                  (when (and (not @(:draining? mb))
                             (not (.isEmpty ^LinkedHashMap (:queue mb))))
                    (vreset! (:draining? mb) true)
                    true)))]
     (when run?
       (submit-drain! mb exec))
     nil)))

(defn offer!
  "Enqueues `item` under `key` (nil uses a fresh unique key for strict FIFO;
   non-nil conflates in place without growing the queue). Evicts any unpopped
   idle item from `offer-if-idle!`. Returns :ok, :closed, or :overflow."
  ([mb key item] (offer! mb key item (:executor mb)))
  ([mb key item exec]
   (let [action (with-lock mb
                  (let [s @(:state mb)
                        ^LinkedHashMap queue (:queue mb)
                        draining? (:draining? mb)]
                    (if (or (= :closing s) (= :closed s))
                      :closed
                      (let [k (if (some? key) key (Object.))]
                        (.remove queue ::idle)
                        (if (and (not (.containsKey queue k))
                                 (>= (.size queue) ^long (:buffer-size mb)))
                          (do (abort-locked! mb :overflow nil nil)
                              (if-not @draining?
                                (do (vreset! draining? true) :overflow-drain)
                                :overflow))
                          (do (.put queue k item)
                              (if (and (= :open s) (not @draining?))
                                (do (vreset! draining? true) :drain)
                                :ok)))))))]
     (case action
       :overflow-drain (do (submit-drain! mb exec) :overflow)
       :drain (do (submit-drain! mb exec) :ok)
       action))))

(defn offer-if-idle!
  "Enqueues `item` (e.g. a keep-alive tick) only when the mailbox is :open,
   empty, and idle. Superseded automatically if a real `offer!` or `close!`
   arrives before it is popped. Returns true when :open/:opening, false when
   closing/closed."
  [mb item]
  (let [result (with-lock mb
                 (let [s @(:state mb)
                       ^LinkedHashMap queue (:queue mb)]
                   (cond
                     (= :opening s) :open
                     (not= :open s) :closed
                     (and (.isEmpty queue)
                          (not @(:draining? mb)))
                     (do (.put queue ::idle item)
                         (vreset! (:draining? mb) true)
                         :drain)
                     :else :open)))]
    (when (= :drain result)
      (submit-drain! mb (:executor mb)))
    (not= :closed result)))

(defn clear-pending!
  "Drops queued items, preserving any final item set by `close!`."
  [mb]
  (with-lock mb
    (let [^LinkedHashMap queue (:queue mb)
          final-item (.get queue final-item-key)]
      (.clear queue)
      (when (some? final-item)
        (.put queue final-item-key final-item))))
  nil)

(defn close!
  "Gracefully closes the mailbox. When :drop-pending? is true, discards queued
   items; otherwise drains them (evicting any unpopped idle item). A non-nil
   :final-item is then written through write-fn and does not count toward the
   buffer size. Returns the mailbox's closed CompletableFuture."
  ([mb] (close! mb nil))
  ([mb {:keys [drop-pending? final-item executor]}]
   (let [exec (or executor (:executor mb))
         drain? (with-lock mb
                  (let [s @(:state mb)
                        ^LinkedHashMap queue (:queue mb)]
                    (when (or (= :open s) (= :opening s))
                      (if drop-pending?
                        (.clear queue)
                        (.remove queue ::idle))
                      (when (some? final-item)
                        (.put queue final-item-key final-item))
                      (vreset! (:state mb) :closing)
                      (when-not @(:draining? mb)
                        (vreset! (:draining? mb) true)
                        true))))]
     (when drain?
       (submit-drain! mb exec))
     (:closed-fut mb))))

(defn abort!
  "Immediately closes the mailbox and drops pending items. When `cause` or
   `error` is non-nil, records the first failure so :closed-fut completes with
   `{:cause cause :error error :item item}` (otherwise nil). Completes
   :closed-fut via the mailbox's executor (or inline when sync) once no write
   is active."
  ([mb cause] (abort! mb cause nil nil))
  ([mb cause error] (abort! mb cause error nil))
  ([mb cause error item]
   (let [drain? (with-lock mb
                  (when-not (= :closed @(:state mb))
                    (abort-locked! mb cause error item)
                    (when-not @(:draining? mb)
                      (vreset! (:draining? mb) true)
                      true)))]
     (when drain?
       (submit-drain! mb (:executor mb)))
     (:closed-fut mb))))
