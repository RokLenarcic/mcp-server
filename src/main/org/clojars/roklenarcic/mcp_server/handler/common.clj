(ns org.clojars.roklenarcic.mcp-server.handler.common
  "Functionality shared by handlers of both protocol eras.

  Shared handlers (tools, prompts, resources, completions) don't know which
  protocol era they're serving. The era's dispatch middleware installs the
  request constructor in req-meta under ::mcp/exchange-fn, a function of
  [rpc-session req-meta params]. When absent, the legacy constructor is used.

  User handlers always receive a `core/Request`. Under the legacy era the
  request object also implements `legacy/LegacyExchange`; check
  `legacy/legacy-exchange?` when calling legacy server-to-client RPC."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc papply]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn exchange
  "Creates the `core/Request` for the incoming request, appropriate for its
   protocol era (also implementing `legacy/LegacyExchange` under legacy eras)."
  [rpc-session req-meta params]
  ((or (::mcp/exchange-fn req-meta) legacy/create-req-session) rpc-session req-meta params))

(defn- strip-handler [m]
  (dissoc m :handler))

(def ^:private handler-list-specs
  {:tools {:sort-key :name :strip-fn tool-registry/tool->wire}
   :prompts {:sort-key :name :strip-fn strip-handler}
   :resources {:sort-key :uri :strip-fn strip-handler}
   :resource-templates {:sort-key :name :strip-fn nil}})

(defn- build-wire-list [items-map sort-key strip-fn]
  (if (empty? items-map)
    []
    (let [items (vals items-map)
          wire-items (if strip-fn (map strip-fn items) items)]
      (vec (sort-by sort-key wire-items)))))

(defn cache-wire-list
  "Attaches a lazy sorted wire-list cache entry for built-in handler map `kind`
   on `session-map`, keyed by reference identity of `(get-in session-map [:handlers kind])`."
  [session-map kind]
  (let [items-map (get-in session-map [:handlers kind])]
    (if (empty? items-map)
      (if (contains? (::mcp/wire-lists session-map) kind)
        (update session-map ::mcp/wire-lists dissoc kind)
        session-map)
      (let [{:keys [sort-key strip-fn]} (get handler-list-specs kind)]
        (assoc-in session-map [::mcp/wire-lists kind]
                  [items-map (delay (build-wire-list items-map sort-key strip-fn))])))))

(defn- format-page [result-key res]
  (if (instance? JSONRPCError res)
    res
    (?assoc {result-key (:items res)} :nextCursor (:nextCursor res))))

(defn paginated-handler-list
  "Paginates built-in handler map `kind` (`:tools`, `:prompts`, `:resources`,
   `:resource-templates`) using its cached sorted wire vector when up to date,
   falling back to building it on demand if `:handlers` was modified directly."
  [session-map kind cursor result-key]
  (let [{:keys [sort-key strip-fn]} (get handler-list-specs kind)
        items-map (get-in session-map [:handlers kind])
        wire-items (if (empty? items-map)
                     []
                     (let [[cached-src cached-delay] (get-in session-map [::mcp/wire-lists kind])]
                       (if (identical? items-map cached-src)
                         @cached-delay
                         (build-wire-list items-map sort-key strip-fn))))]
    (format-page result-key
                 (pagination/paginate wire-items sort-key cursor (mcp/page-size session-map)))))

(defn paginated-list
  "Sorts `items` by `:name`, paginates using the session's configured page size,
   and returns `{result-key page}` with `:nextCursor` when more pages remain,
   or a JSON-RPC error when `cursor` is invalid."
  [rpc-session cursor result-key items]
  (let [page-size (mcp/page-size @rpc-session)
        sorted (if (empty? items) [] (vec (sort-by :name items)))]
    (format-page result-key (pagination/paginate sorted :name cursor page-size))))

(defn- reject-input-required [result]
  (if (c/input-required? result)
    (c/internal-error "input-required is only supported under MCP 2026-07-28")
    result))

(defn invoke
  "Invokes a user handler via `call` (fn [request] result).

   Returns the result (possibly a CompletableFuture). Under MCP 2026-07-28 an
   input-required result is returned as-is (converted to the wire by the era
   middleware); under the legacy era it is turned into an internal error."
  ([request call]
   (let [result (call request)]
     (if (legacy/legacy-exchange? request)
       (papply result reject-input-required)
       result)))
  ([rpc-session req-meta params call]
   (invoke (exchange rpc-session req-meta params) call)))

(defn handle-request-cancelled
  "Handles notifications/cancelled from the client by delegating to the
   transport's `::mcp/cancel-request` callback in `req-meta`."
  [_rpc-session req-meta {:keys [requestId reason]}]
  (let [reason (or reason "Client cancelled")]
    (log/infof "Request %s cancelled: %s" requestId reason)
    (when-let [cancel! (::mcp/cancel-request req-meta)]
      (cancel! requestId reason)))
  nil)
