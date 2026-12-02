(ns org.clojars.roklenarcic.mcp-server.modern
  "API for handlers serving the modern protocol era (MCP 2026-07-28).

  Under the modern era handlers receive a `Request` (not a
   core/RequestExchange). Requests share a mutable server context atom, without
   protocol-level client sessions. The server cannot send requests to the client:
   to get input from the client (sampling,
  elicitation, roots) return `input-required` from the handler (Multi
  Round-Trip Requests).

  Handlers that want to serve both eras check what they received with
   core/legacy-exchange? and use core (legacy) or this namespace
  (modern) accordingly.

  Shared constructors (content, results, errors) are re-exported from core,
  so modern-only code needs only this namespace."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.util :refer [defalias]])
  (:import (java.util.concurrent CompletableFuture)))

(defonce ^:private warned (atom #{}))

(defn warn-deprecated
  "Logs a deprecation warning for feature (a keyword) the first time it is used."
  [feature message]
  (let [[old _] (swap-vals! warned conj feature)]
    (when-not (contains? old feature)
      (log/warn message))))

(def ^:private sep-2577
  "deprecated in MCP 2026-07-28 by SEP-2577, eligible for removal in the first revision on or after 2027-07-28")

(defprotocol Request
  "A modern (MCP 2026-07-28) request - the interface handlers receive under the
   modern protocol era."
  (context [this]
    "Returns the mutable server context atom supplied to the transport (created
     by server/make-session). All modern requests served by that instance share
     this atom, including requests from different HTTP clients. Changes persist
     across requests; handlers dereference it to read current server state.

     On stdio the atom belongs to the running server/stream. Applications manage
     any finer-grained user or workflow state, for example in a store held here.
     Client metadata and request-local data are exposed by the other accessors,
     not written into this shared atom.")
  (transport-meta [this]
    "Returns request-specific transport metadata. For HTTP this is the Ring
      request map, including middleware additions, plus `mcp/request-id`. On
      streams it contains `mcp/request-id` when present. Dispatch also supplies
      `mcp/operation`, a map with :method and, for tools/call or prompts/get,
     :name, or for resources/read, :uri. This identity comes from the parsed
     request and is used by MRTR to prevent cross-operation token reuse.")
  (notification-sender [this]
    "Returns a notification sender (fn [method params] ...), or nil when this
     request has no notification channel. The library builds and serializes the
     JSON-RPC notification envelope. Sending failures propagate as exceptions;
     the return value is not a delivery acknowledgement.

      On HTTP the sender writes only to this request's SSE response stream and
      is usable while that stream is open. Dispatch starts after stream attachment,
      so sends write directly without a pre-attachment notification buffer.
      On stdio it writes to the output stream.
      Notifications must be associated with the request or subscription they concern.
      Client input requests use input-required (MRTR), not this channel.
      The built-in subscriptions/listen handler manages its stream and adds
      subscription IDs separately; it does not expose a subscription-aware
      Request to the resource provider.")
  (request-meta [this]
    "Returns the inbound params._meta map verbatim (keys are not transformed),
     or nil. See client-spec for the protocol defined keys.")
  (input-responses [this]
    "Returns the client's responses to a previous input-required result
     (params.inputResponses), as a map of the input request keys (as parsed by the JSON adapter)
     to the client's result maps, or nil if none.

     Results are returned exactly as the client sent them:
     - elicitation: {:action \"accept\" :content {...}}
     - sampling: {:role ... :content ... :model ... :stopReason ...}
     - roots: {:roots [...]}")
  (request-state [this]
    "Returns the request state echoed back by the client from a previous
     input-required result (params.requestState), or nil. This value is
     attacker-controlled, see the request-state namespace.")
  (log-msg [this level logger msg data]
    "DEPRECATED: Logging is deprecated in MCP 2026-07-28 (SEP-2577). Log to
     stderr (stdio) or use OpenTelemetry instead.

     Logs a message to the client if the request asked for log messages.

     Parameters:
     - level: one of :debug, :info, :notice, :warning, :error, :critical, :alert, :emergency
     - logger: string identifying the logger
     - msg: log message string
     - data: optional additional data to include")
  (report-progress [this msg]
    "Reports progress to the client, msg is a map with :progress :total :message keys.
     Returns true if the notification was sent (the request carried a
     progressToken and the transport can stream notifications).")
  (^CompletableFuture req-cancelled-future [this]
    "Returns a CompletableFuture that completes with a cancellation reason if
     the request is cancelled, or nil when cancellation is unavailable (e.g.
     modern HTTP JSON responses without `mcp/register-cancel`, notifications,
     or untracked exchanges). Changing this future does not affect the
     request. Non-async callbacks attached to this future may run on a
     transport thread; use `.thenAcceptAsync` for blocking or heavy cleanup."))

;; --- Multi Round-Trip Requests (MRTR) ------------------------------------

(defrecord InputRequest [method params])

(defrecord InputRequired [input-requests request-state])

(defn elicitation-input
  "Create a form-mode elicitation input request for use with input-required.

   Parameters:
   - message: human-readable prompt presented to the user
   - json-schema: JSON Schema (map) describing the expected response shape"
  [message json-schema]
  (->InputRequest "elicitation/create" {:mode "form" :message message :requestedSchema json-schema}))

(defn elicitation-url-input
  "Create a URL-mode elicitation input request for use with input-required.

   Parameters:
   - message: human-readable message explaining why the interaction is needed
   - url: the URL that the user should navigate to"
  [message url]
  (->InputRequest "elicitation/create" {:mode "url" :message message :url url}))

(defn sampling-input
  "DEPRECATED: Sampling is deprecated in MCP 2026-07-28 (SEP-2577). Integrate
   with LLM provider APIs directly instead.

   Create a sampling input request for use with input-required.

   Parameters:
   - sampling-request: map created with the sampling-request function"
  {:deprecated "2026-07-28"}
  [sampling-request]
  (warn-deprecated ::sampling (str "Sampling is " sep-2577 ". Integrate with LLM provider APIs directly instead."))
  (->InputRequest "sampling/createMessage" (content/sampling-params sampling-request)))

(defn roots-input
  "DEPRECATED: Roots are deprecated in MCP 2026-07-28 (SEP-2577). Pass
   directories or files via tool parameters, resource URIs or server
   configuration instead.

   Create a roots/list input request for use with input-required."
  {:deprecated "2026-07-28"}
  []
  (warn-deprecated ::roots (str "Roots are " sep-2577 ". Pass directories or files via tool parameters, resource URIs or server configuration instead."))
  (->InputRequest "roots/list" nil))

(defn input-required
  "Create an input-required result (Multi Round-Trip Request).

   Tool, prompt and resource read handlers can return this to request
   additional input from the client. The client gathers the input and retries
   the original request with the responses, upon which the handler is called
   again; use input-responses and request-state to read them. Each retry
   carries the original request again (including tool/prompt arguments), so
   they do not need to be stored in request-state.

   Only supported under the modern protocol era; legacy handlers that return
   this get an internal error.

   Parameters:
   - input-requests: map of server-assigned string keys to input requests
     created with elicitation-input, elicitation-url-input, sampling-input or
     roots-input. May be nil if request-state is provided.
   - request-state: optional opaque string that the client echoes back on
     retry. Treat it as attacker-controlled input on the way back in, see the
     request-state namespace for integrity protection helpers."
  ([input-requests] (input-required input-requests nil))
  ([input-requests request-state]
   (when (and (empty? input-requests) (nil? request-state))
     (throw (ex-info "input-required needs at least one of input-requests or request-state" {})))
   (->InputRequired input-requests request-state)))

(defn input-required?
  "True if x is an input-required result."
  [x]
  (instance? InputRequired x))

(defn client-spec
  "Returns data about client capabilities and information, as sent in the
   request's _meta, exactly as the client sent them. Returns a map with :info, :capabilities and
   :protocol-version keys."
  [request]
  (let [m (request-meta request)]
    {:info (era/meta-get m era/meta-client-info)
     :capabilities (era/meta-get m era/meta-client-capabilities)
     :protocol-version (era/meta-get m era/meta-protocol-version)}))

(defn protocol-version
  "Returns the protocol version in use for the request."
  [request]
  (:protocol-version (client-spec request)))

;; --- re-exports of shared constructors -----------------------------------

;; errors
(defalias ->JSONRPCError c/->JSONRPCError)
(defalias map->JSONRPCError c/map->JSONRPCError)
(defalias invalid-request c/invalid-request)
(defalias invalid-params c/invalid-params)
(defalias internal-error c/internal-error)
(defalias resource-not-found c/resource-not-found)
(defalias header-mismatch c/header-mismatch)
(defalias missing-client-capability c/missing-client-capability)
(defalias unsupported-protocol-version c/unsupported-protocol-version)

;; content
(defalias content-annotations c/content-annotations)
(defalias resource c/resource)
(defalias resource-desc c/resource-desc)
(defalias audio-content c/audio-content)
(defalias image-content c/image-content)
(defalias embedded-content c/embedded-content)
(defalias resource-link c/resource-link)
(defalias text-content c/text-content)
(defalias message c/message)

;; results
(defalias prompt-resp c/prompt-resp)
(defalias completion-resp c/completion-resp)
(defalias tool-error c/tool-error)
(defalias tool-result c/tool-result)
(defalias resource-read-result c/resource-read-result)

;; sampling (for sampling-input), deprecated in MCP 2026-07-28 (SEP-2577)
(defalias ^{:deprecated "2026-07-28"} model-preferences c/model-preferences)
(defalias ^{:deprecated "2026-07-28"} sampling-request c/sampling-request)

(alter-meta! #'log-msg assoc :deprecated "2026-07-28")

(defn log-deprecation-warning
  "Called by Request implementations when log-msg is used."
  []
  (warn-deprecated ::logging (str "Logging is " sep-2577 ". Log to stderr (stdio) or use OpenTelemetry instead.")))
