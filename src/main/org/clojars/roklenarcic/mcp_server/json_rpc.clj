(ns org.clojars.roklenarcic.mcp-server.json-rpc
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as p]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (clojure.lang IAtom)
           (java.util.concurrent CompletableFuture)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defprotocol JSONSerialization
  "Protocol for JSON serialization implementations."
  (json-serialize [this o] "Serializes an object to a JSON string.")
  (json-deserialize [this s] "Deserializes JSON to Clojure data. Returns an Exception instance on parse error."))

(defn base-session
  "Creates a base session with core configuration.
   
   Parameters:
   - base-context: map of additional context data
   - server-info: server information map
   - serde: JSON serialization implementation
   - dispatch-table: function dispatch table for handling requests
   
   Returns a session map with all core MCP configuration."
  [base-context server-info serde dispatch-table]
  (merge #::mcp {:server-info server-info
                 :serde serde
                 :dispatch-table dispatch-table
                 :handlers {}
                 :in-flight {}
                 :logging-level (:logging server-info)}
         base-context))

(defn update-inflight [context f id & args]
  (when id
    (if (instance? IAtom context)
      (apply swap! context update ::mcp/in-flight (fnil f {}) id args)
      (apply update context ::mcp/in-flight (fnil f {}) id args)))
  nil)

(defn inflight-map
  "Returns the map of in-flight request keys to cancellation futures."
  [context]
  (::mcp/in-flight (if (instance? IAtom context) @context context)))

(defn in-flight-key
  "Returns the in-flight map key of a request: the transport-provided
   ::mcp/in-flight-key (modern HTTP, where wire IDs can repeat), else the
   JSON-RPC request ID."
  [req-meta]
  (get req-meta ::mcp/in-flight-key (::mcp/request-id req-meta)))

(defn cancelled-future
  "Returns the request's cancellation future from the in-flight map, or nil
   when the request is not (or no longer) in flight."
  ^CompletableFuture [context req-meta]
  (when-let [key (in-flight-key req-meta)]
    (get (inflight-map context) key)))

;; --- Dispatch ---------------------------------------------------------------

(defrecord Dispatch [legacy modern])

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
   (?assoc {:jsonrpc "2.0"
            :error (?assoc {:code error-code :message message} :data data)}
           :id id)))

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

(defn wrap-error
  "Wraps a handler with error handling middleware that catches exceptions
   and converts them to JSON-RPC error responses.
   
   Parameters:
   - handler: the handler function to wrap
   - logging-level: logging level for caught exceptions
   
   Returns a wrapped handler function."
  [handler logging-level]
  (fn error-middleware [context req-meta params]
    (try
      (let [resp (handler context req-meta params)]
        (if (instance? CompletableFuture resp)
          (.exceptionally ^CompletableFuture resp
                          (fn [e]
                            (log/logp logging-level e "Error in handler")
                            (c/internal-error nil (ex-message e))))
          resp))
      (catch Exception e
        (log/logp logging-level e "Error in handler")
        (c/internal-error nil (ex-message e))))))

(defn wrap-executor
  "Wraps a handler to run asynchronously using the provided executor.
   
   Parameters:
   - handler: the handler function to wrap
   - executor: executor service to use for async execution
   
   Returns a wrapped handler that returns a CompletableFuture."
  [handler executor]
  (fn executor-middleware [context req-meta params]
    ;; Capture before queuing: cancellation may remove the tracking entry while
    ;; this task waits for an executor thread.
    (let [^CompletableFuture cancelled (cancelled-future context req-meta)]
      (-> #(when-not (and cancelled (.isDone cancelled))
             (handler context req-meta params))
          (CompletableFuture/supplyAsync executor)
          (.thenCompose (fn [ret]
                          (if (instance? CompletableFuture ret)
                            ret
                            (CompletableFuture/completedFuture ret))))))))

(defn method-not-found-handler
  "Creates a handler that always reports that a method hasn't been found.
   
   Parameters:
   - method: the method name that was not found
   
   Returns a handler function that returns a method not found error."
  [method]
  (fn [_ _ _] (c/->JSONRPCError p/METHOD_NOT_FOUND (format "Method '%s' not found." method) nil)))

(defn obj->jrpc-resp
  [context resp id]
  (when-let [^CompletableFuture fut (get (inflight-map context) id)]
    (update-inflight context dissoc id)
    (if (.isDone fut)
      (log/debugf "Request %s cancelled, response ignored" id)
      (if (and (map? resp) (= "2.0" (:jsonrpc resp)))
        (assoc resp :id id)
        (make-response resp id)))))

(defn handle-parsed
  "Handles a parsed JSON-RPC message.
   
   Parameters:
   - parsed: parsed message object
   - dispatch-table: function dispatch table
   - context: server context atom (legacy HTTP uses its client session atom)
   - req-meta: request-specific metadata passed to dispatch handlers. Transports
     may provide ::mcp/in-flight-key (and register its cancellation future under
     it) to track a request independently of its wire ID (modern HTTP clients
     can reuse the same ID).
   
   Returns a JSON-RPC response object or CompletableFuture."
  [parsed dispatch-table context req-meta]
  (let [{:keys [id error method params item-type]} parsed
        req-meta (-> req-meta
                     (?assoc ::mcp/request-id id)
                     (assoc ::mcp/operation
                            (case method
                              ("tools/call" "prompts/get") {:method method :name (:name params)}
                              "resources/read" {:method method :uri (:uri params)}
                              {:method method})))
        key (when id (in-flight-key req-meta))
        handle-ex (fn [e]
                    (log/error e "Error handling request ID" id)
                    (make-error-response p/INTERNAL_ERROR (ex-message e) id))]
    (log/debug "Handling parsed message - method:" method "type:" item-type "id:" id)
    (case item-type
      :error {:jsonrpc "2.0" :error error :id id}
      (do
        ;; keep a cancellation future the transport may have registered up front
        (update-inflight context (fn [m k] (update m k #(or % (CompletableFuture.)))) key)
        (let [handler (get dispatch-table method (method-not-found-handler method))
              ^CompletableFuture cancelled (cancelled-future context req-meta)
              recover (fn [e]
                        (update-inflight context dissoc key)
                        (when (and id (not (and cancelled (.isDone cancelled))))
                          (handle-ex e)))
              finish (fn [resp]
                       (when-let [response (obj->jrpc-resp context resp key)]
                         (assoc response :id id)))]
          (try
            (let [result (when-not (and cancelled (.isDone cancelled))
                           (handler context req-meta params))]
              (if (instance? CompletableFuture result)
                (-> ^CompletableFuture result
                    (.thenApply finish)
                    (.exceptionally recover))
                (finish result)))
            (catch Exception e (recover e))))))))

(defn parse-string [msg serde] (-> serde (json-deserialize msg) p/object->requests))

(defn apply-middleware
  "Applies middleware to a handler. Middleware is Reitit style vectors."
  [handler middleware-stack]
  (reduce (fn [h middleware]
            (if (vector? middleware)
              (apply (first middleware) h (rest middleware))
              (middleware h)))
          handler
          (reverse middleware-stack)))

(defn with-middleware
  "Applies same middleware to all handlers in a dispatch table. Middleware is Reitit style vectors.

  The two-argument form applies middleware to both tables of a Dispatch record.
  Pass :legacy or :modern as the third argument to wrap only that era's table.
  Plain maps are legacy-only: :legacy is accepted, :modern throws."
  ([dispatch-table middleware-stack]
   (if (dispatch? dispatch-table)
     (-> dispatch-table
         (with-middleware middleware-stack :legacy)
         (with-middleware middleware-stack :modern))
     (update-vals dispatch-table #(apply-middleware % middleware-stack))))
  ([dispatch-table middleware-stack era]
   (when-not (#{:legacy :modern} era)
     (throw (ex-info "Middleware era must be :legacy or :modern" {:era era})))
   (if (dispatch? dispatch-table)
     (update dispatch-table era with-middleware middleware-stack)
     (if (= era :legacy)
       (with-middleware dispatch-table middleware-stack)
       (throw (ex-info "Cannot apply modern middleware to a legacy-only plain dispatch map"
                       {:era era}))))))

(defn send-notification
  "Sends notification to the client."
  [rpc-session method params]
  (let [{::mcp/keys [send-to-client serde]} @rpc-session]
    (log/debug "Sending notification:" method "with params:" (some? params))
    (send-to-client (json-serialize serde (?assoc {:jsonrpc "2.0" :method method} :params params)))
    nil))
