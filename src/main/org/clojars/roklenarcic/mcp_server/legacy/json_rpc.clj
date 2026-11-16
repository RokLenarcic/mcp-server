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
  (:import (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap ConcurrentLinkedQueue TimeoutException)))

(def ^ConcurrentLinkedQueue client-req-queue
  "Queue for tracking client request timestamps and IDs for timeout management."
  (ConcurrentLinkedQueue.))

(def client-req-cnt
  "Atomic counter for generating unique request IDs."
  (atom 0))

(def ^ConcurrentHashMap client-req-pending
  "Map of pending client requests, keyed by [request-id session-key], where
  session-key is the HTTP session id (string) for Streamable HTTP transports
  or the session atom identity for stream/stdio transports.

  Composite keys prevent a response delivered on session B from completing a
  pending request that originated on session A."
  (ConcurrentHashMap.))

(def last-cleanup (atom 0))

(defn client-req-key
  "Builds the composite key used by `client-req-pending` for a request.

  Uses the HTTP session id (`::mcp/id`) when present, otherwise falls back to
  the session atom identity so non-HTTP transports (stdio, streams) still get
  a stable per-session key."
  [rpc-session id]
  [(long id) (or (::mcp/id @rpc-session) rpc-session)])

(defn cleanup-requests
  "Removes expired client requests from the queue and completes them with timeout errors.

  This function can be called by multiple threads and it still works correctly

   Parameters:
   - expire-ms: timeout in milliseconds after which requests are considered expired"
  [expire-ms]
  (let [t (System/currentTimeMillis)
        iter (.iterator ^ConcurrentLinkedQueue client-req-queue)
        expired-ts (- t expire-ms)
        expired-key (fn [[created-ts id session-key]]
                      (when (< created-ts expired-ts) [id session-key]))]
    ;; throttle to once per 500ms
    (when (= t (swap! last-cleanup #(if (= (quot % 500) (quot t 500)) % t)))
      (log/trace "Cleaning up client requests older than" expire-ms "ms")
      (loop [expired-count 0]
        (if-let [key (and (.hasNext iter) (expired-key (.next iter)))]
          (do
            (.remove iter)
            (when-let [fut (.remove client-req-pending key)]
              (log/debug "Timing out client request with key:" key)
              (.completeExceptionally ^CompletableFuture fut (TimeoutException. "Client Request Timed Out")))
            (recur (inc expired-count)))
          (when (> expired-count 0)
            (log/info "Cleaned up" expired-count "expired client requests")))))))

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
    (if-let [^CompletableFuture cb (.remove client-req-pending (client-req-key context id))]
      (do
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
  (let [{::mcp/keys [send-to-client serde]} @rpc-session
        id (swap! client-req-cnt inc)
        fut (proxy [CompletableFuture] []
              (cancel [interrupt-if-running]
                (when interrupt-if-running (cancel-handler id))
                (.completeExceptionally ^CompletableFuture this (CancellationException.))))
        req (?assoc {:jsonrpc "2.0" :id id :method method} :params params)
        [_ session-key :as pending-key] (client-req-key rpc-session id)
        encoded (rpc/json-serialize serde req)
        queue-entry [(System/currentTimeMillis) id session-key]]
    (log/debug "Sending request:" method "with id:" id "params:" (some? params))
    (.put client-req-pending pending-key fut)
    (.offer client-req-queue queue-entry)
    (try
      (send-to-client encoded)
      (catch Throwable e
        (.remove client-req-pending pending-key)
        (.remove client-req-queue queue-entry)
        (.completeExceptionally fut e)
        (throw e)))
    (log/debug "Request" id "queued, pending responses:" (.size client-req-pending))
    fut))
