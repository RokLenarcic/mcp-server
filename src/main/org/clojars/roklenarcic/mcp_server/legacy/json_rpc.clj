(ns org.clojars.roklenarcic.mcp-server.legacy.json-rpc
  "Server-to-client JSON-RPC requests (legacy protocol versions only).

  Under MCP 2025-11-25 and earlier the server can send requests to the client
  (roots/list, sampling/createMessage, elicitation/create) and correlate the
  client's responses. MCP 2026-07-28 replaces this with Multi Round-Trip
  Requests, so this machinery is only reachable from legacy sessions."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc wire-id-key]])
  (:import (java.util Map$Entry)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap TimeUnit TimeoutException)))

(def client-req-cnt
  "Atomic counter for generating unique request IDs."
  (atom 0))

(def ^ConcurrentHashMap client-req-pending
  "Map of pending client requests, keyed by [request-id session-key], where
  session-key is the session ID across all transports.

  Values are the response CompletableFutures.

  Composite keys prevent a response delivered on session B from completing a
  pending request that originated on session A."
  (ConcurrentHashMap.))

(def ^:private ^ConcurrentHashMap session-pending-counts
  "Per-session count of pending server-to-client requests in `client-req-pending`."
  (ConcurrentHashMap.))

(defn- inc-session-pending! [sk]
  (.compute session-pending-counts sk (fn [_ v] (inc (long (or v 0))))))

(defn- dec-session-pending! [sk]
  (.compute session-pending-counts sk
            (fn [_ v] (when (and v (> (long v) 1)) (dec (long v))))))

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

  Uses the session ID (`::mcp/id`), falling back to atom identity for
  manually constructed sessions without an ID."
  [rpc-session id]
  [(wire-id-key id) (session-key rpc-session)])

(defn- fail-request! [key ^CompletableFuture fut error]
  (when (remove-pending! key fut)
    (.completeExceptionally fut error)))

(defn- cancel-pending! [key ^CompletableFuture fut error cancel!]
  ;; Claim the request before notifying the peer. Completing the future can
  ;; synchronously finish the enclosing HTTP POST and close its SSE stream.
  (boolean
   (when (remove-pending! key fut)
     (try
       (when cancel! (cancel! (first key)))
       (catch Exception e (log/debug e "Failed to notify client of cancellation"))
       (finally (.completeExceptionally fut error)))
     true)))

(defn schedule-timeout!
  "Runs expire! with a TimeoutException after timeout seconds unless fut completes first."
  [^CompletableFuture fut timeout expire!]
  (when (and timeout (not (.isDone fut)))
    ;; Completing the request can run application callbacks. Keep that off the timer thread.
    (let [timer (.orTimeout (CompletableFuture.) (long timeout) TimeUnit/SECONDS)]
      (.exceptionallyAsync timer (fn [_]
                                   (expire! (TimeoutException. "Client Request Timed Out"))
                                   nil))
      (.whenComplete fut (fn [_ _] (.complete timer nil))))))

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

(defn- complete-client-response! [^CompletableFuture cb {:keys [id error result] :as params}]
  (let [error-response? (contains? params :error)]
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
   - missing or non-integer `:id` (server-issued IDs are integers)
   - `:id` that does not correspond to any pending server-initiated request
   - `:id` that corresponds to a request issued on a different session

   Returns nil (this is a notification-shaped handler)."
  [context _ {:keys [id] :as params}]
  (if-not (integer? id)
    (log/debug "Ignoring client response with missing or non-integer id")
    (if-let [entry (remove-pending! (client-req-key context id))]
      (complete-client-response! entry params)
      (log/debug "Ignoring client response for unknown or wrong-session id:" id
                 "(no pending request for this session)"))))

(defn- make-cancellable-future [pending-key cancel-handler]
  (let [callback (volatile! cancel-handler)
        fut (proxy [CompletableFuture] []
              (cancel [interrupt-if-running]
                (cancel-pending! pending-key this (CancellationException.)
                                 (when interrupt-if-running @callback))))]
    ;; A caller may also complete the returned future directly (e.g. orTimeout).
    ;; Drop its pending entry and any captured request bindings in that case too.
    (.whenComplete ^CompletableFuture fut
                   (fn [_ _]
                     (vreset! callback nil)
                     (remove-pending! pending-key fut)))
    fut))

(defn- dispatch-pending-request! [send-to-client encoded pending-key fut timeout cancel!]
  (try
    (schedule-timeout! fut timeout #(cancel-pending! pending-key fut % cancel!))
    (send-to-client encoded)
    (log/debug "Request" (first pending-key) "queued, pending responses:" (.size client-req-pending))
    (catch Throwable e
      (fail-request! pending-key fut e)
      (throw e))))

(defn send-request
  "Sends a request to the client and returns a CompletableFuture for the response.

   Parameters:
   - rpc-session: the session atom
   - sender: optional exchange-specific sender for a legacy HTTP POST
   - method: request method name
   - params: (optional) request parameters
   - cancel-handler: called with the request ID on cancel(true) or timeout
   - timeout: timeout in seconds, or nil to disable

   The timeout applies even if no more messages arrive."
  ([rpc-session method params cancel-handler timeout]
   (send-request rpc-session nil method params cancel-handler timeout))
  ([rpc-session sender method params cancel-handler timeout]
   (let [serde (:serde (runtime/definition rpc-session))
         send-to-client (::mcp/send-to-client @rpc-session)
         id (swap! client-req-cnt inc)
         pending-key (client-req-key rpc-session id)
         encoded (ser/serialize serde (?assoc {:jsonrpc "2.0" :id id :method method} :params params))
         cancel! (some-> cancel-handler bound-fn*)
         fut (make-cancellable-future pending-key cancel!)]
     (log/debug "Sending request:" method "with id:" id "params:" (some? params))
     (put-pending! pending-key fut)
     ;; Teardown can clear the session transport during serialization, even
     ;; when a request-specific sender is available.
     (if (and send-to-client (identical? send-to-client (::mcp/send-to-client @rpc-session)))
       (dispatch-pending-request! (or sender send-to-client) encoded pending-key fut timeout cancel!)
       (fail-request! pending-key fut (ex-info "Session closed" {:type :session-closed})))
     fut)))
