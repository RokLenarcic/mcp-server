(ns ^:no-doc org.clojars.roklenarcic.mcp-server.handler.modern.request
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn- send-notification [sender server method params]
  (when sender
    (sender (ser/serialize (mcp/serde @server)
                           (?assoc {:jsonrpc "2.0" :method method} :params params)))
    true))

(defn create-exchange
  "Creates an MCP 2026-07-28 `core/Request`."
  [{:keys [server transport-meta lifecycle signal] ::mcp/keys [stream-connection send-to-client]}
   {:keys [_meta inputResponses requestState]}]
  (let [transport-meta (request/view-transport-meta transport-meta)
        metadata (request/view-meta _meta)
        cancelled (request/view-signal signal)
        ;; Resolve a live connection's sender at use time, including after disconnect.
        sender #(if stream-connection (::mcp/send-to-client @stream-connection) send-to-client)]
    (reify c/Request
      (server [_] server)
      (context [_] (:context server))
      (transport-meta [_] transport-meta)
      (notification-sender [_]
        (when (sender)
          (fn [method notif-params]
            (send-notification (sender) server method notif-params))))
      (request-meta [_] (some-> metadata deref))
      (client-spec [_]
        {:clientInfo (era/meta-get _meta era/meta-client-info)
         :capabilities (era/meta-get _meta era/meta-client-capabilities)
         :protocolVersion (era/meta-get _meta era/meta-protocol-version)})
      (input-responses [_] inputResponses)
      (request-state [_] requestState)
      (log-msg [_ level logger msg data]
        (c/log-deprecation-warning)
        (h.logging/log-locally level logger msg data)
        (let [server-level (:logging (mcp/server-info @server))]
          (when (and (h.logging/loggable? server-level level)
                     (h.logging/loggable? (era/meta-get _meta era/meta-log-level) level))
            (send-notification (sender) server
                               "notifications/message"
                               (h.logging/message-params level logger msg data))))
        nil)
      (report-progress [_ msg]
        (boolean
         (when-let [token (era/meta-get _meta :progressToken)]
           (when-not (cancel/stop-processing? lifecycle)
             (send-notification (sender) server
                                "notifications/progress"
                                (assoc msg :progressToken token))))))
      (cancelled-future [_] (some-> cancelled deref)))))
