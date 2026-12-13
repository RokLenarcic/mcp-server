(ns org.clojars.roklenarcic.mcp-server.server.websocket.ring
  "Ring 1.11+ WebSocket adapter (`ring.websocket`) for the MCP WebSocket
   transport engine (`server.websocket`).

   Supports both 1-arity (synchronous) and 3-arity (asynchronous) Ring
   handlers. Uses non-blocking 4-arity `ring.websocket/send` when the socket
   implements `ring.websocket.protocols/AsyncSocket`, falling back to blocking
   2-arity `ring.websocket/send` otherwise."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]
            [org.clojars.roklenarcic.mcp-server.server.lazy :as lazy]
            [org.clojars.roklenarcic.mcp-server.server.websocket :as ws-conn]
            [ring.websocket :as ws]
            [ring.websocket.protocols :as wsp])
  (:import (java.nio ByteBuffer CharBuffer)
           (java.nio.charset CodingErrorAction StandardCharsets)))

(defn- subprotocol-token? [value]
  (and (string? value) (re-matches #"[!#$%&'*+.^_`|~0-9A-Za-z-]+" value)))

(defn- close-reason [^String reason]
  ;; A Close control frame has at most 125 payload bytes, two for its status code.
  (let [output (ByteBuffer/allocate 123)
        encoder (doto (.newEncoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPLACE))]
    ;; On overflow the encoder leaves the next code point out in its entirety.
    (.encode encoder (CharBuffer/wrap (or reason "")) output true)
    (String. (.array output) 0 (.position output) StandardCharsets/UTF_8)))

(defn- make-listener
  [session-template req ws-opts]
  (let [conn (atom nil)
        transport-meta (dissoc req :body)]
    (reify wsp/Listener
      (on-open [_ socket]
        (let [async? (satisfies? wsp/AsyncSocket socket)
              transport (cond-> {:ping-fn #(ws/ping socket)
                                 :close-fn (fn [code reason]
                                             (ws/close socket (int code) (close-reason reason)))
                                 :transport-meta transport-meta}
                          async? (assoc :send-async-fn
                                        (fn [text succeed fail]
                                          (ws/send socket text succeed fail)))
                          (not async?) (assoc :send-fn
                                              (fn [text]
                                                (ws/send socket text))))]
          (reset! conn (ws-conn/connect session-template transport ws-opts))))
      (on-message [_ _ message]
        (when-let [c @conn]
          (if (string? message)
            ((:on-text c) message)
            ((:on-binary c) message))))
      (on-pong [_ _ data]
        (when-let [c @conn]
          ((:on-pong c) data)))
      (on-error [_ _ throwable]
        (when-let [c @conn]
          ((:on-error c) throwable)))
      (on-close [_ _ status-code reason]
        (when-let [c @conn]
          ((:on-close c) status-code reason))))))

(defn- handle-upgrade
  [req session-template allowed-request? subprotocols require-subprotocol? ws-opts]
  (cond
    (not (allowed-request? req))
    (http-util/text-resp 403 "Forbidden")

    (not (ws/upgrade-request? req))
    (http-util/text-resp 426 "Upgrade Required" {"Upgrade" "websocket" "Connection" "Upgrade"})

    :else
    (let [protocol (when (seq subprotocols)
                     (some subprotocols (ws/request-protocols req)))]
      (if (and require-subprotocol? (nil? protocol))
        (http-util/text-resp 400 "Unsupported WebSocket subprotocol")
        (cond-> {::ws/listener (make-listener session-template req ws-opts)}
          protocol (assoc ::ws/protocol protocol))))))

(defn ring-handler
  "Creates a Ring 1.11+ WebSocket handler backed by `server.websocket`.

   Parameters:
   - server: mutable server context atom from `server/create-server`
   - opts: option map supporting all `server.websocket/connect` options plus:
     - :allowed-hosts        collection of allowed Host hostnames (403 on mismatch; nil disables)
     - :allowed-origins      collection of allowed Origin header values (403 on mismatch; nil disables).
                             Recommended for browser-reachable WebSocket endpoints to prevent CSWSH.
     - :subprotocols         optional collection of supported Sec-WebSocket-Protocol tokens
     - :require-subprotocol? when true, reject upgrades that do not negotiate one of `:subprotocols` (400)

   Returns a Ring handler supporting both 1-arity and 3-arity Ring conventions.
   Can be composed alongside `server.http/ring-handler` by routing on
   `ring.websocket/upgrade-request?`."
  ([session-template] (ring-handler session-template {}))
  ([session-template {:keys [allowed-hosts allowed-origins subprotocols require-subprotocol?] :as opts}]
   (log/debug "Creating Ring WebSocket handler for MCP")
   (when-not (or (nil? require-subprotocol?) (boolean? require-subprotocol?))
     (throw (ex-info ":require-subprotocol? must be a boolean or nil" {:require-subprotocol? require-subprotocol?})))
   (let [ws-opts (ws-conn/validate-opts opts)
         allowed-request? (http-util/host-origin-check allowed-hosts allowed-origins)
         supported (set (http-util/validate-collection :subprotocols subprotocols subprotocol-token? "WebSocket subprotocol tokens"))]
     (lazy/start-warmup! session-template)
     (fn
       ([req]
        (handle-upgrade req session-template allowed-request? supported require-subprotocol? ws-opts))
       ([req respond raise]
        (http-util/respond-async
         #(handle-upgrade req session-template allowed-request? supported require-subprotocol? ws-opts)
         respond raise))))))
