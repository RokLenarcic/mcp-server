(ns org.clojars.roklenarcic.mcp-server.handler.input-required
  "Multi Round-Trip Requests (MRTR) helpers (modern era only).

  Handlers for tools/call, prompts/get and resources/read may return a
  core/input-required value. Under MCP 2026-07-28 it is sent to the client as
  an InputRequiredResult (resultType \"input_required\"). Legacy handlers
  returning it get an internal error."
  (:require [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn retry-params-error
  "Validates retry fields for modern requests and directly invoked MRTR handlers."
  [responses request-state]
  (cond
    (not (or (nil? responses) (map? responses)))
    (c/invalid-params "inputResponses must be an object or null")

    (and (some? request-state) (not (string? request-state)))
    (c/invalid-params "Invalid request state")))

(defn required-capability
  "Returns the client capability path required by an input request."
  [{:keys [method params]}]
  (case method
    "elicitation/create" (if (= "url" (:mode params)) [:elicitation :url] [:elicitation :form])
    "sampling/createMessage" [:sampling]
    "roots/list" [:roots]
    (throw (ex-info (str "Unknown input request method " method)
                    {:type ::unsupported-input-request-method :method method}))))

(defn missing-capabilities
  "Returns a map of client capabilities required by the input requests but not
   declared by the client, or nil when all are present."
  [capabilities {:keys [input-requests]}]
  (reduce-kv (fn [acc _ req]
               (let [path (required-capability req)]
                 (if (era/has-capability? capabilities path)
                   acc
                   (assoc-in acc path {}))))
             nil
             input-requests))

(defn input-request->wire
  "Converts an InputRequest to the wire format request object."
  [{:keys [method params]}]
  (?assoc {:method method}
          :params params))

(defn ->wire
  "Converts an InputRequired value to an InputRequiredResult map, rejecting
   unencoded state before it can expose captured values."
  [{:keys [input-requests request-state]}]
  (if (or (nil? request-state) (string? request-state))
    (?assoc {:resultType "input_required"}
            :inputRequests (when (seq input-requests)
                             (update-vals input-requests input-request->wire))
            :requestState request-state)
    (c/internal-error "requestState must be a string; wrap mrtr/defn handlers with mrtr/handler")))

(defn validation-error
  "Checks input requests before emitting continuation state or building a wire result."
  [capabilities input-required]
  (try
    (when-let [missing (missing-capabilities capabilities input-required)]
      (c/missing-client-capability missing))
    (catch clojure.lang.ExceptionInfo e
      (if (= ::unsupported-input-request-method (:type (ex-data e)))
        (c/internal-error (ex-message e) {:method (:method (ex-data e))})
        (throw e)))))

(defn input-required->result
  "Converts an InputRequired value to a result or a -32021 error if the client
   lacks a capability needed by one of the input requests."
  [capabilities input-required]
  (or (validation-error capabilities input-required)
      (->wire input-required)))
