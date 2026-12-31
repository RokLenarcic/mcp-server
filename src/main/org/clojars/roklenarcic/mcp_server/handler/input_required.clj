(ns org.clojars.roklenarcic.mcp-server.handler.input-required
  "Multi Round-Trip Requests (MRTR) helpers (modern era only).

  Handlers for tools/call, prompts/get and resources/read may return a
  core/input-required value. Under MCP 2026-07-28 it is sent to the client as
  an InputRequiredResult (resultType \"input_required\"). Legacy handlers
  returning it get an internal error."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc lookup-map]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate]))

(defn retry-params-error
  "Validates retry fields for modern requests and directly invoked MRTR handlers."
  [responses request-state]
  (cond
    (not (or (nil? responses) (map? responses)))
    (c/invalid-params "inputResponses must be an object or null")

    (and (some? request-state) (not (string? request-state)))
    (c/invalid-params "Invalid request state")))

(defn required-capability
  "Returns the capability path for a standard method, or nil for an extension."
  [{:keys [method params]}]
  (case method
    "elicitation/create" (if (#{"url" :url 'url} (c/meta-get (lookup-map params) :mode))
                           [:elicitation :url]
                           [:elicitation :form])
    "sampling/createMessage" (era/sampling-capability params)
    "roots/list" [:roots]
    nil))

(defn missing-capabilities
  "Returns a map of client capabilities required by the input requests but not
   declared by the client, or nil when all are present."
  [capabilities {:keys [input-requests]}]
  (reduce-kv (fn [acc _ req]
               (let [path (required-capability req)]
                 (if (or (nil? path) (era/has-capability? capabilities path))
                   acc
                    ;; A later basic sampling request must not erase sampling.tools.
                   (update-in acc path #(or % {})))))
             nil
             input-requests))

(defn input-request->wire
  "Converts an InputRequest to the wire format request object."
  [{:keys [params] :as req}]
  (cond-> (dissoc (into {} req) "method" "params")
    (nil? params) (dissoc :params)))

(defn ->wire
  "Converts an InputRequired value to an InputRequiredResult map, rejecting
   unencoded state before it can expose captured values."
  [{:keys [input-requests request-state] :as result}]
  (if (or (nil? request-state) (string? request-state))
    (-> (dissoc result :input-requests :request-state :inputRequests :requestState :_meta
                "inputRequests" "requestState" "resultType" "_meta")
        (assoc :resultType "input_required")
        (?assoc :_meta (c/meta-get result :_meta)
                :inputRequests (when (seq input-requests)
                                 (update-vals input-requests input-request->wire))
                :requestState request-state))
    (c/internal-error "requestState must be a string; wrap mrtr/defn handlers with mrtr/handler")))

(defn- valid-input-request? [req]
  (and (map? req)
       (let [{:keys [method params]} req]
         (and (string? method) (not (str/blank? method))
              (or (nil? params) (map? params))))))

(defn- prepare-sampling [result k {:keys [method params]}]
  (if (= "sampling/createMessage" method)
    (try
      (let [expanded (content/expand-sampling-params params)]
        (if (identical? params expanded) result (assoc-in result [:input-requests k :params] expanded)))
      (catch clojure.lang.ExceptionInfo e
        ;; Realizing lazy messages can run application code. Leave its errors to RPC middleware.
        (if-let [message (validate/validation-message e)]
          (reduced (c/internal-error message))
          (throw e))))
    result))

(defn prepare
  "Returns the normalized InputRequired or a JSONRPCError before emitting
   continuation state or building a wire result."
  [capabilities {:keys [input-requests] :as input-required}]
  (let [result-meta (c/meta-get input-required :_meta)]
    (cond
      (and (some? result-meta) (not (map? result-meta)))
      (c/internal-error "InputRequired result :_meta must be a map")

      (not (or (nil? input-requests)
               (and (map? input-requests) (every? valid-input-request? (vals input-requests)))))
      (c/internal-error "Invalid input request")

      :else
      (or (some-> (missing-capabilities capabilities input-required) c/missing-client-capability)
          (reduce-kv prepare-sampling input-required input-requests)))))

(defn input-required->result
  "Converts an InputRequired value to a result or a -32021 error if the client
   lacks a capability needed by one of the input requests."
  [capabilities input-required]
  (let [result (prepare capabilities input-required)]
    (if (c/input-required? result) (->wire result) result)))
