(ns org.clojars.roklenarcic.mcp-server.handler.subscriptions
  "Modern (2026-07-28) subscriptions/listen handler and indexed listener registry.

   Listeners are indexed by notification kind (:tools, :prompts, :resources)
   and subscribed resource URI so fan-out touches only matching listeners.
   Registry mutations serialize on a single ReentrantLock; each index bucket
   stores a single listener directly and promotes to a ConcurrentHashMap on
   multiple listeners so writes stay O(1) and fan-out reads run lock-free
   without blocking concurrent publishers or registry churn.

   Each listener owns a per-listener conflated pending map (`LinkedHashMap`)
   keyed by logical event ([:list-changed kind] or [:resource uri]) and guarded
   by its own lock. Delivering to a listener writes into its pending map and,
   when not already scheduled, enqueues a single pull thunk onto the listener's
   outbound mailbox (either the transport's shared multiplexed mailbox or a
   listener-owned mailbox). The transport pulls at write time — either all
   pending events as a batch (SSE single-flush) or one event per frame
   (WebSocket/stdio round-robin fairness) — so a slow client never accumulates
   unbounded duplicate notifications and never blocks the publisher or other
   listeners."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry :as reg]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.tool-registry :as tool-registry]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc get-key]])
  (:import (java.util LinkedHashMap Map$Entry)
           (java.util.concurrent CompletableFuture ConcurrentHashMap Executor)
           (java.util.concurrent.locks ReentrantLock)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(def ->Registry reg/->Registry)

(defn registry
  "Creates an indexed in-memory subscription registry."
  []
  (->Registry (ReentrantLock.) (ConcurrentHashMap.) (ConcurrentHashMap.) (ConcurrentHashMap.)))

(defn- index-add-locked! [r key listener]
  (reg/index-add-locked! r key listener))

(defmacro ^:private with-listener-lock
  [listener & body]
  `(let [^ReentrantLock lock# (:lock ~listener)]
     (.lock lock#)
     (try ~@body
          (finally (.unlock lock#)))))

(defn- remove-listener-uri! [r key uri]
  (reg/remove-subscription!
   r key [:by-uri uri]
   (fn [{:keys [filter accepted]}]
     (vswap! filter update "resourceSubscriptions" disj uri)
     (vswap! accepted update "resourceSubscriptions"
             (fn [uris] (filterv #(not= uri %) uris))))))

(defn- remove-listener-list-kind! [r key kind]
  (let [[filter-key] (reg/list-changed kind)]
    (reg/remove-subscription!
     r key [:by-list-kind kind]
     (fn [{:keys [filter accepted]}]
       (vswap! filter dissoc filter-key)
       (vswap! accepted dissoc filter-key)))))

(defn listeners
  "Returns a snapshot vector of currently registered listeners."
  [r]
  (reg/listeners r))

(defn listener-view
  "Public immutable view of a listener passed to eligibility and revocation
   predicates."
  [{:keys [request subscription-id accepted]}]
  {:request request
   :subscription-id subscription-id
   :accepted (if (instance? clojure.lang.IDeref accepted) @accepted accepted)})

(defn- serialize-notification [serde subscription-id method params]
  (ser/serialize serde {:jsonrpc "2.0"
                        :method method
                        :params (assoc-in (or params {}) [:_meta era/meta-subscription-id] subscription-id)}))

(defn- clear-listener-closed!
  [{:keys [^LinkedHashMap pending state scheduled?] :as listener}]
  (with-listener-lock listener
    (vreset! state :closed)
    (vreset! scheduled? false)
    (.clear pending)))

(defn- evict-pending!
  [{:keys [^LinkedHashMap pending state] :as listener} conflation-key]
  (with-listener-lock listener
    (when (= :open @state)
      (.remove pending conflation-key))))

(defn- complete-done-after!
  "Completes `done` with `result`, waiting for `mailbox-fut` first when the
   listener owns its mailbox."
  [{:keys [^CompletableFuture done own-mailbox?]} mailbox-fut-fn result]
  (if own-mailbox?
    (.thenAccept ^CompletableFuture (mailbox-fut-fn)
                 (fn [failure]
                   (when-not failure
                     (.complete done result))))
    (.complete done result)))

(defn- fail-listener!
  [r {:keys [id ^CompletableFuture done] :as listener} result]
  (clear-listener-closed! listener)
  (reg/remove-listener! r id)
  (.complete done result)
  nil)

(defn- abort-listener!
  [r {:keys [id ^CompletableFuture done mailbox own-mailbox?] :as listener}]
  (clear-listener-closed! listener)
  (reg/remove-listener! r id)
  (.complete done nil)
  (when own-mailbox?
    (mailbox/abort! mailbox nil))
  nil)

(declare offer-ticket!)

(defn- finish-drained-locked! [{:keys [scheduled? state drain-result]} items]
  (vreset! scheduled? false)
  (if (= :draining @state)
    (do (vreset! state :closed)
        [items false @drain-result])
    [items false nil]))

(defn- pop-batch-locked! [{:keys [^LinkedHashMap pending] :as listener}]
  (let [items (vec (.values pending))]
    (.clear pending)
    (finish-drained-locked! listener items)))

(defn- pop-one-locked! [{:keys [^LinkedHashMap pending] :as listener}]
  (let [it (.iterator (.entrySet pending))
        ^Map$Entry entry (.next it)
        item (.getValue entry)]
    (.remove it)
    (if (.isEmpty pending)
      (finish-drained-locked! listener item)
      [item true nil])))

(defn- pop-pending-locked! [{:keys [^LinkedHashMap pending scheduled? state batch?] :as listener}]
  (with-listener-lock listener
    (cond
      (or (= :closed @state) (.isEmpty pending))
      (do (vreset! scheduled? false)
          [nil false nil])

      batch? (pop-batch-locked! listener)
      :else (pop-one-locked! listener))))

(defn- render-pulled-payload [{:keys [serde subscription-id batch?]} items]
  (if batch?
    (mapv (fn [[method params]]
            (serialize-notification serde subscription-id method params))
          items)
    (let [[method params] items]
      (serialize-notification serde subscription-id method params))))

(defn- pull-from-listener!
  "Invoked by the transport mailbox right before writing. Pops either all
   pending items (:batch? true, for single-flush SSE) or one item (:batch? false,
   for frame-oriented WebSocket / stdio, re-scheduling one ticket when more
   remain). Returns nil when cancelled/empty so the transport skips writing."
  [r {:keys [mailbox] :as listener}]
  (let [[items resched? complete-res] (pop-pending-locked! listener)
        resched-ok? (if resched? (= :ok (offer-ticket! r listener)) true)
        payload (when (and items resched-ok?)
                  (render-pulled-payload listener items))]
    (when (some? complete-res)
      (complete-done-after! listener #(mailbox/close! mailbox) complete-res))
    payload))

(defn- offer-ticket!
  [r {:keys [mailbox own-mailbox? pull-fn] :as listener}]
  (try
    (let [res (mailbox/offer! mailbox pull-fn)]
      (case res
        :overflow (fail-listener! r listener
                                  (c/internal-error "Failed to deliver subscription notification"))
        :closed (when-not own-mailbox?
                  (fail-listener! r listener nil))
        nil)
      res)
    (catch Exception e
      (log/debug e "Failed to deliver subscription notification")
      (fail-listener! r listener
                      (c/internal-error "Failed to deliver subscription notification"))
      :error)))

(defn- enqueue-event!
  [r {:keys [^LinkedHashMap pending scheduled? state] :as listener}
   conflation-key item]
  (let [action (with-listener-lock listener
                 (if (not= :open @state)
                   :closed
                   (do (.put pending conflation-key item)
                       (if @scheduled?
                         :ok
                         (do (vreset! scheduled? true) :schedule)))))]
    (if (= :schedule action)
      (offer-ticket! r listener)
      action)))

(defn- mark-draining-locked!
  [{:keys [^LinkedHashMap pending scheduled? state drain-result] :as listener} result]
  (with-listener-lock listener
    (cond
      (= :closed @state) :noop
      (.isEmpty pending) (do (vreset! state :closed) :complete)
      :else (do (vreset! state :draining)
                (vreset! drain-result result)
                (if @scheduled?
                  :wait
                  (do (vreset! scheduled? true) :schedule))))))

(defn- close-draining! [r {:keys [mailbox] :as listener} result]
  (case (mark-draining-locked! listener result)
    :complete (complete-done-after! listener #(mailbox/close! mailbox) result)
    :schedule (offer-ticket! r listener)
    nil))

(defn- finish-close-listener!
  [r {:keys [subscription-id mailbox] :as listener}
   {:keys [error drop-pending?] :or {drop-pending? true}}]
  (let [result (or error {:_meta {era/meta-subscription-id subscription-id}})]
    (if drop-pending?
      (do (clear-listener-closed! listener)
          (complete-done-after! listener #(mailbox/abort! mailbox) result))
      (close-draining! r listener result))))

(defn close-listener!
  "Gracefully ends a single subscription listener. Drops pending queued
   notifications by default (:drop-pending? true) so revoked or closing clients
   do not receive stale events."
  ([r listener] (close-listener! r listener nil))
  ([r {:keys [id] :as listener} opts]
   (when (reg/remove-listener! r id)
     (finish-close-listener! r listener opts))
   nil))

(defn- invoke-eligibility [can-receive? listener event]
  (try
    (can-receive? (listener-view listener) event)
    (catch Exception e
      (log/warn e "Skipping notification after eligibility check failed for subscription"
                (:subscription-id listener))
      :skip)))

(defn- eval-eligibility [can-receive? listener event]
  (if-not can-receive?
    :allow
    (let [decision (invoke-eligibility can-receive? listener event)]
      (case decision
        (:allow :skip :unsubscribe :close) decision
        (if decision :allow :skip)))))

(defn- unsubscribe-event! [r listener event conflation-key]
  (case (:type event)
    :resource-updated (remove-listener-uri! r (:id listener) (:uri event))
    :list-changed (remove-listener-list-kind! r (:id listener) (:kind event))
    nil)
  (evict-pending! listener conflation-key))

(def ^:private list-changed-items
  (into {}
        (map (fn [[kind [_ method]]]
               [kind {:conflation-key [:list-changed kind]
                      :item [method nil]}]))
        reg/list-changed))

(defn- deliver-one!
  [r {:keys [^CompletableFuture done mailbox] :as listener}
   {:keys [conflation-key item event]} can-receive-event?]
  (when (and (not (.isDone done)) (mailbox/open? mailbox))
    (case (eval-eligibility can-receive-event? listener event)
      :allow (enqueue-event! r listener conflation-key item)
      :skip nil
      :unsubscribe (unsubscribe-event! r listener event conflation-key)
      :close (close-listener! r listener {:drop-pending? true}))))

(defn- deliver-to-listeners!
  [r matched delivery {:keys [can-receive-event? fanout-executor]}]
  (let [deliver #(deliver-one! r % delivery can-receive-event?)]
    (if fanout-executor
      (.execute ^Executor fanout-executor ^Runnable #(reg/for-each-listener! matched deliver))
      (reg/for-each-listener! matched deliver))
    nil))

(defn notify-list-changed
  "Notifies listeners that opted into list changes of kind (:tools, :prompts or :resources).

   Optional `opts` map:
   - :meta                event metadata map passed to `:can-receive-event?`
   - :can-receive-event?  delivery-time eligibility callback `(fn [listener event] ...)`
   - :fanout-executor     optional Executor to run the fan-out & eligibility loop itself"
  ([r kind] (notify-list-changed r kind nil))
  ([r kind opts]
   (when r
     (when-let [matched (reg/matching-listeners r :by-list-kind kind)]
       (deliver-to-listeners! r matched
                              (assoc (list-changed-items kind)
                                     :event {:type :list-changed :kind kind :meta (:meta opts)})
                              opts)))))

(defn notify-resource-updated
  "Notifies listeners subscribed to `uri`.

   Optional `opts` map supports the same keys as `notify-list-changed`."
  ([r uri] (notify-resource-updated r uri nil))
  ([r uri opts]
   (when r
     (when-let [matched (reg/matching-listeners r :by-uri uri)]
       (deliver-to-listeners! r matched
                              {:conflation-key [:resource uri]
                               :item ["notifications/resources/updated" {:uri uri}]
                               :event {:type :resource-updated :uri uri :meta (:meta opts)}}
                              opts)))))

(defn- resources-list-changed? [oh nh]
  (when (or (not= (:resources oh) (:resources nh))
            (not= (:resource-templates oh) (:resource-templates nh)))
    (let [provider (or (:resources-provider nh) (:resources-provider oh))]
      (or (nil? provider) (resources/list-changed-supported? provider)))))

(defn template-watcher
  "Watch function for the server context atom; sends list changed
   notifications to modern listeners."
  [_ _ o n]
  (let [r (::mcp/subscriptions n)
        oh (:handlers o)
        nh (:handlers n)
        opts (when-let [pred (mcp/can-receive-event? n)]
               {:can-receive-event? pred})]
    (when (tool-registry/tools-changed? (:tools oh) (:tools nh)) (notify-list-changed r :tools opts))
    (when (not= (:prompts oh) (:prompts nh)) (notify-list-changed r :prompts opts))
    (when (resources-list-changed? oh nh) (notify-list-changed r :resources opts))))

(defn close-where
  "Gracefully ends all subscriptions in `r` for which `(pred listener-view)`
   returns a truthy value. Drops pending queued notifications by default."
  ([r pred] (close-where r pred nil))
  ([r pred opts]
   (when r
     (run! (fn [listener]
             (when (pred (listener-view listener))
               (close-listener! r listener opts)))
           (listeners r)))))

(defn- unsubscribe-listener-uri! [r pred listener uri]
  (when (pred (listener-view listener))
    (remove-listener-uri! r (:id listener) uri)
    (evict-pending! listener [:resource uri])))

(defn unsubscribe-uri
  "Removes `uri` from matching listeners' accepted subscriptions without closing
   their streams, and drops any queued pending notification for `uri`."
  [r pred uri]
  (when-let [matched (and r (reg/matching-listeners r :by-uri uri))]
    (reg/for-each-listener! matched #(unsubscribe-listener-uri! r pred % uri))))

(defn close-all
  "Gracefully ends all subscriptions in the registry (e.g. on shutdown).
   When `before-snapshot-fn` is supplied, it runs under the registry's lock
   before snapshotting and clearing active listeners; `before-snapshot-fn` must
   not trigger listener delivery."
  ([r] (close-all r nil))
  ([r before-snapshot-fn]
   (when r
     (run! #(finish-close-listener! r % {:drop-pending? true})
           (reg/drain-all-locked! r before-snapshot-fn)))))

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
                                        (into [] (distinct) uris))))))

(defn- make-own-mailbox [send]
  (mailbox/create {:write-fn (fn [item]
                               (when-some [text (if (fn? item) (item) item)]
                                 (send text)))}))

(defn- transport-unavailable? [cancelled shared-mb]
  (or (rpc/cancelled? cancelled)
      (and shared-mb (not (mailbox/open? shared-mb)))))

(defn- registration-rejection [r send {:keys [limit shared-mb cancelled]}]
  (cond
    (transport-unavailable? cancelled shared-mb)
    {:status :cancelled}

    (and (nil? shared-mb) (nil? send))
    {:status :error
     :error (c/internal-error "Subscriptions are not available on this transport")}

    (and limit (>= (reg/entries-count r) limit))
    {:status :error
     :error (c/->JSONRPCError -32000 "Subscription listener capacity reached" {:limit limit})}))

(defn- watch-own-mailbox-failure! [r listener mb]
  (.whenComplete ^CompletableFuture (:closed-fut mb)
                 (fn [failure _]
                   (when failure
                     (when-let [err (:error failure)]
                       (log/debug err "Failed to deliver subscription notification"))
                     (fail-listener! r listener
                                     (c/internal-error "Failed to deliver subscription notification"))))))

(defn- attach-mailbox [r listener mb]
  (let [listener-ref (volatile! nil)
        pull-fn #(pull-from-listener! r @listener-ref)
        listener (assoc listener :mailbox mb :pull-fn pull-fn)]
    (vreset! listener-ref listener)
    listener))

(defn- register-listener
  [r {:keys [rpc-session req-meta key listener shared-mb] :as opts}]
  ;; Only mutate the registry under its own lock. Resolve the stdio sender under
  ;; the same lock used by close-all at EOF, but never invoke I/O here.
  (reg/with-registry-lock r
    (fn [locked-reg]
      (let [send (when (nil? shared-mb)
                   (get req-meta ::mcp/send-to-client (::mcp/send-to-client @rpc-session)))]
        (or (registration-rejection locked-reg send opts)
            (let [mb (or shared-mb (make-own-mailbox send))
                  listener (attach-mailbox locked-reg listener mb)]
              (when (nil? shared-mb)
                (watch-own-mailbox-failure! locked-reg listener mb))
              (index-add-locked! locked-reg key listener)
              {:status :ok :listener listener}))))))

(defn- schedule-initial-ack!
  [r {:keys [^LinkedHashMap pending scheduled? state] :as listener}]
  (let [schedule? (with-listener-lock listener
                    (when (and (not= :closed @state)
                               (not @scheduled?)
                               (not (.isEmpty pending)))
                      (vreset! scheduled? true)
                      true))]
    (when schedule?
      (offer-ticket! r listener))))

(defn- make-listener [req-meta shared-mb {:keys [request accepted serde]}]
  (let [sub-id (mcp/request-id req-meta)
        pending (doto (LinkedHashMap.)
                  (.put ::ack ["notifications/subscriptions/acknowledged" {:notifications accepted}]))]
    {:id (Object.)
     :filter (volatile! (update accepted "resourceSubscriptions" set))
     :accepted (volatile! accepted)
     :request request
     :serde serde
     :subscription-id sub-id
     :done (CompletableFuture.)
     :batch? (boolean (::mcp/outbound-batch? req-meta))
     :own-mailbox? (nil? shared-mb)
     :lock (ReentrantLock.)
     :pending pending
     :scheduled? (volatile! false)
     :state (volatile! :open)
     :drain-result (volatile! nil)}))

(defn- open-listener
  [rpc-session r req-meta {:keys [limit] :as opts}]
  (let [cancelled (rpc/cancelled-future req-meta)
        shared-mb (::mcp/outbound-mailbox req-meta)]
    (if (transport-unavailable? cancelled shared-mb)
      (CompletableFuture/completedFuture nil)
      (let [{:keys [id ^CompletableFuture done] :as listener}
            (make-listener req-meta shared-mb opts)]
        (.whenComplete done (fn [_ _] (reg/remove-listener! r id)))
        (let [{:keys [status error] :as reg-res}
              (register-listener r {:rpc-session rpc-session :req-meta req-meta
                                    :key id :listener listener :limit limit
                                    :shared-mb shared-mb :cancelled cancelled})]
          (case status
            :cancelled (CompletableFuture/completedFuture nil)
            :error error
            :ok (let [listener (:listener reg-res)]
                  (when cancelled
                    (.thenAccept ^CompletableFuture cancelled (fn [_] (abort-listener! r listener))))
                  (schedule-initial-ack! r listener)
                  done)))))))

(defn- validate-subscription-uris [uris max-uris]
  (cond
    (nil? uris) nil
    (not (sequential? uris))
    (c/invalid-params "Subscription resourceSubscriptions must be an array of strings")
    (and max-uris (> (bounded-count (inc max-uris) uris) max-uris))
    (c/invalid-params "Too many resource URIs in subscription" {:limit max-uris})
    (not (every? string? uris))
    (c/invalid-params "Subscription resourceSubscriptions must be an array of strings")))

(defn- validate-listen-params
  [{:keys [subscriptions? max-subscription-uris] ::mcp/keys [subscriptions]} notifications]
  (cond
    (nil? subscriptions)
    (c/internal-error "Subscriptions are not available on this transport")

    (false? subscriptions?)
    (c/->JSONRPCError -32000 "Subscriptions are disabled" nil)

    (not (or (nil? notifications) (map? notifications)))
    (c/invalid-params "Subscription notifications must be an object")

    :else
    (validate-subscription-uris (get-key notifications "resourceSubscriptions")
                                max-subscription-uris)))

(defn- filter-provider-uris [session-map request base-accepted caps]
  (let [provider (get-in session-map [:handlers :resources-provider])]
    (if (and provider
             (resources/subscriptions-supported? provider)
             (contains? base-accepted "resourceSubscriptions"))
      (let [res (resources/filter-subscriptions provider request (get base-accepted "resourceSubscriptions"))]
        (if (instance? JSONRPCError res)
          res
          (accepted-filter (assoc base-accepted "resourceSubscriptions" res) caps)))
      base-accepted)))

(defn- resolve-accepted-filter [session-map request notifications caps]
  (let [base-accepted (filter-provider-uris session-map request (accepted-filter notifications caps) caps)]
    (cond
      (instance? JSONRPCError base-accepted) base-accepted
      (mcp/on-subscribe session-map)
      (let [res ((mcp/on-subscribe session-map) request base-accepted)]
        (if (instance? JSONRPCError res) res (accepted-filter res caps)))
      :else base-accepted)))

(defn listen
  "Handles subscriptions/listen. Acknowledges the subscription, then keeps the
   request open, delivering opted-in notifications until the client cancels
   (notifications/cancelled on stdio/WebSocket, closing the stream on HTTP) or
   the server ends the subscription with close-all / close-where.

   Only notification types advertised in the server capabilities (as returned
   by server/discover) are acknowledged and delivered. When `:on-subscribe`
   is configured on the server, it filters or rejects the accepted notifications
   before acknowledgement."
  [rpc-session req-meta {:keys [notifications] :as params}]
  (let [{:keys [serde server-info handlers max-subscription-listeners]
         ::mcp/keys [subscriptions]
         :as session-map} @rpc-session]
    (or (validate-listen-params session-map notifications)
        (let [caps (discover/->capabilities server-info handlers true
                                            (discover/subscriptions-enabled? session-map))
              request (when-let [ex-fn (::mcp/exchange-fn req-meta)]
                        (ex-fn rpc-session req-meta params))
              accepted (resolve-accepted-filter session-map request notifications caps)]
          (if (instance? JSONRPCError accepted)
            accepted
            (open-listener rpc-session subscriptions req-meta
                           {:request request :accepted accepted
                            :serde serde :limit max-subscription-listeners}))))))
