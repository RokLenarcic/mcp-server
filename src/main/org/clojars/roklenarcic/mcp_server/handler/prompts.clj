(ns org.clojars.roklenarcic.mcp-server.handler.prompts
  "This namespace handles prompt-related MCP protocol operations.
  Prompts are reusable message templates that can be parameterized and
  invoked by clients. This handler manages prompt registration, listing, and execution."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc get-key]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn ->prompt
  "Preprocess spec into shape that corresponds to what we need to return on list request."
  [{:keys [required-args optional-args] :as all}]
  (let [ra (reduce-kv (fn [acc name description]
                        (conj acc (?assoc {:name name :required true} :description description)))
                      []
                      required-args)
        oa (reduce-kv (fn [acc name description]
                        (conj acc (?assoc {:name name :required false} :description description)))
                      []
                      optional-args)]
    (-> (dissoc all :required-args :optional-args)
        (assoc :arguments (into ra oa)))))

(defn- prompt-content-like? [o]
  (or (mc/content-block? o)
      (mc/resource-contents-map? o)
      (string? o)))

(defn- message-like?
  "Whether o can be returned as a prompt message, content block, resource map, or string."
  [o]
  (or (and (mc/message-map? o) (prompt-content-like? (:content o)))
      (prompt-content-like? o)))

(defn ->messages
  "Extracts messages from a prompt response.
   
   Parameters:
   - resp: prompt response (plain GetPromptResult map with :messages, message
     map, content block map, resource contents map, string, or collection)
   
   Returns a collection of message-like items, or a JSONRPCError when resp is
   not one of the supported shapes."
  [resp]
  (log/trace "Extracting messages from response type:" (type resp))
  (cond
    (and (map? resp) (contains? resp :messages))
    (let [msgs (:messages resp)]
      (cond
        (message-like? msgs) [msgs]
        (and (coll? msgs) (not (mc/map-like? msgs)) (every? message-like? msgs)) msgs
        :else (do (log/warn "Prompt handler returned invalid :messages:" (type msgs))
                  (c/internal-error nil "Prompt handler returned an invalid result"))))

    (message-like? resp) [resp]

    (and (coll? resp) (not (mc/map-like? resp)) (every? message-like? resp)) resp

    :else (do (log/warn "Prompt handler returned an unsupported result:" (type resp))
              (c/internal-error nil "Prompt handler returned an invalid result"))))

(defn get-prompt-result
  "Converts a prompt execution result to outbound MCP wire format.

   Parameters:
   - resp: prompt execution result (plain GetPromptResult map, JSONRPCError,
     InputRequired, or message/content values)

   Returns a map in MCP prompt response format with :messages and optional
   :description and :_meta keys."
  ([resp] (get-prompt-result resp nil))
  ([resp stream-limit]
   (if (or (instance? JSONRPCError resp) (m/input-required? resp))
     resp
     (let [envelope? (and (map? resp) (contains? resp :messages))
           messages (->messages resp)]
       (if (instance? JSONRPCError messages)
         (do (content/close-streams! resp)
             messages)
         (do
           (log/trace "Creating prompt result with" (count messages) "messages")
           (let [normalized (mapv #(content/normalize-message % stream-limit) messages)]
             (if envelope?
               (cond-> (assoc resp :messages normalized)
                 (nil? (:description resp)) (dissoc :description)
                 (nil? (:_meta resp)) (dissoc :_meta))
               {:messages normalized}))))))))

(defn prompts-list
  "Handles prompts/list requests from the client.

   Parameters:
   - rpc-session: the session atom
   - cursor: optional pagination cursor from params

   Returns a map with :prompts key containing the (possibly paginated) list of
   available prompts. :nextCursor is included only when more pages remain."
  [rpc-session req-meta {:keys [cursor]}]
  (log/trace "Client requested prompt list")
  (let [res (common/paginated-list rpc-session cursor :prompts
                                   (map #(dissoc % :handler)
                                        (-> @rpc-session mcp/handlers :prompts vals)))]
    (log/debug "Returning" (count (:prompts res)) "prompts")
    res))

(defn- argument-present?
  "Whether a prompt argument has a value, under a string or keyword key."
  [arguments arg-name]
  (some? (get-key arguments (name arg-name))))

(defn prompts-get
  "Handles prompts/get requests from the client.
   
   Parameters:
   - rpc-session: the session atom
   - params: request parameters containing :name (prompt name) and :arguments (prompt arguments)
   
   Returns the result of prompt execution, or an error if the prompt is not found."
  [rpc-session req-meta {:keys [name arguments] :as params}]
  (log/debug "Client requested prompt execution - name:" name)
  (log/trace "Prompt arguments:" arguments)

  (let [session @rpc-session]
    (if-let [{prompt-handler :handler :as prompt} (get-in session [mcp/handlers :prompts name])]
      (let [arguments (if (nil? arguments) {} arguments)
            missing (when (map? arguments)
                      (seq (for [{arg-name :name required :required} (:arguments prompt)
                                 :when (and required (not (argument-present? arguments arg-name)))]
                             arg-name)))]
        (cond
          (not (map? arguments))
          (c/invalid-params "Prompt arguments must be an object")

          missing
          (c/invalid-params {:missing (vec missing)} "Missing required prompt arguments")

          :else
          (do
            (log/trace "Found prompt handler, executing prompt:" name)
            (-> (common/invoke rpc-session req-meta params #(prompt-handler % arguments))
                (content/convert-result get-prompt-result (mcp/max-content-stream-bytes session))))))
      (do (log/info "Prompt not found:" name)
          (log/trace "Available prompts:" (keys (get-in @rpc-session [mcp/handlers :prompts])))
          (c/invalid-params (format "Prompt %s not found" name))))))

(defn add-prompt-handlers [m]
  (assoc m
         "prompts/list" [prompts-list :request]
         "prompts/get" [prompts-get :request]))
