(ns org.clojars.roklenarcic.mcp-server.handler.subscriptions
  "Modern (2026-07-28) subscriptions/listen handler and indexed listener registry.

   Listeners are indexed by notification kind (:tools, :prompts, :resources)
   and subscribed resource URI so fan-out touches only matching listeners.
   Registry mutations serialize on a single ReentrantLock. Immutable index
   buckets capture membership at publication time, even when an executor
   defers fan-out and eligibility checks.

   Each listener owns a per-listener conflated pending map (`LinkedHashMap`)
   keyed by list kind (keyword) or resource URI (string) and guarded
   by its own lock. A listener has at most one pull ticket outstanding on its
   transport's outbound mailbox, including while a write is in flight. It
   pulls either all pending events as a batch (SSE single-flush) or one event
   per frame (WebSocket/stdio round-robin fairness). After a successful write,
   the listener offers another ticket if events remain pending."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.handler.discover :as discover]
            [org.clojars.roklenarcic.mcp-server.handler.modern.request :as modern-request]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry :as reg]
            [org.clojars.roklenarcic.mcp-server.mailbox :as mailbox]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.resource-registry :as resource-registry]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.util :as util :refer [?assoc get-key]])
  (:import (java.util LinkedHashMap Map$Entry)
           (java.util.concurrent CompletableFuture Executor)
           (java.util.concurrent.locks ReentrantLock)
           (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn registry
  "Creates an indexed in-memory subscription registry."
  []
  (reg/registry))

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

(defn- clear-listener!
  "Discard pending events and withdraw any queued pull ticket. Leave a graceful
   result for an active writer, otherwise return :closed so the caller can
   complete outside the lock."
  [{:keys [lock ^LinkedHashMap pending state mailbox pull-ticket]} graceful-result]
  (util/with-lock lock
    (.clear pending)
    (let [prev @state
          next-state (if (and graceful-result (= :writing prev)) graceful-result :closed)]
      (vreset! state next-state)
      (when (and (= :scheduled prev) mailbox pull-ticket)
        (mailbox/withdraw! mailbox pull-ticket))
      next-state)))

(defn- fail-listener!
  [r {:keys [id ^CompletableFuture done] :as listener} result]
  (clear-listener! listener nil)
  (reg/remove-listener! r id)
  (.complete done result)
  nil)

(def ^:private delivery-error (c/internal-error "Failed to deliver subscription notification"))

(defn- fail-delivery! [r listener err]
  (log/debug err "Failed to deliver subscription notification")
  (fail-listener! r listener delivery-error))

(defn- finish-rejected-offer! [r id outcome]
  ;; A detached listener already has a close in progress.
  (when-let [{:keys [^CompletableFuture done] :as listener} (reg/remove-listener! r id)]
    (clear-listener! listener nil)
    (.complete done (when (= :overflow outcome) delivery-error))))

(declare offer-ticket!)

(defn- pop-pending-locked!
  [{:keys [lock ^LinkedHashMap pending state batch?]}]
  (util/with-lock lock
    (when (= :scheduled @state)
      (vreset! state :writing)
      (if batch?
        (let [items (vec (.values pending))]
          (.clear pending)
          items)
        (let [it (.iterator (.entrySet pending))
              ^Map$Entry entry (.next it)
              item (.getValue entry)]
          (.remove it)
          item)))))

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
  "Keep the ticket claimed across writes until no pending events remain."
  [r {:keys [lock ^LinkedHashMap pending state ^CompletableFuture done] :as listener}]
  (let [action (util/with-lock lock
                 (if (= :writing @state)
                   (vreset! state (if (.isEmpty pending) :idle :scheduled))
                   ;; Closed immediately or awaiting delivery of a final result.
                   (let [result @state]
                     (vreset! state :closed)
                     result)))]
    (case action
      :scheduled (offer-ticket! r listener)
      (:closed :idle) nil
      (.complete done action))))

(defn- offer-ticket!
  [r {:keys [id mailbox pull-ticket state] :as listener}]
  (try
    ;; Runs under the mailbox lock: keep the predicate lock-free so
    ;; clear-listener! can safely hold listener lock -> mailbox lock.
    (let [res (mailbox/offer! mailbox pull-ticket #(= :scheduled @state))]
      ;; Completing `done` can run arbitrary response callbacks. Let the
      ;; transport finish teardown first.
      (when (or (= :closed res) (= :overflow res))
        (.thenRun ^CompletableFuture (:closed-fut mailbox)
                  #(finish-rejected-offer! r id res)))
      res)
    (catch Exception e
      (fail-delivery! r listener e)
      :error)))

(def ^:private active-states #{:idle :scheduled :writing})

(defn- enqueue-event!
  [r {:keys [lock ^LinkedHashMap pending state] :as listener}
   subscription-key item]
  (let [schedule? (util/with-lock lock
                    (when (active-states @state)
                      (.put pending subscription-key item)
                      (when (= :idle @state)
                        (vreset! state :scheduled))))]
    (when schedule?
      (offer-ticket! r listener))))

(defn- completion-result [{:keys [subscription-id]}]
  {:_meta {era/meta-subscription-id subscription-id}})

(defn- finish-close-listener!
  [{:keys [^CompletableFuture done mailbox lock state] :as listener} error]
  (let [result (or error (completion-result listener))]
    (if (= :closed (clear-listener! listener result))
      (.complete done result)
      ;; A failed write skips on-write-complete! and an untracked transport
      ;; has no cancellation hook. Race teardown with done so a successful
      ;; write doesn't leave the listener attached to a long-lived mailbox.
      (.thenRun (CompletableFuture/anyOf (into-array CompletableFuture [done (:closed-fut mailbox)]))
                #(when (util/with-lock lock
                         (when (identical? result @state)
                           (vreset! state :closed)))
                   (.complete done result))))))

(defn close-listener!
  "End a listener, discarding notifications that have not been pulled for writing."
  ([r listener] (close-listener! r listener nil))
  ([r {:keys [id] :as listener} {:keys [error]}]
   (when (reg/remove-listener! r id)
     (finish-close-listener! listener error))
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
               [kind {:subscription-key kind
                      :item [method nil]}]))
        era/list-changed-methods))

(defn- deliver-one!
  [r {:keys [state mailbox] :as listener}
   {:keys [subscription-key item event]} can-receive-event?]
  (when (and (active-states @state) (mailbox/open? mailbox))
    (case (eval-eligibility can-receive-event? listener event)
      :allow (enqueue-event! r listener subscription-key item)
      :skip nil
      :unsubscribe (reg/remove-subscription! r (:id listener) subscription-key)
      :close (close-listener! r listener))))

(defn- deliver-to-listeners!
  [r matched delivery {:keys [can-receive-event? fanout-executor]}]
  (let [deliver (fn [_ _ listener] (deliver-one! r listener delivery can-receive-event?))]
    (if fanout-executor
      (.execute ^Executor fanout-executor (bound-fn [] (reduce-kv deliver nil matched)))
      (reduce-kv deliver nil matched))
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
     (when-let [matched (reg/matching-listeners r kind)]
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
     (when-let [matched (reg/matching-listeners r uri)]
       (deliver-to-listeners! r matched
                              {:subscription-key uri
                               :item ["notifications/resources/updated" {:uri uri}]
                               :event {:type :resource-updated :uri uri :meta (:meta opts)}}
                              opts)))))

(defn close-stream!
  "After detaching the connection mailbox, snapshot under the registration
   lock so racing registrations are either included or rejected. Complete
   listeners outside the lock, leaving all other transports alone."
  [r mb]
  (when r
    (run! (fn [listener]
            (when (identical? mb (:mailbox listener))
              (close-listener! r listener)))
          (util/with-lock (:lock r) (reg/listeners r)))))

(defn close-where
  "Gracefully ends all subscriptions in `r` for which `(pred listener-view)`
   returns a truthy value. Drops pending notifications."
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
  (when r
    (doseq [[id listener] (reg/matching-listeners r uri)
            :when (pred (listener-view listener))]
      (reg/remove-subscription! r id uri))))

(defn close-all
  "Gracefully ends all subscriptions in the registry (e.g. on shutdown)."
  [r]
  (when r
    (run! #(finish-close-listener! % nil) (reg/drain-all! r))))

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

(defn- attach-mailbox [r listener mb ticket-factory]
  (let [listener-ref (volatile! nil)
        ;; A shared drain can serialize notifications for several requests.
        pull! (bound-fn [] (pull-from-listener! @listener-ref))
        written! #(on-write-complete! r @listener-ref)
        ticket (if ticket-factory
                 (ticket-factory pull! written! #(fail-delivery! r @listener-ref %))
                 (mailbox/pull-ticket pull! written!))
        listener (assoc listener :mailbox mb :pull-ticket ticket)]
    (vreset! listener-ref listener)
    listener))

(defn- register-listener [r dispatch listener limit]
  (util/with-lock (:lock r)
    (let [{mb ::mcp/outbound-mailbox ticket-factory ::ticket-factory :as transport}
          (runtime/transport-state dispatch)]
      (cond
        (or (cancel/stop-processing? (:lifecycle dispatch))
            (and mb (not (mailbox/open? mb))))
        {:status :cancelled}

        ;; A stream starts with a mailbox key (possibly nil). Disconnect removes
        ;; it before closing registered listeners; finish late arrivals likewise.
        (and (::mcp/stream-connection dispatch) (not (contains? transport ::mcp/outbound-mailbox)))
        {:status :disconnected}

        (not mb)
        {:status :error :error (c/internal-error "Subscriptions are not available on this transport")}

        (and limit (>= (reg/entries-count r) limit))
        {:status :error :error (c/->JSONRPCError -32000 "Subscription listener capacity reached" {:limit limit})}

        :else
        (let [listener (attach-mailbox r listener mb ticket-factory)]
          (reg/index-add-locked! r listener)
          {:status :ok :listener listener})))))

(defn- make-listener [dispatch {:keys [request accepted serde]}]
  (let [sub-id (:id dispatch)
        listener-filter (cond-> accepted
                          (get accepted "resourceSubscriptions")
                          (update "resourceSubscriptions" set))
        pending (doto (LinkedHashMap.)
                  (.put ::ack ["notifications/subscriptions/acknowledged" {:notifications accepted}]))]
    {:id (Object.)
     :accepted (volatile! listener-filter)
     :request request
     :serde serde
     :subscription-id sub-id
     :done (CompletableFuture.)
     :batch? (boolean (::mcp/outbound-batch? dispatch))
     :lock (ReentrantLock.)
     :pending pending
     ;; Reserve the first ticket before indexing. Publishers may append events
     ;; but cannot start delivery until open-listener has wired cancellation.
     :state (volatile! :scheduled)}))

(defn- open-listener [r dispatch opts]
  (let [initial (make-listener dispatch opts)
        {:keys [status error listener]} (register-listener r dispatch initial (:limit opts))]
    (case status
      :cancelled (CompletableFuture/completedFuture nil)
      :disconnected (completion-result initial)
      :error error
      :ok (do
            (cancel/on-cancel! (:lifecycle dispatch) #(fail-listener! r listener nil))
            (when (= :scheduled @(:state listener))
              (offer-ticket! r listener))
            (:done listener)))))

(defn- validate-subscription-uris [uris max-uris]
  (cond
    (nil? uris) nil
    (not (sequential? uris))
    (c/invalid-params "Subscription resourceSubscriptions must be an array of non-blank strings")
    (and max-uris (> (bounded-count (inc max-uris) uris) max-uris))
    (c/invalid-params "Too many resource URIs in subscription" {:limit max-uris})
    (not (every? #(and (string? %) (not (str/blank? %))) uris))
    (c/invalid-params "Subscription resourceSubscriptions must be an array of non-blank strings")))

(defn- validate-list-changed-flags [notifications]
  (some (fn [k]
          (when-let [[_ flag] (or (find notifications k) (find notifications (keyword k)))]
            (when-not (boolean? flag)
              (c/invalid-params (str "Subscription " k " must be a boolean")))))
        ["toolsListChanged" "promptsListChanged" "resourcesListChanged"]))

(defn- validate-listen-params
  [subscriptions {:keys [max-subscription-uris] :as config} notifications]
  (cond
    (nil? subscriptions)
    (c/internal-error "Subscriptions are not available on this transport")

    (not (discover/subscriptions-enabled? config))
    (c/->JSONRPCError -32000 "Subscriptions are disabled" nil)

    (not (or (nil? notifications) (map? notifications)))
    (c/invalid-params "Subscription notifications must be an object")

    :else
    (or (validate-list-changed-flags notifications)
        (validate-subscription-uris (get-key notifications "resourceSubscriptions")
                                    max-subscription-uris))))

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
  [{:keys [server] :as dispatch} {:keys [notifications] :as params}]
  (let [subscriptions (:subscriptions server)
        {:keys [serde server-info handlers max-subscription-listeners] :as session-map} @server]
    (or (validate-listen-params subscriptions session-map notifications)
        (let [caps (discover/->capabilities server-info handlers true
                                            (discover/subscriptions-enabled? session-map))
              request (modern-request/create-exchange dispatch params)
              accepted (resolve-accepted-filter session-map request notifications caps)]
          (if (instance? JSONRPCError accepted)
            accepted
            (open-listener subscriptions dispatch
                           {:request request :accepted accepted
                            :serde serde :limit max-subscription-listeners}))))))
