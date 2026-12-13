(ns org.clojars.roklenarcic.mcp-server.server.streams
  "This namespace handles the stream-based communication layer for the MCP server.
   It manages reading JSON-RPC messages from input streams and writing responses
   to output streams, providing the main server execution loop.

   The caller owns the lifecycle of the input and output streams; this
   namespace does not close them. When `run` returns the caller can close
   the streams (or reuse them for another session).

   `run` mutates the supplied session atom by assoc-ing `::mcp/send-to-client`
   and installing a change-watcher. Both are removed when `run` returns. If
   you want to preserve the original atom value across multiple `run`
   invocations, pass a fresh copy:

     (run (atom @session-template) is os opts)"
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as h.subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply pcatch]])
  (:import (java.io BufferedReader InputStream OutputStream)
           (java.nio.channels ClosedByInterruptException)
           (java.util.concurrent CompletableFuture Phaser)))

(defn modern?
  "Decides whether a parsed message on a stdio connection is served with modern
   (2026-07-28) or legacy semantics.

   - client responses are legacy (only legacy servers send requests)
   - server/discover, subscriptions/listen and messages with modern _meta are modern
   - other notifications are modern unless a legacy session was initialized
   - everything else (initialize, legacy requests) is legacy"
  [session-map parsed]
  (era/modern-connection-message? (some? (::mcp/initialized? session-map)) parsed))

(defn- recover-process-error [item-type id e]
  (log/error (rpc/unwrap-exception e) "Error during message processing")
  (when (or (= :request item-type) (= :pre-parse item-type))
    (rpc/internal-error-response id)))

(defn- unsupported-modern-version? [session-map version]
  (and (some? version)
       (not (and (era/modern-versions version)
                 (era/version-enabled? session-map version)))))

(defn- protocol-error [session-map modern method params]
  (let [version (era/meta-get (:_meta params) era/meta-protocol-version)]
    (cond
      (and modern (unsupported-modern-version? session-map version))
      (c/unsupported-protocol-version (era/enabled-versions session-map) version)

      (and (not modern) (not= "initialize" method) (not (era/legacy-enabled? session-map)))
      (c/invalid-request "Legacy protocol versions are disabled"
                         {:supported (era/enabled-versions session-map)}))))

(defn- dispatch-parsed [session parsed table tracker]
  (let [{:keys [item-type method id]} parsed
        dispatch (fn [req-meta]
                   (pcatch (rpc/handle-parsed parsed table session req-meta)
                           #(recover-process-error item-type id %)))]
    (cond
      (and (= :request item-type) (not= "initialize" method) tracker)
      (cancel/track-dispatch tracker id #(dispatch {::mcp/cancelled-future %}))

      (and (= :notification item-type) (= "notifications/cancelled" method) tracker)
      (dispatch {::mcp/cancel-request #(cancel/cancel-id! tracker %1 %2)})

      :else
      (dispatch nil))))

(defn- process-parsed [session session-map parsed tracker]
  (let [{:keys [item-type method id params]} parsed
        modern (modern? session-map parsed)
        error (protocol-error session-map modern method params)]
    (if (and error (not= :error item-type))
      (when (= :request item-type) (rpc/make-response error id))
      (dispatch-parsed session parsed (rpc/dispatch-for (:dispatch session-map) modern) tracker))))

(defn process
  "Processes a single JSON-RPC message string.

   Parameters:
   - session: the session atom containing server state and configuration
   - str-msg: the JSON-RPC message string to process
   - tracker: (optional) cancellation tracker from `server.cancel/make-tracker`

   Returns a JSON-RPC response object or CompletableFuture, or nil for notifications."
  ([session str-msg] (process session str-msg nil))
  ([session str-msg tracker]
   (try
     (let [{:keys [serde] :as session-map} @session
           parsed (rpc/parse-string str-msg serde)
           {:keys [item-type id]} parsed]
       (log/trace "Processing message of length:" (count str-msg))
       (try
         (process-parsed session session-map parsed tracker)
         (catch Exception e (recover-process-error item-type id e))))
     (catch Exception e (recover-process-error :pre-parse nil e)))))

(defn- serialize-stdio-response [serde response]
  (try
    (http-util/serialize-response serde response)
    (catch Exception e
      (log/error (rpc/unwrap-exception e) "Failed to serialize stdio internal-error response")
      nil)))

(defn- make-line-writer [^OutputStream os]
  (let [mutex (Object.)
        writer (io/writer os :encoding "UTF-8")]
    (fn [json-str]
      (log/trace "Writing response to stream:" json-str)
      (locking mutex
        (doto writer
          (.write ^String json-str)
          (.write (int \newline))
          (.flush))
        nil))))

(defn- make-line-reader [^InputStream is line-limit]
  (if line-limit
    (bounded/utf8-line-reader is line-limit)
    (let [^BufferedReader reader (io/reader is :encoding "UTF-8")]
      #(.readLine reader))))

(defn- write-response! [session-atom write-string-fn response]
  (when-let [json-response (when response
                             (serialize-stdio-response (mcp/serde @session-atom) response))]
    (log/trace "Sending response of length:" (count json-response))
    (write-string-fn json-response)))

(defn- track-async-write! [^Phaser phaser write-fut]
  (when (instance? CompletableFuture write-fut)
    ;; Register before attaching the callback so the party count
    ;; is incremented before the future can complete and decrement it.
    (.register phaser)
    (.whenComplete ^CompletableFuture write-fut
                   (reify java.util.function.BiConsumer
                     (accept [_ _ err]
                       (when err
                         (log/error (rpc/unwrap-exception err) "Failed to write async response to stream"))
                       (.arriveAndDeregister phaser))))))

(defn- read-loop! [{:keys [session-atom read-line! write-string-fn timeout-ms phaser tracker]}]
  (loop []
    (if-let [msg (read-line!)]
      (do (l.rpc/cleanup-requests timeout-ms)
          (track-async-write! phaser
                              (papply (process session-atom msg tracker)
                                      #(write-response! session-atom write-string-fn %)))
          (recur))
      (log/info "EOF reached, stopping server"))))

(defn- close-session-subscriptions! [session-atom]
  ;; Prevent queued listen handlers from opening after close-all and end
  ;; open subscriptions/listen streams so they don't hold up the drain.
  (if-let [registry (::mcp/subscriptions @session-atom)]
    (h.subscriptions/close-all registry #(swap! session-atom dissoc ::mcp/send-to-client))
    (swap! session-atom dissoc ::mcp/send-to-client)))

(defn- await-drain! [^Phaser phaser tracker]
  ;; Release the sentinel party. If all write futures have already
  ;; completed this causes the phaser to terminate; otherwise
  ;; awaitAdvanceInterruptibly blocks until the last write future
  ;; deregisters or a further interrupt aborts the drain.
  (.arriveAndDeregister phaser)
  (try
    (.awaitAdvanceInterruptibly phaser 0)
    (catch InterruptedException _
      (log/info "Stream server drain interrupted, cancelling remaining in-flight requests")
      (cancel/cancel-all! tracker "Stream server stopped")
      (.interrupt (Thread/currentThread)))
    (finally
      (cancel/cancel-all! tracker "Stream server stopped"))))

(defn- shutdown-stream-server! [{:keys [session-atom phaser tracker had-timeout? prev-timeout]}]
  (remove-watch session-atom ::watcher)
  (close-session-subscriptions! session-atom)
  (l.rpc/fail-session-requests! session-atom "Stream server stopped")
  (swap! session-atom (if had-timeout?
                        #(assoc % ::mcp/timeout-ms prev-timeout)
                        #(dissoc % ::mcp/timeout-ms)))
  (await-drain! phaser tracker))

(defn- make-run-context [session-atom ^InputStream is ^OutputStream os opts]
  (let [opts (or opts {})
        line-limit (bounded/validate-limit :max-line-bytes (:max-line-bytes opts))
        timeout-ms (http-util/validate-ms :client-req-timeout-ms (get opts :client-req-timeout-ms 120000) 1)
        session-map @session-atom]
    ;; Drain gate: the phaser starts with 1 party — the sentinel for the run
    ;; loop itself. Each async write future adds a party via .register before
    ;; it is submitted, and removes it via .arriveAndDeregister in its
    ;; .whenComplete callback (fired on both success and error, so it never
    ;; throws). Phase 0 cannot advance until every registered party has
    ;; arrived, which means the sentinel party prevents premature completion
    ;; even if all in-flight write futures finish before the loop exits.
    {:session-atom session-atom
     :line-limit line-limit
     :read-line! (make-line-reader is line-limit)
     :write-string-fn (make-line-writer os)
     :timeout-ms timeout-ms
     :had-timeout? (contains? session-map ::mcp/timeout-ms)
     :prev-timeout (::mcp/timeout-ms session-map)
     :phaser (Phaser. 1)
     :tracker (cancel/make-tracker)}))

(defn- handle-stream-loop-error! [e line-limit]
  (if (= :max-line-bytes (::bounded/limit-exceeded (ex-data e)))
    (log/warn "Stdio input line exceeded" line-limit "bytes; stopping server")
    (throw e)))

(defn run
  "Runs the MCP server using the provided streams for reading and writing
   JSON-RPC messages.

   Mutates `session-atom` by assoc-ing `::mcp/send-to-client` and
   installing a change-watcher. Both are removed when `run` returns.

   Parameters:
   - server-context: atom containing the server context (from `server/create-server`)
   - is: InputStream to read JSON-RPC messages from
   - os: OutputStream to write JSON-RPC responses to
   - opts: (optional) options map containing:
      - :client-req-timeout-ms: timeout in milliseconds for client requests (default 120000; nil disables)
      - :max-line-bytes: maximum UTF-8 bytes per input line, excluding its
        terminator (default nil, unlimited). A larger line stops the server.

   The server will continue running until:
   - The input stream is closed (EOF reached)
   - The thread is interrupted
   - An unrecoverable error occurs

   On shutdown the loop waits for in-flight requests to drain (subject to
   a further interrupt) before returning. The input and output streams are
   not closed; the caller owns their lifecycle.

   The function blocks until the server stops."
  ([session-atom ^InputStream is ^OutputStream os]
   (run session-atom is os {}))
  ([session-atom ^InputStream is ^OutputStream os opts]
   (let [{:keys [line-limit write-string-fn timeout-ms] :as ctx}
         (make-run-context session-atom is os opts)]
     (swap! session-atom assoc ::mcp/send-to-client write-string-fn ::mcp/timeout-ms timeout-ms)
     (add-watch session-atom ::watcher l.client/change-watcher)
     (lazy/start-warmup! session-atom)
     (log/debug "Starting MCP server main loop with timeout:" timeout-ms "ms")
     (try
       (read-loop! ctx)
       (catch clojure.lang.ExceptionInfo e
         (handle-stream-loop-error! e line-limit))
       (catch InterruptedException _
         (log/info "Stream server interrupted, stopping..."))
       (catch ClosedByInterruptException _
         (Thread/interrupted)
         (log/info "Stream server interrupted (channel closed), stopping..."))
       (finally
         (shutdown-stream-server! ctx))))))
