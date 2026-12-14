(ns org.clojars.roklenarcic.mcp-server.legacy.server.sse
  "Server-Sent Events streaming primitives for the MCP Streamable HTTP
  transport.

  Each session has at most one active GET-SSE stream, a bounded outbound
  queue (::mcp/q in the session atom) of messages produced while no stream
  was attached, and a bounded replay buffer of events whose write was either
  confirmed successful or attempted-but-unconfirmed. Both groups are eligible
  for replay on reconnect via `Last-Event-ID`.

  Transport state that does not need to survive a session freeze is kept on
  the `StreamableSession` record rather than in the session atom:
  - `send-mutex`        — serialises SSE writes
  - `sse-next-event-id` — monotonic event id counter (AtomicLong)
  - `replay-buffer`     — LinkedBlockingDeque for Last-Event-ID reconnects
   - `os`                — atom holding the active GET-SSE OutputStream (or nil)
   - `post-streams`      — atom mapping open POST-response streams to close callbacks
   - `closed?`          — boolean atom that also guards stream attachment

  The session atom retains the user-visible, persistable state:
  `::mcp/q` (pending outbound messages), `::mcp/id`, `::mcp/session-creation-time`,
  `::mcp/timeout-ms`, and all core protocol keys.

  Connection model — single GET per session, plus request-scoped POST streams:
  - A session holds at most one GET-SSE stream at a time. When a new GET
    /mcp arrives, `get-resp` calls `set-os!` which atomically replaces the
    registered stream and closes the previous one. This is by design, not
    a limitation.
  - We deliberately do not maintain a list of live GET streams and fan out
    to all (clients would receive duplicates) or pick one (clients cannot
    predict which stream receives which message). Multiple concurrent
    streams to the same session have no coherent delivery semantics.
  - Resilience to dropped GET connections is provided by the replay buffer
    and `Last-Event-ID`: when a write fails the stream is detached and the
    client's next GET resumes from where it left off, with attempted-but-
    unconfirmed events already in the replay buffer for the resumption.
  - Each in-flight POST that returns SSE is registered in the `post-streams`
    atom for the duration of its handler dispatch and bound (per thread) to
    the dynamic var `*post-stream*` so that server-initiated messages
    produced inside the handler scope can be routed deterministically back
    to the originating request's response stream. Notifications produced by
    other concurrent POSTs or by code without the binding fall through to
    the GET stream first and only iterate over the registered POST streams
    as a fallback. POST streams skip the replay buffer and never drain the
    outbound queue: they are ephemeral, last only for the duration of the
    originating request, and have no `Last-Event-ID` resumption semantics.

  Routing priority in `send-to-client-fn`:
  1. `*post-stream*` — when bound, the OutputStream of the in-flight POST
     currently dispatching on this thread. Honoring the binding first
     keeps a handler's notifications correlated with the response of the
     same client request, per the Streamable HTTP spec's preference for
     related server messages on the POST stream.
  2. The active GET-SSE stream — written live through `write-responses`,
     populates the replay buffer. Used when no `*post-stream*` is bound
     (the typical case for an unrelated server-initiated message) or when
     the bound stream's write failed.
  3. Other in-flight POST-response streams (excluding `*post-stream*`,
     which we already attempted). Iterated with `some` +
     `write-to-post-stream` so a stream that has just failed
     self-deregisters and the next one is tried. Ephemeral write, no
     replay buffer append, no queue drain.
  4. `::mcp/q` — the bounded outbound queue, drained on the next GET attach.

  Binding propagation: `*post-stream*` is set by the POST transport
  inside `write-body-to-stream`, so any synchronous code reached from the
  handler (including the `change-watcher` notifications fired during
  dispatch) sees the bound value. Asynchronous handlers that return a
  CompletableFuture must explicitly carry the binding into their
  background work via `clojure.core/bound-fn` (or an equivalent capture)
  if they want notifications produced from background threads to keep
  routing to the originating POST stream. Without that capture the
  binding has unwound by the time the future runs and notifications fall
  through to the GET stream / fallback iteration / queue.

  Every server-to-client SSE message is assigned a monotonic event id from
  `sse-next-event-id` (an AtomicLong on the record) and emitted as

      id: <event-id>
      data: <json>

  The same counter is shared by GET-SSE and POST-SSE streams so event ids
  never collide on the wire.

  When a GET /mcp request arrives with a `Last-Event-ID` header, the
  matching events in the replay buffer (event-id strictly greater than the
  last-event-id) are written out before the pending queue is drained, so
  the client can resume after a transport-level disconnect.

  Delivery semantics on write failure:
  - Events that we never attempted to write (never reached the OutputStream
    inside the failing batch) are re-queued at the head of the outbound
    queue for the next attached stream: at-least-once.
  - Events whose write was attempted but the stream failed during or after
    them (so we cannot tell whether the client received them) are appended
    to the replay buffer only: at-most-once, unless the client reconnects
    with `Last-Event-ID` and the events are still buffered.
   - A failed POST-SSE write detaches and closes the stream and cancels its
     request. Delivery falls through to the next stream or the outbound queue.

  Concurrency:
  - Event id assignment and the choice between live-write and queueing are
    performed under `send-mutex` so concurrent producers cannot interleave
    or reorder events.
  - The same mutex is held while a GET attaches its stream and replays /
    drains, so live producers see a consistent stream state.
   - POST stream registration, deregistration, and the POST response write
     are also serialized under `send-mutex` so a server-initiated fallback
     write cannot interleave with the response write that ends (and
     deregisters) the stream.
   - Session teardown marks the session closed and detaches streams under
     the `closed?` monitor, independently of any ongoing SSE write.

  Buffer eviction:
  - Enqueueing a new message at the tail drops the oldest entry (head)
    when the queue is full, favoring recency.
  - Re-queueing not-yet-attempted messages at the head drops the newest
    entry (tail) when the queue is full, preserving older retried items.
  - The replay buffer drops the oldest entry when full so the most recent
    sends remain available for resumption."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util ArrayList)
           (java.util.concurrent LinkedBlockingDeque)
           (java.util.concurrent.atomic AtomicLong)))

(def streaming-headers
  "Ring headers for an SSE response."
  (assoc http-util/sse-headers "X-Accel-Buffering" "no"))

(def ^:dynamic *post-stream*
  "When bound to an OutputStream of an in-flight POST-SSE response, the
  POST transport tells `send-to-client-fn` to route server-initiated
  messages produced inside the handler dispatch back to that specific
  stream first (see the routing priority in the namespace docstring).

  The binding is established by `post-sse-resp` in the HTTP transport
  before the handler is dispatched and is unwound when the handler
  returns. Synchronous handlers therefore inherit the binding for free.
  Asynchronous handlers that return a CompletableFuture must explicitly
  propagate the binding into their background threads via
  `clojure.core/bound-fn` (or equivalent capture) if they want
  notifications produced from those threads to keep routing to the
  originating POST stream rather than falling through to the GET stream
  / fallback iteration / queue."
  nil)

(defrecord StreamableSession
           [session            ;; atom — core protocol state + id, creation-time, timeout-ms, q, send-to-client
            send-mutex         ;; Object — serialises all SSE writes
            sse-next-event-id  ;; AtomicLong — monotonic event id counter
            replay-buffer      ;; LinkedBlockingDeque — replay buffer for Last-Event-ID reconnects
            os                 ;; atom<OutputStream|nil> — the active GET-SSE stream
            post-streams       ;; atom — maps in-flight POST streams to close callbacks
            closed?            ;; boolean atom — monitor for stream attachment and teardown
            cancel-tracker])   ;; ConcurrentHashMap — in-flight request cancellation tracker

(defn cleanup-buffer
  "Drops events older than `expire-ms` from the head of the buffer.

  The buffer is a FIFO of `[event-id timestamp message]` tuples; this
  prevents memory growth when a client never reconnects."
  [^LinkedBlockingDeque buf expire-ms]
  (let [iter (.iterator buf)
        cut-off (- (System/currentTimeMillis) expire-ms)]
    (loop []
      (when (and (.hasNext iter) (< (second (.next iter)) cut-off))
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

(defn- stream-write-error?
  [e]
  (or (instance? IOException e)
      (instance? IllegalStateException e)))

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
        ^String msg-str (if (string? msg) msg (str msg))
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
  "Drains `q`, appends `record` when supplied, and writes the resulting
  batch to the SSE stream in a single try block.

  `record` is a `[event-id timestamp message]` tuple, or nil when the
  caller only wants to drain the queue.

  On success the batch is appended to the session's replay buffer in
  order, so the events become available to a future reconnect that
  presents `Last-Event-ID`.

  On IOException the stream is detached via `close-os` and the batch is
  partitioned into:
  - attempted events (those whose `write-event` call was begun, including
    the one that threw, plus everything earlier in the batch) — appended
    to the replay buffer only. We cannot tell whether the underlying
    transport delivered them, so we treat them as at-most-once and rely on
    a client reconnect with `Last-Event-ID` to recover any lost ones.
  - not-yet-attempted events (those past the failure point) — pushed back
    onto the head of the queue in original order for the next attached
    stream. The in-flight client-request layer is keyed by id and is
    idempotent under duplicates, so at-least-once redelivery is safe.

  When the queue cannot fit a re-queued entry (bounded capacity), the
  newest entry at the tail is dropped to keep room for the older retried
  item."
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
          (when-not (stream-write-error? e)
            (throw e))
          (log/debug e "SSE stream write or flush failed; closing")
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
        (when-not (stream-write-error? e)
          (throw e))
        (log/debug e "SSE replay write or flush failed; closing")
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
      (when-not (stream-write-error? e)
        (throw e))
      (log/debug e "POST-SSE write or flush failed; closing")
      (when-let [close! (deregister-post-stream ss os)]
        (vswap! failed-streams conj close!))
      false)))

(defn- write-final-post-event!
  [^StreamableSession ss ^OutputStream os msg]
  (let [event-id (.incrementAndGet ^AtomicLong (:sse-next-event-id ss))
        record [event-id (System/currentTimeMillis) msg]]
    (try
      (write-event os record)
      (.flush os)
      (catch Exception e
        (when-not (stream-write-error? e)
          (throw e))
        (log/debug e "POST-SSE response write or flush failed")))))

(defn write-post-response-and-deregister
  "Writes the JSON-RPC response for an in-flight POST as a single SSE
  event on `os` and atomically removes `os` from `post-streams`, both
  under `send-mutex`.

  Combining the two steps under a single mutex acquisition prevents a
  concurrent `send-to-client-fn` from routing one more fallback message
  to `os` after we have written the response — clients should observe
  EOF immediately after the response event, not an unrelated event
  spliced in between.

  `msg` is the already-serialized JSON-RPC response string. When `msg`
  is nil (the handler produced no response — e.g. a cancelled request),
  nothing is written but the stream is still deregistered.

  POST events allocate an event id from `sse-next-event-id` (the same
  counter used by GET-SSE writes, so ids never collide on the wire) but
  are NOT appended to the replay buffer: the POST stream is
  request-scoped and cannot be resumed via `Last-Event-ID`.

  On IOException the failure is logged and swallowed — the request is
  already past handler dispatch and there is no useful place to report a
  failed final write to."
  [^StreamableSession ss ^OutputStream os msg]
  (when-not (closed? ss)
    (locking (:send-mutex ss)
      (when (and msg (contains? @(:post-streams ss) os) (not (closed? ss)))
        (write-final-post-event! ss os msg))
      (deregister-post-stream ss os))))

(defn- cleanup-session-buffers!
  [^StreamableSession ss ^LinkedBlockingDeque q timeout-ms]
  (when timeout-ms
    (cleanup-buffer q timeout-ms)
    (cleanup-buffer (:replay-buffer ss) timeout-ms)))

(defn- try-bound-post-stream!
  [^StreamableSession ss record failed-streams]
  (let [bound *post-stream*]
    (and (contains? @(:post-streams ss) bound)
         (write-to-post-stream ss bound record failed-streams))))

(defn- try-fallback-post-streams!
  [^StreamableSession ss record failed-streams]
  (boolean (some #(when-not (closed? ss)
                    (write-to-post-stream ss % record failed-streams))
                 (keys @(:post-streams ss)))))

(defn- route-after-bound-locked!
  [^StreamableSession ss ^LinkedBlockingDeque q record failed-streams]
  (when-not (closed? ss)
    (if-let [os @(:os ss)]
      (write-responses ss os q record)
      (when-not (or (try-fallback-post-streams! ss record failed-streams)
                    (closed? ss))
        (offer-last-drop-oldest q record)))))

(defn- route-event-locked!
  [^StreamableSession ss ^LinkedBlockingDeque q msg failed-streams]
  (let [event-id (.incrementAndGet ^AtomicLong (:sse-next-event-id ss))
        record [event-id (System/currentTimeMillis) msg]]
    (when-not (try-bound-post-stream! ss record failed-streams)
      (route-after-bound-locked! ss q record failed-streams))))

(defn send-to-client-fn
  "Returns a sender that tries the bound POST, GET, other POSTs, then the queue.
   Failed POSTs are detached during routing and closed outside `send-mutex`."
  [^StreamableSession ss]
  (fn [msg]
    (when (and msg (not (closed? ss)))
      (let [{::mcp/keys [^LinkedBlockingDeque q timeout-ms]} @(:session ss)
            failed-streams (volatile! [])]
        (cleanup-session-buffers! ss q timeout-ms)
        (try
          (locking (:send-mutex ss)
            (when-not (closed? ss)
              (route-event-locked! ss q msg failed-streams)))
          (finally
            (run! (fn [close!] (close! "POST-SSE stream write failed")) @failed-streams)))))))

(defn make-streamable-session
  "Wraps an already-populated session atom in a `StreamableSession` record,
  creating the transport-internal infrastructure (mutex, event-id counter,
  replay buffer, stream slots) and wiring the `send-to-client` closure back
  into the atom.

  `session` must already contain the core protocol keys, `::mcp/id`,
  `::mcp/session-creation-time`, `::mcp/q`, and `::mcp/timeout-ms`.
  `replay-cap` is the capacity of the replay buffer."
  [session replay-cap]
  (let [ss (->StreamableSession
            session
            (Object.)
            (AtomicLong. 0)
            (if replay-cap (LinkedBlockingDeque. (int replay-cap)) (LinkedBlockingDeque.))
            (atom nil)
            (atom {})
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
      (if (stream-write-error? t)
        (do (log/debug t "Initial GET-SSE flush failed; closing")
            false)
        (throw t)))))

(defn- drain-attached-get-stream!
  [^StreamableSession ss ^OutputStream os last-event-id]
  (let [{::mcp/keys [^LinkedBlockingDeque q timeout-ms]} @(:session ss)]
    (cleanup-session-buffers! ss q timeout-ms)
    (when (and last-event-id (not (closed? ss)))
      (replay-events ss os last-event-id))
    ;; The replay or teardown may have detached this stream.
    (when (identical? os @(:os ss))
      (write-responses ss os q nil))))

(defn- attach-get-stream-locked!
  [^StreamableSession ss ^OutputStream os sync? last-event-id]
  (when (set-os! ss os)
    (drain-attached-get-stream! ss os last-event-id)
    (when sync?
      (close-os ss os))
    true))

(defn- attach-get-stream!
  [^StreamableSession ss ^OutputStream os sync? last-event-id]
  (try
    (when-not (locking (:send-mutex ss)
                (attach-get-stream-locked! ss os sync? last-event-id))
      (close-stream-quietly! os "Error closing late GET-SSE stream"))
    (catch Throwable t
      (detach-and-close-os! ss os)
      (throw t))))

(defn get-resp
  "Streamable response body for GET /mcp.

  Registers the response output stream as the session's SSE channel via
  `set-os!` (which closes any previously attached GET stream), optionally
  replays events whose event-id is greater than `last-event-id` from the
  replay buffer, and immediately drains any queued messages so the client
  receives them in order.

  `set-os!` is called inside `send-mutex` so concurrent producers see a
  consistent stream state throughout the attach/replay/drain sequence.

  In synchronous Ring mode the stream is detached on return because the
  adapter will close it; in asynchronous mode the stream remains
  registered until a write fails."
  [^StreamableSession ss sync? last-event-id]
  (reify ring/StreamableResponseBody
    (write-body-to-stream [_ _ os]
      (when (flush-initial-get-stream! ss os)
        (attach-get-stream! ss os sync? last-event-id)))))
