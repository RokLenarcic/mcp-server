(ns org.clojars.roklenarcic.mcp-server.legacy.handler.client
  "Legacy (2025-11-25 and earlier) session behavior: the session-bound
  RequestExchange, server-to-client requests (roots, sampling, elicitation),
  client notifications about roots and progress, and list-changed
  notifications driven by session changes."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.logging :as l.logging]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key]])
  (:import (java.util UUID)
           (java.util.concurrent CancellationException CompletableFuture)
           (java.util.function BiConsumer)))

(defn- notify-progress
  [rpc-session progress-token msg]
  (if (and progress-token (::mcp/send-to-client @rpc-session))
    (do (log/debugf "Notifying progress on token %s: %s" progress-token msg)
        (rpc/send-notification rpc-session "notifications/progress" (assoc msg :progressToken progress-token))
        true)
    false))

(defn send-request
  "Sends a request to the client and returns a CompletableFuture for the response.

   This also handles progress callback, unlike the json-rpc version.

   Parameters:
   - rpc-session: the session atom
   - method: request method name
   - params: (optional) request parameters
   - progress-callback: optional progress callback

   Returns a CompletableFuture that will complete with the client's response."
  [rpc-session method params progress-callback]
  (let [token (when progress-callback (str (UUID/randomUUID)))
        params (if token
                 (do (swap! rpc-session assoc-in [::mcp/client-progress token] progress-callback)
                     (assoc-in params [:_meta :progressToken] token))
                 params)
        cancel-handler #(rpc/send-notification rpc-session "notifications/cancelled" {:requestId %})
        cleanup-progress! (when token
                            #(swap! rpc-session update ::mcp/client-progress dissoc token))]
    (try
      (let [^CompletableFuture fut (l.rpc/send-request rpc-session method params cancel-handler)]
        (when cleanup-progress!
          (.whenComplete fut (reify BiConsumer
                               (accept [_ _ _] (cleanup-progress!)))))
        fut)
      (catch Throwable e
        (when cleanup-progress! (cleanup-progress!))
        (throw e)))))

(defn wrap-check-init
  "Middleware that ensures the session is initialized."
  [handler]
  (fn check-params [rpc-session req-meta params]
    (if (::mcp/initialized? @rpc-session)
      (handler rpc-session req-meta params)
      (c/invalid-params "Session not initialized."))))

(declare create-req-session)

(defn- list-roots-req
  "Sends a request to the client to list its root directories.

   Returns a CompletableFuture containing a vector of root objects. Cancelling
   the returned future propagates cancellation to the underlying client request."
  [rpc-session progress-callback]
  (log/trace "Requesting root list from client")
  (let [^CompletableFuture req-fut (send-request rpc-session "roots/list" nil progress-callback)
        ^CompletableFuture mapped
        (proxy [CompletableFuture] []
          (cancel [interrupt-if-running]
            (let [transitioned? (.completeExceptionally ^CompletableFuture this (CancellationException.))]
              (when transitioned?
                (.cancel req-fut interrupt-if-running))
              transitioned?)))]
    (.whenComplete req-fut
                   (reify BiConsumer
                     (accept [_ res err]
                       (if err
                         (.completeExceptionally mapped (rpc/unwrap-exception err))
                         (try
                           (let [{:keys [roots]} res]
                             (log/debug "Received roots response - count:" (if (map? roots) 1 (count roots)))
                             (.complete mapped (vec (if (map? roots) [roots] roots))))
                           (catch Throwable t
                             (.completeExceptionally mapped t)))))))
    mapped))

(def handle-changed-root
  "Handler for root change notifications from the client."
  (wrap-check-init
   (fn [rpc-session req-meta params]
     (log/debug "Client reported root directory changes")
     (swap! rpc-session dissoc ::mcp/roots)
     (when-let [cb (-> @rpc-session mcp/handlers :roots-changed-callback)]
       (cb (create-req-session rpc-session req-meta params)))
     nil)))

(def handle-progress
  "Handler for progress notification from the client."
  (wrap-check-init
   (fn [rpc-session req-meta params]
     (log/debug "Client reported progress")
     (when-let [token (:progressToken params)]
       (when-let [cb (get-in @rpc-session [::mcp/client-progress token])]
         (cb params)))
     nil)))

(defn list-roots
  "Lists the client's root directories, using caching when appropriate.

   Returns a CompletableFuture containing a vector of root objects. Cancelling
   the returned future for a cached request does not cancel the shared request."
  [rpc-session progress-callback]
  (let [{::mcp/keys [client-capabilities]} @rpc-session
        roots (get-key client-capabilities :roots)]
    (log/debug "Listing client roots - capabilities:" (when (map? client-capabilities) (keys client-capabilities)))
    (if (map? roots)
      (if (true? (get-key roots :listChanged))
        ;; Client supports list change notifications, use cached roots.
        ;; Use a delay to not start a request inside swap! (which can retry),
        ;; and evict the cached delay if the request fails, times out, or is cancelled.
        (let [cached (atom nil)
              evict! #(swap! rpc-session
                             (fn [s]
                               (if (identical? (::mcp/roots s) @cached)
                                 (dissoc s ::mcp/roots)
                                 s)))
              d (delay
                  (try
                    (let [^CompletableFuture fut (list-roots-req rpc-session progress-callback)]
                      (.whenComplete fut (reify BiConsumer
                                           (accept [_ _ err]
                                             (when err (evict!)))))
                      fut)
                    (catch Throwable t
                      (evict!)
                      (throw t))))
              _ (reset! cached d)
              state (swap! rpc-session update ::mcp/roots #(or % d))]
          (log/trace "Using cached/delayed roots request")
          (.copy ^CompletableFuture @(::mcp/roots state)))
        (do
          (log/trace "Client doesn't support list change notifications, requesting fresh roots")
          (list-roots-req rpc-session progress-callback)))
      (do
        (log/trace "Client doesn't support roots capability, returning empty list")
        (CompletableFuture/completedFuture [])))))

(defn do-sampling
  "Requests the client to perform LLM sampling/completion.

   Returns a CompletableFuture containing the sampling result."
  [rpc-session sampling-request progress-callback]
  (log/trace "Requesting sampling from client - max-tokens:" (:max-tokens sampling-request))
  (send-request rpc-session "sampling/createMessage"
                (content/sampling-params sampling-request) progress-callback))

(defn do-elicitation
  "Requests structured input from the user via the client (MCP elicitation/create, form mode).

   Returns a CompletableFuture containing the elicitation result."
  [rpc-session message json-schema progress-callback]
  (log/trace "Requesting elicitation from client - message length:" (count (str message)))
  (send-request rpc-session
                "elicitation/create"
                {:message message
                 :requestedSchema json-schema}
                progress-callback))

(defn do-elicitation-url
  "Requests the client to open a URL for out-of-band interaction (MCP 2025-11-25 URL mode elicitation).

   Returns a CompletableFuture containing the elicitation result."
  [rpc-session message url elicitation-id progress-callback]
  (log/trace "Requesting URL-mode elicitation from client - url:" url)
  (send-request rpc-session
                "elicitation/create"
                {:mode "url"
                 :message message
                 :url url
                 :elicitationId elicitation-id}
                progress-callback))

(defn- send-change-notification!
  [rpc-session method]
  (log/debug "List changed, notifying client:" method)
  (try
    (rpc/send-notification rpc-session method nil)
    (catch Exception e
      (log/warn e "Failed to send list change notification:" method))))

(defn change-watcher
  "Watcher function that monitors session changes and sends notifications to client."
  [_ rpc-session o n]
  (when (::mcp/initialized? o)
    (let [old-handlers (mcp/handlers o)
          new-handlers (mcp/handlers n)]
      (when (not= (:tools old-handlers) (:tools new-handlers))
        (send-change-notification! rpc-session "notifications/tools/list_changed"))
      (when (not= (:prompts old-handlers) (:prompts new-handlers))
        (send-change-notification! rpc-session "notifications/prompts/list_changed"))
      (let [res (or (:resources new-handlers) (:resources old-handlers))]
        (when (and (not= (:resource-templates old-handlers) (:resource-templates new-handlers))
                   (or (nil? res) (resources/supports-list-changed? res)))
          (send-change-notification! rpc-session "notifications/resources/list_changed"))))))

(defn create-req-session
  "Creates a legacy RequestExchange object from a session atom.

   Parameters:
   - rpc-session: the session atom
   - req-meta: request metadata, including `mcp/request-id` if available
   - params: the parsed request params; :_meta is exposed through req-meta.

   Returns a RequestExchange object that handlers can use to interact with the client."
  [rpc-session req-meta params]
  (let [cancelled (when-let [fut (rpc/cancelled-future req-meta)]
                    (.copy fut))
        req-meta (cond-> (dissoc (or req-meta {}) ::mcp/cancelled-future ::mcp/cancel-request)
                   (:_meta params) (assoc ::mcp/request-_meta (:_meta params)))]
    (reify c/RequestExchange
      (req-meta [this] req-meta)
      (client-spec [this]
        (let [{::mcp/keys [client-info client-capabilities protocol-version]} @rpc-session]
          {:info client-info :capabilities client-capabilities :protocol-version protocol-version}))
      (get-session [this] rpc-session)
      (log-msg [this level logger msg data]
        (l.logging/do-log rpc-session level logger msg data))
      (list-roots [this] (list-roots rpc-session nil))
      (list-roots [this progress-callback] (list-roots rpc-session progress-callback))
      (sampling [this req]
        (when (-> @rpc-session ::mcp/client-capabilities :sampling)
          (do-sampling rpc-session req nil)))
      (sampling [this req progress-callback]
        (when (-> @rpc-session ::mcp/client-capabilities :sampling)
          (do-sampling rpc-session req progress-callback)))
      (elicitation [this message json-schema]
        (when (era/has-capability? (::mcp/client-capabilities @rpc-session) [:elicitation :form])
          (do-elicitation rpc-session message json-schema nil)))
      (elicitation [this message json-schema progress-callback]
        (when (era/has-capability? (::mcp/client-capabilities @rpc-session) [:elicitation :form])
          (do-elicitation rpc-session message json-schema progress-callback)))
      (elicitation-url [this message url elicitation-id]
        (when (era/has-capability? (::mcp/client-capabilities @rpc-session) [:elicitation :url])
          (do-elicitation-url rpc-session message url elicitation-id nil)))
      (elicitation-url [this message url elicitation-id progress-callback]
        (when (era/has-capability? (::mcp/client-capabilities @rpc-session) [:elicitation :url])
          (do-elicitation-url rpc-session message url elicitation-id progress-callback)))
      (report-progress [this msg]
        (notify-progress rpc-session (get-in params [:_meta :progressToken]) msg))
      (req-cancelled-future [this]
        cancelled))))
