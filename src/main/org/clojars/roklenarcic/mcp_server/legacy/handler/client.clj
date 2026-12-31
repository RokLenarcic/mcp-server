(ns org.clojars.roklenarcic.mcp-server.legacy.handler.client
  "Legacy (2025-11-25 and earlier) session behavior: server-to-client requests
  (roots, sampling, elicitation) and client notifications about progress."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.content :as content]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [get-key]])
  (:import (java.util UUID)
           (java.util.concurrent CompletableFuture)))

(defn notify-progress
  [rpc-session sender progress-token msg]
  (boolean
   (when progress-token
     (log/debugf "Notifying progress on token %s: %s" progress-token msg)
     (rpc/send-notification rpc-session sender "notifications/progress" (assoc msg :progressToken progress-token)))))

(defn- attach-progress-token [rpc-session params progress-callback]
  (if progress-callback
    (let [token (str (UUID/randomUUID))]
      (swap! rpc-session assoc-in [::mcp/client-progress token] (bound-fn* progress-callback))
      [(assoc-in params [:_meta :progressToken] token)
       #(swap! rpc-session update ::mcp/client-progress dissoc token)])
    [params nil]))

(defn- request-options [opts default-timeout]
  (util/check-unknown-keys! opts #{:timeout :progress-callback} "Legacy client request" true)
  (util/check-optional-fn! :progress-callback (:progress-callback opts))
  (assoc opts :timeout (util/seconds-opt opts :timeout default-timeout)))

(defn- send-request
  "Sends a request to the client and returns a CompletableFuture for the response.

   This also handles progress callback, unlike the json-rpc version.

   Parameters:
   - rpc-session: the session atom
   - sender: exchange-specific sender, or nil to use the session transport
   - method: request method name
   - params: (optional) request parameters
   - opts: resolved :timeout in seconds and optional :progress-callback, :transform

   Returns a CompletableFuture that will complete with the client's response."
  [rpc-session sender method params {:keys [timeout transform progress-callback]}]
  (let [[params cleanup!] (attach-progress-token rpc-session params progress-callback)]
    (try
      (l.rpc/send-request rpc-session sender method params timeout
                          {:on-done cleanup! :transform transform})
      (catch Throwable e
        (when cleanup! (cleanup!))
        (throw e)))))

(defn wrap-check-init
  "Middleware that ensures the session is initialized."
  [handler]
  (fn check-params [{rpc-session :session :as request} params]
    (if (::mcp/initialized? @rpc-session)
      (handler request params)
      (c/invalid-params "Session not initialized."))))

(defn- parse-roots [{:keys [roots]}]
  (let [roots (if (map? roots) [roots] roots)]
    (when-not (and (sequential? roots) (every? map? roots))
      (throw (ex-info "Invalid roots/list response: expected an array of root objects" {:field :roots})))
    (log/debug "Received roots response - count:" (count roots))
    (vec roots)))

(defn ^:no-doc invoke-callback
  "Submit a notification callback if async dispatch is enabled. Its return
   value is ignored; only submission failures and exceptions reach dispatch."
  [request f]
  (if-let [submit (::mcp/submit-callback request)]
    (submit request (bound-fn [] (f) nil))
    (do (f) nil)))

(def handle-progress
  "Handler for progress notification from the client."
  (wrap-check-init
   (fn [{rpc-session :session :as request} params]
     (log/debug "Client reported progress")
     (when-let [token (:progressToken params)]
       (when-let [callback (get-in @rpc-session [::mcp/client-progress token])]
         (invoke-callback request #(callback params)))))))

(defn- cached-list-roots [rpc-session sender opts]
  ;; Invalidation detaches this atom, so late replies cannot refill the new cache.
  (let [cache (or (::mcp/roots @rpc-session)
                  (::mcp/roots (swap! rpc-session update ::mcp/roots #(or % (atom nil)))))]
    (if-let [roots @cache]
      (CompletableFuture/completedFuture roots)
      (let [transform (fn [result]
                        (let [roots (parse-roots result)]
                          (compare-and-set! cache nil roots)
                          roots))]
        (send-request rpc-session sender "roots/list" nil (assoc opts :transform transform))))))

(defn list-roots
  "Cache successful results only for clients advertising roots.listChanged."
  [rpc-session sender opts]
  (let [opts (request-options opts 30)
        {::mcp/keys [client-capabilities]} @rpc-session
        roots (get-key client-capabilities :roots)]
    (log/debug "Listing client roots - capabilities:" (when (map? client-capabilities) (keys client-capabilities)))
    (cond
      (not (map? roots))
      (do (log/trace "Client doesn't support roots capability, returning empty list")
          (CompletableFuture/completedFuture []))

      (true? (get-key roots :listChanged))
      (cached-list-roots rpc-session sender opts)

      :else
      (send-request rpc-session sender "roots/list" nil (assoc opts :transform parse-roots)))))

(defn- supports? [rpc-session cap-path]
  (era/has-capability? (::mcp/client-capabilities @rpc-session) cap-path))

(defn- sampling-options [{::mcp/keys [client-capabilities protocol-version]} params opts]
  (let [opts (request-options opts 300)
        single-block? (= "2025-06-18" protocol-version)]
    (when (era/has-capability? client-capabilities [:sampling])
      (cond
        (and (not single-block?) (era/has-capability? client-capabilities [:sampling :tools]))
        [opts nil]

        (not (era/sampling-tool-options? (util/lookup-map params)))
        [opts #(era/extended-sampling-message? % single-block?)]))))

(defn do-sampling
  "Requests the client to perform LLM sampling/completion.

   Returns a CompletableFuture containing the sampling result, or nil if unsupported."
  [rpc-session sender sampling-request opts]
  (let [[opts unsupported?] (try (sampling-options @rpc-session sampling-request opts)
                                 (catch Throwable t
                                   (content/close-streams! (:messages sampling-request))
                                   (throw t)))]
    (if opts
      (let [stream-limit (mcp/max-content-stream-bytes (runtime/definition rpc-session))]
        (when-let [params (content/sampling-params sampling-request stream-limit unsupported?)]
          (log/trace "Requesting sampling from client - maxTokens:" (:maxTokens sampling-request))
          (send-request rpc-session sender "sampling/createMessage" params opts)))
      (content/close-streams! (:messages sampling-request)))))

(defn do-elicitation
  "Requests structured input from the user via the client (MCP elicitation/create, form mode).

   Returns a CompletableFuture containing the elicitation result, or nil if unsupported."
  [rpc-session sender message json-schema opts]
  (let [opts (request-options opts 900)]
    (when (supports? rpc-session [:elicitation :form])
      (log/trace "Requesting elicitation from client - message length:" (count (str message)))
      (send-request rpc-session sender "elicitation/create"
                    {:message message :requestedSchema json-schema} opts))))

(defn do-elicitation-url
  "Requests the client to open a URL for out-of-band interaction (MCP 2025-11-25 URL mode elicitation).

   Returns a CompletableFuture containing the elicitation result, or nil if unsupported."
  [rpc-session sender message url elicitation-id opts]
  (let [opts (request-options opts 300)]
    (when (supports? rpc-session [:elicitation :url])
      (log/trace "Requesting URL-mode elicitation from client - url:" url)
      (send-request rpc-session sender "elicitation/create"
                    {:mode "url" :message message :url url :elicitationId elicitation-id} opts))))
