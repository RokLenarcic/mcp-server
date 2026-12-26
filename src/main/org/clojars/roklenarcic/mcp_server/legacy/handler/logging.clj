(ns org.clojars.roklenarcic.mcp-server.legacy.handler.logging
  "Session-scoped logging (legacy protocol versions only).

  Under MCP 2025-11-25 and earlier the client sets a session-wide log level
  with logging/setLevel. MCP 2026-07-28 removes that method in favor of a
  per-request log level in `_meta`."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.logging :as h.logging]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]))

(defn logging-set-level
  "Handles logging/setLevel requests from the client.

   Only messages at or above this level will be sent to the client via
   notifications.

   Parameters:
   - request: the dispatch request with its legacy session
   - params: request parameters containing :level (string log level name)

   Returns an empty map on success, or an error for invalid levels."
  [{rpc-session :session} {:keys [level]}]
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
  (fn [{:keys [server] :as request} params]
    (if (get-in @server [mcp/server-info :logging])
      (handler request params)
      (c/method-not-found "logging/setLevel"))))

(defn do-log
  "Logs locally. While the server enables client logging, forwards messages
   that meet the session threshold or, by default, the server threshold."
  [rpc-session sender level logger msg data]
  (h.logging/log-locally level logger msg data)
  (when-let [server-level (::mcp/logging-level (runtime/definition rpc-session))]
    (when (h.logging/loggable? (or (::mcp/logging-level @rpc-session) server-level) level)
      (log/debug "Forwarding log message to client - level:" level "logger:" logger)
      (rpc/send-notification rpc-session sender "notifications/message"
                             (h.logging/message-params level logger msg data))))
  nil)
