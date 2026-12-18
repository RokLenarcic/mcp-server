(ns org.clojars.roklenarcic.mcp-server.legacy.server.sse
  "Server-Sent Events streaming primitives for legacy MCP Streamable HTTP.

   State split:
   - `StreamableSession` holds ephemeral transport state (see record fields).
   - The session atom keeps protocol state plus `::mcp/q` (bounded outbound queue),
     `::mcp/id`, `::mcp/session-creation-time`, and `::mcp/sse-retention-ms`.

   Connection model & routing (`send-to-client-fn`):
   - At most one GET-SSE stream per session (`set-os!` replaces and closes the
     previous one); `Last-Event-ID` replays from `replay-buffer` on reconnect.
   - In-flight SSE POSTs register in `post-streams`. Each exchange gets a
     sender that prefers its POST (ephemeral: no replay append, no queue drain).
   - Events share one monotonic `sse-next-event-id` (`id: <n>\\ndata: <json>`)
     and route in order:
     1. The exchange's originating POST, if still registered
     2. Active GET-SSE stream (drains `::mcp/q`, appends to `replay-buffer`)
     3. Other open POST streams (ephemeral fallback)
     4. `::mcp/q` (drained on next GET attach)

   Failure, eviction, and locking:
   - On GET write failure, attempted events go to `replay-buffer` only
     (at-most-once unless replayed via `Last-Event-ID`) and unattempted events
     return to the head of `::mcp/q` (at-least-once).
   - Failed POST writes detach, close, cancel their request, and fall through.
   - Bounded eviction: tail enqueue and replay drop oldest (head); head re-queue
     drops newest (tail).
   - `send-mutex` serializes event IDs, routing, GET attach/replay/drain, and
     POST registration/final write; `closed?` monitors stream attachment/teardown."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util ArrayList)
           (java.util.concurrent LinkedBlockingDeque TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

(defrecord StreamableSession
           [session            ;; atom — core protocol state + id, creation-time, sse-retention-ms, q, send-to-client
            send-mutex         ;; Object — serialises all SSE writes
            sse-next-event-id  ;; AtomicLong — monotonic event id counter
            replay-buffer      ;; LinkedBlockingDeque — replay buffer for Last-Event-ID reconnects
            os                 ;; atom<OutputStream|nil> — the active GET-SSE stream
            post-streams       ;; atom — maps in-flight POST streams to close callbacks
            last-access-ns     ;; AtomicLong — shared with the in-memory session store
            closed?            ;; boolean atom — monitor for stream attachment and teardown
            cancel-tracker])   ;; ConcurrentHashMap — in-flight request cancellation tracker

(defn mono-ns ^long []
  (System/nanoTime))

(defn touch-session!
  "Record activity without overwriting a concurrent, later access."
  [^StreamableSession ss]
  (let [^AtomicLong last-access (:last-access-ns ss)]
    (loop []
      (let [previous (.get last-access)]
        (when-not (.compareAndSet last-access previous (mono-ns))
          (recur))))))

(defn cleanup-buffer
  "Drops events older than `expire-ms` from the head of the buffer.

  The buffer is a FIFO of `[event-id timestamp-ns message]` tuples; this
  prevents memory growth when a client never reconnects."
  [^LinkedBlockingDeque buf expire-ms]
  (let [iter (.iterator buf)
        now-ns (mono-ns)
        expire-ns (.toNanos TimeUnit/MILLISECONDS expire-ms)]
    (loop []
      (when (and (.hasNext iter)
                 (> (unchecked-subtract now-ns (long (second (.next iter)))) expire-ns))
        (.remove iter)
        (recur)))))

(defn- offer-last-drop-oldest
  "Offers `item` at the tail. If the buffer is at capacity, removes the head
  (oldest) to make room first."
  [^LinkedBlockingDeque q item]
  (when-not (.offerLast q item)
    (.pollFirst q)
    (.offerLast q item)))

(defn- offer-first-drop-newest
  "Offers `item` at the head. If the buffer is at capacity, removes the tail
  (newest) to make room first."
  [^LinkedBlockingDeque q item]
  (when-not (.offerFirst q item)
    (.pollLast q)
    (.offerFirst q item)))

(defn- close-stream-quietly!
  [^OutputStream os msg]
  (when os
    (try (.close os)
         (catch Throwable e
           (log/debug e msg)))))

(defn- handle-write-error! [^Throwable e msg]
  (when-not (or (instance? IOException e) (instance? IllegalStateException e))
    (throw e))
  (log/debug e msg))

(defn closed? [^StreamableSession ss]
  @(:closed? ss))

(defn detach-session-streams!
  "Marks the session closed and detaches all streams. Returns a function to
   close them outside the attachment lock, or nil if already closed."
  [^StreamableSession ss]
  (locking (:closed? ss)
    (when (compare-and-set! (:closed? ss) false true)
      (let [[get-os] (reset-vals! (:os ss) nil)
            [post-streams] (reset-vals! (:post-streams ss) {})]
        (fn []
          (close-stream-quietly! get-os "Error closing session GET-SSE stream")
          (run! (fn [close!] (close! nil)) (vals post-streams)))))))

(defn set-os!
  "Registers `new-os` as the active GET-SSE stream on the StreamableSession,
   closing the previous stream if one was attached and it differs from `new-os`.

   Must be called under `send-mutex` so producers see a consistent stream state.
   Returns true on success; if the session is closed, the caller retains `new-os`."
  [^StreamableSession ss new-os]
  (when-let [[old] (locking (:closed? ss)
                     (when-not (closed? ss)
                       (reset-vals! (:os ss) new-os)))]
    (when (and old (not (identical? old new-os)))
      (close-stream-quietly! old "Error closing old GET-SSE stream"))
    true))

(defn close-os
  "Detaches `os` from the StreamableSession's GET stream slot if it is
   still the registered stream. Returns true if detached; does not close it."
  [^StreamableSession ss os]
  (compare-and-set! (:os ss) os nil))

(defn- detach-and-close-os!
  "Detaches `os` from the StreamableSession's GET stream slot and closes it
   quietly so async Ring adapters complete their underlying `AsyncContext`."
  [^StreamableSession ss ^OutputStream os]
  (when (or (close-os ss os) (not (closed? ss)))
    (close-stream-quietly! os "Error closing failed GET-SSE stream")))

(defn register-post-stream
  "Registers `os` and its close callback before dispatch. The callback
   receives a cancellation reason after a failed write, or nil on session
   teardown (which already cancels all requests). If registration fails
   because the session is closed, the caller closes `os`."
  ([ss os]
   (register-post-stream ss os (fn [_] (close-stream-quietly! os "Error closing POST-SSE stream"))))
  ([^StreamableSession ss os close!]
   (when-not (closed? ss)
     (locking (:send-mutex ss)
       (locking (:closed? ss)
         (when-not (closed? ss)
           (swap! (:post-streams ss) assoc os close!)
           true))))))

(defn deregister-post-stream
  "Removes `os` from the open POST streams and returns its close callback."
  [^StreamableSession ss os]
  (when-not (closed? ss)
    (locking (:send-mutex ss)
      (let [streams @(:post-streams ss)]
        ;; Publish the new idle baseline before a sweep can observe an empty map.
        (when (and (= 1 (count streams)) (contains? streams os))
          (touch-session! ss)))
      (let [[streams] (swap-vals! (:post-streams ss) dissoc os)]
        (get streams os)))))

(def ^:private ^"[B" sse-id-prefix-bytes (.getBytes "id: " StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-data-sep-bytes (.getBytes "\ndata: " StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-frame-suffix-bytes (.getBytes "\n\n" StandardCharsets/UTF_8))

(defn- write-event
  "Writes a single SSE frame to `os` as UTF-8 bytes in a single
  `OutputStream.write(byte[])` call.

  Writing bytes directly (rather than through a buffered Writer) means
  every event hits the OutputStream on its own write call, so a mid-batch
  IOException surfaces immediately and the partition between attempted
  and not-yet-attempted events in `write-responses` is exact."
  [^OutputStream os [event-id _ msg]]
  (let [^String id-str (str event-id)
        ^String msg-str (json-common/single-line-json (str msg))
        ^bytes id-bytes (.getBytes id-str StandardCharsets/UTF_8)
        ^bytes msg-bytes (.getBytes msg-str StandardCharsets/UTF_8)
        prefix-len (alength sse-id-prefix-bytes)
        id-len (alength id-bytes)
        sep-len (alength sse-data-sep-bytes)
        msg-len (alength msg-bytes)
        suffix-len (alength sse-frame-suffix-bytes)
        o2 (+ prefix-len id-len)
        o3 (+ o2 sep-len)
        o4 (+ o3 msg-len)
        ^bytes frame (byte-array (+ o4 suffix-len))]
    (System/arraycopy sse-id-prefix-bytes 0 frame 0 prefix-len)
    (System/arraycopy id-bytes 0 frame prefix-len id-len)
    (System/arraycopy sse-data-sep-bytes 0 frame o2 sep-len)
    (System/arraycopy msg-bytes 0 frame o3 msg-len)
    (System/arraycopy sse-frame-suffix-bytes 0 frame o4 suffix-len)
    (.write os frame)))

(defn- recover-failed-batch!
  [^StreamableSession ss ^LinkedBlockingDeque q ^ArrayList batch ^long n]
  (let [^LinkedBlockingDeque replay (:replay-buffer ss)
        ambiguous (.subList batch 0 n)
        unsent (.subList batch n (.size batch))]
    ;; Attempted events go to the replay buffer only. We don't
    ;; know whether the transport delivered them; reconnect via
    ;; Last-Event-ID is the recovery path.
    (run! #(offer-last-drop-oldest replay %) ambiguous)
    ;; Not-yet-attempted events go back to the head of the queue
    ;; in original order so the next attached stream delivers
    ;; them first.
    (run! #(offer-first-drop-newest q %) (reverse unsent))))

(defn write-responses
  "Drains `q`, appends `record` (a `[event-id timestamp-ns message]` tuple, or nil)
   when supplied, and writes the batch to `os`. Appends to `replay-buffer` on
   success; on write failure detaches/closes `os` and partitions attempted vs.
   unattempted events per namespace failure semantics."
  [^StreamableSession ss ^OutputStream os ^LinkedBlockingDeque q record]
  (let [batch (ArrayList.)
        ^LinkedBlockingDeque replay (:replay-buffer ss)
        attempted (volatile! 0)]
    (.drainTo q batch)
    (when record
      (.add batch record))
    (log/debug "SSE write - batch size:" (.size batch))
    (locking os
      (try
        (run! (fn [evt]
                (vswap! attempted inc)
                (write-event os evt))
              batch)
        (.flush os)
        ;; Success: append to the replay buffer so the events can be
        ;; resent on a reconnect that supplies Last-Event-ID.
        (run! #(offer-last-drop-oldest replay %) batch)
        (catch Exception e
          (handle-write-error! e "SSE stream write or flush failed; closing")
          (detach-and-close-os! ss os)
          (recover-failed-batch! ss q batch @attempted))))
    nil))

(defn- write-replay-batch!
  [^StreamableSession ss ^OutputStream os events]
  (log/debug "SSE replay - replaying events:" (count events))
  (locking os
    (try
      (run! #(write-event os %) events)
      (.flush os)
      (catch Exception e
        (handle-write-error! e "SSE replay write or flush failed; closing")
        (detach-and-close-os! ss os)))))

(defn replay-events
  "Writes events from the session's replay buffer with event-id strictly
  greater than `last-event-id` to `os`, in event-id order.

  On IOException (or IllegalStateException on a closed async context) the stream
  is detached and closed. The replay buffer is left intact so subsequent
  reconnects can attempt the same replay."
  [^StreamableSession ss ^OutputStream os last-event-id]
  (when last-event-id
    (let [^LinkedBlockingDeque replay (:replay-buffer ss)
          events (filter (fn [[eid _ _]] (> eid last-event-id))
                         (iterator-seq (.iterator replay)))]
      (when (seq events)
        (write-replay-batch! ss os events))))
  nil)

(defn- write-to-post-stream
  "Writes one event without touching the queue or replay buffer. On failure,
   detaches the stream and records its close callback for after routing."
  [^StreamableSession ss ^OutputStream os record failed-streams]
  (try
    (write-event os record)
    (.flush os)
    true
    (catch Exception e
      (handle-write-error! e "POST-SSE write or flush failed; closing")
      (when-let [close! (deregister-post-stream ss os)]
        (vswap! failed-streams conj close!))
      false)))

(defn write-post-response-and-deregister
  "Atomically writes the serialized JSON-RPC response `msg` (when non-nil) to
   POST stream `os` and removes `os` from `post-streams` under `send-mutex` so
   no fallback event can interleave before EOF. Write errors are logged and
   swallowed."
  [^StreamableSession ss ^OutputStream os msg]
  (when-not (closed? ss)
    (locking (:send-mutex ss)
      (when (and msg (contains? @(:post-streams ss) os) (not (closed? ss)))
        (let [record [(.incrementAndGet ^AtomicLong (:sse-next-event-id ss))
                      (mono-ns)
                      msg]]
          (try
            (write-event os record)
            (.flush os)
            (catch Exception e
              (handle-write-error! e "POST-SSE response write or flush failed")))))
      (deregister-post-stream ss os))))

(defn- cleanup-session-buffers!
  [^StreamableSession ss ^LinkedBlockingDeque q retention-ms]
  (when retention-ms
    (cleanup-buffer q retention-ms)
    (cleanup-buffer (:replay-buffer ss) retention-ms)))

(defn- route-event-locked!
  [^StreamableSession ss ^LinkedBlockingDeque q preferred-post msg failed-streams]
  (let [record [(.incrementAndGet ^AtomicLong (:sse-next-event-id ss))
                (mono-ns)
                msg]]
    (when-not (and (contains? @(:post-streams ss) preferred-post)
                   (write-to-post-stream ss preferred-post record failed-streams))
      (when-not (closed? ss)
        (if-let [os @(:os ss)]
          (write-responses ss os q record)
          (when-not (or (some #(when-not (closed? ss)
                                 (write-to-post-stream ss % record failed-streams))
                              (keys @(:post-streams ss)))
                        (closed? ss))
            (offer-last-drop-oldest q record)))))))

(defn send-to-client-fn
  "Returns a sender that tries the preferred POST, GET, other POSTs, then the queue.
   Failed POSTs are detached during routing and closed outside `send-mutex`."
  ([ss] (send-to-client-fn ss nil))
  ([^StreamableSession ss preferred-post]
   (fn [msg]
     (when (and msg (not (closed? ss)))
       (let [{::mcp/keys [^LinkedBlockingDeque q sse-retention-ms]} @(:session ss)
             failed-streams (volatile! [])]
         (cleanup-session-buffers! ss q sse-retention-ms)
         (try
           (locking (:send-mutex ss)
             (when-not (closed? ss)
               (route-event-locked! ss q preferred-post msg failed-streams)))
           (finally
             (run! (fn [close!] (close! "POST-SSE stream write failed")) @failed-streams))))))))

(defn make-streamable-session
  "Wraps an already-populated session atom in a `StreamableSession` record,
  creating the transport-internal infrastructure (mutex, event-id counter,
  replay buffer, stream slots) and wiring the `send-to-client` closure back
  into the atom.

  `session` must already contain the core protocol keys, `::mcp/id`,
  `::mcp/session-creation-time`, `::mcp/q`, and `::mcp/sse-retention-ms`.
  `replay-cap` is the capacity of the replay buffer."
  [session replay-cap]
  (let [ss (->StreamableSession
            session
            (Object.)
            (AtomicLong. 0)
            (if replay-cap (LinkedBlockingDeque. (int replay-cap)) (LinkedBlockingDeque.))
            (atom nil)
            (atom {})
            (AtomicLong.)
            (atom false)
            (cancel/make-tracker))]
    (swap! session assoc ::mcp/send-to-client (send-to-client-fn ss))
    ss))

(defn- flush-initial-get-stream!
  [^StreamableSession ss ^OutputStream os]
  (try
    (if (closed? ss)
      (do (close-stream-quietly! os "Error closing late GET-SSE stream")
          false)
      (do
        ;; Flush so the client sees the 200 + headers immediately.
        (.flush os)
        true))
    (catch Throwable t
      (close-stream-quietly! os "Error closing failed GET-SSE stream")
      (handle-write-error! t "Initial GET-SSE flush failed; closing")
      false)))

(defn- attach-get-stream!
  [^StreamableSession ss ^OutputStream os sync? last-event-id]
  (try
    (let [attached?
          (locking (:send-mutex ss)
            (when (set-os! ss os)
              (let [{::mcp/keys [^LinkedBlockingDeque q sse-retention-ms]} @(:session ss)]
                (cleanup-session-buffers! ss q sse-retention-ms)
                (when (and last-event-id (not (closed? ss)))
                  (replay-events ss os last-event-id))
                ;; The replay or teardown may have detached this stream.
                (when (identical? os @(:os ss))
                  (write-responses ss os q nil)))
              (when sync?
                (close-os ss os))
              true))]
      (when-not attached?
        (close-stream-quietly! os "Error closing late GET-SSE stream")))
    (catch Throwable t
      (detach-and-close-os! ss os)
      (throw t))))

(defn get-resp
  "Streamable response body for GET /mcp. Attaches the stream under `send-mutex`,
   replays events after `last-event-id`, and drains `::mcp/q`. Detaches on
   return when `sync?` is true; stays attached in async mode until failure."
  [^StreamableSession ss sync? last-event-id]
  (reify ring/StreamableResponseBody
    (write-body-to-stream [_ _ os]
      (when (flush-initial-get-stream! ss os)
        (attach-get-stream! ss os sync? last-event-id)))))
