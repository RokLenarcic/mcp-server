(ns org.clojars.roklenarcic.mcp-server.handler.logging
  "Logging helpers shared by both protocol eras: level mapping, thresholds and
  the notifications/message payload.

  Legacy (session-scoped, logging/setLevel) logging lives in
  legacy.handler.logging. Modern (2026-07-28) logging uses the per-request
  `io.modelcontextprotocol/logLevel` `_meta` key."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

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

(def ^:private level-lookup
  (reduce-kv (fn [m k _] (assoc m k k (name k) k)) {} level-severity))

(defn parse-level
  "Parses an MCP level string/keyword, returns level keyword or nil if invalid.
   Namespaced keywords are not MCP levels and are rejected."
  [level]
  (when (or (string? level) (keyword? level))
    (level-lookup level)))

(defn loggable?
  "Returns true when msg-level meets or exceeds threshold-level. Unknown levels
   on either side are never loggable."
  [threshold-level msg-level]
  (let [msg-severity (level-severity (parse-level msg-level))
        threshold-severity (level-severity (parse-level threshold-level))]
    (boolean (and msg-severity threshold-severity (>= msg-severity threshold-severity)))))

(defn log-locally
  "Logs locally. A level without a tools.logging equivalent logs at :info."
  [level logger msg data]
  (let [lvl (get clj-logging-level (parse-level level) :info)]
    (log/log lvl nil (print-str logger msg (pr-str data)))))

(defn message-params
  "Builds params for a notifications/message notification."
  [level logger msg data]
  (?assoc {:level (name level)
           :data {:message msg
                  :details data}}
          :logger logger))
