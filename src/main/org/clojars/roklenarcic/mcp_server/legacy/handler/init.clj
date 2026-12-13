(ns org.clojars.roklenarcic.mcp-server.legacy.handler.init
  "The initialize handshake (legacy protocol versions only)."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc get-key]]))

(def server-protocol-version era/latest-legacy-version)

(def allowed-protocol-versions era/legacy-versions)

(def ->capabilities discover/->capabilities)

(defn- valid-client-info? [client-info]
  (and (map? client-info)
       (string? (get-key client-info :name))
       (string? (get-key client-info :version))))

(defn initialize-handler [rpc-session _req-meta {:keys [protocolVersion capabilities clientInfo]}]
  (let [{::mcp/keys [server-info handlers] :as sess} @rpc-session
        enabled (era/enabled-versions sess)
        enabled-legacy (filterv allowed-protocol-versions enabled)]
    (cond
      (empty? enabled-legacy)
      (c/invalid-request (cond-> {:supported enabled}
                           (some? protocolVersion) (assoc :requested protocolVersion))
                         "Legacy protocol versions are disabled")

      (not (and (string? protocolVersion) (seq protocolVersion)))
      (c/invalid-params "Param 'protocolVersion' must be a non-empty string")

      (and (era/modern-versions protocolVersion) (era/version-enabled? sess protocolVersion))
      (c/invalid-request {:supported enabled :requested protocolVersion}
                         (format "Protocol version %s does not use the initialize handshake; send requests with per-request _meta instead. Supported versions: %s"
                                 protocolVersion enabled))

      (not (map? capabilities))
      (c/invalid-params "Param 'capabilities' must be an object")

      (not (valid-client-info? clientInfo))
      (c/invalid-params "Param 'clientInfo' must be an object with string 'name' and 'version'")

      :else
      (let [negotiated (if (and (allowed-protocol-versions protocolVersion)
                                (era/version-enabled? sess protocolVersion))
                         protocolVersion
                         (first enabled-legacy))
            [old _] (swap-vals! rpc-session
                                (fn [s]
                                  (if (some? (::mcp/initialized? s))
                                    s
                                    (assoc s
                                           ::mcp/initialized? false
                                           ::mcp/client-capabilities capabilities
                                           ::mcp/client-info clientInfo
                                           ::mcp/protocol-version negotiated))))]
        (if (some? (::mcp/initialized? old))
          (c/invalid-params "Session is initialized already")
          (?assoc {:protocolVersion negotiated
                   :serverInfo (discover/->server-info server-info)
                   :capabilities (->capabilities server-info handlers)}
                  :instructions (:instructions server-info)))))))

(defn init-notify-handler [rpc-session _ _]
  (swap! rpc-session update ::mcp/initialized? #(if (false? %) true %))
  nil)

(defn add-init-handlers [m]
  (assoc m
         "initialize" [initialize-handler :request]
         "notifications/initialized" [init-notify-handler :notification]))
