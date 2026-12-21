(ns org.clojars.roklenarcic.mcp-server.json-rpc
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as p]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc]])
  (:import (clojure.lang IDeref)
           (java.util.concurrent CompletableFuture)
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
          ::mcp/stream-connection
          ::mcp/send-to-client
          ::mcp/outbound-mailbox
          ::mcp/outbound-batch?
          ::mcp/cancelled-future
          ::mcp/cancel-request
          ::mcp/validated-meta
          ::mcp/validated-tools))

(defprotocol ^:no-doc RequestBase
  (-transport-meta [this])
  (-request-meta [this])
  (-cancelled-future [this]))

(defn ^:no-doc base-request
  "Builds shared lazy request accessors (`-transport-meta`, `-request-meta`,
   and `-cancelled-future`) for era-specific `core/Request` implementations."
  [req-meta raw-meta]
  (let [transport-meta (delay (sanitize-transport-meta req-meta))
        req-meta-map (when (map? raw-meta) (delay (util/stringify-meta-keys raw-meta)))
        cancelled (when-let [^CompletableFuture fut (cancelled-future req-meta)]
                    (delay (.copy fut)))]
    (reify RequestBase
      (-transport-meta [_] @transport-meta)
      (-request-meta [_] (when req-meta-map @req-meta-map))
      (-cancelled-future [_] (when cancelled @cancelled)))))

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

(defn ^:no-doc dispatch-entry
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
      (c/method-not-found method))))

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

(def ^:private internal-error-message "Internal server error")

(defn internal-error-response
  "Creates a generic JSON-RPC internal error response without exception details."
  [id]
  (make-error-response p/INTERNAL_ERROR internal-error-message id))

(util/defalias unwrap-exception util/unwrap-exception)
(util/defalias ^:no-doc recoverable-cause util/recoverable-cause)

(defn- expose-error-messages? [context]
  (mcp/expose-error-messages? (if (instance? IDeref context) (runtime/definition context) context)))

(defn- exception-error [cause expose-message?]
  (c/internal-error (or (when (true? expose-message?) (not-empty (ex-message cause)))
                        internal-error-message)))

(defn wrap-error
  "Recovers from handler exceptions, logs their causes at `logging-level`
   (debug for cancelled requests), and returns
   JSON-RPC internal errors. The optional `:expose-message?` boolean overrides
   the session's `mcp/expose-error-messages?` setting for this handler."
  ([handler logging-level] (wrap-error handler logging-level nil))
  ([handler logging-level options]
   (fn error-middleware [context req-meta params]
     (let [recover (fn [e]
                     (let [cause (recoverable-cause e)]
                       (log/logp (if (cancelled? (cancelled-future req-meta)) :debug logging-level)
                                 cause "Error in handler")
                       (exception-error cause (get options :expose-message? (expose-error-messages? context)))))]
       (try
         (util/pcatch (handler context req-meta params) recover)
         (catch Exception e (recover e)))))))

(defn wrap-executor
  "Runs a handler on the provided executor with the caller's dynamic bindings.
   
   Parameters:
   - handler: the handler function to wrap
   - executor: executor service to use for async execution
   
   Returns a wrapped handler that returns a CompletableFuture."
  [handler executor]
  (fn executor-middleware [context req-meta params]
    (let [cancelled (cancelled-future req-meta)]
      (if (cancelled? cancelled)
        (CompletableFuture/completedFuture nil)
        (-> (bound-fn []
              (when-not (cancelled? cancelled)
                (handler context req-meta params)))
            (CompletableFuture/supplyAsync executor)
            (.thenCompose (fn [ret]
                            (if (instance? CompletableFuture ret)
                              ret
                              (CompletableFuture/completedFuture ret)))))))))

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
  (let [cause (recoverable-cause e)
        req-cancelled? (and (some? id) (cancelled? cancelled))]
    (log/logp (if req-cancelled? :debug :error) cause
              "Error handling JSON-RPC" item-type method "ID" id)
    (when (and (some? id) (not req-cancelled?))
      (make-response (exception-error cause (expose-error-messages? context)) id))))

(defn- finish-response [id cancelled resp]
  (when (some? id)
    (cond
      (cancelled? cancelled)
      (do (log/debug "Request cancelled, response ignored")
          nil)

      (and (map? resp) (= "2.0" (:jsonrpc resp)))
      (assoc resp :id id)

      :else
      (make-response resp id))))

(defn params-error
  "JSON-RPC allows arrays, but MCP requires params to be an object when present."
  [params]
  (when-not (or (nil? params) (map? params))
    (c/invalid-params "Params must be an object")))

(defn- invoke-resolved
  [resolved context req-meta {:keys [id params] :as parsed} cancelled]
  (let [recover (fn [e] (recover-dispatch context parsed cancelled e))
        finish (fn [resp] (finish-response id cancelled resp))]
    (try
      (let [result (or (params-error params) (resolved context req-meta params))]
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

(defn- handle-message
  [parsed dispatch-table resolved context req-meta]
  (let [{:keys [id error method item-type]} parsed
        req-meta (prepare-req-meta req-meta parsed)
        cancelled (cancelled-future req-meta)]
    (log/debug "Handling parsed message - method:" method "type:" item-type "id:" id)
    (when-not (cancelled? cancelled)
      (if (= :error item-type)
        {:jsonrpc "2.0" :error error :id id}
        (dispatch-resolved parsed
                           (if (identical? ::unresolved resolved)
                             (resolve-method dispatch-table item-type method)
                             resolved)
                           context req-meta cancelled)))))

(defn handle-resolved
  "Handles a parsed JSON-RPC message whose method has already been resolved
   against a dispatch table via `resolve-method`."
  [parsed resolved context req-meta]
  (handle-message parsed nil resolved context req-meta))

(defn handle-parsed
  "Handles a parsed JSON-RPC message.
   
   Parameters:
   - parsed: parsed message object
   - dispatch-table: function dispatch table
   - context: shared server (modern) or client session atom (legacy)
   - req-meta: request-specific metadata passed to dispatch handlers. Transports
     supply `::mcp/cancelled-future` (a CompletableFuture completed with a
     reason on cancel, or nil/absent when cancellation is unavailable) on
     requests, and `::mcp/cancel-request` on `notifications/cancelled` when
     supporting notification-based cancellation.
   
   Returns a JSON-RPC response object or CompletableFuture."
  [parsed dispatch-table context req-meta]
  (handle-message parsed dispatch-table ::unresolved context req-meta))

(defn parse-string
  ([msg serde] (parse-string msg serde false))
  ([msg serde expose-message?]
   (try
     (p/object->requests (ser/deserialize serde msg))
     (catch Exception e
       (log/debug "JSON Parse error" (ex-message e))
       (p/parse-error e expose-message?)))))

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
  and retains it for `server/assoc-method` and `server/assoc-notification`.
  Pass :legacy or :modern as the third argument to wrap only
  that era's table. Plain maps are legacy-only: :legacy is accepted, :modern throws."
  ([dispatch-table middleware-stack]
   (if (dispatch? dispatch-table)
     (-> dispatch-table
         (with-middleware middleware-stack :legacy)
         (with-middleware middleware-stack :modern))
     (update-vals dispatch-table #(update (dispatch-entry %) 0 apply-middleware middleware-stack))))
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
  "Sends via the exchange's sender or the session default. Drop after disconnect."
  ([rpc-session method params] (send-notification rpc-session nil method params))
  ([rpc-session sender method params]
   (if-let [session-sender (::mcp/send-to-client @rpc-session)]
     (let [serde (mcp/serde (runtime/definition rpc-session))]
       (log/debug "Sending notification:" method "with params:" (some? params))
       ((or sender session-sender) (ser/serialize serde (?assoc {:jsonrpc "2.0" :method method} :params params))))
     (log/debug "No client transport, dropping notification:" method))
   nil))
