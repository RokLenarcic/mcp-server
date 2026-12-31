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
            [org.clojars.roklenarcic.mcp-server.server.background :as background]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc wire-id-key]])
  (:import (java.util Map$Entry)
           (java.util.concurrent CancellationException CompletableFuture ConcurrentHashMap TimeoutException)
           (java.util.concurrent.atomic AtomicBoolean AtomicLong)))

(def ^:private ^AtomicLong client-req-cnt
  "Atomic counter for generating unique request IDs."
  (AtomicLong. 0))

(defn- pending-map
  "Returns the session's pending client-request map, or nil if none has been
   allocated yet."
  ^ConcurrentHashMap [rpc-session]
  (when rpc-session
    (::mcp/client-pending @rpc-session)))

(defn- ensure-pending-map
  "Returns the session's pending client-request map, allocating it lazily so
   each session atom owns its own pending requests."
  ^ConcurrentHashMap [rpc-session]
  (or (::mcp/client-pending @rpc-session)
      (::mcp/client-pending
       (swap! rpc-session
              (fn [s]
                (if (::mcp/client-pending s)
                  s
                  (assoc s ::mcp/client-pending (ConcurrentHashMap.))))))))

(defn has-pending-requests?
  "Returns true when `rpc-session` has at least one pending server-to-client request."
  [rpc-session]
  (boolean
   (when-let [^ConcurrentHashMap pending (pending-map rpc-session)]
     (not (.isEmpty pending)))))

(defn- fail-request! [^ConcurrentHashMap pending req-key finish! error]
  (when (.remove pending req-key finish!)
    (finish! :error error nil)))

(defn- schedule-timeout!
  "Runs expire! with a TimeoutException after timeout seconds unless fut completes first."
  [server ^CompletableFuture fut timeout expire!]
  (when (and timeout (not (.isDone fut)))
    (background/schedule-until! server fut timeout
                                #(expire! (TimeoutException. "Client Request Timed Out")))))

(defn fail-session-requests!
  "Fails and removes all pending client requests belonging to `rpc-session`
   (e.g. when a legacy HTTP session is deleted or a stream server shuts down)."
  ([rpc-session] (fail-session-requests! rpc-session "Session closed"))
  ([rpc-session message]
   (when-let [^ConcurrentHashMap pending (pending-map rpc-session)]
     (when-not (.isEmpty pending)
       (run! (fn [^Map$Entry e]
               (fail-request! pending (.getKey e) (.getValue e) (ex-info message {:type :session-closed})))
             (.entrySet pending))))))

(defn- client-response-error [{:keys [error] :as params}]
  (if (contains? params :result)
    (ex-info "Malformed client response: both result and error are present" {:type :jsonrpc-client-error})
    (let [{:keys [code message data]} (when (map? error) error)
          message (if (string? message) message "Malformed client error response")]
      (ex-info message {:code code :type :jsonrpc-client-error :data data}))))

(defn handle-client-response
  "Handles responses from the client to our requests.

   Parameters:
   - request: dispatch request with the session owning the pending client-request map
   - params: response parameters containing :error, :result, and :id

   The pending future is looked up in this session's map by normalized `:id`.
   The following cases are tolerated and ignored (returning nil, which the HTTP
   transport maps to 202 No Content):
   - missing or non-integer `:id` (server-issued IDs are integers)
   - `:id` that does not correspond to any pending server-initiated request
     on this session

   Returns nil (this is a notification-shaped handler)."
  [{context :session} {:keys [id] :as params}]
  (if-not (integer? id)
    (log/debug "Ignoring client response with missing or non-integer id")
    (if-let [finish! (when-let [^ConcurrentHashMap pending (pending-map context)]
                       (.remove pending (wire-id-key id)))]
      (do (finish! :response params nil)
          nil)
      (log/debug "Ignoring client response for unknown or wrong-session id:" id
                 "(no pending request for this session)"))))

(defn- resolve-response [transform {:keys [id result] :as params}]
  (let [error-response? (contains? params :error)]
    (log/debug "Handling client response for id:" id "error:" error-response?)
    (cond
      error-response? [false (client-response-error params)]
      transform (try [true (transform result)]
                     (catch Throwable t [false t]))
      :else [true result])))

(defn- make-request-future [^ConcurrentHashMap pending req-key notify-cancel! cleanup! transform]
  (let [claimed? (AtomicBoolean. false)
        callback (volatile! notify-cancel!)
        finish-ref (volatile! nil)
        ^CompletableFuture app
        (proxy [CompletableFuture] []
          (cancel [interrupt-if-running]
            (let [^CompletableFuture this this
                  finish! @finish-ref]
              (if (and finish! (not (.isDone this))
                       (finish! :cancel (boolean interrupt-if-running) (CancellationException.)))
                (.isCancelled this)
                false))))
        ;; Run cleanup and any cancellation notification on the thread that claims
        ;; completion before completing `app`, because completing `app` can synchronously
        ;; finish the enclosing HTTP POST SSE stream.
        finish! (fn self [kind a b]
                  (if (.compareAndSet claimed? false true)
                    (let [cancel! (when (and (= :cancel kind) a) @callback)]
                      (try
                        ;; Detach the consumer future before cleanup can trigger a competing cancel.
                        (vreset! finish-ref nil)
                        (vreset! callback nil)
                        (.remove pending req-key self)
                        (when cleanup! (cleanup!))
                        (when cancel!
                          (try (cancel!)
                               (catch Exception e
                                 (log/debug e "Failed to notify client of cancellation"))))
                        (finally
                          (case kind
                            :response (let [[ok? out] (resolve-response transform a)]
                                        (if ok?
                                          (.complete app out)
                                          (.completeExceptionally app out)))
                            :error (.completeExceptionally app a)
                            :cancel (.completeExceptionally app b))))
                      true)
                    false))]
    (vreset! finish-ref finish!)
    [finish! app]))

(defn- dispatch-pending-request!
  [server send-to-client encoded ^ConcurrentHashMap pending req-key finish! ^CompletableFuture app timeout]
  (try
    (schedule-timeout! server app timeout #(finish! :cancel true %))
    ;; Accepted race: teardown may fail the future after the transport check
    ;; but before this send. Any late response is ignored.
    (send-to-client encoded)
    (log/debug "Request" req-key "queued, pending responses:" (.size pending))
    (catch Throwable e
      (fail-request! pending req-key finish! e)
      (throw e))))

(defn send-request
  "Sends a request to the client and returns a CompletableFuture for the response.

   Parameters:
   - rpc-session: the session atom
   - sender: optional exchange-specific sender for a legacy HTTP POST
   - method: request method name
   - params: (optional) request parameters
   - timeout: timeout in seconds, or nil to disable
   - opts: optional map of {:on-done fn :transform fn} where :on-done runs once
     before completion and :transform maps a successful client result before
     completing the future

   `cancel(true)` and request timeout attempt to send `notifications/cancelled`
   before completing the future. The timeout applies even if no more messages arrive."
  ([rpc-session method params timeout]
   (send-request rpc-session nil method params timeout nil))
  ([rpc-session sender method params timeout]
   (send-request rpc-session sender method params timeout nil))
  ([rpc-session sender method params timeout {:keys [on-done transform]}]
   (let [serde (:serde (runtime/definition rpc-session))
         send-to-client (::mcp/send-to-client @rpc-session)
         id (.incrementAndGet client-req-cnt)
         req-key (wire-id-key id)
         encoded (ser/serialize serde (?assoc {:jsonrpc "2.0" :id id :method method} :params params))
         notify-cancel! (bound-fn []
                          (rpc/send-notification rpc-session sender "notifications/cancelled" {:requestId id}))
         pending (ensure-pending-map rpc-session)
         [finish! app] (make-request-future pending req-key notify-cancel! on-done transform)]
     (log/debug "Sending request:" method "with id:" id "params:" (some? params))
     (.put pending req-key finish!)
     ;; Teardown can clear the session transport during serialization, even
     ;; when a request-specific sender is available.
     (if (and send-to-client (identical? send-to-client (::mcp/send-to-client @rpc-session)))
       (dispatch-pending-request! (runtime/server rpc-session) (or sender send-to-client) encoded pending req-key finish! app timeout)
       (fail-request! pending req-key finish! (ex-info "Session closed" {:type :session-closed})))
     app)))
