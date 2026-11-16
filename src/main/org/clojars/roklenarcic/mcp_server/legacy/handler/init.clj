(ns org.clojars.roklenarcic.mcp-server.legacy.handler.init
  "The initialize handshake (legacy protocol versions only)."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(def server-protocol-version era/latest-legacy-version)

(def allowed-protocol-versions era/legacy-versions)

(def ->capabilities discover/->capabilities)

(defn initialize-handler [rpc-session _req-meta {:keys [protocolVersion capabilities clientInfo]}]
  (let [{::mcp/keys [server-info handlers] :as sess} @rpc-session]
    (cond
      (allowed-protocol-versions protocolVersion)
      (if (some? (::mcp/initialized? sess))
        (c/invalid-params "Session is initialized already")
        (do (swap! rpc-session
                   assoc
                   ::mcp/initialized? false
                   ::mcp/client-capabilities capabilities
                   ::mcp/client-info clientInfo
                   ::mcp/protocol-version protocolVersion)
            (?assoc {:protocolVersion protocolVersion
                     :serverInfo (discover/->server-info server-info)
                     :capabilities (->capabilities server-info handlers)}
                    :instructions (:instructions server-info))))

      (era/modern-versions protocolVersion)
      (c/invalid-request {:supported era/supported-versions :requested protocolVersion}
                         (format "Protocol version %s does not use the initialize handshake; send requests with per-request _meta instead. Supported versions: %s"
                                 protocolVersion era/supported-versions))

      :else
      (c/invalid-request (format "Invalid protocol version %s, supported version %s" protocolVersion allowed-protocol-versions)))))

(defn init-notify-handler [rpc-session _ _]
  (swap! rpc-session update ::mcp/initialized? #(if (false? %) true %))
  nil)

(defn add-init-handlers [m]
  (assoc m "initialize" initialize-handler "notifications/initialized" init-notify-handler))
