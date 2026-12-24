(ns org.clojars.roklenarcic.mcp-server.handler.completions
  "MCP completion/complete handler."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn completion-result
  "Normalizes a completion handler return value into the MCP wire CompleteResult
   format ({:completion {...}} with optional top-level :_meta).

   Accepts a full CompleteResult map or a sequential collection of strings.
   Returns at most 100 suggestions.
   JSONRPCError values are passed through unchanged. InputRequired is rejected
   because completion/complete does not support multi round-trip requests."
  [resp]
  (cond
    (instance? JSONRPCError resp) resp
    (c/input-required? resp) (c/internal-error "completion/complete does not support input-required")
    (sequential? resp) (c/completion-result resp)
    (and (map? resp) (contains? resp :completion)) (mc/normalize-completion-result resp)
    :else (throw (ex-info "Completion handler must return a sequence of strings or a completion-result"
                          {:type (type resp)}))))

(defn- params-error [ref argument context]
  (cond
    (not (map? ref))
    (c/invalid-params "Param 'ref' must be an object")

    (not (#{"ref/prompt" "ref/resource"} (:type ref)))
    (c/invalid-params "Param 'ref.type' must be 'ref/prompt' or 'ref/resource'")

    (and (= "ref/prompt" (:type ref)) (not (string? (:name ref))))
    (c/invalid-params "Param 'ref.name' must be a string")

    (and (= "ref/resource" (:type ref)) (not (string? (:uri ref))))
    (c/invalid-params "Param 'ref.uri' must be a string")

    (not (map? argument))
    (c/invalid-params "Param 'argument' must be an object")

    (not (string? (:name argument)))
    (c/invalid-params "Param 'argument.name' must be a string")

    (not (string? (:value argument)))
    (c/invalid-params "Param 'argument.value' must be a string")

    (and (some? context) (not (map? context)))
    (c/invalid-params "Param 'context' must be an object")

    (contains? context :arguments)
    (let [arguments (:arguments context)]
      (when-not (and (map? arguments) (every? string? (vals arguments)))
        (c/invalid-params "Param 'context.arguments' must be an object of strings")))))

(defn do-completion
  "Looks up the handler by prompt name or resource URI, falling back to the
   default handler. Both receive the request and wire params without :_meta."
  [server-context req-meta {:keys [ref argument context] :as params}]
  (let [{:keys [completions def-completion]} (:handlers (runtime/definition server-context))
        supported? (or (some? def-completion) (boolean (seq completions)))]
    (or
     (when-not supported?
       (log/info "Completion requested but completions are not supported")
       (c/method-not-found "completion/complete"))
     (params-error ref argument context)
     (let [{:keys [name type uri]} ref
           target (if (= "ref/resource" type) uri name)
           input (dissoc params :_meta)]
       (log/trace "Processing completion request - type:" type "target:" target "argument:" (:name argument))
       (log/trace "Completion argument value:" (:value argument))

       (if-let [handler (or (get completions [type target]) def-completion)]
         (do (log/trace "Invoking completion handler for" type "/" target)
             (-> (common/invoke server-context req-meta params #(handler % input))
                 (papply completion-result)))
         (do (log/info "No completion handler found for" type "/" target)
             (log/trace "Available specific completions:" (keys completions))
             (c/invalid-params (format "Completion %s/%s not found" type target))))))))
