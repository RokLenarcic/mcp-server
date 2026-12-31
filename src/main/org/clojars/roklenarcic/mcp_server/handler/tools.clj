(ns org.clojars.roklenarcic.mcp-server.handler.tools
  "MCP tools/list and tools/call handlers."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.schema.diagnostics :as diag]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn map->tool-message
  "Normalizes a CallToolResult or shorthand content for the wire, passing
   JSONRPCError and InputRequired through unchanged."
  ([resp] (map->tool-message resp nil))
  ([resp stream-limit]
   (cond
     (instance? JSONRPCError resp)
     (do (log/debug "Tool returned JSONRPCError - code:" (:code resp))
         resp)

     (c/input-required? resp)
     resp

     (and (map? resp) (contains? resp :content) (not (contains? resp :role)))
     (do (log/debug "Tool returned result envelope")
         (cond-> (assoc (mc/normalize-result-meta "Tool" resp)
                        :content (content/->content-vector (:content resp) stream-limit)
                        :isError (boolean (:isError resp)))
           (nil? (:structuredContent resp)) (dissoc :structuredContent)))

     :else
     (do (log/debug "Tool returned normal response")
         {:content (content/->content-vector resp stream-limit)
          :isError false}))))

(def tools-list (common/list-handler :tools))

(defn tools-call
  "Validates arguments with :params-validator when configured, then calls the tool.
   Schema violations return tool errors without execution; validator exceptions
   become internal errors."
  [{:keys [server] :as request} {:keys [name arguments] :as params}]
  (log/debug "Client requested tool execution - name:" name)
  (log/trace "Tool arguments:" arguments)

  (let [session @server
        tools (or (::mcp/validated-tools request) (get-in session [:handlers :tools]))]
    (if-let [tool (get tools name)]
      (let [arguments (if (nil? arguments) {} arguments)]
        (if-not (map? arguments)
          (c/invalid-params "Tool arguments must be an object")
          (let [errors (tool-registry/validate-arguments (mcp/params-validator session) tool arguments)]
            (if (seq errors)
              (let [message (diag/validation-message errors)]
                (log/debug "Tool argument validation failed:" name message)
                (mc/tool-error message))
              (do (log/trace "Found tool handler, executing tool:" name)
                  (-> (common/invoke request params (:handler tool) arguments)
                      (content/convert-result (:lifecycle request) map->tool-message (mcp/max-content-stream-bytes session))))))))
      (do
        (log/warn "Tool not found:" name)
        (log/trace "Available tools:" (keys (get-in session [:handlers :tools])))
        (c/invalid-params (format "Tool %s not found" name))))))
