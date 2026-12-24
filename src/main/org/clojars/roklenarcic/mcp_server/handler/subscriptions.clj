(ns org.clojars.roklenarcic.mcp-server.handler.subscriptions
  "Modern (2026-07-28) subscriptions/listen handler and indexed listener registry.

   Listeners are indexed by notification kind (:tools, :prompts, :resources)
   and subscribed resource URI so fan-out touches only matching listeners.
   Registry mutations serialize on a single ReentrantLock. Immutable index
   buckets capture membership at publication time, even when an executor
   defers fan-out and eligibility checks.

   Each listener owns a per-listener conflated pending map (`LinkedHashMap`)
   keyed by subscription ([:by-list-kind kind] or [:by-uri uri]) and guarded
   by its own lock. A listener has at most one pull ticket outstanding on its
   outbound mailbox (either the transport's shared mailbox or a listener-owned
   mailbox), including while a write is in flight. The mailbox pulls at write
   time — either all pending events as a batch (SSE single-flush) or one event
   per frame (WebSocket/stdio round-robin fairness). After a successful write,
   the listener offers another ticket if events remain pending."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.modern.request :as modern-request]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry :as reg]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.resource-registry :as resource-registry]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc get-key]])
  (:import (java.util LinkedHashMap Map$Entry)
           (java.util.concurrent CompletableFuture ConcurrentHashMap Executor)
           (java.util.concurrent.locks ReentrantLock)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn registry
  "Creates an indexed in-memory subscription registry."
  []
  (reg/->Registry (ReentrantLock.) (ConcurrentHashMap.) (ConcurrentHashMap.) (ConcurrentHashMap.)))

(defmacro ^:private with-listener-lock
  [listener & body]
  `(let [^ReentrantLock lock# (:lock ~listener)]
     (.lock lock#)
     (try ~@body
          (finally (.unlock lock#)))))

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
   :accepted @accepted})

(defn- serialize-notification [serde subscription-id method params]
  (ser/serialize serde {:jsonrpc "2.0"
                        :method method
                        :params (assoc-in (or params {}) [:_meta era/meta-subscription-id] subscription-id)}))

(defn- clear-listener-closed!
  [{:keys [^LinkedHashMap pending state ticket-outstanding?] :as listener}]
  (with-listener-lock listener
    (vreset! state :closed)
    (vreset! ticket-outstanding? false)
    (.clear pending)))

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

(defn- fail-delivery!
  ([r listener] (fail-delivery! r listener nil))
  ([r listener err]
   (when err
     (log/debug err "Failed to deliver subscription notification"))
   (fail-listener! r listener (c/internal-error "Failed to deliver subscription notification"))))

(defn- abort-listener!
  [r {:keys [mailbox own-mailbox?] :as listener}]
  (fail-listener! r listener nil)
  (when own-mailbox?
    (mailbox/abort! mailbox nil))
  nil)

(declare offer-ticket!)

(defn- pop-pending-locked!
  [{:keys [^LinkedHashMap pending state batch?] :as listener}]
  (with-listener-lock listener
    (cond
      (or (= :closed @state) (.isEmpty pending)) nil

      batch?
      (let [items (vec (.values pending))]
        (.clear pending)
        items)

      :else
      (let [it (.iterator (.entrySet pending))
            ^Map$Entry entry (.next it)
            item (.getValue entry)]
        (.remove it)
        item))))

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
   for frame-oriented WebSocket / stdio). Returns nil when closed/empty so the
   transport skips writing."
  [listener]
  (when-let [items (pop-pending-locked! listener)]
    (render-pulled-payload listener items)))

(defn- on-write-complete!
  "Invoked by the mailbox strictly after a pulled step completes (either after
   its payload finishes writing, or immediately when pull returned nil).
   Decides whether to reschedule remaining pending items, complete a draining
   listener, or go idle."
  [r {:keys [mailbox ^LinkedHashMap pending ticket-outstanding? state drain-result] :as listener}]
  (let [action
        (with-listener-lock listener
          ;; Closing clears pending under this lock. Keep the ticket claimed
          ;; across writes until the last pending event has been sent.
          (if (.isEmpty pending)
            (do (vreset! ticket-outstanding? false)
                (when (= :draining @state)
                  (vreset! state :closed)
                  :complete))
            :schedule))]
    (case action
      :schedule (offer-ticket! r listener)
      :complete (complete-done-after! listener #(mailbox/close! mailbox) @drain-result)
      nil)))

(defn- offer-ticket!
  [r {:keys [mailbox own-mailbox? pull-ticket] :as listener}]
  (try
    (let [res (mailbox/offer! mailbox pull-ticket)]
      ;; Completing `done` can run arbitrary response callbacks. Let the
      ;; transport finish teardown first (own mailboxes already have a watcher).
      (when (and (not own-mailbox?) (not= :ok res))
        (.thenRun ^CompletableFuture (:closed-fut mailbox)
                  #(if (= :overflow res)
                     (fail-delivery! r listener)
                     (fail-listener! r listener nil))))
      res)
    (catch Exception e
      (fail-delivery! r listener e)
      :error)))

(defn- enqueue-event!
  [r {:keys [^LinkedHashMap pending ticket-outstanding? state] :as listener}
   subscription-key item]
  (let [schedule? (with-listener-lock listener
                    (when (= :open @state)
                      (.put pending subscription-key item)
                      (when-not @ticket-outstanding?
                        (vreset! ticket-outstanding? true))))]
    (when schedule?
      (offer-ticket! r listener))))

(defn- mark-draining-locked!
  [{:keys [^LinkedHashMap pending ticket-outstanding? state drain-result] :as listener} result]
  (with-listener-lock listener
    (cond
      (= :closed @state) nil

      (and (not @ticket-outstanding?) (.isEmpty pending))
      (do (vreset! state :closed) :complete)

      :else
      (do (vreset! state :draining)
          (vreset! drain-result result)
          (when-not @ticket-outstanding?
            (vreset! ticket-outstanding? true)
            :schedule)))))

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

(def ^:private list-changed-items
  (into {}
        (map (fn [[kind method]]
               [kind {:subscription-key [:by-list-kind kind]
                      :item [method nil]}]))
        era/list-changed-methods))

(defn- deliver-one!
  [r {:keys [^CompletableFuture done mailbox] :as listener}
   {:keys [subscription-key item event]} can-receive-event?]
  (when (and (not (.isDone done)) (mailbox/open? mailbox))
    (case (eval-eligibility can-receive-event? listener event)
      :allow (enqueue-event! r listener subscription-key item)
      :skip nil
      :unsubscribe (reg/remove-subscription! r (:id listener) subscription-key)
      :close (close-listener! r listener {:drop-pending? true}))))

(defn- deliver-to-listeners!
  [r matched delivery {:keys [can-receive-event? fanout-executor]}]
  (let [deliver #(deliver-one! r % delivery can-receive-event?)]
    (if fanout-executor
      (.execute ^Executor fanout-executor (bound-fn [] (reg/for-each-listener! matched deliver)))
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
                              {:subscription-key [:by-uri uri]
                               :item ["notifications/resources/updated" {:uri uri}]
                               :event {:type :resource-updated :uri uri :meta (:meta opts)}}
                              opts)))))

(defn close-stream!
  "After disabling the connection sender, snapshot under the registration
   lock so racing registrations are either included or rejected. Complete
   listeners outside the lock, leaving all other transports alone."
  [r connection]
  (when r
    (run! (fn [listener]
            (when (identical? connection (:stream-connection listener))
              (close-listener! r listener {:drop-pending? true})))
          (reg/with-registry-lock r reg/listeners))))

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

(defn unsubscribe-uri
  "Removes `uri` from matching listeners for future publications. Earlier or
   concurrent publications may still deliver updates on these streams."
  [r pred uri]
  (when-let [matched (and r (reg/matching-listeners r :by-uri uri))]
    (let [subscription-key [:by-uri uri]]
      (reg/for-each-listener! matched
                              (fn [listener]
                                (when (pred (listener-view listener))
                                  (reg/remove-subscription! r (:id listener) subscription-key)))))))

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
  (mailbox/create {:write-fn send}))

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
                     (fail-delivery! r listener (:error failure))))))

(defn- attach-mailbox [r listener mb]
  (let [listener-ref (volatile! nil)
        ;; A shared drain can serialize notifications for several requests.
        ticket (mailbox/pull-ticket (bound-fn [] (pull-from-listener! @listener-ref))
                                    #(on-write-complete! r @listener-ref))
        listener (assoc listener :mailbox mb :pull-ticket ticket)]
    (vreset! listener-ref listener)
    listener))

(defn- register-listener
  [r {:keys [req-meta key listener shared-mb] :as opts}]
  (reg/with-registry-lock r
    (fn [locked-reg]
      (let [send (when (nil? shared-mb) (runtime/sender req-meta))]
        (or (registration-rejection locked-reg send opts)
            (let [mb (or shared-mb (make-own-mailbox send))
                  listener (attach-mailbox locked-reg listener mb)]
              (when (nil? shared-mb)
                (watch-own-mailbox-failure! locked-reg listener mb))
              (reg/index-add-locked! locked-reg key listener)
              {:status :ok :listener listener}))))))

(defn- schedule-initial-ack!
  [r {:keys [^LinkedHashMap pending ticket-outstanding? state] :as listener}]
  (let [schedule? (with-listener-lock listener
                    (when (and (not= :closed @state)
                               (not @ticket-outstanding?)
                               (not (.isEmpty pending)))
                      (vreset! ticket-outstanding? true)
                      true))]
    (when schedule?
      (offer-ticket! r listener))))

(defn- make-listener [req-meta shared-mb {:keys [request accepted serde]}]
  (let [sub-id (mcp/request-id req-meta)
        listener-filter (cond-> accepted
                          (get accepted "resourceSubscriptions")
                          (update "resourceSubscriptions" set))
        pending (doto (LinkedHashMap.)
                  (.put ::ack ["notifications/subscriptions/acknowledged" {:notifications accepted}]))]
    {:id (Object.)
     :stream-connection (::mcp/stream-connection req-meta)
     :accepted (volatile! listener-filter)
     :request request
     :serde serde
     :subscription-id sub-id
     :done (CompletableFuture.)
     :batch? (boolean (::mcp/outbound-batch? req-meta))
     :own-mailbox? (nil? shared-mb)
     :lock (ReentrantLock.)
     :pending pending
     :ticket-outstanding? (volatile! false)
     :state (volatile! :open)
     :drain-result (volatile! nil)}))

(defn- open-listener
  [r req-meta {:keys [limit] :as opts}]
  (let [cancelled (rpc/cancelled-future req-meta)
        shared-mb (::mcp/outbound-mailbox req-meta)
        {:keys [id ^CompletableFuture done] :as listener}
        (make-listener req-meta shared-mb opts)]
    (.whenComplete done (fn [_ _] (reg/remove-listener! r id)))
    (let [{:keys [status error] :as reg-res}
          (register-listener r {:req-meta req-meta
                                :key id :listener listener :limit limit
                                :shared-mb shared-mb :cancelled cancelled})]
      (case status
        :cancelled (CompletableFuture/completedFuture nil)
        :error error
        :ok (let [listener (:listener reg-res)]
              (when cancelled
                (.thenAccept ^CompletableFuture cancelled (fn [_] (abort-listener! r listener))))
              (schedule-initial-ack! r listener)
              done)))))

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
  [subscriptions {:keys [subscriptions? max-subscription-uris]} notifications]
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

(defn- uri-subset? [uris allowed]
  (and (sequential? uris) (every? (set allowed) uris)))

(defn- filter-provider-uris [session-map request base-accepted]
  ;; accepted-filter already checked subscription support on this snapshot.
  (if-let [uris (get base-accepted "resourceSubscriptions")]
    (let [provider (resource-registry/provider session-map)
          res (resources/filter-subscriptions provider request uris)]
      (cond
        (instance? JSONRPCError res) res
        (identical? uris res) base-accepted
        (uri-subset? res uris) (assoc base-accepted "resourceSubscriptions" (into [] (distinct) res))
        :else (c/internal-error "filter-subscriptions must return a sequential subset of the requested URI strings or a JSONRPCError")))
    base-accepted))

(defn- apply-admission-filter [on-subscribe request base-accepted caps]
  (let [res (on-subscribe request base-accepted)
        uris (get-key res "resourceSubscriptions")]
    (cond
      (instance? JSONRPCError res) res
      (not (map? res)) (c/internal-error ":on-subscribe must return a map or a JSONRPCError")
      (and (some? uris) (not (uri-subset? uris (get base-accepted "resourceSubscriptions"))))
      (c/internal-error ":on-subscribe must return a sequential subset of the accepted resource URI strings")
      :else
      (let [accepted (accepted-filter res caps)]
        (if (every? #(contains? base-accepted %) (keys accepted))
          accepted
          (c/internal-error ":on-subscribe must return a subset of the accepted notifications"))))))

(defn- resolve-accepted-filter [session-map request notifications caps]
  (let [base-accepted (filter-provider-uris session-map request (accepted-filter notifications caps))
        on-subscribe (mcp/on-subscribe session-map)]
    (if (and on-subscribe (not (instance? JSONRPCError base-accepted)))
      (apply-admission-filter on-subscribe request base-accepted caps)
      base-accepted)))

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
  (let [subscriptions (:subscriptions rpc-session)
        {:keys [serde server-info handlers max-subscription-listeners]
         :as session-map} @rpc-session]
    (or (validate-listen-params subscriptions session-map notifications)
        (let [caps (discover/->capabilities server-info handlers true
                                            (discover/subscriptions-enabled? session-map))
              request (modern-request/create-exchange rpc-session req-meta params)
              accepted (resolve-accepted-filter session-map request notifications caps)]
          (if (instance? JSONRPCError accepted)
            accepted
            (open-listener subscriptions req-meta
                           {:request request :accepted accepted
                            :serde serde :limit max-subscription-listeners}))))))
