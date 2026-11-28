(ns org.clojars.roklenarcic.mcp-server.handler.prompts
  "This namespace handles prompt-related MCP protocol operations.
  Prompts are reusable message templates that can be parameterized and
  invoked by clients. This handler manages prompt registration, listing, and execution."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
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

(defn- message-like?
  "Whether o can be returned as a prompt message, content block or resource."
  [o]
  (or (satisfies? p/Message o)
      (satisfies? p/Content o)
      (satisfies? p/ResourceContents o)))

(defn ->messages
  "Extracts messages from a prompt response.
   
   Parameters:
   - resp: prompt response (PromptResponse, Message, Content, ResourceContents, or collection)
   
   Returns a collection of message objects, or a JSONRPCError when resp is not one of the supported shapes."
  [resp]
  (log/trace "Extracting messages from response type:" (type resp))
  (cond
    (satisfies? p/PromptResponse resp) (->messages (p/-prompt-msgs resp))
    (message-like? resp) [resp]
    (and (coll? resp) (not (map? resp)) (every? message-like? resp)) resp
    :else (do (log/warn "Prompt handler returned an unsupported result:" (type resp))
              (c/internal-error nil "Prompt handler returned an invalid result"))))

(defn get-prompt-result
  "Converts a prompt execution result to MCP wire format.

   Parameters:
   - resp: prompt execution result (PromptResponse, JSONRPCError, or messages)

   Returns a map in MCP prompt response format with :description, :messages,
   and optional :_meta keys."
  ([resp] (get-prompt-result resp nil))
  ([resp stream-limit]
   (if (or (instance? JSONRPCError resp) (m/input-required? resp))
     resp
     (let [is-prompt-resp? (satisfies? p/PromptResponse resp)
           description (when is-prompt-resp? (p/-prompt-desc resp))
           _meta (when is-prompt-resp? (p/-prompt-meta resp))
           messages (->messages resp)]
       (if (instance? JSONRPCError messages)
         messages
         (do
           (log/trace "Creating prompt result with" (count messages) "messages")
           (-> {:messages (mapv #(content/proto->message % stream-limit) messages)}
               (?assoc :description description :_meta _meta))))))))

(defn prompts-list
  "Handles prompts/list requests from the client.

   Parameters:
   - rpc-session: the session atom
   - cursor: optional pagination cursor from params

   Returns a map with :prompts key containing the (possibly paginated) list of
   available prompts. :nextCursor is included only when more pages remain."
  [rpc-session req-meta {:keys [cursor]}]
  (log/trace "Client requested prompt list")
  (let [page-size (mcp/page-size @rpc-session)
        prompts (sort-by :name (or (-> @rpc-session mcp/handlers :prompts vals) []))
        {:keys [items nextCursor]} (pagination/paginate
                                    (mapv #(dissoc % :handler) prompts)
                                    :name cursor page-size)]
    (log/debug "Returning" (count items) "prompts")
    (?assoc {:prompts items} :nextCursor nextCursor)))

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
