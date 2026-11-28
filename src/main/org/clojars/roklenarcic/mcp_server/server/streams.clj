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
  (cond
    (= :client-resp (:method parsed)) false
    (era/modern-message? parsed) true
    (= :notification (:item-type parsed)) (nil? (::mcp/initialized? session-map))
    :else false))

(defn process
  "Processes a single JSON-RPC message string.

   Parameters:
   - session: the session atom containing server state and configuration
   - str-msg: the JSON-RPC message string to process

   Returns a JSON-RPC response object or CompletableFuture, or nil for notifications."
  [session str-msg]
  (let [recover (fn [e]
                  (log/error (rpc/unwrap-exception e) "Error during message processing")
                  (rpc/internal-error-response nil))]
    (try
      (let [{::mcp/keys [dispatch-table serde] :as session-map} @session
            parsed (rpc/parse-string str-msg serde)
            modern (modern? session-map parsed)
            {:keys [item-type method id params]} parsed
            version (era/meta-get (:_meta params) era/meta-protocol-version)
            error (cond
                    (and modern (some? version)
                         (not (and (era/modern-versions version) (era/version-enabled? session-map version))))
                    (c/unsupported-protocol-version (era/enabled-versions session-map) version)

                    (and (not modern) (not= "initialize" method) (not (era/legacy-enabled? session-map)))
                    (c/invalid-request {:supported (era/enabled-versions session-map)}
                                       "Legacy protocol versions are disabled"))]
        (log/trace "Processing message of length:" (count str-msg) "modern:" modern)
        (if (and error (not= :error item-type))
          (when (= :request item-type) (rpc/make-response error id))
          (pcatch (rpc/handle-parsed parsed (rpc/dispatch-for dispatch-table modern) session nil) recover)))
      (catch Exception e (recover e)))))

(defn run
  "Runs the MCP server using the provided streams for reading and writing
   JSON-RPC messages.

   Mutates `session-atom` by assoc-ing `::mcp/send-to-client` and
   installing a change-watcher. Both are removed when `run` returns.

   Parameters:
   - session-atom: atom containing the session state (from `server/make-session`)
   - is: InputStream to read JSON-RPC messages from
   - os: OutputStream to write JSON-RPC responses to
   - opts: options map containing:
      - :client-req-timeout-ms: timeout in milliseconds for client requests (default: 120000)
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
  [session-atom ^InputStream is ^OutputStream os {:keys [client-req-timeout-ms max-line-bytes]}]
  (let [line-limit (bounded/validate-limit :max-line-bytes max-line-bytes)
        mutex (Object.)
        writer (io/writer os :encoding "UTF-8")
        write-string-fn (fn [json-str]
                          (log/trace "Writing response to stream:" json-str)
                          (locking mutex
                            (doto writer
                              (.write ^String json-str)
                              (.write (int \newline))
                              (.flush))
                            nil))
        read-line! (if line-limit
                     (bounded/utf8-line-reader is line-limit)
                     (let [^BufferedReader reader (io/reader is :encoding "UTF-8")]
                       #(.readLine reader)))
        timeout-ms (or client-req-timeout-ms 120000)
        ;; Drain gate: the phaser starts with 1 party — the sentinel for the run
        ;; loop itself. Each async write future adds a party via .register before
        ;; it is submitted, and removes it via .arriveAndDeregister in its
        ;; .whenComplete callback (fired on both success and error, so it never
        ;; throws). Phase 0 cannot advance until every registered party has
        ;; arrived, which means the sentinel party prevents premature completion
        ;; even if all in-flight write futures finish before the loop exits.
        ^Phaser phaser (Phaser. 1)]
    (swap! session-atom assoc ::mcp/send-to-client write-string-fn)
    (add-watch session-atom ::watcher l.client/change-watcher)
    (log/debug "Starting MCP server main loop with timeout:" timeout-ms "ms")
    (try
      (loop []
        (if-let [msg (read-line!)]
          (do (l.rpc/cleanup-requests timeout-ms)
              (let [write-fut (papply (process session-atom msg)
                                      (fn [response]
                                        (when response
                                          (let [json-response (rpc/json-serialize (mcp/serde @session-atom) response)]
                                            (log/trace "Sending response of length:" (count json-response))
                                            (write-string-fn json-response)))))]
                (when (instance? CompletableFuture write-fut)
                  ;; Register before attaching the callback so the party count
                  ;; is incremented before the future can complete and decrement it.
                  (.register phaser)
                  (.whenComplete ^CompletableFuture write-fut
                                 (reify java.util.function.BiConsumer
                                   (accept [_ _ _] (.arriveAndDeregister phaser))))))
              (recur))
          (log/info "EOF reached, stopping server")))
      (catch clojure.lang.ExceptionInfo e
        (if (= :max-line-bytes (::bounded/limit-exceeded (ex-data e)))
          (log/warn "Stdio input line exceeded" line-limit "bytes; stopping server")
          (throw e)))
      (catch InterruptedException _
        (log/info "Stream server interrupted, stopping..."))
      (catch ClosedByInterruptException _
        (log/info "Stream server interrupted (channel closed), stopping..."))
      (finally
        (remove-watch session-atom ::watcher)
        ;; Prevent queued listen handlers from opening after close-all. They
        ;; resolve the sender while holding this same registry lock.
        (if-let [registry (::mcp/subscriptions @session-atom)]
          (locking registry (swap! session-atom dissoc ::mcp/send-to-client))
          (swap! session-atom dissoc ::mcp/send-to-client))
        ;; End open subscriptions/listen streams, so they don't hold up the drain.
        (some-> (::mcp/subscriptions @session-atom) h.subscriptions/close-all)
        ;; Release the sentinel party. If all write futures have already
        ;; completed this causes the phaser to terminate; otherwise
        ;; awaitAdvance blocks until the last write future deregisters.
        (.arriveAndDeregister phaser)
        (.awaitAdvance phaser 0)))))
