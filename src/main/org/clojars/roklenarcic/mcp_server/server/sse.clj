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
            [org.clojars.roklenarcic.mcp-server.util :as util]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CancellationException CompletableFuture ScheduledExecutorService TimeUnit)))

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
      (catch Throwable t
        ;; Rendering can fail before the mailbox starts closing.
        (mailbox/close! mailbox)
        (let [cause (util/recoverable-cause t)]
          (log/error cause "Failed to send final SSE response")))))
  nil)

(defn- sse-fail-reason [cause item]
  (case cause
    :cancelled item
    :overflow "SSE buffer overflow"
    :executor-rejected "SSE executor rejected write task"
    :write-error (if (identical? mailbox/idle-item item) "SSE keep-alive failed" "Response stream closed")
    "Response stream closed"))

(defn- safe-cancel-sse! [cancel reason]
  (try (cancel reason)
       (catch Exception cancellation-error
         (log/debug cancellation-error "SSE cancellation callback failed"))))

(defn cancel-stream!
  "Stop accepting events now. Notify the handler from the terminal drain."
  [mailbox reason]
  (mailbox/abort! mailbox :cancelled nil (or reason "Client disconnected"))
  nil)

(defn- stream-cleanup [keep-alive os on-fail]
  (fn [{:keys [cause item error]}]
    (util/cancel-timer-atom! keep-alive "SSE keep-alive")
    (http-util/close-stream-quietly! os "SSE close failed")
    (when cause
      (when (and error (not (instance? IOException error)))
        (log/error error "SSE write failed unexpectedly"))
      (safe-cancel-sse! on-fail (sse-fail-reason cause item)))))

(defn- make-sse-stream
  "The mailbox owns the timer, output stream and cancellation callback."
  [^OutputStream os on-fail sse-executor sse-buffer-size]
  (let [keep-alive (atom nil)
        mb (mailbox/create
            {:write-fn #(write-sse-frame! os %)
             :on-close (stream-cleanup keep-alive os on-fail)
             :executor sse-executor
             :buffer-size sse-buffer-size
             :rethrow-sync-errors? (nil? sse-executor)})]
    {:mailbox mb
     :send! (fn [msg] (mailbox/offer! mb msg) nil)
     :keep-alive keep-alive}))

(defn- start-keep-alive!
  [mb interval-ms]
  (when (and interval-ms (pos? interval-ms))
    ;; An exception from the scheduled task suppresses subsequent ticks.
    (.scheduleAtFixedRate ^ScheduledExecutorService @scheduler
                          #(when (false? (mailbox/offer-if-idle! mb))
                             (throw (CancellationException. "SSE stream closed")))
                          interval-ms interval-ms TimeUnit/MILLISECONDS)))

(defn- start-sse-dispatch!
  [^OutputStream os {:keys [mailbox send! keep-alive]}
   {:keys [dispatch keep-alive-ms ^CompletableFuture cancelled]}]
  (let [flush-failed? (and (not (rpc/cancelled? cancelled))
                           (not (http-util/flush-initial-sse! os)))]
    (cond
      flush-failed? (cancel-stream! mailbox "SSE response failed")
      (rpc/cancelled? cancelled) (do (mailbox/abort! mailbox) nil)
      :else (do (util/install-timer! keep-alive (start-keep-alive! mailbox keep-alive-ms)
                                     #(mailbox/open? mailbox) "SSE keep-alive")
                (dispatch send! mailbox)))))

(defn- await-stream-close!
  [{:keys [^CompletableFuture closed-fut] :as mailbox}]
  (try
    @closed-fut
    (catch InterruptedException _
      (try
        (cancel-stream! mailbox "SSE stream interrupted")
        ;; Ring must not regain ownership while the writer is active.
        (.join closed-fut)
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
        (let [{:keys [mailbox] :as stream}
              (make-sse-stream os cancel sse-executor sse-buffer-size)]
          (try
            (http-util/dispatch-sse! #(start-sse-dispatch! os stream opts)
                                     #(finish! mailbox %1 %2)
                                     #(mailbox/abort! mailbox))
            (finally
              ;; Even fatal dispatch errors can leave an active write behind.
              (when sync? (await-stream-close! mailbox))))
          nil)))))

(defn streaming-response
  "Dispatches when Ring attaches the stream, after HTTP status is committed.
   Errors become JSON-RPC events. With :sync? the writer waits for closure."
  [opts]
  {:status 200
   :headers http-util/sse-headers
   :body (sse-resp-body (update opts :dispatch bound-fn*))})
