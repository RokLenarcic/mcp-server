(ns org.clojars.roklenarcic.mcp-server.legacy
  "API for legacy MCP protocol versions (2025-11-25 and earlier) and deprecated
   SEP-2577 sampling/roots helpers.

   Legacy handlers receive a request object that implements both `core/Request`
   (for era-neutral operations: server, state, transport-meta, request-meta,
   client-spec, report-progress, cancelled-future, log-msg, notification-sender)
   and `LegacyExchange` (for server-to-client RPC: sampling, elicitation,
   elicitation-url, list-roots).

   For legacy HTTP session storage, see `org.clojars.roklenarcic.mcp-server.legacy.server.http`."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as l.client]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as l.logging]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc stringify-meta-keys]])
  (:import (java.util.concurrent CompletableFuture)))

(def ^:private sep-2577
  "deprecated in MCP 2026-07-28 by SEP-2577, eligible for removal in the first revision on or after 2027-07-28")

(defprotocol LegacyExchange
  "Server-to-client RPC operations available only on legacy (2025-11-25 and
   earlier) session exchanges. Legacy exchanges also implement `core/Request`.

   Use `legacy-exchange?` to check whether a handler's request supports these
   operations."
  (^CompletableFuture list-roots [this] [this progress-callback]
    "Lists the client's root directories/URIs.

     If progress-callback is supplied, it will be called when client reports progress.

     Returns a CompletableFuture containing a vector of root objects. If the
     client supports roots list-change notifications, the request is shared
     and cancelling this future only cancels the caller's wait.")
  (^CompletableFuture sampling [this sampling-request] [this sampling-request progress-callback]
    "Requests the client to perform LLM sampling/completion.
     Returns CompletableFuture with result, or nil if client doesn't support sampling.

     If progress-callback is supplied, it will be called when client reports progress.

     sampling-request should be created with the sampling-request function.")
  (^CompletableFuture elicitation [this message json-schema] [this message json-schema progress-callback]
    "Requests structured input from the user via the client (MCP elicitation/create, form mode).
     Returns CompletableFuture with result, or nil if client doesn't support form-mode elicitation.

     Parameters:
     - message: human-readable prompt presented to the user
     - json-schema: JSON Schema (a map) describing the expected response shape;
       MCP restricts this to a flat object schema with primitive properties

     If progress-callback is supplied, it will be called when client reports progress.")
  (^CompletableFuture elicitation-url [this message url elicitation-id]
    [this message url elicitation-id progress-callback]
    "Requests the client to open a URL for out-of-band interaction (MCP 2025-11-25 URL mode elicitation).
     Returns CompletableFuture with result, or nil if client doesn't support URL-mode elicitation.

     Parameters:
     - message: human-readable message explaining why the interaction is needed
     - url: the URL that the user should navigate to
     - elicitation-id: a unique identifier for the elicitation

     If progress-callback is supplied, it will be called when client reports progress."))

(defprotocol LegacyResourceSubscriptions
  "Optional protocol for custom resource providers that support legacy
   (2025-11-25 and earlier) per-session `resources/subscribe` and
   `resources/unsubscribe` requests.

   If a provider also implements `resources/ResourceSubscriptions`, its
   `supports-subscriptions?` result controls whether subscriptions are active
   in both eras."
  (subscribe [this exchange uri]
    "Subscribes the client to receive notifications when `uri` changes.

     The provider is responsible for existence and authorization checks;
     return `core/resource-not-found` or another `JSONRPCError` on failure.

     Returns `this` (or any non-error value) on success or a `JSONRPCError` on
     failure, either directly or in a `CompletableFuture`.")
  (unsubscribe [this exchange uri]
    "Removes the client's subscription to `uri`.

     Returns `this` (or any non-error value) on success or a `JSONRPCError` on
     failure, either directly or in a `CompletableFuture`.")
  (subscribed? [this exchange uri]
    "Returns true if the legacy session's client is currently subscribed to
     notifications for `uri`, false otherwise."))

(defn legacy-subscriptions-supported?
  "True if `provider` supports legacy per-session resource subscriptions."
  [provider]
  (boolean (and (satisfies? LegacyResourceSubscriptions provider)
                (or (not (satisfies? res/ResourceSubscriptions provider))
                    (res/supports-subscriptions? provider)))))

(defn legacy-exchange?
  "True if x is a legacy exchange implementing `LegacyExchange`, false otherwise
   (e.g. an MCP 2026-07-28 Request)."
  [x]
  (satisfies? LegacyExchange x))

(defn- when-client-capability [rpc-session cap-path f]
  (when (era/has-capability? (::mcp/client-capabilities @rpc-session) cap-path)
    (f)))

(defn create-req-session
  "Creates a legacy exchange object implementing both `core/Request` and
   `LegacyExchange` from a session atom.

   Parameters:
   - rpc-session: the session atom
   - req-meta: request metadata, including `mcp/request-id` if available
   - params: the parsed request params; :_meta is exposed through `core/request-meta`."
  [rpc-session req-meta params]
  (let [raw-meta (:_meta params)
        transport-meta (delay (rpc/sanitize-transport-meta req-meta))
        req-meta-map (when (map? raw-meta) (delay (stringify-meta-keys raw-meta)))
        cancelled (when-let [^CompletableFuture fut (rpc/cancelled-future req-meta)]
                    (delay (.copy fut)))]
    (reify
      c/Request
      (server [_] rpc-session)
      (state [_] (:state @rpc-session))
      (transport-meta [_] @transport-meta)
      (notification-sender [_]
        (when (::mcp/send-to-client @rpc-session)
          (fn [method notif-params]
            (rpc/send-notification rpc-session method notif-params)
            true)))
      (request-meta [_] (if req-meta-map @req-meta-map raw-meta))
      (client-spec [_]
        (let [{::mcp/keys [client-info client-capabilities protocol-version]} @rpc-session]
          {:clientInfo client-info
           :capabilities client-capabilities
           :protocolVersion protocol-version}))
      (input-responses [_] nil)
      (request-state [_] nil)
      (log-msg [_ level logger msg data]
        (l.logging/do-log rpc-session level logger msg data))
      (report-progress [_ msg]
        (l.client/notify-progress rpc-session (era/meta-get raw-meta :progressToken) msg))
      (cancelled-future [_]
        (when cancelled @cancelled))

      LegacyExchange
      (list-roots [_] (l.client/list-roots rpc-session nil))
      (list-roots [_ progress-callback] (l.client/list-roots rpc-session progress-callback))
      (sampling [this req] (sampling this req nil))
      (sampling [_ req progress-callback]
        (when (-> @rpc-session ::mcp/client-capabilities :sampling)
          (l.client/do-sampling rpc-session req progress-callback)))
      (elicitation [this message json-schema] (elicitation this message json-schema nil))
      (elicitation [_ message json-schema progress-callback]
        (when-client-capability rpc-session [:elicitation :form]
                                #(l.client/do-elicitation rpc-session message json-schema progress-callback)))
      (elicitation-url [this message url elicitation-id]
        (elicitation-url this message url elicitation-id nil))
      (elicitation-url [_ message url elicitation-id progress-callback]
        (when-client-capability rpc-session [:elicitation :url]
                                #(l.client/do-elicitation-url rpc-session message url elicitation-id progress-callback))))))

(defn exchange
  "Creates a legacy session-level exchange (implementing `core/Request` and
   `LegacyExchange`) for background client communication (logging, roots,
   sampling, elicitation) outside a handler.

   For stdio, supply the running server's session atom. For legacy HTTP,
   supply the actual live client session, not the server template. The session
   must have a transport sender installed for client communication.

   This does not represent an inbound request: it has no request params or
   progress token. Cancellation tracking is unavailable unless `req-meta`
   supplies `::mcp/cancelled-future`. Inside handlers, use the supplied request."
  ([session] (exchange session nil))
  ([session req-meta] (create-req-session session req-meta {})))

(defn notify-elicitation-complete
  "Sends notifications/elicitation/complete to the client (MCP 2025-11-25,
   legacy sessions only; removed in 2026-07-28).

   Call this when an out-of-band URL-mode elicitation interaction completes on
   the server side, to inform the client that it may retry the original request.

   Parameters:
   - session: the session atom
   - elicitation-id: the elicitationId from the original elicitation/create request"
  [session elicitation-id]
  (rpc/send-notification session "notifications/elicitation/complete"
                         {:elicitationId elicitation-id}))

(defn set-roots-changed-callback
  "Sets (or unsets if nil) a callback that is called whenever a legacy client's
   roots change.

   Parameters:
   - session: the session atom
   - callback: function (fn [exchange] ...) to call on root changes, or nil to unset

   Returns the session atom."
  [session callback]
  (if callback
    (do (log/info "Setting roots changed callback")
        (swap! session update :handlers assoc :roots-changed-callback callback)
        (lazy/register! session callback))
    (do (log/info "Unsetting roots changed callback")
        (swap! session update :handlers dissoc :roots-changed-callback)))
  session)

(def handle-changed-root
  "Handler for root change notifications from a legacy client."
  (l.client/wrap-check-init
   (fn [rpc-session req-meta params]
     (log/debug "Client reported root directory changes")
     (swap! rpc-session dissoc ::mcp/roots)
     (when-let [cb (-> @rpc-session :handlers :roots-changed-callback)]
       (cb (create-req-session rpc-session req-meta params)))
     nil)))

;; --- Sampling & deprecated SEP-2577 MRTR input constructors --------------

(defn model-preferences
  "Create a wire-shaped ModelPreferences map for a sampling request.

   Parameters:
   - hints: vector of model hints (e.g., [{:name \"claude-3-sonnet\"}])
   - intelligence-priority: priority for intelligence vs speed (double)
   - speed-priority: priority for speed vs intelligence (double)"
  [hints intelligence-priority speed-priority]
  (?assoc {}
          :hints hints
          :intelligencePriority intelligence-priority
          :speedPriority speed-priority))

(defn sampling-request
  "Create a wire-shaped `sampling/createMessage` params map.

   Parameters:
   - messages: one or more message maps, content block maps, or strings
   - model-preferences: wire ModelPreferences map (e.g., from `model-preferences`)
   - system-prompt: string containing the system prompt
   - max-tokens: maximum number of tokens to generate"
  [messages model-preferences system-prompt max-tokens]
  (?assoc {:messages (if (sequential? messages) (vec messages) [messages])}
          :modelPreferences (not-empty model-preferences)
          :systemPrompt system-prompt
          :maxTokens max-tokens))

(defn sampling-input
  "DEPRECATED: Sampling is deprecated in MCP 2026-07-28 (SEP-2577). Integrate
   with LLM provider APIs directly instead.

   Create a sampling input request for use with `core/input-required`.

   Parameters:
   - sampling-request: map created with `sampling-request`"
  {:deprecated "2026-07-28"}
  [sampling-request]
  (c/warn-deprecated ::sampling (str "Sampling is " sep-2577 ". Integrate with LLM provider APIs directly instead."))
  (c/->InputRequest "sampling/createMessage" (content/sampling-params sampling-request)))

(defn roots-input
  "DEPRECATED: Roots are deprecated in MCP 2026-07-28 (SEP-2577). Pass
   directories or files via tool parameters, resource URIs or server
   configuration instead.

   Create a roots/list input request for use with `core/input-required`."
  {:deprecated "2026-07-28"}
  []
  (c/warn-deprecated ::roots (str "Roots are " sep-2577 ". Pass directories or files via tool parameters, resource URIs or server configuration instead."))
  (c/->InputRequest "roots/list" nil))
