(ns org.clojars.roklenarcic.mcp-server.legacy
  "API for legacy MCP protocol versions (2025-11-25 and earlier) and deprecated
   SEP-2577 sampling/roots helpers.

   Legacy handlers receive a request object that implements `core/Request`
   for era-neutral operations, `core/SessionScoped` for session context,
   and `LegacyExchange` for session identity and server-to-client RPC.
   Use `session-id` and `session-exchange` to reach a client outside a handler.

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
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (java.util.concurrent CompletableFuture)))

(defprotocol LegacyExchange
  "Session identity and client operations available only on legacy (2025-11-25 and
   earlier) session exchanges. Legacy exchanges also implement `core/Request`.

   Use `legacy-exchange?` to check whether a handler's request supports these
   operations.

   Client request options: :timeout is a positive integer in seconds (nil
   disables the timeout). Expiry completes the future with TimeoutException.
   :progress-callback is an optional function of one progress notification map."
  (^String session-id [this]
    "Returns the opaque string ID of this legacy session. Save it to look up
     a fresh `session-exchange` on the same server later.")
  (^CompletableFuture list-roots [this] [this opts]
    "Lists the client's root directories/URIs.

     Options: :timeout (default 30 seconds; nil disables), :progress-callback.

     Returns a CompletableFuture containing a vector of root objects. If the
     client supports roots list-change notifications, the request is shared
     until invalidated. Each caller has its own timeout. Cancellation or timeout
     only cancels the shared request once no callers are waiting.")
  (^CompletableFuture sampling [this sampling-request] [this sampling-request opts]
    "Requests the client to perform LLM sampling/completion.
     Returns CompletableFuture with result, or nil if client doesn't support sampling.

     Options: :timeout (default 300 seconds; nil disables), :progress-callback.

     sampling-request should be created with the sampling-request function.")
  (^CompletableFuture elicitation [this message json-schema] [this message json-schema opts]
    "Requests structured input from the user via the client (MCP elicitation/create, form mode).
     Returns CompletableFuture with result, or nil if client doesn't support form-mode elicitation.

     Parameters:
     - message: human-readable prompt presented to the user
     - json-schema: JSON Schema (a map) describing the expected response shape;
       MCP restricts this to a flat object schema with primitive properties

     Options: :timeout (default 900 seconds for the form response; nil disables),
     :progress-callback.")
  (^CompletableFuture elicitation-url [this message url elicitation-id]
    [this message url elicitation-id opts]
    "Requests the client to open a URL for out-of-band interaction (MCP 2025-11-25 URL mode elicitation).
     Returns CompletableFuture with result, or nil if client doesn't support URL-mode elicitation.

     Parameters:
     - message: human-readable message explaining why the interaction is needed
     - url: the URL that the user should navigate to
     - elicitation-id: a unique identifier for the elicitation

     Options: :timeout (default 300 seconds; nil disables), :progress-callback.
     The timeout covers consent to open the URL, not completion in the browser.")
  (notify-elicitation-complete [this elicitation-id]
    "Sends notifications/elicitation/complete (MCP 2025-11-25) when a URL-mode
     interaction finishes, so the client can retry the original request.
     Use the elicitationId from the original elicitation/create request."))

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

(defn ^:no-doc create-req-session
  "Creates a legacy exchange object implementing `core/Request`, `core/SessionScoped` and
   `LegacyExchange` from a session atom.

   Parameters:
   - rpc-session: the session atom
   - req-meta: request metadata, including `mcp/request-id` if available
   - params: the parsed request params; :_meta is exposed through `core/request-meta`."
  [rpc-session req-meta params]
  (let [raw-meta (:_meta params)
        sender (::mcp/send-to-client req-meta)
        base (rpc/base-request req-meta raw-meta)]
    (reify
      c/Request
      (server [_] (runtime/server rpc-session))
      (context [_] (:context (runtime/server rpc-session)))
      (transport-meta [_] (rpc/-transport-meta base))
      (notification-sender [_]
        (when (::mcp/send-to-client @rpc-session)
          (fn [method notif-params]
            (rpc/send-notification rpc-session sender method notif-params)
            true)))
      (request-meta [_] (rpc/-request-meta base))
      (client-spec [_]
        (let [{::mcp/keys [client-info client-capabilities protocol-version]} @rpc-session]
          {:clientInfo client-info
           :capabilities client-capabilities
           :protocolVersion protocol-version}))
      (input-responses [_] nil)
      (request-state [_] nil)
      (log-msg [_ level logger msg data]
        (l.logging/do-log rpc-session sender level logger msg data))
      (report-progress [_ msg]
        (l.client/notify-progress rpc-session sender (era/meta-get raw-meta :progressToken) msg))
      (cancelled-future [_] (rpc/-cancelled-future base))

      c/SessionScoped
      (session-context [_] (::mcp/session-context @rpc-session))

      LegacyExchange
      (session-id [_] (::mcp/id @rpc-session))
      (list-roots [this] (list-roots this nil))
      (list-roots [_ opts] (l.client/list-roots rpc-session sender opts))
      (sampling [this req] (sampling this req nil))
      (sampling [_ req opts]
        (when (-> @rpc-session ::mcp/client-capabilities :sampling)
          (l.client/do-sampling rpc-session sender req opts)))
      (elicitation [this message json-schema] (elicitation this message json-schema nil))
      (elicitation [_ message json-schema opts]
        (when-client-capability rpc-session [:elicitation :form]
                                #(l.client/do-elicitation rpc-session sender message json-schema opts)))
      (elicitation-url [this message url elicitation-id]
        (elicitation-url this message url elicitation-id nil))
      (elicitation-url [_ message url elicitation-id opts]
        (when-client-capability rpc-session [:elicitation :url]
                                #(l.client/do-elicitation-url rpc-session sender message url elicitation-id opts)))
      (notify-elicitation-complete [_ elicitation-id]
        (rpc/send-notification rpc-session sender "notifications/elicitation/complete"
                               {:elicitationId elicitation-id})))))

(defn session-ids
  "Snapshot vector of initialized legacy session IDs across this server's
   transports. A session can disconnect before `session-exchange` is called."
  [server]
  (vec (keys (:sessions server))))

(defn session-exchange
  "Returns a fresh `LegacyExchange` implementing `core/Request` and
   `core/SessionScoped` for an initialized session on this server, or nil
   if the ID is unknown or the session has disconnected.

   Use an ID from `session-id` or `session-ids`. Session context, logging and
   client communication are available, but there is no inbound request,
   transport metadata, progress token or cancellation tracking."
  [server id]
  (when-let [session (runtime/session-by-id server id)]
    (create-req-session session nil nil)))

(defn set-roots-changed-callback
  "Sets (or unsets if nil) a callback that is called whenever a legacy client's
   roots change.

   Parameters:
   - server: the shared server
   - callback: function (fn [exchange] ...) to call on root changes, or nil to unset

   Returns the server."
  [server callback]
  (if callback
    (do (log/info "Setting roots changed callback")
        (swap! (runtime/definition-atom server) update :handlers assoc :roots-changed-callback callback)
        (lazy/register! server callback))
    (do (log/info "Unsetting roots changed callback")
        (swap! (runtime/definition-atom server) update :handlers dissoc :roots-changed-callback)))
  server)

(def handle-changed-root
  "Handler for root change notifications from a legacy client."
  (l.client/wrap-check-init
   (fn [rpc-session req-meta params]
     (log/debug "Client reported root directory changes")
     (swap! rpc-session dissoc ::mcp/roots)
     (when-let [cb (-> (runtime/definition rpc-session) :handlers :roots-changed-callback)]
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
  (c/warn-sep-2577 ::sampling "Sampling is" "Integrate with LLM provider APIs directly instead.")
  (c/->InputRequest "sampling/createMessage" (content/sampling-params sampling-request)))

(defn roots-input
  "DEPRECATED: Roots are deprecated in MCP 2026-07-28 (SEP-2577). Pass
   directories or files via tool parameters, resource URIs or server
   configuration instead.

   Create a roots/list input request for use with `core/input-required`."
  {:deprecated "2026-07-28"}
  []
  (c/warn-sep-2577 ::roots "Roots are" "Pass directories or files via tool parameters, resource URIs or server configuration instead.")
  (c/->InputRequest "roots/list" nil))
