(ns org.clojars.roklenarcic.mcp-server.legacy.handler.logging
  "Session-scoped logging (legacy protocol versions only).

  Under MCP 2025-11-25 and earlier the client sets a session-wide log level
  with logging/setLevel. MCP 2026-07-28 removes that method in favor of a
  per-request log level in `_meta`."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]))

(defn logging-set-level
  "Handles logging/setLevel requests from the client.

   Only messages at or above this level will be sent to the client via
   notifications.

   Parameters:
   - rpc-session: the session atom
   - params: request parameters containing :level (string log level name)

   Returns an empty map on success, or an error for invalid levels."
  [rpc-session req-meta {:keys [level]}]
  (log/debug "Client requesting logging level change to:" level)
  (if-let [lvl (h.logging/parse-level level)]
    (do
      (log/trace "Setting client logging level to:" level)
      (swap! rpc-session assoc ::mcp/logging-level lvl)
      {})
    (do
      (log/info "Client requested unsupported logging level:" level)
      (c/invalid-params (str "Unsupported logging level " level)))))

(defn wrap-logging-enabled
  "Middleware that answers logging/setLevel with method not found unless the
   server declares logging in its server-info."
  [handler]
  (fn [rpc-session req-meta params]
    (if (get-in @rpc-session [mcp/server-info :logging])
      (handler rpc-session req-meta params)
      ((rpc/method-not-found-handler "logging/setLevel") rpc-session req-meta params))))

(defn do-log
  "Logs a message locally and forwards it to the client when the session has
   a logging level configured and the message meets the threshold."
  [rpc-session level logger msg data]
  (h.logging/log-locally level logger msg data)
  (when-let [threshold (::mcp/logging-level @rpc-session)]
    (when (h.logging/loggable? threshold level)
      (log/debug "Forwarding log message to client - level:" level "logger:" logger)
      (rpc/send-notification rpc-session "notifications/message"
                             (h.logging/message-params level logger msg data)))))
