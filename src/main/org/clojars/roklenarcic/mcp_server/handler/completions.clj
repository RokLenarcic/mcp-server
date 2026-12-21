(ns org.clojars.roklenarcic.mcp-server.handler.completions
  "This namespace handles completion-related MCP protocol operations.
   Completions provide auto-completion suggestions for various MCP entities
   such as resource URIs, prompt arguments, tool parameters, etc."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- normalize-completion [{:keys [values total hasMore] :as completion}]
  (when-not (sequential? values)
    (throw (ex-info "Completion :values must be a sequence of strings" {})))
  (when (and (contains? completion :total) (not (nat-int? total)))
    (throw (ex-info "Completion :total must be a non-negative integer" {})))
  (when (and (contains? completion :hasMore) (not (boolean? hasMore)))
    (throw (ex-info "Completion :hasMore must be a boolean" {})))
  ;; A wire map can supply lazy values without a total. Probe just one extra
  ;; suggestion rather than counting the entire sequence to detect truncation.
  (let [page (if (vector? values) values (vec (take 101 values)))
        truncated? (> (count page) 100)
        items (if truncated? (subvec page 0 100) page)]
    (when-not (every? string? items)
      (throw (ex-info "Completion :values must contain only strings" {})))
    (cond-> (assoc completion :values items)
      truncated? (assoc :hasMore true)
      (nil? (:_meta completion)) (dissoc :_meta))))

(defn- normalize-result [{:keys [completion _meta] :as result}]
  (when-not (map? completion)
    (throw (ex-info "Completion result :completion must be a map" {})))
  (when-not (or (nil? _meta) (map? _meta))
    (throw (ex-info "Completion result :_meta must be a map" {})))
  (cond-> (update result :completion normalize-completion)
    (nil? _meta) (dissoc :_meta)))

(defn completion-result
  "Normalizes a completion handler return value into the MCP wire CompleteResult
   format ({:completion {...}} with optional top-level :_meta).

   Accepts a full wire CompleteResult map (containing :completion), an inner
   completion map (containing :values), or a sequential collection of strings.
   Returns at most 100 suggestions.
   JSONRPCError values are passed through unchanged. InputRequired is rejected
   because completion/complete does not support multi round-trip requests."
  [resp]
  (cond
    (instance? JSONRPCError resp) resp
    (c/input-required? resp) (c/internal-error "completion/complete does not support input-required")
    (and (map? resp) (contains? resp :completion)) (normalize-result resp)
    (and (map? resp) (contains? resp :values)) (normalize-result {:completion resp})
    (sequential? resp) (normalize-result (c/completion-result resp))
    :else (throw (ex-info "Completion handler returned an invalid result" {:type (type resp)}))))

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
  "Processes a completion request by routing to the appropriate completion handler.

   This function implements the completion resolution strategy:
   1. First, try to find a specific completion handler for the ref type and target
   2. If not found, fall back to the general completion handler
   3. If no handlers are available, return an error

   Both specific and default completion handlers have the uniform 2-arity
   signature `(fn [request {:keys [ref argument context]}] ...)` receiving the
   MCP wire `completion/complete` params (without `:_meta`).

   Parameters:
   - server-context: the shared server or legacy session
   - params: completion request parameters containing:
     - :ref: map with :type identifying what to complete. The target is :name
       for prompt refs and :uri for resource refs (ref/resource)
     - :argument: map with :name and :value of the argument being completed
     - :context: optional map with previously-resolved arguments under :arguments
       (MCP 2025-06-18)

   Returns a completion response or error."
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

(def handler do-completion)
