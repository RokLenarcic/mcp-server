(ns org.clojars.roklenarcic.mcp-server.server.streams
  "Line-delimited JSON-RPC. Concurrent runs share a server but own their
   senders, cancellation trackers and legacy session state."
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
  (:import (java.io BufferedReader InputStream InterruptedIOException OutputStream Writer)
           (java.net SocketTimeoutException)
           (java.nio.channels ClosedByInterruptException)
           (java.util.concurrent CompletableFuture Phaser)))

(defn modern?
  "Applies `era/modern-connection-message?` to a stdio connection."
  ([session-map parsed]
   (modern? (some-> (::mcp/server session-map) deref) session-map parsed))
  ([definition session-map parsed]
   (era/modern-connection-message? definition (some? (::mcp/initialized? session-map)) parsed)))

(defn- recover-process-error [e item-type id]
  (let [cause (rpc/recoverable-cause e)]
    (log/error cause "Error during message processing")
    (when (or (= :request item-type) (= :pre-parse item-type))
      (rpc/internal-error-response id))))

(defn- process-parsed [connection definition parsed tracker]
  (let [{:keys [item-type id]} parsed
        state @connection
        modern (modern? definition state parsed)
        error (era/protocol-version-error definition modern parsed)]
    (if (and error (not= :error item-type))
      (when (= :request item-type) (rpc/make-response error id))
      (let [target (if modern (::mcp/server state) connection)
            table (rpc/dispatch-for (:dispatch definition) modern)
            metadata (cond-> (::transport-meta state)
                       modern (assoc ::mcp/stream-connection connection))]
        (cancel/dispatch-message tracker parsed metadata
                                 #(pcatch (rpc/handle-parsed parsed table target %)
                                          recover-process-error item-type id))))))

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
  "Processes one JSON-RPC string on a `connection`, optionally tracking
   cancellation via `server.cancel/make-tracker`. Returns a response, a
   CompletableFuture or nil for notifications."
  ([conn str-msg] (process conn str-msg nil))
  ([conn str-msg tracker]
   (try
     (let [{:keys [serde expose-error-messages?] :as definition} (runtime/definition conn)
           parsed (rpc/parse-string str-msg serde expose-error-messages?)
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
  ;; Detach under the write lock so even a response still being serialized
  ;; when the drain is interrupted cannot write after run returns.
  (let [writer (volatile! (io/writer os :encoding "UTF-8"))]
    {:write-string-fn (fn [json-str]
                        (locking writer
                          (when-let [^Writer w @writer]
                            (log/trace "Writing response to stream:" json-str)
                            (.write w (json-common/single-line-json json-str))
                            (.write w (int \newline))
                            (.flush w))))
     :detach-writer! #(locking writer (vreset! writer nil))}))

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
    ;; A buffered or non-interruptible read can return with the flag set.
    ;; Consume the first interrupt here so only a further one aborts draining.
    (let [msg (when-not (.isInterrupted (Thread/currentThread)) (read-line!))]
      (cond
        (Thread/interrupted) (log/info "Stream server interrupted, stopping...")
        (nil? msg) (log/info "EOF reached, stopping server")
        :else
        (do (track-async-write! phaser
                                (papply (process conn msg tracker)
                                        write-response! server write-string-fn))
            (recur))))))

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

(defn- shutdown-stream-server! [{:keys [conn phaser tracker detach-writer!]}]
  (try
    (close-connection! conn)
    (await-drain! phaser tracker)
    (finally (detach-writer!))))

(defn- make-run-context [server ^InputStream is ^OutputStream os opts]
  (let [conn (connection server nil opts)
        ^BufferedReader reader (io/reader is :encoding "UTF-8")
        {:keys [write-string-fn detach-writer!]} (make-line-writer os)]
    (swap! conn assoc ::mcp/send-to-client write-string-fn)
    ;; The read loop holds one party so a gap between writes cannot end phase 0.
    {:server server
     :conn conn
     :read-line! #(.readLine reader)
     :write-string-fn write-string-fn
     :detach-writer! detach-writer!
     :phaser (Phaser. 1)
     :tracker (cancel/make-tracker)}))

(defn run
  "Runs the server on trusted local stdio until EOF or interruption. Lines are
   unbounded; use HTTP or WebSocket for untrusted peers. Pass `:transport-meta`
   in opts to expose a map via `core/transport-meta` on every request.

   An interrupt stops dispatch after the current read or handler returns.
   Shutdown drains responses; another interrupt cancels pending requests.
   Active writes finish before return. Both streams remain open for the caller."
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
       (catch SocketTimeoutException e
         (throw e))
       (catch InterruptedIOException _
         (Thread/interrupted)
         (log/info "Stream server I/O interrupted, stopping..."))
       (catch ClosedByInterruptException _
         (Thread/interrupted)
         (log/info "Stream server interrupted (channel closed), stopping..."))
       (finally
         (shutdown-stream-server! ctx))))))
