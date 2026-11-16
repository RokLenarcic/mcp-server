(ns org.clojars.roklenarcic.mcp-server.handler.completions
  "This namespace handles completion-related MCP protocol operations.
  Completions provide auto-completion suggestions for various MCP entities
  such as resource URIs, prompt arguments, tool parameters, etc."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn completion-result
  "Wraps a completion handler return value into the MCP wire format.

   MCP requires the result to be shaped as {:completion {...}}.
   JSONRPCError values are passed through unchanged so the caller
   receives a proper error response. InputRequired is rejected because
   completion/complete does not support multi round-trip requests."
  [resp]
  (cond
    (instance? JSONRPCError resp) resp
    (m/input-required? resp) (c/internal-error nil "completion/complete does not support input-required")
    :else {:completion resp}))

(defn do-completion
  "Processes a completion request by routing to the appropriate completion handler.

   This function implements the completion resolution strategy:
   1. First, try to find a specific completion handler for the ref type/name combination
   2. If not found, fall back to the general completion handler
   3. If no handlers are available, return an error

   Parameters:
   - rpc-session: the session atom
   - params: completion request parameters containing:
     - :ref: map with :type and :name identifying what to complete
     - :argument: map with :name and :value of the argument being completed
     - :context: optional map with previously-resolved arguments under :arguments
       (MCP 2025-06-18); forwarded as the trailing positional argument to
       user-defined handlers, or nil when absent.

   Returns a completion response or error."
  [rpc-session req-meta {{:keys [name type]} :ref :keys [argument context] :as params}]
  (log/trace "Processing completion request - type:" type "name:" name "argument:" (:name argument))
  (log/trace "Completion argument value:" (:value argument))

  ;; Try specific completion handler first
  (if-let [handler (get-in @rpc-session [::mcp/handlers :completions [type name]])]
    (do (log/trace "Found specific completion handler for" type "/" name)
        (-> (common/invoke rpc-session req-meta params
                           #(handler % (:name argument) (:value argument) context))
            (papply completion-result)))
    (if-let [handler (get-in @rpc-session [::mcp/handlers :def-completion])]
      (do (log/trace "Using general completion handler for" type "/" name)
          (-> (common/invoke rpc-session req-meta params
                             #(handler % type name (:name argument) (:value argument) context))
              (papply completion-result)))
      (do (log/info "No completion handler found for" type "/" name)
          (log/trace "Available specific completions:" (keys (get-in @rpc-session [::mcp/handlers :completions])))
          (log/trace "General completion handler available:" (some? (get-in @rpc-session [::mcp/handlers :def-completion])))
          (c/invalid-params (format "Completion %s/%s not found" type name))))))

(def handler do-completion)
