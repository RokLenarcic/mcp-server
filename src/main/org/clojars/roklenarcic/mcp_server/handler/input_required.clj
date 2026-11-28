(ns org.clojars.roklenarcic.mcp-server.handler.input-required
  "Multi Round-Trip Requests (MRTR) helpers (modern era only).

  Handlers for tools/call, prompts/get and resources/read may return a
  modern/input-required value. Under MCP 2026-07-28 it is sent to the client as
  an InputRequiredResult (resultType \"input_required\"). Legacy handlers
  returning it get an internal error."
  (:require [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn required-capability
  "Returns the client capability path required by an input request."
  [{:keys [method params]}]
  (case method
    "elicitation/create" (if (= "url" (:mode params)) [:elicitation :url] [:elicitation :form])
    "sampling/createMessage" [:sampling]
    "roots/list" [:roots]
    (throw (ex-info (str "Unknown input request method " method)
                    {:type ::unsupported-input-request-method :method method}))))

(defn has-capability?
  "Whether the client capabilities declare the capability at path. A capability
   must be an object. Elicitation modes must be declared explicitly, except an
   empty elicitation capability object also implies form support for backward
   compatibility."
  [capabilities path]
  (or (map? (get-in capabilities path))
      (and (= path [:elicitation :form]) (= {} (:elicitation capabilities)))))

(defn missing-capabilities
  "Returns a map of client capabilities required by the input requests but not
   declared by the client, or nil when all are present."
  [capabilities {:keys [input-requests]}]
  (reduce-kv (fn [acc _ req]
               (let [path (required-capability req)]
                 (if (has-capability? capabilities path)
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
  "Converts an InputRequired value to an InputRequiredResult map."
  [{:keys [input-requests request-state]}]
  (?assoc {:resultType "input_required"}
          :inputRequests (when (seq input-requests)
                           (update-vals input-requests input-request->wire))
          :requestState request-state))

(defn input-required->result
  "Converts an InputRequired value to a result or a -32021 error if the client
   lacks a capability needed by one of the input requests."
  [capabilities input-required]
  (try
    (if-let [missing (missing-capabilities capabilities input-required)]
      (c/missing-client-capability missing)
      (->wire input-required))
    (catch clojure.lang.ExceptionInfo e
      (if (= ::unsupported-input-request-method (:type (ex-data e)))
        (c/internal-error {:method (:method (ex-data e))} (ex-message e))
        (throw e)))))
