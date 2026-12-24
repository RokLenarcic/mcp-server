(ns org.clojars.roklenarcic.mcp-server.json-rpc
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as p]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc]])
  (:import (clojure.lang IDeref)
           (java.util.concurrent CompletableFuture RejectedExecutionException)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn base-session
  "Creates the base server definition with an empty handler registry."
  [server-info serde dispatch]
  {:server-info server-info
   :serde serde
   :dispatch dispatch
   :handlers {}
   ::mcp/logging-level (:logging server-info)})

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
          ::mcp/submit-callback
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

(defn wrap-async
  "Calls (submit req-meta cancelled invoke) unless already cancelled. The
   zero-argument invoke checks cancellation again under the caller's dynamic
   bindings. submit must return a CompletableFuture for the final result."
  [handler submit]
  (fn async-middleware [context req-meta params]
    (let [cancelled (cancelled-future req-meta)]
      (if (cancelled? cancelled)
        (CompletableFuture/completedFuture nil)
        (submit req-meta cancelled
                (bound-fn []
                  (when-not (cancelled? cancelled)
                    (handler context req-meta params))))))))

(defn- busy [reason]
  (c/->JSONRPCError 429 "Too many concurrent requests. Retry after outstanding requests finish."
                    {:reason reason :retryable true}))

(def ^:no-doc executor-rejected (busy "executor_rejected"))
(def ^:no-doc queue-full (busy "queue_full"))

(defn executor-submitter
  "Returns a submit function for wrap-async that runs invoke on executor
   and flattens a CompletableFuture returned by the handler. Rejected
   submissions return a retryable JSON-RPC error."
  [executor]
  (fn [_ _ invoke]
    (try
      (-> (CompletableFuture/supplyAsync invoke executor)
          (.thenCompose (fn [ret]
                          (if (instance? CompletableFuture ret)
                            ret
                            (CompletableFuture/completedFuture ret)))))
      (catch RejectedExecutionException _
        (CompletableFuture/completedFuture executor-rejected)))))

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

(defn- finish-response [id method cancelled resp]
  (cond
    (nil? id)
    (do
      (when (or (identical? resp queue-full) (identical? resp executor-rejected))
        (log/info "Dropped JSON-RPC notification" method (get-in resp [:data :reason])))
      nil)

    (cancelled? cancelled)
    (do (log/debug "Request cancelled, response ignored")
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
  [resolved context req-meta {:keys [id method params] :as parsed} cancelled]
  (let [recover (fn [e] (recover-dispatch context parsed cancelled e))
        finish (fn [resp] (finish-response id method cancelled resp))]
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
  "Dispatches to the shared server (modern) or session atom (legacy).
   Returns a response, CompletableFuture or nil. Transports supporting
   cancellation pass `::mcp/cancelled-future` in req-meta on requests and
   `::mcp/cancel-request` on `notifications/cancelled`."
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
  "Sends via the exchange's sender or the session default. Drop after disconnect."
  ([rpc-session method params] (send-notification rpc-session nil method params))
  ([rpc-session sender method params]
   (if-let [session-sender (::mcp/send-to-client @rpc-session)]
     (let [serde (mcp/serde (runtime/definition rpc-session))]
       (log/debug "Sending notification:" method "with params:" (some? params))
       ((or sender session-sender) (ser/serialize serde (?assoc {:jsonrpc "2.0" :method method} :params params))))
     (log/debug "No client transport, dropping notification:" method))
   nil))
