(ns org.clojars.roklenarcic.mcp-server.era
  "Protocol era constants and helpers.

  MCP has two eras:
  - legacy: protocol versions that establish a session with an `initialize`
    handshake (2025-11-25 and earlier)
  - modern: protocol versions that carry version, client info and client
    capabilities on every request in `_meta` (2026-07-28 and later)

   This namespace can be required from anywhere; its dependencies do not load
   the server or transports."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key]]))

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

(defn has-capability?
  "Whether the client capabilities declare an object at path. Elicitation
   modes must be declared explicitly; an empty elicitation object also
   implies form support for backward compatibility."
  [capabilities path]
  (or (map? (get-in capabilities path))
      (and (= path [:elicitation :form]) (= {} (:elicitation capabilities)))))

(def latest-legacy-version "2025-11-25")

(def latest-modern-version "2026-07-28")

(def meta-protocol-version "io.modelcontextprotocol/protocolVersion")
(def meta-client-info "io.modelcontextprotocol/clientInfo")
(def meta-client-capabilities "io.modelcontextprotocol/clientCapabilities")
(def meta-log-level "io.modelcontextprotocol/logLevel")
(def meta-server-info "io.modelcontextprotocol/serverInfo")
(def meta-subscription-id "io.modelcontextprotocol/subscriptionId")

(defn- alt-meta-key [k]
  (case k
    "io.modelcontextprotocol/protocolVersion" :io.modelcontextprotocol/protocolVersion
    :io.modelcontextprotocol/protocolVersion "io.modelcontextprotocol/protocolVersion"
    "io.modelcontextprotocol/clientInfo" :io.modelcontextprotocol/clientInfo
    :io.modelcontextprotocol/clientInfo "io.modelcontextprotocol/clientInfo"
    "io.modelcontextprotocol/clientCapabilities" :io.modelcontextprotocol/clientCapabilities
    :io.modelcontextprotocol/clientCapabilities "io.modelcontextprotocol/clientCapabilities"
    "io.modelcontextprotocol/logLevel" :io.modelcontextprotocol/logLevel
    :io.modelcontextprotocol/logLevel "io.modelcontextprotocol/logLevel"
    "io.modelcontextprotocol/serverInfo" :io.modelcontextprotocol/serverInfo
    :io.modelcontextprotocol/serverInfo "io.modelcontextprotocol/serverInfo"
    "io.modelcontextprotocol/subscriptionId" :io.modelcontextprotocol/subscriptionId
    :io.modelcontextprotocol/subscriptionId "io.modelcontextprotocol/subscriptionId"
    "progressToken" :progressToken
    :progressToken "progressToken"
    nil))

(defn meta-get
  "Reads a reserved `_meta` key. JSON parsers may produce string or keyword
  keys, so both are tried (see util/get-key)."
  [m k]
  (if-some [alt (alt-meta-key k)]
    (get-key m k alt)
    (get-key m k)))

(defn modern-meta?
  "True when a `_meta` map carries a modern protocol version declaration."
  [_meta]
  (some? (meta-get _meta meta-protocol-version)))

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
   - other notifications are modern unless a legacy session was initialized
   - everything else (initialize, legacy requests) is legacy"
  [legacy-initialized? parsed]
  (cond
    (= :client-resp (:method parsed)) false
    (modern-message? parsed) true
    (= :notification (:item-type parsed)) (not legacy-initialized?)
    :else false))
