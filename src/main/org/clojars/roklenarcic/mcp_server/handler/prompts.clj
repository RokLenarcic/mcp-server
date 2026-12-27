(ns org.clojars.roklenarcic.mcp-server.handler.prompts
  "MCP prompts/list and prompts/get handlers."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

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
  "Extracts messages from a GetPromptResult or shorthand, returning a
   JSONRPCError for unsupported shapes."
  [resp]
  (log/trace "Extracting messages from response type:" (type resp))
  (let [msgs (if (and (map? resp) (contains? resp :messages)) (:messages resp) resp)]
    (cond
      (message-like? msgs) [msgs]
      (and (coll? msgs) (not (mc/map-like? msgs)) (every? message-like? msgs)) msgs
      :else (do (log/warn "Prompt handler returned an invalid result:" (type msgs))
                (c/internal-error "Prompt handler returned an invalid result")))))

(defn get-prompt-result
  "Normalizes prompt messages for the wire, passing errors and InputRequired through."
  ([resp] (get-prompt-result resp nil))
  ([resp stream-limit]
   (if (or (instance? JSONRPCError resp) (c/input-required? resp))
     resp
     (let [envelope (when (and (map? resp) (contains? resp :messages))
                      (mc/normalize-result-meta "Prompt" resp))
           messages (->messages resp)]
       (if (instance? JSONRPCError messages)
         (do (content/close-streams! resp)
             messages)
         (do
           (log/trace "Creating prompt result with" (count messages) "messages")
           (let [normalized (mapv #(content/normalize-message % stream-limit) messages)]
             (if envelope
               (cond-> (assoc envelope :messages normalized)
                 (nil? (:description resp)) (dissoc :description))
               {:messages normalized}))))))))

(def prompts-list (common/list-handler :prompts))

(defn- argument-present?
  "Whether a prompt argument has a value, under a string or keyword key."
  [arguments arg-name]
  (some? (get-key arguments (name arg-name))))

(defn prompts-get
  "Checks argument values and required arguments before invoking the named prompt."
  [{:keys [server] :as request} {:keys [name arguments] :as params}]
  (log/debug "Client requested prompt execution - name:" name)
  (log/trace "Prompt arguments:" arguments)

  (let [session @server]
    (if-let [{prompt-handler :handler :as prompt} (get-in session [:handlers :prompts name])]
      (let [arguments (if (nil? arguments) {} arguments)
            missing (when (map? arguments)
                      (keep (fn [{:keys [name required]}]
                              (when (and required (not (argument-present? arguments name)))
                                name))
                            (:arguments prompt)))]
        (cond
          (not (map? arguments))
          (c/invalid-params "Prompt arguments must be an object")

          (not (every? string? (vals arguments)))
          (c/invalid-params "Prompt argument values must be strings")

          (seq missing)
          (c/invalid-params "Missing required prompt arguments" {:missing (vec missing)})

          :else
          (do
            (log/trace "Found prompt handler, executing prompt:" name)
            (-> (common/invoke request params prompt-handler arguments)
                (content/convert-result (:lifecycle request) get-prompt-result (mcp/max-content-stream-bytes session))))))
      (do (log/info "Prompt not found:" name)
          (log/trace "Available prompts:" (keys (get-in session [:handlers :prompts])))
          (c/invalid-params (format "Prompt %s not found" name))))))
