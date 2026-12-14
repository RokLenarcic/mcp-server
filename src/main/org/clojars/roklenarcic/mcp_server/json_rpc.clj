(ns org.clojars.roklenarcic.mcp-server.json-rpc
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as p]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (clojure.lang IDeref)
           (java.util.concurrent CompletableFuture CompletionException)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn base-session
  "Creates a base server context map with core configuration.

   Parameters:
   - server-info: server information map
   - serde: JSON serialization implementation
   - dispatch: Dispatch record for handling requests

   Returns a server context map with all core MCP configuration."
  ([server-info serde dispatch]
   {:server-info server-info
    :serde serde
    :dispatch dispatch
    :handlers {}
    ::mcp/logging-level (:logging server-info)}))

(defn clone-session-state
  "Prepares `:state` for a cloned legacy client session. When the server was
   created from a map/value (`::mcp/shared-state?` false), copies the current
   state value into a fresh atom; when created from a user-supplied atom,
   keeps the shared atom."
  [session-map]
  (let [st (:state session-map)]
    (if (and st (not (::mcp/shared-state? session-map)))
      (assoc session-map :state (atom @st))
      session-map)))

(defn cancelled-future
  "Returns the request's cancellation future from `req-meta`, or nil when
   cancellation is not tracked for this request."
  ^CompletableFuture [req-meta]
  (::mcp/cancelled-future req-meta))

(defn cancelled?
  "True when `fut` is present and has completed (i.e. the request was cancelled)."
  [^CompletableFuture fut]
  (boolean (and fut (.isDone fut))))

(defn sanitize-transport-meta
  "Strips internal library transport keys from `req-meta` before exposing it to
   handlers via `core/transport-meta`."
  [req-meta]
  (dissoc (or req-meta {})
          ::mcp/exchange-fn
          ::mcp/send-to-client
          ::mcp/outbound-mailbox
          ::mcp/outbound-batch?
          ::mcp/cancelled-future
          ::mcp/cancel-request
          ::mcp/validated-meta))

;; --- Dispatch ---------------------------------------------------------------

(defrecord Dispatch [legacy modern legacy-middleware modern-middleware warm-handlers])

(defn dispatch
  "Creates a Dispatch record with `:legacy` and `:modern` tables, retaining
   per-era middleware stacks (so subsequent `server/assoc-method` calls apply
   them automatically) and warm lazy-handler entries."
  ([legacy modern]
   (->Dispatch legacy modern [] [] []))
  ([legacy modern legacy-middleware modern-middleware warm-handlers]
   (->Dispatch legacy modern (vec legacy-middleware) (vec modern-middleware) (vec warm-handlers))))

(defn dispatch?
  "True if x is a two-era Dispatch (as opposed to a plain dispatch table map)."
  [x]
  (instance? Dispatch x))

(defn dispatch-for
  "Returns the dispatch table for the era. `dispatch` is a Dispatch record or a
  plain map (treated as a legacy-only table, with an empty modern table)."
  [dispatch modern?]
  (if (dispatch? dispatch)
    (if modern? (:modern dispatch) (:legacy dispatch))
    (when-not modern? dispatch)))

(defn resolve-method
  "Resolves a parsed method against a dispatch table map whose values are
   [handler type] pairs (where type is :request, :notification, or nil for either).

   Returns:
   - the handler function when it should be invoked
   - a JSONRPCError when a request should fail before dispatch
     (method not found, or a notification method called with an id)
   - nil when a notification should be ignored without calling a handler"
  [dispatch-table item-type method]
  (if-let [[handler kind] (get dispatch-table method)]
    (cond
      (or (nil? kind) (= kind item-type)) handler
      (= :request item-type) (c/invalid-request (format "Method '%s' is a notification and must not have an id." method))
      :else nil)
    (when (= :request item-type)
      (c/->JSONRPCError p/METHOD_NOT_FOUND (format "Method '%s' not found." method) nil))))

(defn make-error-response
  "Creates a JSON-RPC error response map.
   
   Parameters:
   - error-code: numeric error code
   - message: error message string
   - data: (optional) additional error data
   - id: request ID
   
   Returns a JSON-RPC error response map."
  ([error-code message id] (make-error-response error-code message nil id))
  ([error-code message data id]
   {:jsonrpc "2.0"
    :error (?assoc {:code error-code :message message} :data data)
    :id id}))

(defn make-response
  "Creates a JSON-RPC success response map.
   
   Parameters:
   - result: the result data (or JSONRPCError for error responses)
   - id: request ID
   
   Returns a JSON-RPC response map."
  [result id]
  (if (instance? JSONRPCError result)
    (make-error-response (:code result) (:message result) (:data result) id)
    {:jsonrpc "2.0" :result result :id id}))

(defn invalid-request
  "Creates an invalid request error response.
   
   Parameters:
   - data: (optional) error data
   - id: request ID
   
   Returns an invalid request error response."
  ([id] (invalid-request nil id))
  ([data id] (make-error-response p/INVALID_REQUEST "Invalid Request" data id)))

(def ^:private internal-error-message "Internal server error")

(defn internal-error-response
  "Creates a generic JSON-RPC internal error response without exception details."
  [id]
  (make-error-response p/INTERNAL_ERROR internal-error-message id))

(defn unwrap-exception
  "Unwraps CompletionException layers that have a cause."
  ^Throwable [^Throwable error]
  (if-let [cause (when (instance? CompletionException error) (ex-cause error))]
    (recur cause)
    error))

(defn- expose-error-messages? [context]
  (mcp/expose-error-messages? (if (instance? IDeref context) @context context)))

(defn- exception-error [cause expose-message?]
  (c/internal-error (or (when (true? expose-message?) (not-empty (ex-message cause)))
                        internal-error-message)))

(defn wrap-error
  "Catches handler exceptions, logs their causes at `logging-level`, and returns
   JSON-RPC internal errors. The optional `:expose-message?` boolean overrides
   the session's `mcp/expose-error-messages?` setting for this handler."
  ([handler logging-level] (wrap-error handler logging-level nil))
  ([handler logging-level options]
   (fn error-middleware [context req-meta params]
     (let [recover (fn [e]
                     (let [cause (unwrap-exception e)]
                       (log/logp logging-level cause "Error in handler")
                       (exception-error cause (get options :expose-message? (expose-error-messages? context)))))]
       (try
         (let [resp (handler context req-meta params)]
           (if (instance? CompletableFuture resp)
             (.exceptionally ^CompletableFuture resp recover)
             resp))
         (catch Exception e (recover e)))))))

(defn wrap-executor
  "Wraps a handler to run asynchronously using the provided executor.
   
   Parameters:
   - handler: the handler function to wrap
   - executor: executor service to use for async execution
   
   Returns a wrapped handler that returns a CompletableFuture."
  [handler executor]
  (fn executor-middleware [context req-meta params]
    (let [cancelled (cancelled-future req-meta)]
      (if (cancelled? cancelled)
        (CompletableFuture/completedFuture nil)
        (-> #(when-not (cancelled? cancelled)
               (handler context req-meta params))
            (CompletableFuture/supplyAsync executor)
            (.thenCompose (fn [ret]
                            (if (instance? CompletableFuture ret)
                              ret
                              (CompletableFuture/completedFuture ret)))))))))

(defn method-not-found-handler
  "Creates a handler that always reports that a method hasn't been found.
   
   Parameters:
   - method: the method name that was not found
   
   Returns a handler function that returns a method not found error."
  [method]
  (fn [_ _ _] (c/->JSONRPCError p/METHOD_NOT_FOUND (format "Method '%s' not found." method) nil)))

(defn- prepare-req-meta
  [req-meta {:keys [id method params]}]
  (-> (if (some? id)
        (assoc req-meta mcp/request-id id)
        (dissoc req-meta mcp/request-id ::mcp/cancelled-future))
      (assoc mcp/operation
             (case method
               ("tools/call" "prompts/get") {:method method :name (:name params)}
               "resources/read" {:method method :uri (:uri params)}
               {:method method}))))

(defn- recover-dispatch
  [context {:keys [id method item-type]} cancelled e]
  (let [cause (unwrap-exception e)
        req-cancelled? (and (some? id) (cancelled? cancelled))]
    (log/logp (if req-cancelled? :debug :error) cause
              "Error handling JSON-RPC" item-type method "ID" id)
    (when (and (some? id) (not req-cancelled?))
      (make-response (exception-error cause (expose-error-messages? context)) id))))

(defn- finish-response [id cancelled resp]
  (when (some? id)
    (cond
      (cancelled? cancelled)
      (do (log/debugf "Request %s cancelled, response ignored" id)
          nil)

      (and (map? resp) (= "2.0" (:jsonrpc resp)))
      (assoc resp :id id)

      :else
      (make-response resp id))))

(defn- invoke-resolved
  [resolved context req-meta {:keys [id params] :as parsed} cancelled]
  (let [recover (fn [e] (recover-dispatch context parsed cancelled e))
        finish (fn [resp] (finish-response id cancelled resp))]
    (try
      ;; MCP requires object params. Arrays are valid JSON-RPC, so this is an MCP rule.
      (let [result (if (or (nil? params) (map? params))
                     (resolved context req-meta params)
                     (c/invalid-params "Params must be an object"))]
        (if (instance? CompletableFuture result)
          (-> ^CompletableFuture result
              (.thenApply finish)
              (.exceptionally recover))
          (finish result)))
      (catch Exception e (recover e)))))

(defn- dispatch-resolved
  [parsed resolved context req-meta cancelled]
  (let [{:keys [id method]} parsed]
    (cond
      (instance? JSONRPCError resolved)
      (make-response resolved id)

      (nil? resolved)
      (do (log/debugf "Ignoring notification for method '%s'" method)
          nil)

      :else
      (invoke-resolved resolved context req-meta parsed cancelled))))

(defn handle-resolved
  "Handles a parsed JSON-RPC message whose method has already been resolved
   against a dispatch table via `resolve-method`."
  [parsed resolved context req-meta]
  (let [{:keys [id error method item-type]} parsed
        req-meta (prepare-req-meta req-meta parsed)
        cancelled (cancelled-future req-meta)]
    (log/debug "Handling parsed message - method:" method "type:" item-type "id:" id)
    (when-not (cancelled? cancelled)
      (if (= :error item-type)
        {:jsonrpc "2.0" :error error :id id}
        (dispatch-resolved parsed resolved context req-meta cancelled)))))

(defn handle-parsed
  "Handles a parsed JSON-RPC message.
   
   Parameters:
   - parsed: parsed message object
   - dispatch-table: function dispatch table
   - context: server context atom (legacy HTTP uses its client session atom)
   - req-meta: request-specific metadata passed to dispatch handlers. Transports
     supply `::mcp/cancelled-future` (a CompletableFuture completed with a
     reason on cancel, or nil/absent when cancellation is unavailable) on
     requests, and `::mcp/cancel-request` on `notifications/cancelled` when
     supporting notification-based cancellation.
   
   Returns a JSON-RPC response object or CompletableFuture."
  [parsed dispatch-table context req-meta]
  (let [{:keys [id error method item-type]} parsed
        req-meta (prepare-req-meta req-meta parsed)
        cancelled (cancelled-future req-meta)]
    (log/debug "Handling parsed message - method:" method "type:" item-type "id:" id)
    (when-not (cancelled? cancelled)
      (if (= :error item-type)
        {:jsonrpc "2.0" :error error :id id}
        (dispatch-resolved parsed (resolve-method dispatch-table item-type method)
                           context req-meta cancelled)))))

(defn parse-string [msg serde]
  (try
    (p/object->requests (ser/deserialize serde msg))
    (catch Exception e
      (log/debug "JSON Parse error" (ex-message e))
      (p/parse-error e))))

(defn apply-middleware
  "Applies middleware to a handler. Middleware is Reitit style vectors."
  [handler middleware-stack]
  (reduce (fn [h middleware]
            (if (vector? middleware)
              (apply (first middleware) h (rest middleware))
              (middleware h)))
          handler
          (reverse middleware-stack)))

(defn- prepend-middleware [existing middleware-stack]
  (into (vec middleware-stack) existing))

(defn with-middleware
  "Applies same middleware to all handlers in a dispatch table. Middleware is Reitit style vectors.

  The two-argument form applies middleware to both tables of a Dispatch record
  and retains the middleware so subsequent `server/assoc-method` calls receive
  it automatically. Pass :legacy or :modern as the third argument to wrap only
  that era's table. Plain maps are legacy-only: :legacy is accepted, :modern throws."
  ([dispatch-table middleware-stack]
   (if (dispatch? dispatch-table)
     (-> dispatch-table
         (with-middleware middleware-stack :legacy)
         (with-middleware middleware-stack :modern))
     (update-vals dispatch-table #(update % 0 apply-middleware middleware-stack))))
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
  "Sends notification to the client. Dropped when the session has no client transport."
  [rpc-session method params]
  (let [{:keys [serde] ::mcp/keys [send-to-client]} @rpc-session]
    (if send-to-client
      (do (log/debug "Sending notification:" method "with params:" (some? params))
          (send-to-client (ser/serialize serde (?assoc {:jsonrpc "2.0" :method method} :params params))))
      (log/debug "No client transport, dropping notification:" method))
    nil))
