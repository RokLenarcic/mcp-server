(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.runtime
  "Ownership of server definitions and legacy protocol state."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp])
  (:import (clojure.lang IDeref)
           (java.util UUID)
           (java.util.concurrent ConcurrentHashMap)))

(defrecord Server [definition context session-context-fn subscriptions sessions
                   execute-handler scheduled-executor outbound-executor]
  IDeref
  (deref [_] @definition))

;; Active sessions and listeners refer back to the server.
(defmethod print-method Server [server ^java.io.Writer w]
  (.write w (str "#<MCP server " (get-in @server [:server-info :name]) ">")))

(defn create [definition {:keys [context session-context-fn scheduled-executor outbound-executor]}
              subscriptions execute-handler]
  (->Server (atom definition) context session-context-fn subscriptions
            (ConcurrentHashMap.) execute-handler scheduled-executor outbound-executor))

(defn server? [target]
  (instance? Server target))

(defn server
  "Resolve a dispatch target (server or legacy session) to the shared server."
  [target]
  (if (server? target) target (or (::mcp/server @target) target)))

(defn definition [target]
  @(server target))

(defn definition-atom [target]
  (if (server? target)
    (:definition target)
    (throw (ex-info (str "Registration and configuration require the shared server from server/create-server "
                         "or core/server on a request")
                    {:target-type (type target)}))))

(defn transport-state
  "Resolve modern transport state at use time. A queued handler may run after disconnect."
  [req-meta]
  (if-let [conn (::mcp/stream-connection req-meta)] @conn req-meta))

(defn sender [req-meta]
  (::mcp/send-to-client (transport-state req-meta)))

(defn new-session
  "Allocate protocol state only. The handshake supplies the application context."
  [server transport]
  (atom (assoc transport
               ::mcp/server server
               ::mcp/id (or (::mcp/id transport) (str (UUID/randomUUID))))))

(defn session-by-id [server id]
  (when (string? id)
    (get (:sessions server) id)))

(defn initialize!
  "Only the winning initialize creates application state. Never run user code
   in a retriable swap! function or while constructing speculative connections."
  [session negotiated]
  (locking session
    (when-not (some? (::mcp/initialized? @session))
      (let [factory (:session-context-fn (server session))
            context (when factory (factory))]
        (swap! session merge negotiated {::mcp/initialized? false
                                         ::mcp/session-context context})
        true))))

(defn initialized! [session]
  (locking session
    (when (false? (::mcp/initialized? @session))
      (let [state (swap! session assoc ::mcp/initialized? true)]
        (when-let [^ConcurrentHashMap sessions (and (::mcp/send-to-client state)
                                                    (:sessions (::mcp/server state)))]
          (.put sessions (::mcp/id state) session)))))
  nil)

(defn disconnect! [session]
  ;; Serialize with initialized! so late notifications cannot resurrect a session.
  (locking session
    (when-let [^ConcurrentHashMap sessions (:sessions (::mcp/server @session))]
      (.remove sessions (::mcp/id @session) session))
    (swap! session dissoc ::mcp/send-to-client ::mcp/outbound-mailbox ::mcp/roots)))
