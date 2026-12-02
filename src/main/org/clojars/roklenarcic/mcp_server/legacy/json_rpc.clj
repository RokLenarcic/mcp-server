(ns org.clojars.roklenarcic.mcp-server.legacy.json-rpc
  "Server-to-client JSON-RPC requests (legacy protocol versions only).

  Under MCP 2025-11-25 and earlier the server can send requests to the client
  (roots/list, sampling/createMessage, elicitation/create) and correlate the
  client's responses. MCP 2026-07-28 replaces this with Multi Round-Trip
  Requests, so this machinery is only reachable from legacy sessions."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (java.util Map$Entry)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap TimeoutException)))

(defrecord PendingRequest [^CompletableFuture fut ^long created-ms deadline-ms])

(def ^:private default-timeout-ms 120000)

(def client-req-cnt
  "Atomic counter for generating unique request IDs."
  (atom 0))

(def ^ConcurrentHashMap client-req-pending
  "Map of pending client requests, keyed by [request-id session-key], where
  session-key is the HTTP session id (string) for Streamable HTTP transports
  or the session atom identity for stream/stdio transports.

  Values are PendingRequest records holding the response CompletableFuture,
  creation timestamp, and optional per-request deadline timestamp.

  Composite keys prevent a response delivered on session B from completing a
  pending request that originated on session A."
  (ConcurrentHashMap.))

(def last-cleanup (atom 0))

(defn session-key
  "Returns the stable per-session key used for tracking pending client requests."
  [rpc-session]
  (or (::mcp/id @rpc-session) rpc-session))

(defn client-req-key
  "Builds the composite key used by `client-req-pending` for a request.

  Uses the HTTP session id (`::mcp/id`) when present, otherwise falls back to
  the session atom identity so non-HTTP transports (stdio, streams) still get
  a stable per-session key."
  [rpc-session id]
  [(long id) (session-key rpc-session)])

(defn- pending-future ^CompletableFuture [entry]
  (if (instance? PendingRequest entry)
    (:fut ^PendingRequest entry)
    entry))

(defn- expired? [entry ^long now expire-ms]
  (when (instance? PendingRequest entry)
    (let [^PendingRequest pr entry
          deadline (or (:deadline-ms pr)
                       (when expire-ms (+ (:created-ms pr) (long expire-ms))))]
      (and deadline (<= (long deadline) now)))))

(defn cleanup-requests
  "Removes expired pending client requests and completes them with timeout errors.

  Each pending request carries its own deadline derived from its session's
  `::mcp/timeout-ms` so servers with different timeouts do not cross-timeout
  each other. Entries created without a session timeout fall back to `expire-ms`.

  This function can be called concurrently by multiple threads.

   Parameters:
   - expire-ms: fallback timeout in milliseconds for entries without an explicit deadline"
  ([] (cleanup-requests default-timeout-ms))
  ([expire-ms]
   (let [t (System/currentTimeMillis)]
     ;; throttle to once per 500ms
     (when (= t (swap! last-cleanup #(if (= (quot % 500) (quot t 500)) % t)))
       (log/trace "Cleaning up expired client requests")
       (let [expired-count (volatile! 0)]
         (doseq [^Map$Entry e (.entrySet client-req-pending)]
           (let [k (.getKey e)
                 v (.getValue e)]
             (when (expired? v t expire-ms)
               (when (.remove client-req-pending k v)
                 (vswap! expired-count inc)
                 (log/debug "Timing out client request with key:" k)
                 (.completeExceptionally (pending-future v) (TimeoutException. "Client Request Timed Out"))))))
         (when (pos? @expired-count)
           (log/info "Cleaned up" @expired-count "expired client requests")))))))

(defn fail-session-requests!
  "Fails and removes all pending client requests belonging to `rpc-session`
   (e.g. when a legacy HTTP session is deleted or a stream server shuts down)."
  ([rpc-session] (fail-session-requests! rpc-session "Session closed"))
  ([rpc-session message]
   (let [sk (session-key rpc-session)]
     (doseq [^Map$Entry e (.entrySet client-req-pending)]
       (let [k (.getKey e)
             v (.getValue e)]
         (when (= sk (second k))
           (when (.remove client-req-pending k v)
             (.completeExceptionally (pending-future v)
                                     (ex-info message {:type :session-closed})))))))))

(defn handle-client-response
  "Handles responses from the client to our requests.

   Parameters:
   - context: the session atom — used to derive the composite pending-key
   - _req-meta: unused
   - params: response parameters containing :error, :result, and :id

   The pending future is looked up by `[id session-key]`. The following cases
   are tolerated and ignored (returning nil, which the HTTP transport maps to
   202 No Content):
   - missing or non-numeric `:id` (malformed client response)
   - `:id` that does not correspond to any pending server-initiated request
   - `:id` that corresponds to a request issued on a different session

   Returns nil (this is a notification-shaped handler)."
  [context _ {:keys [error result id] :as params}]
  (if
   (or (nil? params) (nil? id) (not (number? id)))
    (log/debug "Ignoring client response with missing id")
    (if-let [entry (.remove client-req-pending (client-req-key context id))]
      (let [^CompletableFuture cb (pending-future entry)]
        (log/debug "Handling client response for id:" id "error:" (some? error))
        (if-let [{:keys [code message data]} error]
          (do (log/debug "Client responded with error - code:" code "message:" message)
              (.completeExceptionally cb (ex-info message {:code code :type :jsonrpc-client-error :data data})))
          (do (log/debug "Client responded with success result")
              (.complete cb result)))
        nil)
      (log/debug "Ignoring client response for unknown or wrong-session id:" id
                 "(no pending request for this session)"))))

(defn send-request
  "Sends a request to the client and returns a CompletableFuture for the response.

   Parameters:
   - rpc-session: the session atom
   - method: request method name
   - params: (optional) request parameters
   - cancel-handler: handler function when cancel method is called on returned future

   Returns a CompletableFuture that will complete with the client's response."
  [rpc-session method params cancel-handler]
  (let [{::mcp/keys [send-to-client serde timeout-ms]} @rpc-session
        id (swap! client-req-cnt inc)
        pending-key (client-req-key rpc-session id)
        req (?assoc {:jsonrpc "2.0" :id id :method method} :params params)
        encoded (rpc/json-serialize serde req)
        now (System/currentTimeMillis)
        deadline (when timeout-ms (+ now (long timeout-ms)))
        fut (proxy [CompletableFuture] []
              (cancel [interrupt-if-running]
                (let [transitioned? (.completeExceptionally ^CompletableFuture this (CancellationException.))]
                  (when transitioned?
                    (.remove client-req-pending pending-key)
                    (when (and interrupt-if-running cancel-handler)
                      (cancel-handler id)))
                  transitioned?)))
        entry (->PendingRequest fut now deadline)]
    (log/debug "Sending request:" method "with id:" id "params:" (some? params))
    (.put client-req-pending pending-key entry)
    (try
      (send-to-client encoded)
      (catch Throwable e
        (.remove client-req-pending pending-key entry)
        (.completeExceptionally fut e)
        (throw e)))
    (log/debug "Request" id "queued, pending responses:" (.size client-req-pending))
    fut))
