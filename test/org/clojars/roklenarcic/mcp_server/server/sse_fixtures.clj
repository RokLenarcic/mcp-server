(ns org.clojars.roklenarcic.mcp-server.server.sse-fixtures
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.legacy.server.sse :as sse]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [ring.core.protocols :as ring])
  (:import (java.util.concurrent CompletableFuture)
           (org.clojars.roklenarcic.mcp_server.legacy.server.sse Stream)))

(defn attach-get! [ss os]
  (ring/write-body-to-stream (sse/get-resp ss false nil) nil os))

(defn get-os [ss]
  (when-let [^Stream stream (:get @(:streams ss))] (.-os stream)))

(defn post-outputs [ss]
  (into #{} (map (fn [^Stream stream] (.-os stream))) (:posts @(:streams ss))))

(defn session-sender [ss]
  (::mcp/send-to-client @(:session ss)))

(defn start-post!
  "Attach a pending POST. Test payloads are already serialized."
  [ss os]
  (let [result (CompletableFuture.)
        sender (volatile! nil)
        dispatch (fn [m] (vreset! sender (::mcp/send-to-client m)) result)
        serde (reify ser/Serializer (serialize [_ value] value))]
    (ring/write-body-to-stream (sse/reserve-post! ss dispatch serde false {:id (str (random-uuid))}) nil os)
    {:send! @sender :finish! #(.complete result %)}))
