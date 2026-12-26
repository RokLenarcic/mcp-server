(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.request
  "Immutable dispatch request. Params travel separately; middleware copies
   share one transport-owned lifecycle. Only the public view crosses into
   application handlers."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as-alias rpc]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (clojure.lang Atom)
           (java.util.concurrent CompletableFuture)))

(defrecord Request [id method item-type server session transport-meta lifecycle signal])

;; Don't print connection state, credentials or a circular tracker.
(defmethod print-method Request [{:keys [id method]} ^java.io.Writer w]
  (.write w (str "#<MCP request " method " " id ">")))

(defn create
  "Build the dispatch request for a shared server or legacy session."
  ([target] (create target nil {}))
  ([target {:keys [id method item-type params error]} transport-meta]
   (let [session (when (instance? Atom target) target)
         server (if session (runtime/server session) target)
         operation (case method
                     ("tools/call" "prompts/get") {:method method :name (:name params)}
                     "resources/read" {:method method :uri (:uri params)}
                     {:method method})
         transport-meta (cond-> (or transport-meta {})
                          method (assoc mcp/operation operation)
                          (some? id) (assoc mcp/request-id id)
                          (nil? id) (dissoc mcp/request-id))]
     (cond-> (->Request id method item-type server session transport-meta nil nil)
       error (assoc :error error)))))

(defn with-lifecycle [request lifecycle]
  ;; A deferred middleware call may create the view after cancellation has
  ;; released the active state's references. Keep the original signal.
  (if (and lifecycle (some? (:id request)))
    (assoc request :lifecycle lifecycle :signal (cancel/cancelled-future lifecycle))
    request))

(defn with-cancel-target [request tracker params]
  (if (and tracker (= :notification (:item-type request)) (= "notifications/cancelled" (:method request)))
    (assoc request ::mcp/cancel-request (cancel/cancel-callback tracker (:requestId params)))
    request))

(defn view-transport-meta
  "Strip reserved keys after middleware has enriched the transport metadata."
  [transport-meta]
  (dissoc (or transport-meta {})
          ::mcp/stream-connection
          ::mcp/send-to-client
          ::mcp/outbound-mailbox
          ::mcp/outbound-batch?
          ::mcp/cancellation
          ::rpc/application-signal
          ::mcp/cancel-request
          ::mcp/submit-callback
          ::mcp/validated-meta
          ::mcp/validated-tools))

(defn view-meta [raw-meta]
  (when (map? raw-meta) (delay (util/stringify-meta-keys raw-meta))))

(defn view-signal [^CompletableFuture signal]
  (when signal (delay (.copy signal))))
