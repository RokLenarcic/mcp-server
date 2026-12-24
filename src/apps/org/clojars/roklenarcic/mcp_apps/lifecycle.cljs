(ns org.clojars.roklenarcic.mcp-apps.lifecycle
  "State and promise outcomes of an MCP Apps connection and its opening tool call."
  (:require [org.clojars.roklenarcic.mcp-apps.promise :as promise]))

(defn abort-error []
  (js/DOMException. "MCP Apps connection stopped" "AbortError"))

(defn create [on-change]
  ;; :pending holds the opening tool's facts until completion, cancellation or stop.
  {:state (volatile! {:pending {}
                      :snapshot {:stage :connecting
                                 :connected? false
                                 :error nil
                                 :context nil
                                 :host-capabilities nil
                                 :input nil
                                 :input-final? false
                                 :output nil}})
   :connection (promise/deferred)
   :outcome (promise/deferred)
   :cleanup (promise/deferred)
   :on-change on-change})

(defn snapshot [{:keys [state]}]
  (:snapshot @state))

(defn connecting? [lifecycle]
  (= :connecting (:stage (snapshot lifecycle))))

(defn- accumulate [{:keys [input result] :as pending} event {:keys [arguments reason] :as params}]
  (cond
    (= event :host-context-changed) (update pending :context merge params)
    ;; Cancellation is final. A result is final only once its input has arrived.
    (or (= :cancelled (:stage result)) (and input result)) pending
    :else
    (case event
      :tool-input-partial (if (or input (nil? arguments)) pending (assoc pending :preview arguments))
      :tool-input (if input pending (assoc pending :input (or arguments {})))
      :tool-result (if result pending (assoc pending :result {:stage :completed :output params}))
      :tool-cancelled (assoc pending :result {:stage :cancelled :reason reason}))))

(defn- next-snapshot [snapshot {:keys [preview input result]}]
  (case (:stage snapshot)
    :waiting-for-input
    (cond
      input (assoc snapshot :stage :inputs-finalized :input input :input-final? true)
      (= :cancelled (:stage result)) (merge snapshot result)
      :else (assoc snapshot :input preview))

    :inputs-finalized (merge snapshot result)
    snapshot))

(defn- publish! [{:keys [state on-change]} after pending settle!]
  (let [before (:snapshot @state)]
    (vswap! state assoc :snapshot after :pending pending)
    ;; A callback may disconnect synchronously. Commit this transition's
    ;; promises first, even though their continuations will run later.
    (when settle! (settle!))
    (when (and on-change (not= before after))
      (try
        (on-change before after)
        (catch :default error
          (js/console.error "MCP Apps state callback failed" error))))
    ;; Never chain a callback's return value (it may be our own cleanup promise).
    nil))

(defn- advance! [{:keys [state outcome] :as lifecycle}]
  ;; Publish one stage at a time: an on-change callback can disconnect at any step.
  (loop []
    (let [{:keys [snapshot pending]} @state
          after (when (and pending (:connected? snapshot)) (next-snapshot snapshot pending))]
      (when (and after (not= snapshot after))
        (if (#{:completed :cancelled} (:stage after))
          (publish! lifecycle after nil #((:resolve outcome) after))
          (do (publish! lifecycle after pending nil)
              (recur)))))))

(defn start-handshake! [{:keys [state] :as lifecycle} start!]
  ;; Store the promise before start! can run application or transport code.
  (let [handshake (.then (js/Promise.resolve) #(when (connecting? lifecycle) (start!)))]
    (vswap! state assoc :handshake handshake)
    handshake))

(defn connected! [{:keys [state connection] :as lifecycle} handle context host-capabilities]
  (let [{:keys [snapshot pending]} @state]
    (when (= :connecting (:stage snapshot))
      (vswap! state dissoc :handshake)
      (publish! lifecycle
                (assoc snapshot
                       :stage :waiting-for-input
                       :connected? true
                       :context (merge {} context (:context pending))
                       :host-capabilities (or host-capabilities {})
                       :input (:preview pending))
                (dissoc pending :context)
                #((:resolve connection) handle))
      (advance! lifecycle))))

(defn receive! [{:keys [state] :as lifecycle} event params]
  (let [{:keys [snapshot pending]} @state]
    (cond
      (and (:connected? snapshot) (= event :host-context-changed))
      (publish! lifecycle (update snapshot :context merge params) pending nil)

      pending
      (do (vswap! state update :pending accumulate event params)
          (advance! lifecycle)))))

(defn- reject-pending! [{:keys [connection outcome]} stage error]
  (let [cause (or error (abort-error))]
    (when (= stage :connecting)
      ((:reject connection) cause))
    ((:reject outcome) cause)))

(defn disconnect! [{:keys [state cleanup] :as lifecycle} error cleanup!]
  (let [{:keys [snapshot pending handshake]} @state]
    (when-not (#{:disconnecting :disconnected} (:stage snapshot))
      ;; Commit the stage before callbacks, abort or close can reenter disconnect!.
      (publish! lifecycle
                (assoc snapshot :stage :disconnecting :connected? false :error error)
                nil
                (when pending #(reject-pending! lifecycle (:stage snapshot) error)))
      ((:resolve cleanup)
       (.finally (cleanup! handshake)
                 (fn []
                   (vswap! state dissoc :handshake)
                   (publish! lifecycle (assoc (:snapshot @state) :stage :disconnected) nil nil)))))
    (:promise cleanup)))
