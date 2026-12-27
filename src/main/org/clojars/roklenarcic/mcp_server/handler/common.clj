(ns org.clojars.roklenarcic.mcp-server.handler.common
  "Functionality shared by handlers of both protocol eras.

  User handlers always receive a `core/Request`. Under the legacy era the
  request object also implements `legacy/LegacyExchange`; check
  `legacy/legacy-exchange?` when calling legacy server-to-client RPC."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.modern.request :as modern-request]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn exchange
  "Creates the `core/Request` for the incoming request, appropriate for its
   protocol era (also implementing `legacy/LegacyExchange` under legacy eras)."
  [request params]
  (if (:session request)
    (legacy/create-req-session request params)
    (modern-request/create-exchange request params)))

(defn- strip-handler [m]
  (dissoc m :handler))

(def ^:private handler-list-specs
  {:tools {:sort-key :name :strip-fn tool-registry/tool->wire}
   :prompts {:sort-key :name :strip-fn strip-handler}
   :resources {:sort-key :uri :strip-fn strip-handler}
   :resource-templates {:sort-key :name :result-key :resourceTemplates}})

(defn- build-wire-list [items-map {:keys [sort-key strip-fn]}]
  (let [items (vals items-map)]
    (vec (sort-by sort-key (if strip-fn (map strip-fn items) items)))))

(defn cache-wire-list
  "Attaches a lazy sorted wire-list cache entry for built-in handler map `kind`
   on `session-map`, keyed by reference identity of `(get-in session-map [:handlers kind])`."
  [session-map kind]
  (let [items-map (get-in session-map [:handlers kind])]
    (if (empty? items-map)
      (if (contains? (::mcp/wire-lists session-map) kind)
        (update session-map ::mcp/wire-lists dissoc kind)
        session-map)
      (assoc-in session-map [::mcp/wire-lists kind]
                [items-map (delay (build-wire-list items-map (handler-list-specs kind)))]))))

(defn- format-page [result-key res]
  (if (instance? JSONRPCError res)
    res
    (?assoc {result-key (:items res)} :nextCursor (:nextCursor res))))

(defn paginated-handler-list
  "Paginates built-in handler map `kind` (`:tools`, `:prompts`, `:resources`,
   `:resource-templates`) using its cached sorted wire vector when up to date,
   falling back to building it on demand if `:handlers` was modified directly."
  [session-map kind cursor]
  (let [{:keys [sort-key result-key] :or {result-key kind} :as spec} (handler-list-specs kind)
        items-map (get-in session-map [:handlers kind])
        [cached-src cached-delay] (get-in session-map [::mcp/wire-lists kind])
        wire-items (cond
                     (empty? items-map) []
                     (identical? items-map cached-src) @cached-delay
                     :else (build-wire-list items-map spec))]
    (format-page result-key
                 (pagination/paginate wire-items sort-key cursor (mcp/page-size session-map)))))

(defn list-handler [kind]
  (fn [{:keys [server]} {:keys [cursor]}]
    (paginated-handler-list @server kind cursor)))

(defn- reject-input-required [result]
  (if (c/input-required? result)
    (c/internal-error "input-required is only supported under MCP 2026-07-28")
    result))

(defn- handler-result [request result]
  (if (:session request)
    (papply result reject-input-required)
    result))

(defn invoke
  "Calls a handler with the application request and input, or a resource
   method with the provider first. Rejects input-required results on legacy
   sessions, including asynchronous results."
  ([request params handler input]
   (handler-result request (handler (exchange request params) input)))
  ([request params method provider input]
   (handler-result request (method provider (exchange request params) input))))

(defn handle-request-cancelled
  "Handles notifications/cancelled from the client by delegating to the
   transport's `::mcp/cancel-request` callback on the request."
  [request {:keys [requestId reason]}]
  (when-let [cancel! (::mcp/cancel-request request)]
    (cancel! requestId (if (string? reason) reason "Client cancelled")))
  nil)
