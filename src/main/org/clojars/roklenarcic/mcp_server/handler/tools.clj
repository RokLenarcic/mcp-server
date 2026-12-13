(ns org.clojars.roklenarcic.mcp-server.handler.tools
  "This namespace handles tool-related MCP protocol operations.
  Tools are functions that clients can call with structured parameters.
  This handler manages tool registration, listing, and execution."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.protocol :as p])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn map->tool-message
  "Converts a tool execution result to outbound MCP tool response format.

   Parameters:
   - resp: tool execution result. May be a JSONRPCError, an InputRequired
     record, a plain CallToolResult wire map (containing :content, optional
     :isError, :structuredContent, :_meta), a content block or resource
     contents map, a sequential collection of content values, a non-map scalar,
     or nil.

   Returns a map in MCP tool response format with :content, :isError, and
   optional :structuredContent and :_meta keys."
  ([resp] (map->tool-message resp nil))
  ([resp stream-limit]
   (cond
     (instance? JSONRPCError resp)
     (do (log/debug "Tool returned JSONRPCError - code:" (:code resp))
         resp)

     (m/input-required? resp)
     resp

     (and (map? resp) (contains? resp :content) (not (contains? resp :role)))
     (do (log/debug "Tool returned result envelope")
         (cond-> (assoc resp
                        :content (content/->content-vector (:content resp) stream-limit)
                        :isError (boolean (:isError resp)))
           (nil? (:structuredContent resp)) (dissoc :structuredContent)
           (nil? (:_meta resp)) (dissoc :_meta)))

     :else
     (do (log/debug "Tool returned normal response")
         {:content (content/->content-vector resp stream-limit)
          :isError false}))))

(defn tools-list
  "Handles tools/list requests from the client.

   Parameters:
   - rpc-session: the session atom
   - cursor: optional pagination cursor from params

   Returns a map with :tools key containing the (possibly paginated) list of
   available tools. :nextCursor is included only when more pages remain."
  [rpc-session req-meta {:keys [cursor]}]
  (log/debug "Client requested tool list")
  (let [res (common/paginated-list rpc-session cursor :tools
                                   (map #(dissoc % :handler)
                                        (-> @rpc-session mcp/handlers :tools vals)))]
    (log/trace "Returning" (count (:tools res)) "tools")
    res))

(defn tools-call
  "Handles tools/call requests from the client.
   
   Parameters:
   - rpc-session: the session atom
   - params: request parameters containing :name (tool name) and :arguments (tool arguments)
   
   If a SchemaValidator is configured on the session (via set-params-validator) and
   the tool has an :inputSchema, arguments are validated before the handler is called.
   Invalid arguments produce an invalid-params error; the handler is never invoked.
   Validator exceptions are handled by the JSON-RPC dispatcher as internal errors.
   
   Returns the result of tool execution, or an error if the tool is not found
   or if argument validation fails."
  [rpc-session req-meta {:keys [name arguments] :as params}]
  (log/debug "Client requested tool execution - name:" name)
  (log/trace "Tool arguments:" arguments)

  (let [session @rpc-session]
    (if-let [tool (get-in session [mcp/handlers :tools name])]
      (let [arguments (if (nil? arguments) {} arguments)]
        (if-not (map? arguments)
          (c/invalid-params "Tool arguments must be an object")
          (let [validator (mcp/params-validator session)
                schema (:inputSchema tool)
                errors (when (some? schema)
                         (p/-validate validator (mcp/serde session) schema arguments))]
            (if (seq errors)
              (do (log/debug "Tool argument validation failed:" name errors)
                  (c/invalid-params (str "Schema validation failed: " (str/join "; " errors))))
              (do (log/trace "Found tool handler, executing tool:" name)
                  (-> (common/invoke rpc-session req-meta params #((:handler tool) % arguments))
                      (content/convert-result map->tool-message (mcp/max-content-stream-bytes session))))))))
      (do
        (log/warn "Tool not found:" name)
        (log/trace "Available tools:" (keys (get-in session [mcp/handlers :tools])))
        (c/invalid-params (format "Tool %s not found" name))))))

(defn add-tool-handlers [m]
  (assoc m
         "tools/list" [tools-list :request]
         "tools/call" [tools-call :request]))
