(ns org.clojars.roklenarcic.mcp-server.server.streams
  "Shared JSON-RPC dispatch for stdio and WebSocket connections, and the
   line-delimited stdio transport. Connections share a server but own their
   senders, cancellation trackers and legacy session state."
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as h.subscriptions]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.common :as json-common]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [papply pcatch]])
  (:import (java.io BufferedReader InputStream InterruptedIOException OutputStream Writer)
           (java.net SocketTimeoutException)
           (java.nio.channels ClosedByInterruptException)
           (java.util.concurrent CompletableFuture Phaser)))

(defn- subscription-mailbox [send!]
  ;; One reusable ticket per listener. Don't impose a second, smaller limit
  ;; on the number of listeners when a writer is busy.
  (mailbox/create {:buffer-size nil :write-fn (fn [write!] (write! send!))}))

(defn- inline-ticket [pull! written! failed!]
  ;; A stdio pull or write failure belongs to this ticket, even when a
  ;; different listener's publisher is draining the queue.
  (fn [send!]
    (try
      (when-let [payload (pull!)] (send! payload))
      (written!)
      (catch Exception e (failed! (util/recoverable-cause e))))))

(defn connection
  "Creates a connection for low-level `process` calls. Reuse it for the
   lifetime of one stream pair or WebSocket. WebSocket supplies its shared
   outbound mailbox; stdio gets an inline mailbox for subscriptions only."
  ([server] (connection server nil {}))
  ([server send! opts] (connection server send! opts nil))
  ([server send! opts outbound-mailbox]
   (util/check-unknown-keys! opts #{:transport-meta} "stream" true)
   (runtime/new-session server
                        (cond-> {::mcp/send-to-client send!
                                 ::mcp/outbound-mailbox outbound-mailbox
                                 ::transport-meta (:transport-meta opts)}
                          (and send! (nil? outbound-mailbox))
                          (assoc ::mcp/outbound-mailbox (subscription-mailbox send!)
                                 ::h.subscriptions/ticket-factory inline-ticket)))))

(defn modern?
  "Applies `era/modern-connection-message?` to a connection."
  ([session-map parsed]
   (modern? (some-> (::mcp/server session-map) deref) session-map parsed))
  ([definition session-map parsed]
   (era/modern-connection-message? definition (some? (::mcp/initialized? session-map)) parsed)))

(defn- recover-process-error [e item-type id]
  (let [cause (rpc/recoverable-cause e)]
    (log/error cause "Error during message processing")
    (when (or (= :request item-type) (= :pre-parse item-type))
      (rpc/internal-error-response id))))

(defn- stream-request [conn definition parsed]
  (let [state @conn
        modern (modern? definition state parsed)
        target (if modern (::mcp/server state) conn)]
    (cond-> (request/create target parsed (::transport-meta state))
      modern (assoc ::mcp/stream-connection conn))))

(defn- dispatch-message
  [{:keys [id item-type method] :as request} table params dispatch-subscription]
  (if (and dispatch-subscription (= :request item-type) (= "subscriptions/listen" method))
    (dispatch-subscription id #(rpc/handle-parsed request table params))
    (rpc/handle-parsed request table params)))

(defn- admit-message
  [{:keys [session item-type method id] :as request} definition parsed
   {:keys [accept-legacy? dispatch-subscription]}]
  (let [modern (nil? session)]
    (if-let [error (era/protocol-version-error definition modern parsed)]
      (when (= :request item-type) (rpc/make-response error id))
      (when (or modern (nil? accept-legacy?) (accept-legacy? method))
        (dispatch-message request (rpc/dispatch-for (:dispatch definition) modern)
                          (:params parsed) dispatch-subscription)))))

(defn- process-parsed
  [conn definition {:keys [item-type method id error] :as parsed} tracker {:keys [open?] :as opts}]
  (let [lifecycle (when (and (= :request item-type) (not= "initialize" method))
                    (cancel/track! tracker id))]
    (cond
      (= :error item-type) {:jsonrpc "2.0" :error error :id id}
      (= ::cancel/duplicate lifecycle) (rpc/duplicate-id-response id)
      :else
      (cancel/run-cancellable
       lifecycle
       (fn []
         ;; Teardown can race parsing and registration. Check after tracking,
         ;; and recover synchronous errors before cancellation decides the reply.
         (try
           (when (or (nil? open?) (open?))
             ;; WebSocket supplies a connection-wide predicate. Stdio drains
             ;; ordinary requests at EOF even after its subscription mailbox closes.
             (when open?
               (cancel/observe-transport! lifecycle open?))
             (-> (stream-request conn definition parsed)
                 (request/with-lifecycle lifecycle)
                 (request/with-cancel-target tracker (:params parsed))
                 (admit-message definition parsed opts)))
           (catch Throwable e (recover-process-error e item-type id))))))))

(defn process
  "Processes one JSON-RPC string on a `connection`, optionally tracking
   cancellation via `server.cancel/make-tracker`. Returns a response, a
   CompletableFuture or nil for notifications. WebSocket supplies the same
   definition snapshot it uses for serialization, plus :open?,
   :accept-legacy? (called with the method) and an optional :dispatch-subscription
   function of [id invoke]."
  ([conn str-msg] (process conn str-msg nil))
  ([conn str-msg tracker]
   (process conn str-msg tracker (runtime/definition conn) nil))
  ([conn str-msg tracker {:keys [serde expose-error-messages?] :as definition} opts]
   (try
     (let [{:keys [item-type id] :as parsed} (rpc/parse-string str-msg serde expose-error-messages?)]
       (log/trace "Processing message of length:" (count str-msg))
       (try
         (pcatch (process-parsed conn definition parsed tracker opts)
                 recover-process-error item-type id)
         (catch Exception e (recover-process-error e item-type id))))
     (catch Exception e (recover-process-error e :pre-parse nil)))))

;; --- Line-delimited stdio --------------------------------------------------

(defn- serialize-stdio-response [serde response]
  (try
    (rpc/serialize-response serde response)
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
  (let [mb (::mcp/outbound-mailbox @conn)]
    (runtime/disconnect! conn)
    (when mb
      (h.subscriptions/close-stream! (:subscriptions (runtime/server conn)) mb)
      (mailbox/abort! mb)))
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
  (let [{:keys [write-string-fn detach-writer!]} (make-line-writer os)
        conn (connection server write-string-fn opts)
        ^BufferedReader reader (io/reader is :encoding "UTF-8")]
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

   EOF drains outstanding responses without waiting for cancelled requests'
   handler futures. An interrupt stops dispatch after the current read or handler returns.
   Shutdown drains responses; another interrupt cancels pending requests.
   Active writes finish before return. Both streams remain open for the caller."
  ([server ^InputStream is ^OutputStream os]
   (run server is os {}))
  ([server ^InputStream is ^OutputStream os opts]
   (let [ctx (make-run-context server is os opts)]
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
