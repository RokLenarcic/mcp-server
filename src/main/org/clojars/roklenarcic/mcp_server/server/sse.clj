(ns org.clojars.roklenarcic.mcp-server.server.sse
  "Per-request Server-Sent Events streaming for modern MCP Streamable HTTP.

   Each streaming modern request owns one `mailbox`-backed SSE channel, a
   coalesced keep-alive timer (which detects disconnects via write failure),
   and deterministic stream teardown. Unlike legacy SSE (`legacy.server.sse`),
   there are no sessions, no GET stream, and no replay buffer."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [stream-io]]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [fn-once]]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CancellationException CompletableFuture ScheduledExecutorService ScheduledFuture TimeUnit)))

(def default-sse-keep-alive
  "Default interval in seconds of keep-alive comments on modern SSE response streams.
   Besides keeping intermediaries from closing idle connections, the periodic
   write is what detects a client disconnect (write failure = cancellation)."
  15)

(def ^:private ^ScheduledExecutorService scheduler
  (delay (util/new-daemon-scheduler "mcp-sse-keepalive")))

(def ^:private ^"[B" sse-keep-alive-bytes (.getBytes ":\n\n" StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-data-prefix-bytes (.getBytes "data: " StandardCharsets/UTF_8))
(def ^:private ^"[B" sse-frame-suffix-bytes (.getBytes "\n\n" StandardCharsets/UTF_8))

(defn- write-sse-data!
  [^OutputStream os ^String msg]
  (let [data (.getBytes (json-common/single-line-json msg) StandardCharsets/UTF_8)]
    (stream-io
     (.write os sse-data-prefix-bytes)
     (.write os data)
     (.write os sse-frame-suffix-bytes))))

(defn- write-sse-frame!
  [^OutputStream os msg]
  (cond
    (nil? msg) nil
    (identical? mailbox/idle-item msg)
    (stream-io
     (.write os sse-keep-alive-bytes)
     (.flush os))
    (string? msg)
    (do (write-sse-data! os msg)
        (stream-io (.flush os)))
    (seq msg)
    (do (run! #(write-sse-data! os %) msg)
        (stream-io (.flush os)))))

;; @CodeScene(disable: "Excess Number of Function Arguments")
(defn- finish-sse!
  "Closes a live SSE mailbox with the final JSON-RPC event if one can be
   rendered. Cancellation aborts the mailbox through the dispatcher's hook."
  [mailbox serde id response error]
  (when (mailbox/open? mailbox)
    (try
      (let [response (if error (http-util/internal-error-response id error) response)]
        (mailbox/close! mailbox (when response (http-util/serialize-response serde response id))))
      (catch Exception e
        (log/error e "Failed to send final SSE response"))
      (finally
        ;; Rendering can fail before the mailbox starts closing.
        (when (mailbox/open? mailbox)
          (mailbox/close! mailbox)))))
  nil)

(defn- sse-fail-reason [cause item]
  (case cause
    :overflow "SSE buffer overflow"
    :executor-rejected "SSE executor rejected write task"
    :write-error (if (identical? mailbox/idle-item item) "SSE keep-alive failed" "Response stream closed")
    "Response stream closed"))

(defn- safe-cancel-sse! [cancel reason]
  (try (cancel reason)
       (catch Exception cancellation-error
         (log/debug cancellation-error "SSE cancellation callback failed"))))

(defn- make-fail-notifier [on-fail]
  (fn-once [reason error]
           (when (and error (not (instance? IOException error)))
             (log/error error "SSE write failed unexpectedly"))
           (safe-cancel-sse! on-fail reason)))

(defn- attach-stream-cleanup!
  [^CompletableFuture mailbox-closed keep-alive ^OutputStream os notify-fail!]
  (let [closed (.whenComplete mailbox-closed
                              (fn [_ _]
                                (try
                                  (util/cancel-timer-atom! keep-alive "SSE keep-alive")
                                  (finally
                                    (http-util/close-stream-quietly! os "SSE close failed")))))]
    ;; A cancellation callback may reenter the stream and wait on `closed`.
    (.thenAccept closed
                 (fn [failure]
                   (when-let [{:keys [cause item error]} failure]
                     (notify-fail! (sse-fail-reason cause item) error))))
    closed))

(defn- make-keep-alive-setter [keep-alive mb]
  (fn [^ScheduledFuture sf]
    (when sf
      (reset! keep-alive sf)
      (when-not (mailbox/open? mb)
        (util/cancel-timer-atom! keep-alive "SSE keep-alive")))))

(defn- make-sse-stream
  "SSE stream channel backed by `mailbox`. Supports both inline synchronous
   writes (`sse-executor` nil) and bounded (or unbounded when `sse-buffer-size`
   is nil) asynchronous draining with batch fairness and coalesced keep-alives.
   `closed` settles after the timer and output stream have been cleaned up."
  [^OutputStream os on-fail sse-executor sse-buffer-size]
  (let [keep-alive (atom nil)
        notify-fail! (make-fail-notifier on-fail)
        mb (mailbox/create
            {:write-fn #(write-sse-frame! os %)
             :on-overflow #(notify-fail! (sse-fail-reason :overflow nil) nil)
             :executor sse-executor
             :buffer-size sse-buffer-size
             :rethrow-sync-errors? (nil? sse-executor)})
        closed (attach-stream-cleanup! (:closed-fut mb) keep-alive os notify-fail!)]
    {:mailbox mb
     :send! (fn [msg] (mailbox/offer! mb msg) nil)
     :closed closed
     :set-keep-alive! (make-keep-alive-setter keep-alive mb)}))

(defn- start-keep-alive!
  [mb interval-ms]
  (when (and interval-ms (pos? interval-ms))
    ;; An exception from the scheduled task suppresses subsequent ticks.
    (.scheduleAtFixedRate ^ScheduledExecutorService @scheduler
                          #(when (false? (mailbox/offer-if-idle! mb))
                             (throw (CancellationException. "SSE stream closed")))
                          interval-ms interval-ms TimeUnit/MILLISECONDS)))

(defn- start-sse-dispatch!
  [^OutputStream os {:keys [mailbox send! set-keep-alive!]}
   {:keys [dispatch cancel keep-alive-ms ^CompletableFuture cancelled]}]
  (let [flush-failed? (and (not (rpc/cancelled? cancelled))
                           (not (http-util/flush-initial-sse! os)))]
    (when flush-failed?
      (safe-cancel-sse! cancel "SSE response failed"))
    ;; Dispatch hasn't installed its cancellation hook yet.
    (if (or flush-failed? (rpc/cancelled? cancelled))
      (do (mailbox/abort! mailbox nil) nil)
      (do (set-keep-alive! (start-keep-alive! mailbox keep-alive-ms))
          (dispatch send! mailbox)))))

(defn- await-stream-close!
  [closed mailbox cancel]
  (try
    @closed
    (catch InterruptedException _
      (try
        (safe-cancel-sse! cancel "SSE stream interrupted")
        ;; Dispatch may have finished while the mailbox is still draining.
        (mailbox/abort! mailbox)
        nil
        (finally
          (.interrupt (Thread/currentThread)))))))

(defn sse-resp-body
  "Streams the response to a modern request as SSE. Notifications produced
   while handling the request are written as events; the final response ends
   the stream. Write failures cancel the request, and cancellation aborts the
   stream even if dispatch is still pending."
  [{:keys [cancel serde sync? id sse-executor sse-buffer-size] :as opts}]
  ;; Capture Ring request bindings before either body attachment or dispatch
  ;; completion moves response serialization onto another thread.
  (let [finish! (bound-fn [mailbox response error]
                  (finish-sse! mailbox serde id response error))]
    (reify ring/StreamableResponseBody
      (write-body-to-stream [_ _ os]
        (let [{:keys [mailbox closed] :as stream}
              (make-sse-stream os cancel sse-executor sse-buffer-size)]
          (http-util/dispatch-sse! #(start-sse-dispatch! os stream opts)
                                   #(finish! mailbox %1 %2)
                                   #(mailbox/abort! mailbox))
          (when sync?
            (await-stream-close! closed mailbox cancel)))))))

;; @CodeScene(disable: "Excess Number of Function Arguments")
(defn streaming-response
  "Returns an SSE Ring response. Dispatch runs when Ring attaches the output
   stream, using its sender directly. The transport does not schedule handler
   execution; handlers may return plain values or CompletableFutures.

   HTTP status is committed before dispatch. Later processing errors are sent
   as JSON-RPC error events. `sync?` controls whether body consumption waits for
   stream closure; both modes close the stream after the final response."
  [dispatch cancel cancelled id serde sync? keep-alive-ms sse-executor sse-buffer-size]
  {:status 200
   :headers http-util/sse-headers
   :body (sse-resp-body {:dispatch (bound-fn* dispatch) :cancel cancel :cancelled cancelled
                         :id id :serde serde :sync? sync? :keep-alive-ms keep-alive-ms
                         :sse-executor sse-executor :sse-buffer-size sse-buffer-size})})
