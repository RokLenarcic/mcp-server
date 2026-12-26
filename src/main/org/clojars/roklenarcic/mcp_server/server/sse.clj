(ns org.clojars.roklenarcic.mcp-server.server.sse
  "Per-request Server-Sent Events streaming for modern MCP Streamable HTTP.

   Each streaming modern request owns one `mailbox`-backed SSE channel, a
   coalesced keep-alive timer (which detects disconnects via write failure),
   and deterministic stream teardown. Unlike legacy SSE (`legacy.server.sse`),
   there are no sessions, no GET stream, and no replay buffer."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util :refer [stream-io]]
            [org.clojars.roklenarcic.mcp-server.util :as util]
            [ring.core.protocols :as ring])
  (:import (java.io IOException OutputStream)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent CancellationException TimeUnit)))

(def default-sse-keep-alive
  "Default interval in seconds of keep-alive comments on modern SSE response streams.
   Besides keeping intermediaries from closing idle connections, the periodic
   write is what detects a client disconnect (write failure = cancellation)."
  15)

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

(defn- close-sse! [mailbox final-item]
  (try
    (mailbox/close! mailbox final-item)
    ;; Inline writes rethrow after stream-cleanup has handled the failure.
    ;; Unlike a notification sender, the final writer has no caller to notify.
    (catch Exception _ nil)))

;; @CodeScene(disable: "Excess Number of Function Arguments")
(defn- finish-sse!
  "Closes a live SSE mailbox with the final JSON-RPC event if one can be
   rendered. A disconnect aborts the mailbox before notifying the handler."
  [mailbox serde id response error]
  (when (mailbox/open? mailbox)
    (try
      (let [response (if error (rpc/internal-error-response id error) response)]
        (close-sse! mailbox (when response (rpc/serialize-response serde response id))))
      (catch Throwable t
        ;; Rendering can fail before the mailbox starts closing.
        (close-sse! mailbox nil)
        (let [cause (util/recoverable-cause t)]
          (log/error cause "Failed to render final SSE response")))))
  nil)

(defn- sse-fail-reason [cause item]
  (case cause
    :cancelled item
    :overflow "SSE buffer overflow"
    :executor-rejected "SSE executor rejected write task"
    :write-error (if (identical? mailbox/idle-item item) "SSE keep-alive failed" "Response stream closed")
    "Response stream closed"))

(defn cancel-stream!
  "Stop accepting events now. Notify the handler from the terminal drain."
  [mailbox reason]
  (mailbox/abort! mailbox :cancelled nil (or reason "Client disconnected"))
  nil)

(defn- stream-cleanup [os lifecycle]
  (fn [{:keys [cause item error]}]
    (http-util/close-stream-quietly! os "SSE close failed")
    (when cause
      (when (and error (not (instance? IOException error)))
        (log/error error "SSE write failed unexpectedly"))
      (cancel/cancel! lifecycle (sse-fail-reason cause item)))))

(defn- make-sse-stream
  [^OutputStream os {:keys [server lifecycle]} buffer-size]
  (mailbox/create-outbound server
                           {:write-fn #(write-sse-frame! os %)
                            :on-close (stream-cleanup os lifecycle)
                            :buffer-size buffer-size
                            :rethrow-sync-errors? true}))

(defn- attach-stream [request mailbox]
  (cancel/observe-transport! (:lifecycle request) #(mailbox/open? mailbox))
  (assoc request
         ::mcp/send-to-client (fn [msg] (mailbox/offer! mailbox msg) nil)
         ::mcp/outbound-mailbox mailbox
         ::mcp/outbound-batch? true))

(defn- start-keep-alive!
  [server mb interval-ms]
  (when (and interval-ms (pos? interval-ms))
    ;; An exception from the scheduled task suppresses subsequent ticks.
    (background/schedule-periodic-until!
     server (:closed-fut mb) interval-ms TimeUnit/MILLISECONDS
     #(when (false? (mailbox/offer-if-idle! mb))
        (throw (CancellationException. "SSE stream closed"))))))

(defn- start-sse-dispatch!
  [^OutputStream os mailbox {:keys [request dispatch keep-alive-ms register-cancel!]}]
  (let [{:keys [server lifecycle]} request
        flush-failed? (and (not (cancel/stop-processing? lifecycle))
                           (not (http-util/flush-initial-sse! os)))]
    (cond
      flush-failed? (cancel-stream! mailbox "SSE response failed")
      (cancel/stop-processing? lifecycle) (do (mailbox/abort! mailbox) nil)
      :else (let [attached (attach-stream request mailbox)]
              (start-keep-alive! server mailbox keep-alive-ms)
              (when register-cancel! (register-cancel! #(cancel-stream! mailbox %)))
              (dispatch attached)))))

(defn sse-resp-body
  "Streams the response to a modern request as SSE. Notifications produced
   while handling the request are written as events; the final response ends
   the stream. Write failures cancel the request, and cancellation aborts the
   stream even if dispatch is still pending."
  [{:keys [request serde sync? sse-buffer-size] :as opts}]
  ;; Capture Ring request bindings before either body attachment or dispatch
  ;; completion moves response serialization onto another thread.
  (let [id (:id request)
        start! (bound-fn [os mailbox] (start-sse-dispatch! os mailbox opts))
        finish! (bound-fn [mailbox response error]
                  (finish-sse! mailbox serde id response error))]
    (reify ring/StreamableResponseBody
      (write-body-to-stream [_ _ os]
        (let [mailbox (make-sse-stream os request sse-buffer-size)]
          (try
            (http-util/dispatch-sse! #(start! os mailbox)
                                     #(finish! mailbox %1 %2)
                                     #(mailbox/abort! mailbox))
            (finally
              ;; Even fatal dispatch errors can leave an active write behind.
              (when sync?
                (http-util/await-stream-close! (:closed-fut mailbox)
                                               #(cancel-stream! mailbox "SSE stream interrupted")))))
          nil)))))

(defn streaming-response
  "Dispatches when Ring attaches the stream, after HTTP status is committed.
   Errors become JSON-RPC events. With :sync? the writer waits for closure."
  [opts]
  {:status 200
   :headers http-util/sse-headers
   :body (sse-resp-body opts)})
