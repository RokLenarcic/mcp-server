(ns org.clojars.roklenarcic.mcp-server.server.http-util
  "Ring request/response helpers shared by the HTTP transports."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]))

(def sse-headers
  "Common Ring headers for an SSE response."
  {"Content-Type" "text/event-stream"
   "Cache-Control" "no-cache"})

(defn header
  "Lowercase header lookup."
  [req name]
  (get-in req [:headers name]))

(defn accepts?
  "True when `accept-header` lists `mime-type` or */*."
  [accept-header mime-type]
  (boolean
   (when accept-header
     (some (fn [^String part]
             (let [media (-> part (str/split #";") first str/trim)]
               (or (= media mime-type) (= media "*/*"))))
           (str/split accept-header #",")))))

(defn json-content-type?
  "True when the request declares Content-Type: application/json."
  [req]
  (boolean
   (when-let [ct (header req "content-type")]
     (str/starts-with? (str/trim ct) "application/json"))))

(defn json-resp
  "Builds a Ring response with `body` serialized as JSON."
  [status body serde]
  {:status status
   :body (rpc/json-serialize serde body)
   :headers {"Content-Type" "application/json"}})

(defn internal-error-response
  "Builds a minimal internal-error response without retaining exception data."
  [id error]
  (log/error error "Failed to produce JSON-RPC response")
  (rpc/make-error-response parse/INTERNAL_ERROR "Internal server error" id))

(defn serialize-response
  "Serializes a response, falling back to a minimal internal error if result
   serialization fails. Both attempts happen before any transport write."
  ([serde response] (serialize-response serde response (:id response)))
  ([serde response id]
   (try
     (rpc/json-serialize serde response)
     (catch Exception e
       (rpc/json-serialize serde (internal-error-response id e))))))

(defn empty-resp [status]
  {:status status :body "" :headers {}})

(defn text-resp
  "Builds a plain-text HTTP response for transport-level failures."
  ([status body] (text-resp status body {}))
  ([status body headers]
   {:status status :body body
    :headers (assoc headers "Content-Type" "text/plain; charset=utf-8")}))

(defn error-resp
  "Builds a JSON Ring response carrying a JSON-RPC error object."
  ([status code message data serde]
   (error-resp status code message data nil serde))
  ([status code message data id serde]
   (json-resp status (rpc/make-error-response code message data id) serde)))

(defn parse-body [req serde]
  (let [msg (slurp (:body req))]
    (log/debug "Received message length:" (count msg))
    (rpc/parse-string msg serde)))

(defn post-headers-error
  "Validates common POST headers; returns a Ring error response or nil."
  [req serde]
  (cond
    (not (json-content-type? req))
    (error-resp 400 parse/INVALID_REQUEST "Invalid Request"
                "Content-Type must be application/json" serde)

    (not (accepts? (header req "accept") "text/event-stream"))
    (error-resp 406 parse/INVALID_REQUEST "Not Acceptable"
                "Accept must include text/event-stream" serde)))
