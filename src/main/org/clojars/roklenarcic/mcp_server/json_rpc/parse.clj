(ns org.clojars.roklenarcic.mcp-server.json-rpc.parse
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.util :refer [map-of ?assoc]]))

(def ^:const PARSE_ERROR
  "JSON-RPC 2.0 error code for parse errors."
  -32700)

(def ^:const INVALID_REQUEST
  "JSON-RPC 2.0 error code for invalid requests."
  -32600)

(def ^:const METHOD_NOT_FOUND
  "JSON-RPC 2.0 error code for method not found."
  -32601)

(def ^:const INVALID_PARAMS
  "JSON-RPC 2.0 error code for invalid parameters."
  -32602)

(def ^:const INTERNAL_ERROR
  "JSON-RPC 2.0 error code for internal errors."
  -32603)

;; MCP-specific error codes
(def ^:const RESOURCE_NOT_FOUND
  "MCP-specific error code for resource not found."
  -32002)

(def ^:const HEADER_MISMATCH
  "MCP 2026-07-28 error code: HTTP headers do not match the request body, or
  required headers are missing/malformed."
  -32020)

(def ^:const MISSING_REQUIRED_CLIENT_CAPABILITY
  "MCP 2026-07-28 error code: processing the request requires a client
  capability the client did not declare."
  -32021)

(def ^:const UNSUPPORTED_PROTOCOL_VERSION
  "MCP 2026-07-28 error code: the requested protocol version is not supported."
  -32022)

(defrecord Parsed [id result error method params item-type])

(defn ->request
  "Creates a parsed request message.
   
   Parameters:
   - method: method name string
   - params: method parameters (optional, defaults to nil)
   - id: request ID (string or integer)
   
   Returns a Parsed record representing a request."
  ([method id] (->request method nil id))
  ([method params id]
   (let [item-type :request]
     (map->Parsed (map-of id method params item-type)))))

(defn ->notification
  "Creates a parsed notification message.
   
   Parameters:
   - method: method name string
   - params: method parameters (optional, defaults to nil)
   
   Returns a Parsed record representing a notification."
  ([method] (->notification method nil))
  ([method params]
   (let [item-type :notification]
     (map->Parsed (map-of method params item-type)))))

(defn ->error
  "Creates a parsed error message.
   
   Parameters:
   - error-code: numeric error code
   - message: error message string
   - data: additional error data (optional, defaults to nil)
   - id: request ID that caused the error
   
   Returns a Parsed record representing an error."
  ([error-code message id] (->error error-code message nil id))
  ([error-code message data id]
   (let [item-type :error
         error (?assoc {:code error-code :message message} :data data)]
     (map->Parsed (map-of error id item-type)))))

(defn parse-error
  "Creates a parse error message from an exception.
   
   Parameters:
   - e: exception that occurred during parsing
   
   Returns a Parsed record representing a parse error."
  [e]
  (->error PARSE_ERROR "Parse error" (ex-message e) nil))

(defn invalid-request
  "Creates an invalid request error message.
   
   Parameters:
   - data: error data (optional, defaults to nil)
   - id: request ID (optional, defaults to nil)
   
   Returns a Parsed record representing an invalid request error."
  ([id] (invalid-request nil id))
  ([data id]
   (->error INVALID_REQUEST "Invalid Request" data id)))

(defn- valid-response? [msg has-id? has-result? has-error?]
  (and has-id?
       (not (contains? msg :method))
       (not= has-result? has-error?)))

(defn- parse-client-response [msg has-id? has-result? has-error? response-id]
  (if (valid-response? msg has-id? has-result? has-error?)
    (->notification :client-resp (select-keys msg [:id :result :error]))
    (invalid-request "A response must have an ID and exactly one of result or error, with no method" response-id)))

(defn- valid-params? [params]
  ;; Treat explicit null params like omitted params for compatibility.
  (or (nil? params) (vector? params) (map? params)))

(defn- parse-call [{:keys [method id params]} has-id? response-id]
  (cond
    (not (string? method)) (invalid-request "Method must be a string" response-id)
    (not (valid-params? params)) (invalid-request "Params must be an object or array" response-id)
    has-id? (->request method params id)
    :else (->notification method params)))

(defn parse-request
  "Parses and validates a JSON-RPC message object.

   Returns a Parsed record, with item-type :error if the message is invalid."
  [msg]
  (if-not (map? msg)
    (invalid-request "Message must be a JSON object" nil)
    (let [{:keys [jsonrpc id]} msg
          has-id? (contains? msg :id)
          has-result? (contains? msg :result)
          has-error? (contains? msg :error)
          response-id (when (or (string? id) (integer? id)) id)]
      (cond
        (not= "2.0" jsonrpc)
        (invalid-request "Wrong JSONRPC version" response-id)

        (and has-id? (nil? response-id))
        (invalid-request "ID must be a string or integer" nil)

        (or has-result? has-error?)
        (parse-client-response msg has-id? has-result? has-error? response-id)

        :else
        (parse-call msg has-id? response-id)))))

(defn object->requests
  "Creates a Parsed JSON-RPC message from a parsed JSON payload.

   The MCP 2025-06-18 protocol no longer supports JSON-RPC batches, so any
   array payload is rejected with an Invalid Request error.

   Parameters:
   - parsed-json: a parsed JSON value or an Exception from parsing

   Returns a Parsed record."
  [parsed-json]
  (cond
    (sequential? parsed-json)
    (do
      (log/debug "Rejecting JSON-RPC batch payload (not supported by MCP 2025-06-18)")
      (invalid-request "Batch requests are not supported" nil))

    (instance? Exception parsed-json)
    (parse-error parsed-json)

    :else
    (parse-request parsed-json)))
