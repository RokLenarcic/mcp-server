(ns org.clojars.roklenarcic.mcp-server.legacy.json-rpc
  "Server-to-client JSON-RPC requests (legacy protocol versions only).

  Under MCP 2025-11-25 and earlier the server can send requests to the client
  (roots/list, sampling/createMessage, elicitation/create) and correlate the
  client's responses. MCP 2026-07-28 replaces this with Multi Round-Trip
  Requests, so this machinery is only reachable from legacy sessions."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (java.util Map$Entry)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap TimeUnit TimeoutException)
           (java.util.function BiFunction)))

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

(def ^:private ^ConcurrentHashMap session-pending-counts
  "Per-session count of pending server-to-client requests in `client-req-pending`."
  (ConcurrentHashMap.))

(def last-cleanup (atom 0))

(defn- inc-session-pending! [sk]
  (.compute session-pending-counts sk
            (reify BiFunction
              (apply [_ _ v]
                (inc (long (or v 0)))))))

(defn- dec-session-pending! [sk]
  (.compute session-pending-counts sk
            (reify BiFunction
              (apply [_ _ v]
                (when (and v (> (long v) 1))
                  (dec (long v)))))))

(defn- put-pending! [k entry]
  ;; Count before publishing so teardown cannot miss a visible entry.
  (inc-session-pending! (second k))
  (when (some? (.put client-req-pending k entry))
    (dec-session-pending! (second k))))

(defn- remove-pending!
  ([k]
   (when-let [removed (.remove client-req-pending k)]
     (dec-session-pending! (second k))
     removed))
  ([k entry]
   (when (.remove client-req-pending k entry)
     (dec-session-pending! (second k))
     true)))

(defn session-key
  "Returns the stable per-session key used for tracking pending client requests."
  [rpc-session]
  (or (::mcp/id @rpc-session) rpc-session))

(defn has-pending-requests?
  "Returns true when `rpc-session` has at least one pending server-to-client request."
  [rpc-session]
  (boolean
   (when (and rpc-session (not (.isEmpty client-req-pending)))
     (when-let [n (.get session-pending-counts (session-key rpc-session))]
       (pos? (long n))))))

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

(defn- fail-request! [key entry error]
  (when (remove-pending! key entry)
    (.completeExceptionally (pending-future entry) error)))

(defn- schedule-timeout! [key entry timeout-ms]
  (let [^CompletableFuture fut (pending-future entry)
        timer (.orTimeout (CompletableFuture.) (long timeout-ms) TimeUnit/MILLISECONDS)]
    ;; Completing the request can run application callbacks. Keep that off the timer thread.
    (.exceptionallyAsync timer (fn [_]
                                 (fail-request! key entry (TimeoutException. "Client Request Timed Out"))
                                 nil))
    (.whenComplete fut (fn [_ _] (.complete timer nil)))))

(defn- expired? [entry ^long now expire-ms]
  (when (instance? PendingRequest entry)
    (let [^PendingRequest pr entry
          deadline (or (:deadline-ms pr)
                       (when expire-ms (+' (:created-ms pr) (long expire-ms))))]
      (and deadline (<= deadline now)))))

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
   (when-not (.isEmpty client-req-pending)
     (let [t (System/currentTimeMillis)]
       ;; throttle to once per 500ms
       (when (= t (swap! last-cleanup #(if (= (quot % 500) (quot t 500)) % t)))
         (log/trace "Cleaning up expired client requests")
         (let [expired-count (volatile! 0)]
           (run! (fn [^Map$Entry e]
                   (let [k (.getKey e)
                         v (.getValue e)]
                     (when (and (expired? v t expire-ms) (remove-pending! k v))
                       (vswap! expired-count inc)
                       (log/debug "Timing out client request with key:" k)
                       (.completeExceptionally (pending-future v) (TimeoutException. "Client Request Timed Out")))))
                 (.entrySet client-req-pending))
           (when (pos? @expired-count)
             (log/info "Cleaned up" @expired-count "expired client requests"))))))))

(defn fail-session-requests!
  "Fails and removes all pending client requests belonging to `rpc-session`
   (e.g. when a legacy HTTP session is deleted or a stream server shuts down)."
  ([rpc-session] (fail-session-requests! rpc-session "Session closed"))
  ([rpc-session message]
   (when (has-pending-requests? rpc-session)
     (let [sk (session-key rpc-session)]
       (run! (fn [^Map$Entry e]
               (let [k (.getKey e)]
                 (when (= sk (second k))
                   (fail-request! k (.getValue e) (ex-info message {:type :session-closed})))))
             (.entrySet client-req-pending))))))

(defn- complete-client-response! [entry {:keys [id error result] :as params}]
  (let [^CompletableFuture cb (pending-future entry)
        error-response? (contains? params :error)]
    (log/debug "Handling client response for id:" id "error:" error-response?)
    (if error-response?
      (let [{:keys [code message data]} (when (map? error) error)
            message (if (string? message) message "Malformed client error response")]
        (.completeExceptionally cb (ex-info message {:code code :type :jsonrpc-client-error :data data})))
      (.complete cb result))
    nil))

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
  [context _ {:keys [id] :as params}]
  (if (or (nil? params) (not (number? id)))
    (log/debug "Ignoring client response with missing id")
    (if-let [entry (remove-pending! (client-req-key context id))]
      (complete-client-response! entry params)
      (log/debug "Ignoring client response for unknown or wrong-session id:" id
                 "(no pending request for this session)"))))

(defn- make-cancellable-future [pending-key id cancel-handler]
  (proxy [CompletableFuture] []
    (cancel [interrupt-if-running]
      (let [transitioned? (.completeExceptionally ^CompletableFuture this (CancellationException.))]
        (when transitioned?
          (remove-pending! pending-key)
          (when (and interrupt-if-running cancel-handler)
            (cancel-handler id)))
        transitioned?))))

(defn- dispatch-pending-request! [send-to-client encoded pending-key entry id timeout-ms]
  (try
    (when timeout-ms
      (schedule-timeout! pending-key entry timeout-ms))
    (send-to-client encoded)
    (log/debug "Request" id "queued, pending responses:" (.size client-req-pending))
    (catch Throwable e
      (fail-request! pending-key entry e)
      (throw e))))

(defn send-request
  "Sends a request to the client and returns a CompletableFuture for the response.

   Parameters:
   - rpc-session: the session atom
   - method: request method name
   - params: (optional) request parameters
   - cancel-handler: handler function when cancel method is called on returned future

   Returns a CompletableFuture for the client's response. A configured
   `::mcp/timeout-ms` applies even if no more messages arrive."
  [rpc-session method params cancel-handler]
  (let [{:keys [serde] ::mcp/keys [send-to-client timeout-ms]} @rpc-session
        id (swap! client-req-cnt inc)
        pending-key (client-req-key rpc-session id)
        encoded (ser/serialize serde (?assoc {:jsonrpc "2.0" :id id :method method} :params params))
        now (System/currentTimeMillis)
        deadline (when timeout-ms (+' now (long timeout-ms)))
        fut (make-cancellable-future pending-key id cancel-handler)
        entry (->PendingRequest fut now deadline)]
    (log/debug "Sending request:" method "with id:" id "params:" (some? params))
    (put-pending! pending-key entry)
    ;; Teardown can clear the sender and sweep pending requests during serialization.
    (if (and send-to-client (identical? send-to-client (::mcp/send-to-client @rpc-session)))
      (dispatch-pending-request! send-to-client encoded pending-key entry id timeout-ms)
      (fail-request! pending-key entry (ex-info "Session closed" {:type :session-closed})))
    fut))
