(ns org.clojars.roklenarcic.mcp-server.handler.logging
  "Logging helpers shared by both protocol eras: level mapping, thresholds and
  the notifications/message payload.

  Legacy (session-scoped, logging/setLevel) logging lives in
  legacy.handler.logging. Modern (2026-07-28) logging uses the per-request
  `io.modelcontextprotocol/logLevel` `_meta` key."
  (:require [clojure.tools.logging :as log]))

(def clj-logging-level
  "Maps MCP protocol log levels to Clojure tools.logging levels.

   MCP supports more granular logging levels than most Clojure logging
   frameworks, so some levels are mapped to the closest equivalent."
  {:debug :debug      ; Detailed debug information
   :info :info        ; General informational messages
   :notice :info      ; Normal but significant conditions (mapped to info)
   :warning :warn     ; Warning conditions
   :error :error      ; Error conditions
   :critical :error   ; Critical conditions (mapped to error)
   :alert :fatal      ; Action must be taken immediately
   :emergency :fatal  ; System is unusable
   })

(def level-severity
  "Numeric severity for each MCP log level. Higher = more severe."
  {:debug     0
   :info      1
   :notice    2
   :warning   3
   :error     4
   :critical  5
   :alert     6
   :emergency 7})

(defn parse-level
  "Parses a client supplied level string/keyword, returns level keyword or nil if invalid."
  [level]
  (when (or (string? level) (keyword? level))
    (let [k (keyword (name level))]
      (when (contains? level-severity k) k))))

(defn loggable?
  "Returns true when msg-level meets or exceeds threshold-level."
  [threshold-level msg-level]
  (>= (level-severity msg-level 0) (level-severity threshold-level 0)))

(defn log-locally [level logger msg data]
  (log/logp (clj-logging-level level) logger msg (pr-str data)))

(defn message-params
  "Builds params for a notifications/message notification."
  [level logger msg data]
  {:level (name level)
   :logger logger
   :data {:message msg
          :details data}})
