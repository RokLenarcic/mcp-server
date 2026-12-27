(ns org.clojars.roklenarcic.mcp-server.json-rpc
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as p]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc]])
  (:import (clojure.lang IDeref)
           (java.util.concurrent CompletableFuture)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn base-session
  "Creates the base server definition with an empty handler registry."
  [server-info serde dispatch]
  {:server-info server-info
   :serde serde
   :dispatch dispatch
   :handlers {}
   ::mcp/logging-level (:logging server-info)})

;; --- Dispatch ---------------------------------------------------------------

(defrecord Dispatch [legacy modern legacy-middleware modern-middleware warm-handlers])

(defn dispatch
  "Creates a Dispatch record with `:legacy` and `:modern` tables, retaining
   per-era middleware stacks for `server/assoc-method` and
   `server/assoc-notification`, and warm lazy-handler entries."
  ([legacy modern]
   (->Dispatch legacy modern [] [] []))
  ([legacy modern legacy-middleware modern-middleware warm-handlers]
   (->Dispatch legacy modern (vec legacy-middleware) (vec modern-middleware) (vec warm-handlers))))

(defn dispatch?
  "True if x is a two-era Dispatch (as opposed to a plain dispatch table map)."
  [x]
  (instance? Dispatch x))

(defn ^:no-doc  dispatch-entry
  "A bare legacy handler accepts both requests and notifications."
  [entry]
  (if (vector? entry) entry [entry nil]))

(defn dispatch-for
  "Returns the dispatch table for the era. `dispatch` is a Dispatch record or a
  plain map (treated as a legacy-only table, with an empty modern table)."
  [dispatch modern?]
  (if (dispatch? dispatch)
    (if modern? (:modern dispatch) (:legacy dispatch))
    (when-not modern? dispatch)))

(defn resolve-method
  "Resolves a parsed method against a dispatch table of bare handlers or
   [handler type] pairs. Type is :request, :notification, or nil for either.
   A bare handler is equivalent to [handler nil].

   Returns:
   - the handler function when it should be invoked
   - a JSONRPCError when a request should fail before dispatch
     (method not found, or a notification method called with an id)
   - nil when a notification should be ignored without calling a handler"
  [dispatch-table item-type method]
  (if-let [entry (get dispatch-table method)]
    (let [[handler kind] (dispatch-entry entry)]
      (cond
        (or (nil? kind) (= kind item-type)) handler
        (= :request item-type) (c/invalid-request (format "Method '%s' is a notification and must not have an id." method))
        :else nil))
    (when (= :request item-type)
      (c/method-not-found method))))

(defn make-error-response
  "Creates a JSON-RPC error response, omitting nil data."
  ([error-code message id] (make-error-response error-code message nil id))
  ([error-code message data id]
   {:jsonrpc "2.0"
    :error (?assoc {:code error-code :message message} :data data)
    :id id}))

(defn make-response
  "Wraps a result or JSONRPCError in a JSON-RPC response."
  [result id]
  (if (instance? JSONRPCError result)
    (make-error-response (:code result) (:message result) (:data result) id)
    {:jsonrpc "2.0" :result result :id id}))

(defn duplicate-id-response [id]
  (make-response (c/invalid-request "Request ID already in use") id))

(def ^:private internal-error-message "Internal server error")

(util/defalias unwrap-exception util/unwrap-exception)

(defn ^:no-doc recoverable?
  "Nested data can exhaust the stack during validation or rendering even
   after parsing succeeded. Only recover from this Error at RPC boundaries."
  [cause]
  (or (instance? Exception cause) (ser/stack-overflow? cause)))

(defn ^:no-doc recoverable-cause [error]
  (let [cause (unwrap-exception error)]
    (if (recoverable? cause) cause (throw cause))))

(defn internal-error-response
  "Creates a generic JSON-RPC internal error response. If supplied, the cause
   is logged but not included in the response."
  ([id] (make-error-response p/INTERNAL_ERROR internal-error-message id))
  ([id error]
   (let [cause (recoverable-cause error)]
     (log/error cause "Failed to produce JSON-RPC response")
     (internal-error-response id))))

(defn serialize-response
  "Serializes a response, falling back to a minimal internal error if result
   serialization fails. Both attempts happen before any transport write."
  ([serde response] (serialize-response serde response (:id response)))
  ([serde response id]
   (try
     (ser/serialize serde response)
     (catch Throwable e
       (ser/serialize serde (internal-error-response id e))))))

(defn- expose-error-messages? [server]
  (mcp/expose-error-messages? (if (instance? IDeref server) @server server)))

(defn- exception-error [cause expose-message?]
  (c/internal-error (or (when (true? expose-message?) (not-empty (ex-message cause)))
                        internal-error-message)))

(defn wrap-error
  "Recovers from handler exceptions, logs their causes at `logging-level`
   (debug for cancelled requests), and returns
   JSON-RPC internal errors. The optional `:expose-message?` boolean overrides
   the server's `mcp/expose-error-messages?` setting for this handler."
  ([handler logging-level] (wrap-error handler logging-level nil))
  ([handler logging-level options]
   (fn error-middleware [{:keys [server lifecycle] :as request} params]
     (let [recover (fn [e]
                     (let [cause (recoverable-cause e)]
                       (log/logp (if (cancel/cancellation-claimed? lifecycle) :debug logging-level)
                                 cause "Error in handler")
                       (exception-error cause (get options :expose-message? (expose-error-messages? server)))))]
       (try
         (util/pcatch (handler request params) recover)
         (catch Throwable e (recover e)))))))

(defn- busy [reason]
  (c/->JSONRPCError 429 "Too many concurrent requests. Retry after outstanding requests finish."
                    {:reason reason :retryable true}))

(def ^:no-doc executor-rejected (busy "executor_rejected"))
(def ^:no-doc queue-full (busy "queue_full"))

(defn- recover-dispatch
  [server id method item-type cancellation e]
  (let [cause (recoverable-cause e)
        req-cancelled? (and (some? id) (cancel/cancellation-claimed? cancellation))]
    (log/logp (if req-cancelled? :debug :error) cause
              "Error handling JSON-RPC" item-type method "ID" id)
    (when (and (some? id) (not (cancel/stop-processing? cancellation)))
      (make-response (exception-error cause (expose-error-messages? server)) id))))

(defn- finish-response [id method cancellation resp]
  (cond
    (nil? id)
    (do
      (when (or (identical? resp queue-full) (identical? resp executor-rejected))
        (log/info "Dropped JSON-RPC notification" method (get-in resp [:data :reason])))
      nil)

    (cancel/stop-processing? cancellation)
    (do (log/debug "Request stopped, response ignored")
        nil)

    (and (map? resp) (= "2.0" (:jsonrpc resp)))
    (assoc resp :id id)

    :else
    (make-response resp id)))

(defn params-error
  "JSON-RPC allows arrays, but MCP requires params to be an object when present."
  [params]
  (when-not (or (nil? params) (map? params))
    (c/invalid-params "Params must be an object")))

(defn- invoke-resolved
  [resolved {:keys [server id method item-type lifecycle] :as request} params]
  ;; Completion should not keep the incoming payload or transport alive.
  (let [recover (fn [e] (recover-dispatch server id method item-type lifecycle e))
        finish (fn [resp error]
                 (if error
                   (recover error)
                   (try (finish-response id method lifecycle resp)
                        (catch Throwable e (recover e)))))]
    (try
      (let [result (or (params-error params)
                       (if-let [execute (:execute-handler server)]
                         (execute resolved request params)
                         (resolved request params)))]
        (if (instance? CompletableFuture result)
          (.handle ^CompletableFuture result finish)
          (finish result nil)))
      (catch Throwable e (recover e)))))

(defn handle-resolved
  "Dispatch a request with an already resolved method."
  [{:keys [id method item-type lifecycle] :as request} resolved params]
  (log/debug "Handling parsed message - method:" method "type:" item-type "id:" id)
  (when-not (cancel/stop-processing? lifecycle)
    (cond
      (= :error item-type) {:jsonrpc "2.0" :error (:error request) :id id}
      (instance? JSONRPCError resolved) (make-response resolved id)
      (nil? resolved) (log/debugf "Ignoring notification for method '%s'" method)
      :else (invoke-resolved resolved request params))))

(defn handle-parsed
  "Resolve and dispatch a request. Returns a response, CompletableFuture or nil."
  [{:keys [item-type method] :as request} dispatch-table params]
  (handle-resolved request (resolve-method dispatch-table item-type method) params))

(defn parse-string
  ([msg serde] (parse-string msg serde false))
  ([msg serde expose-message?]
   (try
     (p/object->requests (ser/deserialize serde msg))
     (catch Throwable t
       (let [e (recoverable-cause t)]
         (log/debug "JSON Parse error" (ex-message e))
         (p/parse-error e expose-message?))))))

(defn apply-middleware
  "Wraps a handler with functions or Reitit-style [wrap & args] vectors.
   A {::wrap-method wrap} entry receives (wrap handler method) at registration."
  ([handler middleware-stack] (apply-middleware handler middleware-stack nil))
  ([handler middleware-stack method]
   (reduce (fn [h middleware]
             (cond
               (vector? middleware) (apply (first middleware) h (rest middleware))
               (::wrap-method middleware) ((::wrap-method middleware) h method)
               :else (middleware h)))
           handler
           (reverse middleware-stack))))

(defn- prepend-middleware [existing middleware-stack]
  (into (vec middleware-stack) existing))

(defn with-middleware
  "Applies same middleware to all handlers in a dispatch table. Middleware is Reitit style vectors.

  The two-argument form applies middleware to both tables of a Dispatch record
  and retains it for `server/assoc-method` and `server/assoc-notification`.
  Pass :legacy or :modern as the third argument to wrap only
  that era's table. Plain maps are legacy-only: :legacy is accepted, :modern throws."
  ([dispatch-table middleware-stack]
   (if (dispatch? dispatch-table)
     (-> dispatch-table
         (with-middleware middleware-stack :legacy)
         (with-middleware middleware-stack :modern))
     (into {} (map (fn [[method entry]]
                     [method (update (dispatch-entry entry) 0 apply-middleware middleware-stack method)]))
           dispatch-table)))
  ([dispatch-table middleware-stack era]
   (when-not (#{:legacy :modern} era)
     (throw (ex-info "Middleware era must be :legacy or :modern" {:era era})))
   (cond
     (dispatch? dispatch-table)
     (let [mw-key (if (= era :legacy) :legacy-middleware :modern-middleware)]
       (-> dispatch-table
           (update era with-middleware middleware-stack)
           (update mw-key prepend-middleware middleware-stack)))
     (= era :legacy) (with-middleware dispatch-table middleware-stack)
     :else (throw (ex-info "Cannot apply modern middleware to a legacy-only plain dispatch map"
                           {:era era})))))

(defn send-notification
  "Sends via the exchange's sender or the session default. Returns true if the
   sender was invoked, or nil if disconnected. This does not confirm delivery."
  ([rpc-session method params] (send-notification rpc-session nil method params))
  ([rpc-session sender method params]
   (if-let [session-sender (::mcp/send-to-client @rpc-session)]
     (let [serde (mcp/serde (runtime/definition rpc-session))]
       (log/debug "Sending notification:" method "with params:" (some? params))
       ((or sender session-sender) (ser/serialize serde (?assoc {:jsonrpc "2.0" :method method} :params params)))
       true)
     (do (log/debug "No client transport, dropping notification:" method)
         nil))))
