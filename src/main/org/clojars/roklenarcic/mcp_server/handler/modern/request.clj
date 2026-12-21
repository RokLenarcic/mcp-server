(ns ^:no-doc org.clojars.roklenarcic.mcp-server.handler.modern.request
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn- send-notification [sender rpc-session method params]
  (when sender
    (sender (ser/serialize (mcp/serde @rpc-session)
                           (?assoc {:jsonrpc "2.0" :method method} :params params)))
    true))

(defn create-exchange
  "Creates an MCP 2026-07-28 `core/Request`."
  [rpc-session req-meta params]
  (let [{:keys [_meta inputResponses requestState]} params
        base (rpc/base-request req-meta _meta)]
    (reify c/Request
      (server [_] rpc-session)
      (context [_] (:context rpc-session))
      (transport-meta [_] (rpc/-transport-meta base))
      (notification-sender [_]
        (when (runtime/sender req-meta)
          (fn [method notif-params]
            (send-notification (runtime/sender req-meta) rpc-session method notif-params))))
      (request-meta [_] (rpc/-request-meta base))
      (client-spec [_]
        {:clientInfo (era/meta-get _meta era/meta-client-info)
         :capabilities (era/meta-get _meta era/meta-client-capabilities)
         :protocolVersion (era/meta-get _meta era/meta-protocol-version)})
      (input-responses [_] inputResponses)
      (request-state [_] requestState)
      (log-msg [_ level logger msg data]
        (c/log-deprecation-warning)
        (h.logging/log-locally level logger msg data)
        (let [server-level (:logging (mcp/server-info @rpc-session))]
          (when (and (h.logging/loggable? server-level level)
                     (h.logging/loggable? (h.logging/parse-level (era/meta-get _meta era/meta-log-level)) level))
            (send-notification (runtime/sender req-meta) rpc-session
                               "notifications/message"
                               (h.logging/message-params level logger msg data)))))
      (report-progress [_ msg]
        (boolean
         (when-let [token (era/meta-get _meta :progressToken)]
           (send-notification (runtime/sender req-meta) rpc-session
                              "notifications/progress"
                              (assoc msg :progressToken token)))))
      (cancelled-future [_] (rpc/-cancelled-future base)))))
