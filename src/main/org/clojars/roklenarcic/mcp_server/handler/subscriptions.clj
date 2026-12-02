(ns org.clojars.roklenarcic.mcp-server.handler.subscriptions
  "subscriptions/listen (MCP 2026-07-28): long-lived notification streams for
   list changes and resource updates.

   A registry of active listeners is created with the session template
   (::mcp/subscriptions). Changes to the template's tools, prompts and resource
   templates, and calls to server/notify-resource-changed or server/notify-*-list-changed,
   are delivered to matching listeners through a conflating single-flight mailbox."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc get-key]])
  (:import (java.util HashMap HashSet)
           (java.util.concurrent CompletableFuture Executor)
           (java.util.concurrent.locks ReentrantLock)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(def ^:private list-changed
  {:tools ["toolsListChanged" "notifications/tools/list_changed"]
   :prompts ["promptsListChanged" "notifications/prompts/list_changed"]
   :resources ["resourcesListChanged" "notifications/resources/list_changed"]})

(defrecord Registry [^ReentrantLock lock ^HashMap entries ^HashMap by-list-kind ^HashMap by-uri])

(defn registry
  "Creates an indexed in-memory subscription registry."
  []
  (->Registry (ReentrantLock.) (HashMap.) (HashMap.) (HashMap.)))

(defn- with-registry-lock [^Registry reg f]
  (let [^ReentrantLock lock (:lock reg)]
    (.lock lock)
    (try (f reg)
         (finally (.unlock lock)))))

(defn- add-to-index! [^HashMap index index-key listener-key]
  (let [^HashSet bucket (or (.get index index-key)
                            (let [s (HashSet.)]
                              (.put index index-key s)
                              s))]
    (.add bucket listener-key)))

(defn- remove-from-index! [^HashMap index index-key listener-key]
  (when-let [^HashSet bucket (.get index index-key)]
    (.remove bucket listener-key)
    (when (.isEmpty bucket)
      (.remove index index-key))))

(defn- index-add-locked! [^Registry reg key listener]
  (let [^HashMap entries (:entries reg)
        ^HashMap by-list (:by-list-kind reg)
        ^HashMap by-uri (:by-uri reg)
        flt (:filter listener)]
    (.put entries key listener)
    (doseq [[kind [filter-key _]] list-changed]
      (when (get flt filter-key)
        (add-to-index! by-list kind key)))
    (doseq [uri (get flt "resourceSubscriptions")]
      (add-to-index! by-uri uri key))))

(defn- index-remove-locked! [^Registry reg key]
  (when-let [listener (.remove ^HashMap (:entries reg) key)]
    (let [^HashMap by-list (:by-list-kind reg)
          ^HashMap by-uri (:by-uri reg)
          flt (:filter listener)]
      (doseq [[kind [filter-key _]] list-changed]
        (when (get flt filter-key)
          (remove-from-index! by-list kind key)))
      (doseq [uri (get flt "resourceSubscriptions")]
        (remove-from-index! by-uri uri key)))
    listener))

(defn- remove-listener! [reg key]
  (with-registry-lock reg #(index-remove-locked! % key)))

(defn- remove-listener-uri! [reg key uri]
  (with-registry-lock reg
    (fn [^Registry r]
      (remove-from-index! (:by-uri r) uri key))))

(defn- remove-listener-list-kind! [reg key kind]
  (with-registry-lock reg
    (fn [^Registry r]
      (remove-from-index! (:by-list-kind r) kind key))))

(defn listeners
  "Returns a snapshot vector of currently registered listeners."
  [reg]
  (with-registry-lock reg #(vec (.values ^HashMap (:entries ^Registry %)))))

(defn- matching-list-listeners [reg kind]
  (with-registry-lock reg
    (fn [^Registry r]
      (if-let [^HashSet ks (.get ^HashMap (:by-list-kind r) kind)]
        (let [^HashMap entries (:entries r)]
          (into [] (keep #(.get entries %)) ks))
        []))))

(defn- matching-uri-listeners [reg uri]
  (with-registry-lock reg
    (fn [^Registry r]
      (if-let [^HashSet ks (.get ^HashMap (:by-uri r) uri)]
        (let [^HashMap entries (:entries r)]
          (into [] (keep #(.get entries %)) ks))
        []))))

(defn listener-view
  "Public immutable view of a listener passed to eligibility and revocation
   predicates."
  [{:keys [request subscription-id accepted]}]
  {:request request
   :subscription-id subscription-id
   :accepted accepted})

(defn- serialize-notification [serde subscription-id method params]
  (rpc/json-serialize serde {:jsonrpc "2.0"
                             :method method
                             :params (assoc-in (or params {}) [:_meta era/meta-subscription-id] subscription-id)}))

(defn close-listener!
  "Gracefully ends a single subscription listener. Drops pending queued
   notifications by default (:drop-pending? true) so revoked or closing clients
   do not receive stale events."
  ([reg listener] (close-listener! reg listener nil))
  ([reg {:keys [id subscription-id ^CompletableFuture done mailbox shared-mailbox?]}
    {:keys [error drop-pending?] :or {drop-pending? true}}]
   (when (remove-listener! reg id)
     (let [result (or error {:_meta {era/meta-subscription-id subscription-id}})]
       (if shared-mailbox?
         (do (when drop-pending?
               (mailbox/clear-pending! mailbox))
             (.complete done result))
         (.thenAccept ^CompletableFuture (mailbox/close! mailbox {:drop-pending? drop-pending?})
                      (fn [failure]
                        (when-not failure
                          (.complete done result)))))))
   nil))

(defn- eval-eligibility [can-receive? listener event]
  (if can-receive?
    (let [decision (can-receive? (listener-view listener) event)]
      (case decision
        (:allow :skip :unsubscribe :close) decision
        (if decision :allow :skip)))
    :allow))

(defn- resolve-drain-executor [mailbox {:keys [executor sync?]}]
  (cond
    sync? nil
    (some? executor) executor
    :else (:executor mailbox)))

(defn- deliver-to-listeners!
  [reg matched conflation-key method params event {:keys [can-receive-event? fanout-executor] :as opts}]
  (let [run-fanout
        (fn []
          (doseq [{:keys [id serde subscription-id ^CompletableFuture done mailbox] :as listener} matched]
            (when (and (not (.isDone done)) (mailbox/open? mailbox))
              (case (eval-eligibility can-receive-event? listener event)
                :allow
                (mailbox/offer! mailbox conflation-key
                                #(serialize-notification serde subscription-id method params)
                                (resolve-drain-executor mailbox opts))

                :skip nil

                :unsubscribe
                (case (:type event)
                  :resource-updated (remove-listener-uri! reg id (:uri event))
                  :list-changed (remove-listener-list-kind! reg id (:kind event))
                  nil)

                :close
                (close-listener! reg listener {:drop-pending? true})))))]
    (if fanout-executor
      (.execute ^Executor fanout-executor ^Runnable run-fanout)
      (run-fanout))
    nil))

(defn notify-list-changed
  "Notifies listeners that opted into list changes of kind (:tools, :prompts or :resources).

   Optional `opts` map:
   - :meta                event metadata map passed to `:can-receive-event?`
   - :can-receive-event?  delivery-time eligibility callback `(fn [listener event] ...)`
   - :executor            per-call Executor override for draining idle mailboxes
   - :sync?               when true, drains idle mailboxes synchronously inline
   - :fanout-executor     optional Executor to run the fan-out & eligibility loop itself"
  ([reg kind] (notify-list-changed reg kind nil))
  ([reg kind opts]
   (when reg
     (let [[_ method] (list-changed kind)
           matched (matching-list-listeners reg kind)]
       (when (seq matched)
         (deliver-to-listeners! reg matched [:list-changed kind] method nil
                                {:type :list-changed :kind kind :meta (:meta opts)}
                                opts))))))

(defn notify-resource-updated
  "Notifies listeners subscribed to `uri`.

   Optional `opts` map supports the same keys as `notify-list-changed`."
  ([reg uri] (notify-resource-updated reg uri nil))
  ([reg uri opts]
   (when reg
     (let [matched (matching-uri-listeners reg uri)]
       (when (seq matched)
         (deliver-to-listeners! reg matched [:resource uri]
                                "notifications/resources/updated" {:uri uri}
                                {:type :resource-updated :uri uri :meta (:meta opts)}
                                opts))))))

(defn template-watcher
  "Watch function for the session template atom; sends list changed
   notifications to modern listeners."
  [_ _ o n]
  (let [reg (::mcp/subscriptions n)
        oh (mcp/handlers o)
        nh (mcp/handlers n)
        opts (when-let [pred (mcp/can-receive-event? n)]
               {:can-receive-event? pred})]
    (when (not= (:tools oh) (:tools nh)) (notify-list-changed reg :tools opts))
    (when (not= (:prompts oh) (:prompts nh)) (notify-list-changed reg :prompts opts))
    (when (not= (:resource-templates oh) (:resource-templates nh)) (notify-list-changed reg :resources opts))))

(defn close-where
  "Gracefully ends all subscriptions in `reg` for which `(pred listener-view)`
   returns a truthy value. Drops pending queued notifications by default."
  ([reg pred] (close-where reg pred nil))
  ([reg pred opts]
   (when reg
     (doseq [listener (listeners reg)
             :when (pred (listener-view listener))]
       (close-listener! reg listener opts)))))

(defn unsubscribe-uri
  "Removes `uri` from matching listeners' subscription index without closing
   their streams."
  [reg pred uri]
  (when reg
    (doseq [listener (matching-uri-listeners reg uri)
            :when (pred (listener-view listener))]
      (remove-listener-uri! reg (:id listener) uri))))

(defn close-all
  "Gracefully ends all subscriptions in the registry (e.g. on shutdown).
   When `before-snapshot-fn` is supplied, it runs under the registry's lock
   before snapshotting active listeners; `before-snapshot-fn` must not
   trigger listener delivery."
  ([reg] (close-all reg nil))
  ([reg before-snapshot-fn]
   (when reg
     (let [snapshot (with-registry-lock reg
                      (fn [^Registry r]
                        (when before-snapshot-fn (before-snapshot-fn))
                        (vec (.values ^HashMap (:entries r)))))]
       (doseq [listener snapshot]
         (close-listener! reg listener {:drop-pending? true}))))))

(defn- accepted-filter
  "The subset of the requested filter the server honors: a notification type
   is acknowledged only when the server's (modern) capabilities advertise it."
  [requested capabilities]
  (let [allowed? (fn [k path] (and (true? (get-key requested k)) (true? (get-in capabilities path))))]
    (?assoc {}
            "toolsListChanged" (when (allowed? "toolsListChanged" [:tools :listChanged]) true)
            "promptsListChanged" (when (allowed? "promptsListChanged" [:prompts :listChanged]) true)
            "resourcesListChanged" (when (allowed? "resourcesListChanged" [:resources :listChanged]) true)
            "resourceSubscriptions" (let [uris (get-key requested "resourceSubscriptions")]
                                      (when (and (true? (get-in capabilities [:resources :subscribe]))
                                                 (sequential? uris) (every? string? uris))
                                        (vec uris))))))

(defn- make-listener-mailbox
  [send ^CompletableFuture done]
  (let [mb (doto (mailbox/create {:write-fn (fn [item] (send (item)))})
             mailbox/hold!)]
    (.whenComplete ^CompletableFuture (:closed-fut mb)
                   (fn [failure _]
                     (when failure
                       (when-let [err (:error failure)]
                         (log/debug err "Failed to deliver subscription notification"))
                       (.complete done (c/internal-error nil "Failed to deliver subscription notification")))))
    mb))

(defn- register-listener
  [rpc-session reg req-meta key listener limit shared-mb ack-fn cancelled]
  ;; Only mutate the registry under its own lock. Resolve the stdio sender under
  ;; the same lock used by close-all at EOF, but never invoke it here.
  (with-registry-lock reg
    (fn [^Registry r]
      (let [session-map @rpc-session
            send (when-not shared-mb
                   (get req-meta ::mcp/send-to-client (::mcp/send-to-client session-map)))]
        (cond
          (or (rpc/cancelled? cancelled)
              (and shared-mb (not (mailbox/open? shared-mb))))
          ::cancelled

          (and (nil? shared-mb) (nil? send))
          (c/internal-error nil "Subscriptions are not available on this transport")

          (and limit (>= (.size ^HashMap (:entries r)) limit))
          (c/->JSONRPCError -32000 "Subscription listener capacity reached" {:limit limit})

          :else
          (let [mb (or shared-mb (make-listener-mailbox send (:done listener)))
                listener (assoc listener :mailbox mb :shared-mailbox? (boolean shared-mb))]
            (when-not shared-mb
              (mailbox/offer! mb nil ack-fn))
            (index-add-locked! r key listener)
            listener))))))

(defn- open-listener
  [rpc-session reg req-meta request accepted serde limit]
  (let [cancelled (rpc/cancelled-future req-meta)
        shared-mb (::mcp/stream-mailbox req-meta)]
    (if (or (rpc/cancelled? cancelled)
            (and shared-mb (not (mailbox/open? shared-mb))))
      (CompletableFuture/completedFuture nil)
      (let [done (CompletableFuture.)
            key (Object.)
            sub-id (mcp/request-id req-meta)
            ack-fn #(serialize-notification serde sub-id
                                            "notifications/subscriptions/acknowledged"
                                            {:notifications accepted})
            listener {:id key
                      :filter (update accepted "resourceSubscriptions" set)
                      :accepted accepted
                      :request request
                      :serde serde
                      :subscription-id sub-id
                      :done done}]
        (.whenComplete done (fn [_ _] (remove-listener! reg key)))
        (when shared-mb
          (mailbox/hold! shared-mb)
          (mailbox/offer! shared-mb nil ack-fn))
        (let [registration (try
                             (register-listener rpc-session reg req-meta key listener limit shared-mb ack-fn cancelled)
                             (catch Throwable t
                               (when shared-mb (mailbox/clear-pending! shared-mb))
                               (throw t)))]
          (cond
            (= ::cancelled registration)
            (do (when shared-mb (mailbox/clear-pending! shared-mb))
                (CompletableFuture/completedFuture nil))

            (instance? JSONRPCError registration)
            (do (when shared-mb (mailbox/clear-pending! shared-mb))
                registration)

            :else
            (let [mb (:mailbox registration)]
              (when cancelled
                (.thenAccept ^CompletableFuture cancelled
                             (fn [_]
                               ;; A clean abort can also trigger a graceful-close observer.
                               (.complete done nil)
                               (when-not shared-mb
                                 (mailbox/abort! mb nil)))))
              (when-not (.isDone done)
                (try
                  (mailbox/start! mb)
                  (catch Exception e
                    (log/debug e "Failed to deliver subscription acknowledgement")
                    (when-not (.isDone done)
                      (.complete done (c/internal-error nil "Failed to deliver subscription notification"))))))
              done)))))))

(defn listen
  "Handles subscriptions/listen. Acknowledges the subscription, then keeps the
   request open, delivering opted-in notifications until the client cancels
   (notifications/cancelled on stdio, closing the stream on HTTP) or the
   server ends the subscription with close-all / close-where.

   Only notification types advertised in the server capabilities (as returned
   by server/discover) are acknowledged and delivered. When `mcp/on-subscribe`
   is configured on the session, it filters or rejects the accepted notifications
   before acknowledgement."
  [rpc-session req-meta {:keys [notifications] :as params}]
  (let [{::mcp/keys [subscriptions serde server-info handlers max-subscription-listeners max-subscription-uris]
         :as session-map} @rpc-session
        uris (get-key notifications "resourceSubscriptions")]
    (cond
      (nil? subscriptions) (c/internal-error nil "Subscriptions are not available on this transport")
      (not (or (nil? notifications) (map? notifications)))
      (c/invalid-params nil "Subscription notifications must be an object")

      (and max-subscription-uris (sequential? uris)
           (> (bounded-count (inc max-subscription-uris) uris) max-subscription-uris))
      (c/invalid-params {:limit max-subscription-uris} "Too many resource URIs in subscription")

      :else
      (let [caps (discover/->capabilities server-info handlers true)
            base-accepted (accepted-filter notifications caps)
            request (when-let [ex-fn (::mcp/exchange-fn req-meta)]
                      (ex-fn rpc-session req-meta params))
            accepted (if-let [on-sub (mcp/on-subscribe session-map)]
                       (let [res (on-sub request base-accepted)]
                         (if (instance? JSONRPCError res)
                           res
                           (accepted-filter res caps)))
                       base-accepted)]
        (if (instance? JSONRPCError accepted)
          accepted
          (open-listener rpc-session subscriptions req-meta request accepted serde max-subscription-listeners))))))
