(ns org.clojars.roklenarcic.mcp-server.era
  "Protocol era constants and helpers.

  MCP has two eras:
  - legacy: protocol versions that establish a session with an `initialize`
    handshake (2025-11-25 and earlier)
  - modern: protocol versions that carry version, client info and client
    capabilities on every request in `_meta` (2026-07-28 and later)

   This namespace can be required from anywhere; its dependencies do not load
   the server or transports."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key lookup-map ordered-array?]]))

(def modern-versions
  "Supported modern (stateless, per-request _meta) protocol versions."
  #{"2026-07-28"})

(def legacy-versions
  "Supported legacy (initialize handshake) protocol versions."
  #{"2025-06-18" "2025-11-25"})

(def supported-versions
  "All supported protocol versions, newest first."
  ["2026-07-28" "2025-11-25" "2025-06-18"])

(defn normalize-supported-versions [versions]
  (when-not (and (or (sequential? versions) (set? versions))
                 (seq versions)
                 (every? (set supported-versions) versions))
    (throw (ex-info "Supported protocol versions must be a non-empty subset of the implemented versions"
                    {:configured versions :supported supported-versions})))
  (filterv (set versions) supported-versions))

(defn enabled-versions [context]
  (get context mcp/supported-versions supported-versions))

(defn version-enabled? [context version]
  (boolean (some #{version} (enabled-versions context))))

(defn legacy-enabled? [context]
  (boolean (some legacy-versions (enabled-versions context))))

(defn modern-enabled? [context]
  (boolean (some modern-versions (enabled-versions context))))

(defn has-capability?
  "Whether the client capabilities declare an object at path. Each key in
   the capabilities map may be a keyword or string. Elicitation
   modes must be declared explicitly; an empty elicitation object also
   implies form support for backward compatibility."
  [capabilities path]
  (let [field #(get-key (lookup-map %1) %2)]
    (or (some? (lookup-map (reduce field capabilities path)))
        (and (= path [:elicitation :form])
             (= {} (lookup-map (field capabilities :elicitation)))))))

(def latest-legacy-version "2025-11-25")

(def latest-modern-version "2026-07-28")

(defn sampling-block-type
  "Read the wire type consistently for capability checks and raw MRTR histories."
  [block]
  (let [t (get-key (lookup-map block) :type)
        s (cond
            (simple-ident? t) (name t)
            (string? t) t)]
    (when (and s (not (str/blank? s))) s)))

(defn- sampling-tool-block? [block]
  (#{"tool_use" "tool_result"} (sampling-block-type block)))

(defn extended-sampling-message? [message single-block?]
  (when-let [message (lookup-map message)]
    (or (sampling-tool-block? message)
        ;; An extension block can have its own :content field.
        (when (or (contains? message :role) (contains? message "role"))
          (let [content (get-key message :content)]
            (if (ordered-array? content)
              (or single-block? (some sampling-tool-block? content))
              (sampling-tool-block? content)))))))

(defn sampling-tool-options? [params]
  ;; Even an empty tools list requires sampling.tools.
  (some #(contains? params %) [:tools "tools" :toolChoice "toolChoice"]))

(defn sampling-capability
  "The required client capability, or nil for a sampling feature unavailable
   in the negotiated version."
  ([params] (sampling-capability params latest-modern-version))
  ([params version]
   (let [single-block? (= version "2025-06-18")
         params (lookup-map params)
         messages (get-key params :messages)
         items (if (ordered-array? messages) messages [messages])]
     (if (or (sampling-tool-options? params)
             (some #(extended-sampling-message? % single-block?) items))
       (when-not single-block? [:sampling :tools])
       [:sampling]))))

(def meta-protocol-version "io.modelcontextprotocol/protocolVersion")
(def meta-client-info "io.modelcontextprotocol/clientInfo")
(def meta-client-capabilities "io.modelcontextprotocol/clientCapabilities")
(def meta-log-level "io.modelcontextprotocol/logLevel")
(def meta-server-info "io.modelcontextprotocol/serverInfo")
(def meta-subscription-id "io.modelcontextprotocol/subscriptionId")

(def ^:private alt-meta-keys
  (into {}
        (mapcat (fn [s]
                  (let [kw (keyword s)]
                    [[s kw] [kw s]])))
        [meta-protocol-version
         meta-client-info
         meta-client-capabilities
         meta-log-level
         meta-server-info
         meta-subscription-id
         "progressToken"]))

(defn meta-get
  "Reads a reserved `_meta` key. JSON parsers may produce string or keyword
  keys, so both are tried (see util/get-key)."
  [m k]
  (if-some [alt (get alt-meta-keys k)]
    (get-key m k alt)
    (get-key m k)))

(defn meta-contains?
  "Whether a reserved `_meta` field is present, including an explicit null."
  [m k]
  (and (map? m) (or (contains? m k) (contains? m (alt-meta-keys k)))))

(defn valid-client-info? [client-info]
  (and (map? client-info)
       (string? (get-key client-info :name))
       (string? (get-key client-info :version))))

(defn progress-token-error [_meta]
  (when (meta-contains? _meta :progressToken)
    (let [token (meta-get _meta :progressToken)]
      (when-not (or (string? token) (integer? token))
        (c/invalid-params "progressToken must be a string or integer"
                          {:invalidMeta ["progressToken"]})))))

(defn modern-meta?
  "True when a `_meta` map carries a modern protocol version declaration."
  [_meta]
  (meta-contains? _meta meta-protocol-version))

(defn modern-message?
  "True when a parsed JSON-RPC message should be served with modern semantics:
  it is `server/discover`, or its params carry a modern `_meta`."
  [{:keys [method params]}]
  (or (= "server/discover" method)
      (= "subscriptions/listen" method)
      (modern-meta? (:_meta params))))

(defn modern-connection-message?
  "Decides whether a parsed message on a multiplexed bidirectional connection
   (stdio, WebSocket) is served with modern (2026-07-28) or legacy semantics.

   - client responses are legacy (only legacy servers send requests)
   - server/discover, subscriptions/listen and messages with modern _meta are modern
   - cancellations are modern when legacy support is disabled
   - other notifications are modern unless a legacy session was initialized
   - everything else (initialize, legacy requests) is legacy"
  ([legacy-initialized? parsed]
   (modern-connection-message? {} legacy-initialized? parsed))
  ([context legacy-initialized? parsed]
   (cond
     (= :client-resp (:method parsed)) false
     (modern-message? parsed) true
     ;; On legacy-only connections, cancellation is intentionally dropped until
     ;; initialize establishes the session. Initialize itself cannot be cancelled;
     ;; this leaves the edge case of a ping still pending during the handshake.
     (= :notification (:item-type parsed))
     (or (not legacy-initialized?)
         (and (= "notifications/cancelled" (:method parsed))
              (not (legacy-enabled? context))))
     :else false)))

(defn modern-version-error
  "Validate a supplied modern protocol version before dispatch or in middleware."
  [context version]
  (cond
    (not (string? version))
    (c/invalid-params (str meta-protocol-version " must be a string") {:invalidMeta [meta-protocol-version]})

    (not (and (modern-versions version) (version-enabled? context version)))
    (c/unsupported-protocol-version (enabled-versions context) version)))

(defn protocol-version-error
  "Validates the protocol era/version of a parsed message on a multiplexed
   connection (stdio, WebSocket). Returns a `JSONRPCError` or nil if allowed."
  [context modern? {:keys [method params]}]
  (let [version (meta-get (:_meta params) meta-protocol-version)]
    (cond
      (and modern? (some? version))
      (modern-version-error context version)

      (and modern? (not (modern-enabled? context)))
      (c/invalid-request "Modern protocol versions are disabled"
                         {:supported (enabled-versions context)})

      (and (not modern?) (not= "initialize" method) (not (legacy-enabled? context)))
      (c/invalid-request "Legacy protocol versions are disabled"
                         {:supported (enabled-versions context)}))))

(def list-changed-methods
  {:tools "notifications/tools/list_changed"
   :prompts "notifications/prompts/list_changed"
   :resources "notifications/resources/list_changed"})

(defn changed-list-kinds
  "Returns a vector of changed list kinds (:tools, :prompts, :resources)
   between `old-handlers` and `new-handlers`, or nil when handlers are identical."
  [old-handlers new-handlers]
  (when-not (identical? old-handlers new-handlers)
    (cond-> []
      (tool-registry/tools-changed? (:tools old-handlers) (:tools new-handlers)) (conj :tools)
      (not= (:prompts old-handlers) (:prompts new-handlers)) (conj :prompts)
      (resources/list-changed? old-handlers new-handlers) (conj :resources))))
