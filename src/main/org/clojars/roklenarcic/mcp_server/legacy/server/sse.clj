(ns org.clojars.roklenarcic.mcp-server.legacy.server.sse
  "Server-Sent Events streaming primitives for legacy MCP Streamable HTTP.

   Ring owns each output through the initial flush. Once attached, the session
   writer owns all I/O including closure. Producers change stream eligibility
   under the registry monitor; the writer reads a single immutable snapshot.

   Events prefer their originating POST, then GET, another POST, or the GET
   backlog. Final responses stay on their POST. Only GET events have replay
   IDs. The writer moves each event from backlog to replay before attempting
   it, so a failed write leaves the unattempted suffix in place."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [ring.core.protocols :as ring])
  (:import (java.io OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util ArrayDeque)
           (java.util.concurrent CompletableFuture TimeUnit)
           (java.util.concurrent.atomic AtomicLong)))

;; Identity belongs to the attachment, even when an adapter reuses its output.
(deftype Stream [^OutputStream os tracked ^CompletableFuture closed])

(defrecord StreamableSession
           [session mailbox streams last-access-ns cancel-tracker
            ;; Writer-owned GET state.
            next-id q capacity replay-buffer replay-cap retention-ns])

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

(defn closed? [^StreamableSession ss]
  (not (mailbox/open? (:mailbox ss))))

(defn active-post-stream?
  "True when at least one POST-SSE stream is currently open on `ss`."
  [^StreamableSession ss]
  (boolean (seq (:posts @(:streams ss)))))

(defn- make-stream ^Stream [os tracked sync?]
  (Stream. os tracked (when sync? (CompletableFuture.))))

(defn- stream-completion ^CompletableFuture [ss ^Stream stream]
  ;; Normally the writer closes each stream before completing the mailbox.
  ;; If emergency cleanup was rejected, only the mailbox can wake Ring.
  (CompletableFuture/anyOf (into-array CompletableFuture [(.-closed stream) (:closed-fut (:mailbox ss))])))

(defn- close-stream! [^Stream stream]
  (try
    (http-util/close-stream-quietly! (.-os stream) "Error closing legacy SSE stream")
    (finally (when-let [^CompletableFuture closed (.-closed stream)] (.complete closed nil)))))

(def ^:private empty-registry {:get nil :posts #{} :closing #{}})

(defn- detach!
  "Claim an attachment for immediate writer close or defer it to a queued
   close. Deferred attachments remain owned even if abort discards the queue."
  [{:keys [streams] :as ss} stream defer?]
  (locking streams
    (let [{:keys [posts] :as current} @streams
          next (cond
                 (identical? stream (:get current)) (assoc current :get nil)
                 (posts stream) (do
                                  ;; Refresh the idle baseline before publishing the last detach.
                                  (touch-session! ss)
                                  (update current :posts disj stream)))]
      (when next
        (vreset! streams (cond-> next defer? (update :closing conj stream)))))))

(defn- close-attached! [ss stream]
  (when (detach! ss stream false)
    (close-stream! stream)))

(defn- abort-post! [ss stream]
  (when (detach! ss stream true)
    (mailbox/offer! (:mailbox ss) [:close stream])))

(defn- close-retired! [{:keys [streams]} stream]
  ;; Only the queued close can release this entry. Even if an earlier write
  ;; fails, events ahead of the close must still see a cancelled POST.
  (locking streams (vswap! streams update :closing disj stream))
  (close-stream! stream))

(defn- finish-session! [{:keys [streams] :as ss} on-close {:keys [cause item]}]
  (let [{:keys [get posts closing]} (locking streams
                                      (let [snapshot @streams]
                                        (vreset! streams empty-registry)
                                        snapshot))
        reason (case cause
                 :session-closed item
                 :overflow "Session SSE buffer overflow"
                 "Session SSE writer failed")]
    (try
      (when on-close (on-close ss reason))
      (finally
        (when get (close-stream! get))
        (run! close-stream! posts)
        (run! close-stream! closing)))))

(defn close-session! [ss reason]
  (mailbox/abort! (:mailbox ss) :session-closed nil reason))

(def ^:private ^"[B" sse-data-prefix-bytes (.getBytes "data: " StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-frame-suffix-bytes (.getBytes "\n\n" StandardCharsets/UTF_8))

(defn- write-frame!
  "Writes a single SSE frame to `os` as UTF-8 bytes in a single
  `OutputStream.write(byte[])` call.

  Writing bytes directly (rather than through a buffered Writer) means
  every event hits the OutputStream on its own write call."
  [^OutputStream os ^bytes prefix msg]
  (let [^bytes msg-bytes (.getBytes (json-common/single-line-json (str msg)) StandardCharsets/UTF_8)
        prefix-len (alength prefix)
        msg-len (alength msg-bytes)
        suffix-len (alength sse-frame-suffix-bytes)
        ^bytes frame (byte-array (+ prefix-len msg-len suffix-len))]
    (System/arraycopy prefix 0 frame 0 prefix-len)
    (System/arraycopy msg-bytes 0 frame prefix-len msg-len)
    (System/arraycopy sse-frame-suffix-bytes 0 frame (+ prefix-len msg-len) suffix-len)
    (.write os frame)))

(defn- write-event [os [event-id _ msg]]
  (write-frame! os (.getBytes (str "id: " event-id "\ndata: ") StandardCharsets/UTF_8) msg))

(defn- write-post-event! [^OutputStream os msg]
  (write-frame! os sse-data-prefix-bytes msg)
  (.flush os))

(defn- append! [^ArrayDeque buffer limit event]
  (when (and limit (>= (.size buffer) (long limit)))
    (.removeFirst buffer))
  (.addLast buffer event))

(defn- expire! [^ArrayDeque buffer ^long now ^long retention]
  (while (and (not (.isEmpty buffer))
              (> (unchecked-subtract now (long (second (.peekFirst buffer)))) retention))
    (.removeFirst buffer)))

(defn- cleanup-buffers! [{:keys [q replay-buffer retention-ns]} now]
  (when retention-ns
    (expire! q now retention-ns)
    (expire! replay-buffer now retention-ns)))

(defn- drain-get!
  [{:keys [^ArrayDeque q ^ArrayDeque replay-buffer replay-cap streams] :as ss}
   ^Stream stream last-event-id]
  (let [^OutputStream os (.-os stream)
        active? #(and (identical? stream (:get @streams)) (not (closed? ss)))]
    (try
      (when last-event-id
        (let [events (filter #(> (first %) last-event-id) replay-buffer)]
          (when (seq events)
            (doseq [event events :while (active?)]
              (write-event os event))
            (.flush os))))
      (when (active?)
        ;; Flush attempted writes, but leave the unattempted suffix for a new GET.
        (while (and (not (.isEmpty q)) (active?))
          (let [event (.removeFirst q)]
            (append! replay-buffer replay-cap event)
            (write-event os event)))
        (.flush os))
      (catch Exception e
        (log/debug e "GET-SSE write or flush failed")
        (close-attached! ss stream)))))

(defn- start-get! [{:keys [streams] :as ss} ^Stream stream last-event-id]
  (when (identical? stream (:get @streams))
    (cleanup-buffers! ss (mono-ns))
    (drain-get! ss stream last-event-id)
    (if (.-closed stream)
      (close-attached! ss stream)
      (locking streams
        (when (identical? stream (:get @streams))
          (vswap! streams dissoc :pending?))))))

(defn- deliver-get! [{:keys [q capacity next-id] :as ss} {:keys [get pending?]} msg]
  (let [now (mono-ns)]
    (cleanup-buffers! ss now)
    (append! q capacity [(vswap! next-id inc) now msg])
    ;; Events ahead of a reconnect in the mailbox must wait for its replay.
    (when (and get (not pending?))
      (drain-get! ss get nil))))

(defn- deliver-post! [ss ^Stream stream msg]
  (try
    (write-post-event! (.-os stream) msg)
    true
    (catch Exception e
      (log/debug e "POST-SSE write failed; detaching stream")
      (close-attached! ss stream)
      (cancel/cancel! (.-tracked stream) "POST-SSE stream write failed")
      false)))

(defn- route-event! [ss preferred msg]
  ;; Retry the current event in place. The remaining FIFO belongs to the
  ;; session; it never has to be recovered from a failed stream.
  (loop []
    (let [{:keys [get posts closing] :as registry} @(:streams ss)]
      (when-not (or (closed? ss) (closing preferred))
        (if-let [post (or (posts preferred) (when-not get (first posts)))]
          (when-not (deliver-post! ss post msg) (recur))
          (deliver-get! ss registry msg))))))

(defn- deliver! [ss [op target msg old]]
  (when-not (closed? ss)
    (case op
      :event (route-event! ss target msg)
      :get (do (when old (close-retired! ss old))
               (start-get! ss target msg))
      :close (close-retired! ss target)
      :final (when ((:posts @(:streams ss)) target)
               ;; A final response is never eligible for fallback.
               (try
                 (when msg (deliver-post! ss target msg))
                 (finally (close-attached! ss target)))))))

(defn- sender [{:keys [streams mailbox]} preferred]
  (fn [msg]
    (when msg
      ;; Sends after detachment are session events, not queued POST events.
      (mailbox/offer! mailbox [:event (when preferred ((:posts @streams) preferred)) msg])
      nil)))

(def default-buffer-size 1024)

(defn make-streamable-session
  "Wraps an already-populated session atom in a `StreamableSession` record,
  creating the transport-internal infrastructure (mailbox, event-id counter,
  GET queue, replay buffer, stream slots) and wiring the `send-to-client`
  closure back into the atom.

  `opts` keys:
  - `:capacity` - outbound queue capacity (or nil for unbounded)
  - `:replay-cap` - replay buffer capacity (or nil for unbounded)
  - `:sse-retention` - age-based eviction limit in seconds (or nil)
  - `:sse-buffer-size` - maximum queued operations per session (or nil)
  - `:on-close` - (fn [ss reason]) for session teardown on the writer"
  [session {:keys [capacity replay-cap sse-retention sse-buffer-size on-close]
            :or {sse-buffer-size default-buffer-size}}]
  (let [self (volatile! nil)
        mb (mailbox/create-outbound (runtime/server session)
                                    {:write-fn #(deliver! @self %)
                                     :buffer-size sse-buffer-size
                                     :on-close #(finish-session! @self on-close %)})
        ss (map->StreamableSession
            {:session session
             :mailbox mb
             :streams (volatile! empty-registry)
             :next-id (volatile! 0)
             :q (ArrayDeque.)
             :capacity capacity
             :replay-buffer (ArrayDeque.)
             :replay-cap replay-cap
             :retention-ns (when sse-retention (.toNanos TimeUnit/SECONDS sse-retention))
             :last-access-ns (AtomicLong.)
             :cancel-tracker (cancel/make-tracker)})]
    (vreset! self ss)
    (swap! session assoc ::mcp/send-to-client (sender ss nil))
    ss))

(defn- register-stream!
  [{:keys [streams] :as ss} ^Stream stream]
  (locking streams
    (let [tracked (.-tracked stream)
          {old :get :as current} @streams]
      (when (and (not (closed? ss)) (or (nil? tracked) (cancel/cancelled-future tracked)))
        (vreset! streams (if tracked
                           (update current :posts conj stream)
                           (cond-> (assoc current :get stream :pending? true)
                             old (update :closing conj old))))
        current))))

(defn- attach!
  "Return the previous registry on handoff. Ring closes only unattached streams."
  [ss ^Stream stream]
  (let [previous (try
                   (when (and (not (closed? ss)) (http-util/flush-initial-sse! (.-os stream)))
                     (register-stream! ss stream))
                   (catch Throwable t
                     (close-stream! stream)
                     (throw t)))]
    (when-not previous (close-stream! stream))
    previous))

(defn get-resp
  "Streamable response body for GET /mcp. Attaches the stream,
   replays events after `last-event-id`, and drains `q`. Detaches on return
   when `sync?` is true; stays attached in async mode until failure."
  [^StreamableSession ss sync? last-event-id]
  (reify ring/StreamableResponseBody
    (write-body-to-stream [_ _ os]
      (let [stream (make-stream os nil sync?)]
        (when-let [previous (attach! ss stream)]
          (mailbox/offer! (:mailbox ss) [:get stream last-event-id (:get previous)])
          (when sync? (.join (stream-completion ss stream))))))))

(defn- dispatch-post-sse [ss ^Stream stream dispatch abort!]
  (let [tracked (.-tracked stream)]
    (cancel/run-cancellable
     tracked
     (fn []
       (when (attach! ss stream)
         ;; A cancellation during registration runs this hook immediately.
         (cancel/on-cancel! tracked abort!)
         (when-let [cancelled (and (not (closed? ss)) (cancel/cancelled-future tracked))]
           (dispatch {::mcp/cancelled-future cancelled
                      ::mcp/send-to-client (sender ss stream)})))))))

(defn- await-post-stream-close!
  [^CompletableFuture stream-closed tracked abort!]
  (try
    @stream-closed
    (catch InterruptedException _
      (try
        (cancel/cancel! tracked "POST-SSE stream interrupted")
        (finally
          (try
            (abort!)
            ;; Ring must not regain ownership while a worker is still writing.
            (.join stream-closed)
            (finally
              (.interrupt (Thread/currentThread)))))))))

(defn- stream-post-sse!
  [^StreamableSession ss ^OutputStream os tracked dispatch! serialize! sync? id]
  (let [stream (make-stream os tracked sync?)
        abort! #(abort-post! ss stream)
        finish! (fn [resp error]
                  (try
                    (when ((:posts @(:streams ss)) stream)
                      (let [resp (if error (http-util/internal-error-response id error) resp)]
                        (mailbox/offer! (:mailbox ss) [:final stream (when resp (serialize! resp))])))
                    (catch Throwable t
                      (abort!)
                      (if (instance? Exception t)
                        (log/error t "POST-SSE response failed")
                        (throw t)))))]
    (try
      (http-util/dispatch-sse! #(dispatch! stream abort!) finish! abort!)
      (finally
        ;; A fatal dispatch error can leave the close queued on the writer.
        (when sync?
          (await-post-stream-close! (stream-completion ss stream) tracked abort!))))
    nil))

(defn- attachment-deadline ^CompletableFuture [ss tracked]
  (let [attachment (CompletableFuture.)]
    (try
      (background/schedule-until! (runtime/server (:session ss)) attachment 30
                                  #(when (.complete attachment nil)
                                     (cancel/cancel! tracked "POST-SSE attachment timed out")))
      (catch Throwable t
        (cancel/cancel! tracked "POST-SSE attachment deadline failed")
        (throw t)))
    (cancel/on-cancel! tracked #(.complete attachment nil))
    attachment))

(defn reserve-post!
  "Reserves cancellation tracking for a legacy POST-SSE request and returns a
   StreamableResponseBody, or nil if the session is already closed.

   Lifecycle: reserved -> attached -> finished | cancelled.
   Tracking starts before Ring attaches the stream so `notifications/cancelled`
   can suppress dispatch before `write-body-to-stream` runs. Reservations
   expire after 30 seconds if Ring never starts writing. Writes the final
   response through the session writer and waits for stream
   closure only when `sync?` is true."
  [^StreamableSession ss dispatch serde sync? id]
  (when-let [tracked (locking (:streams ss)
                       (when-not (closed? ss)
                         (cancel/track! (:cancel-tracker ss) id)))]
    ;; Stream attachment and future completion may run on other threads.
    (let [attachment (attachment-deadline ss tracked)
          dispatch! (bound-fn [stream abort!] (dispatch-post-sse ss stream dispatch abort!))
          serialize! (bound-fn [resp] (http-util/serialize-response serde resp id))]
      ;; Only the winner can dispatch or expire this reservation. A late
      ;; timeout must never cancel an attached stream or a reused request ID.
      (reify ring/StreamableResponseBody
        (write-body-to-stream [_ _ os]
          (if (.complete attachment nil)
            (stream-post-sse! ss os tracked dispatch! serialize! sync? id)
            (http-util/close-stream-quietly! os "Error closing unattached POST-SSE stream")))))))
