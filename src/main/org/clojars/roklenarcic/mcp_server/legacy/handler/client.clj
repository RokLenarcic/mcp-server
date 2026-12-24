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
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [get-key]])
  (:import (java.util UUID)
           (java.util.concurrent CancellationException CompletableFuture)
           (java.util.concurrent.atomic AtomicBoolean)
           (java.util.function BiConsumer)))

(defn notify-progress
  [rpc-session sender progress-token msg]
  (if (and progress-token (::mcp/send-to-client @rpc-session))
    (do (log/debugf "Notifying progress on token %s: %s" progress-token msg)
        (rpc/send-notification rpc-session sender "notifications/progress" (assoc msg :progressToken progress-token))
        true)
    false))

(defn- attach-progress-token [rpc-session params {:keys [progress-callback progress-waiters]}]
  (if (or progress-callback progress-waiters)
    (let [token (str (UUID/randomUUID))]
      (swap! rpc-session assoc-in [::mcp/client-progress token]
             (or progress-waiters (bound-fn* progress-callback)))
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
  [rpc-session sender method params {:keys [timeout transform] :as opts}]
  (let [[params cleanup!] (attach-progress-token rpc-session params opts)]
    (try
      (l.rpc/send-request rpc-session sender method params timeout
                          {:on-done cleanup! :transform transform})
      (catch Throwable e
        (when cleanup! (cleanup!))
        (throw e)))))

(defn wrap-check-init
  "Middleware that ensures the session is initialized."
  [handler]
  (fn check-params [rpc-session req-meta params]
    (if (::mcp/initialized? @rpc-session)
      (handler rpc-session req-meta params)
      (c/invalid-params "Session not initialized."))))

(defn- parse-roots [{:keys [roots]}]
  (let [roots (if (map? roots) [roots] roots)]
    (when-not (and (sequential? roots) (every? map? roots))
      (throw (ex-info "Invalid roots/list response: expected an array of root objects" {:field :roots})))
    (log/debug "Received roots response - count:" (count roots))
    (vec roots)))

(defn- list-roots-req
  "Sends a request to the client to list its root directories.

   Returns a CompletableFuture containing a vector of root objects. Cancelling
   the returned future propagates cancellation to the client before completing."
  [rpc-session sender opts]
  (log/trace "Requesting root list from client")
  (send-request rpc-session sender "roots/list" nil (assoc opts :transform parse-roots)))

(defn ^:no-doc wrap-callback-submitter [handler submit]
  (fn [context req-meta params]
    (handler context (assoc req-meta ::mcp/submit-callback submit) params)))

(defn ^:no-doc invoke-callback
  "Submit a notification callback if async dispatch is enabled. Its return
   value is ignored; only submission failures and exceptions reach dispatch."
  [req-meta f]
  (if-let [submit (::mcp/submit-callback req-meta)]
    (submit (dissoc req-meta ::mcp/submit-callback) nil (bound-fn [] (f) nil))
    (do (f) nil)))

(defn- progress-thunk [target params]
  (if (ifn? target)
    #(target params)
    ;; Snapshot the shared roots callbacks before a reply clears the waiters.
    (when-let [callbacks (not-empty (into [] (keep val) @target))]
      #(doseq [cb callbacks]
         (try (cb params)
              (catch Exception t
                (log/warn t "Roots progress callback failed")))))))

(def handle-progress
  "Handler for progress notification from the client."
  (wrap-check-init
   (fn [rpc-session req-meta params]
     (log/debug "Client reported progress")
     (when-let [token (:progressToken params)]
       (when-let [target (get-in @rpc-session [::mcp/client-progress token])]
         (when-let [thunk (progress-thunk target params)]
           (invoke-callback req-meta thunk)))))))

(defn- evict-cached-roots! [rpc-session waiters]
  (swap! rpc-session
         (fn [s]
           (if (identical? (:waiters (::mcp/roots s)) waiters)
             (dissoc s ::mcp/roots)
             s))))

(defn- shared-roots-request [rpc-session sender waiters]
  (try
    ;; Always request progress: callers with callbacks may join after the request is sent.
    (let [^CompletableFuture fut (list-roots-req rpc-session sender {:timeout nil :progress-waiters waiters})]
      (.whenComplete fut
                     (fn [roots err]
                       (when err (evict-cached-roots! rpc-session waiters))
                       (let [err (when err (rpc/unwrap-exception err))]
                         (run! (fn [finish!]
                                 (finish! :roots roots err))
                               (keys (first (reset-vals! waiters nil)))))))
      fut)
    (catch Throwable t
      (evict-cached-roots! rpc-session waiters)
      (throw t))))

(defn- roots-cache [cached rpc-session sender]
  ;; Never send from inside swap!, which can retry.
  (or cached
      (let [waiters (atom {})]
        {:request (delay (shared-roots-request rpc-session sender waiters))
         :waiters waiters})))

(defn- stop-waiting! [^CompletableFuture request waiters waiter interrupt-if-running]
  ;; nil closes admission atomically with the last waiter leaving.
  (let [[before after] (swap-vals! waiters #(not-empty (dissoc % waiter)))]
    (when (contains? before waiter)
      (when-not after (.cancel request (boolean interrupt-if-running)))
      true)))

(defn- make-roots-waiter [request waiters]
  (let [claimed? (AtomicBoolean. false)
        finish-ref (volatile! nil)
        ^CompletableFuture caller
        (proxy [CompletableFuture] []
          (cancel [interrupt-if-running]
            (let [^CompletableFuture this this]
              (if (and (not (.isDone this))
                       (@finish-ref :leave (boolean interrupt-if-running) (CancellationException.)))
                (.isCancelled this)
                false))))
        finish! (fn self [kind a b]
                  (if (.compareAndSet claimed? false true)
                    (let [leave! (fn [interrupt?]
                                   (when (realized? request)
                                     (stop-waiting! @request waiters self interrupt?)))]
                      (case kind
                        :roots (if b
                                 (.completeExceptionally caller b)
                                 (.complete caller a))
                        :leave (try
                                 (leave! a)
                                 (finally
                                   (.completeExceptionally caller b)))
                        :external (leave! false))
                      true)
                    false))]
    (vreset! finish-ref finish!)
    ;; Best-effort cleanup if a caller manually completes the consumer-facing future.
    (.whenComplete caller
                   (reify BiConsumer
                     (accept [_ _ _]
                       (finish! :external nil nil))))
    [finish! caller]))

(defn- cached-list-roots [rpc-session sender {:keys [timeout progress-callback]}]
  (loop []
    (let [{:keys [request waiters]} (::mcp/roots (swap! rpc-session update ::mcp/roots roots-cache rpc-session sender))
          [finish! ^CompletableFuture caller] (make-roots-waiter request waiters)
          progress (some-> progress-callback bound-fn*)]
      (if (swap! waiters #(when % (assoc % finish! progress)))
        (let [_ @request]
          (l.rpc/schedule-timeout! caller timeout #(finish! :leave true %))
          caller)
        (let [^CompletableFuture shared @request]
          (if (and (.isDone shared) (not (.isCompletedExceptionally shared)))
            (.copy shared)
            ;; The last caller is cancelling this request. Retry with a fresh one.
            (do (evict-cached-roots! rpc-session waiters)
                (recur))))))))

(defn list-roots
  "Lists the client's root directories, using caching when appropriate.

   Callers sharing a pending request have independent timeouts."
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
      (do (log/trace "Client doesn't support list change notifications, requesting fresh roots")
          (list-roots-req rpc-session sender opts)))))

(defn- supports? [rpc-session cap-path]
  (era/has-capability? (::mcp/client-capabilities @rpc-session) cap-path))

(defn do-sampling
  "Requests the client to perform LLM sampling/completion.

   Returns a CompletableFuture containing the sampling result, or nil if unsupported."
  [rpc-session sender sampling-request opts]
  (let [opts (try (request-options opts 300)
                  (catch Throwable t
                    (content/close-streams! (:messages sampling-request))
                    (throw t)))]
    (if (supports? rpc-session [:sampling])
      (do (log/trace "Requesting sampling from client - maxTokens:" (:maxTokens sampling-request))
          (send-request rpc-session sender "sampling/createMessage"
                        (content/sampling-params sampling-request) opts))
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
