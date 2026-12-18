(ns org.clojars.roklenarcic.mcp-server.server.streams
  "This namespace handles the stream-based communication layer for the MCP server.
   It manages reading JSON-RPC messages from input streams and writing responses
   to output streams, providing the main server execution loop.

   The caller owns the lifecycle of the input and output streams; this
   namespace does not close them. When `run` returns the caller can close
   the streams (or reuse them for another session).

   Each run owns its sender, cancellation tracker and legacy protocol state.
   The server and its definition can be shared by multiple concurrent runs."
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as h.subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [papply pcatch]])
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

(defn- recover-process-error [e item-type id]
  (log/error (rpc/unwrap-exception e) "Error during message processing")
  (when (or (= :request item-type) (= :pre-parse item-type))
    (rpc/internal-error-response id)))

(defn- dispatch-parsed [target parsed table tracker metadata]
  (let [{:keys [item-type method id params]} parsed
        dispatch (fn [req-meta]
                   (pcatch (rpc/handle-parsed parsed table target (merge metadata req-meta))
                           recover-process-error item-type id))]
    (cond
      (and (= :request item-type) (not= "initialize" method) tracker)
      (cancel/track-dispatch tracker id #(dispatch {::mcp/cancelled-future %}))

      (and (= :notification item-type) (= "notifications/cancelled" method) tracker)
      (dispatch {::mcp/cancel-request (cancel/cancel-callback tracker (:requestId params))})

      :else
      (dispatch nil))))

(defn- process-parsed [connection definition parsed tracker]
  (let [{:keys [item-type id]} parsed
        state @connection
        modern (modern? state parsed)
        error (era/protocol-version-error definition modern parsed)]
    (if (and error (not= :error item-type))
      (when (= :request item-type) (rpc/make-response error id))
      (dispatch-parsed (if modern (::mcp/server state) connection)
                       parsed (rpc/dispatch-for (:dispatch definition) modern) tracker
                       (cond-> (::transport-meta state)
                         modern (assoc ::mcp/stream-connection connection))))))

(defn connection
  "Creates a connection for low-level `process` calls. Reuse it for the
   lifetime of one stream pair. `run` manages this automatically."
  ([server] (connection server nil {}))
  ([server send! opts]
   (util/check-unknown-keys! opts #{:transport-meta} "stream" true)
   (runtime/new-session server
                        {::mcp/send-to-client send!
                         ::transport-meta (:transport-meta opts)})))

(defn process
  "Processes a single JSON-RPC message string.

   Parameters:
   - conn: the connection created by `connection`
   - str-msg: the JSON-RPC message string to process
   - tracker: (optional) cancellation tracker from `server.cancel/make-tracker`

   Returns a JSON-RPC response object or CompletableFuture, or nil for notifications."
  ([conn str-msg] (process conn str-msg nil))
  ([conn str-msg tracker]
   (try
     (let [{:keys [serde] :as definition} (runtime/definition conn)
           parsed (rpc/parse-string str-msg serde)
           {:keys [item-type id]} parsed]
       (log/trace "Processing message of length:" (count str-msg))
       (try
         (process-parsed conn definition parsed tracker)
         (catch Exception e (recover-process-error e item-type id))))
     (catch Exception e (recover-process-error e :pre-parse nil)))))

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
          (.write (json-common/single-line-json json-str))
          (.write (int \newline))
          (.flush))
        nil))))

(defn- write-response! [response server write-string-fn]
  (when-let [json-response (when response
                             (serialize-stdio-response (mcp/serde @server) response))]
    (log/trace "Sending response of length:" (count json-response))
    (write-string-fn json-response)))

(defn- track-async-write! [^Phaser phaser write-fut]
  (when (instance? CompletableFuture write-fut)
    ;; Register before attaching the callback so the party count
    ;; is incremented before the future can complete and decrement it.
    (.register phaser)
    (.whenComplete ^CompletableFuture write-fut
                   (fn [_ err]
                     (when err
                       (log/error (rpc/unwrap-exception err) "Failed to write async response to stream"))
                     (.arriveAndDeregister phaser)))))

(defn- read-loop! [{:keys [conn server read-line! write-string-fn phaser tracker]}]
  (loop []
    (if-let [msg (read-line!)]
      (do (track-async-write! phaser
                              (papply (process conn msg tracker)
                                      write-response! server write-string-fn))
          (recur))
      (log/info "EOF reached, stopping server"))))

(defn close-connection!
  "Detaches one stream's sender, subscriptions and pending client requests."
  [conn]
  (runtime/disconnect! conn)
  (h.subscriptions/close-stream! (:subscriptions (runtime/server conn)) conn)
  (l.rpc/fail-session-requests! conn "Stream server stopped"))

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
      (.interrupt (Thread/currentThread)))
    (finally
      (cancel/cancel-all! tracker "Stream server stopped"))))

(defn- shutdown-stream-server! [{:keys [conn phaser tracker]}]
  (close-connection! conn)
  (await-drain! phaser tracker))

(defn- make-run-context [server ^InputStream is ^OutputStream os opts]
  (let [conn (connection server nil opts)
        ^BufferedReader reader (io/reader is :encoding "UTF-8")
        send! (make-line-writer os)]
    (swap! conn assoc ::mcp/send-to-client send!)
    ;; Drain gate: the phaser starts with 1 party — the sentinel for the run
    ;; loop itself. Each async write future adds a party via .register before
    ;; it is submitted, and removes it via .arriveAndDeregister in its
    ;; .whenComplete callback (fired on both success and error, so it never
    ;; throws). Phase 0 cannot advance until every registered party has
    ;; arrived, which means the sentinel party prevents premature completion
    ;; even if all in-flight write futures finish before the loop exits.
    {:server server
     :conn conn
     :read-line! #(.readLine reader)
     :write-string-fn send!
     :phaser (Phaser. 1)
     :tracker (cancel/make-tracker)}))

(defn run
  "Runs the MCP server using the provided streams for reading and writing
   JSON-RPC messages. Intended for trusted local stdio pipes; use HTTP or
   WebSocket transports for remote or untrusted peers (lines are unbounded).

   Parameters:
   - server: shared server from `server/create-server`
   - is: InputStream to read JSON-RPC messages from
   - os: OutputStream to write JSON-RPC responses to
   - opts: (optional) options map containing:
      - :transport-meta: map available via core/transport-meta on every message

   The server will continue running until:
   - The input stream is closed (EOF reached)
   - The thread is interrupted
   - An unrecoverable error occurs

   On shutdown the loop waits for in-flight requests to drain (subject to
   a further interrupt) before returning. The input and output streams are
   not closed; the caller owns their lifecycle.

   The function blocks until the server stops."
  ([server ^InputStream is ^OutputStream os]
   (run server is os {}))
  ([server ^InputStream is ^OutputStream os opts]
   (let [ctx (make-run-context server is os opts)]
     (lazy/start-warmup! server)
     (log/debug "Starting MCP server main loop")
     (try
       (read-loop! ctx)
       (catch InterruptedException _
         (log/info "Stream server interrupted, stopping..."))
       (catch ClosedByInterruptException _
         (Thread/interrupted)
         (log/info "Stream server interrupted (channel closed), stopping..."))
       (finally
         (shutdown-stream-server! ctx))))))
