(ns org.clojars.roklenarcic.mcp-server.handler.common
  "Functionality shared by handlers of both protocol eras.

  Shared handlers (tools, prompts, resources, completions) don't know which
   protocol era they're serving. The era's dispatch middleware installs the
   request constructor in req-meta under ::mcp/exchange-fn, a function of
   [rpc-session req-meta params]. When absent, the legacy constructor is used.

  User handlers receive a core/RequestExchange under the legacy era and a
  modern/Request under the modern era. The two are deliberately not unified;
  handlers that serve both eras check which one they got with
   core/legacy-exchange?."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc papply]]))

(defn exchange
  "Creates the exchange for the request, appropriate for its protocol era:
   a core/RequestExchange (legacy) or a modern/Request (modern)."
  [rpc-session req-meta params]
  ((or (::mcp/exchange-fn req-meta) l.client/create-req-session) rpc-session req-meta params))

(defn exchange-session
  "Returns the session/context atom from either a legacy RequestExchange or a
   modern Request, or nil otherwise."
  [exchange]
  (cond
    (c/legacy-exchange? exchange) (c/get-session exchange)
    (satisfies? m/Request exchange) (m/context exchange)))

(defn paginated-list
  "Sorts `items` by `:name`, paginates using the session's configured page size,
   and returns `{result-key page}` with `:nextCursor` when more pages remain."
  [rpc-session cursor result-key items]
  (let [page-size (mcp/page-size @rpc-session)
        {:keys [items nextCursor]} (pagination/paginate (sort-by :name items) :name cursor page-size)]
    (?assoc {result-key items} :nextCursor nextCursor)))

(defn- reject-input-required [result]
  (if (m/input-required? result)
    (c/internal-error nil "input-required is only supported under MCP 2026-07-28")
    result))

(defn invoke
  "Invokes a user handler via `call` (fn [exchange] result).

   Returns the result (possibly a CompletableFuture). Under the modern era an
   input-required result is returned as-is (converted to the wire by the era
   middleware); under the legacy era it is turned into an internal error."
  ([request call]
   (let [result (call request)]
     (if (c/legacy-exchange? request)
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
