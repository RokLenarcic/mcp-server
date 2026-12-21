(ns org.clojars.roklenarcic.mcp-apps.opening
  "Single-lifecycle state of an MCP Apps connection and its opening tool call."
  (:require [org.clojars.roklenarcic.mcp-apps.promise :as promise]))

(defn create [on-change]
  {:state (volatile! {:snapshot {:stage :connecting
                                 :connected? false
                                 :error nil
                                 :context nil
                                 :host-capabilities nil
                                 :input nil
                                 :input-final? false
                                 :output nil}})
   :outcome (promise/deferred)
   :on-change on-change})

(defn snapshot [{:keys [state]}]
  (:snapshot @state))

(defn- outcome-settled? [stage]
  (contains? #{:completed :cancelled :failed} stage))

(defn- publish! [{:keys [state outcome on-change] :as opening} after]
  (let [before (snapshot opening)]
    (when (and (not (:stopped? @state)) (not= before after))
      (vswap! state assoc :snapshot after)
      (when on-change
        (try
          (on-change before after)
          (catch :default error
            (js/console.error "MCP Apps state callback failed" error))))
      (when (and (not (outcome-settled? (:stage before)))
                 (contains? #{:completed :cancelled} (:stage after)))
        ((:resolve outcome) after)))))

(defn- next-snapshot [snapshot {:keys [preview input outcome] :as pending}]
  (case (:stage snapshot)
    :waiting-for-input
    (cond
      (contains? pending :input) (assoc snapshot :stage :inputs-finalized :input input :input-final? true)
      (= :cancelled (:stage outcome)) (merge (assoc snapshot :input preview) outcome)
      :else (assoc snapshot :input preview))

    :inputs-finalized (merge snapshot outcome)
    snapshot))

(defn- advance! [{:keys [state] :as opening}]
  (loop []
    (when-not (:stopped? @state)
      (let [{:keys [snapshot pending]} @state
            after (next-snapshot snapshot pending)]
        (when (not= snapshot after)
          (publish! opening after)
          (recur))))))

(defn connected! [{:keys [state] :as opening} context host-capabilities]
  (let [before (snapshot opening)]
    (when (= :connecting (:stage before))
      (publish! opening (assoc before
                               :stage :waiting-for-input
                               :connected? true
                               :context context
                               :host-capabilities host-capabilities
                               :input (get-in @state [:pending :preview])))
      (advance! opening))))

(defn fail! [{:keys [state outcome] :as opening} error]
  (let [before (snapshot opening)]
    (when (and (not (:stopped? @state)) (= :connecting (:stage before)))
      (publish! opening (assoc before :stage :failed :connected? false :error error))
      (vswap! state assoc :stopped? true)
      ((:reject outcome) error))))

(defn update-context! [opening patch]
  (publish! opening (update (snapshot opening) :context merge patch)))

(defn- cancelled-outcome? [outcome]
  (= :cancelled (:stage outcome)))

(defn- cancel-blocked? [{:keys [input outcome]}]
  ;; An unmatched result must not prevent cancellation before final input.
  (or (cancelled-outcome? outcome) (boolean (and input outcome))))

(defn- buffer-tool-input-partial [{:keys [input outcome] :as pending} params]
  (if (or input (cancelled-outcome? outcome) (nil? (:arguments params)))
    pending
    (assoc pending :preview (:arguments params))))

(defn- buffer-tool-input [{:keys [input outcome] :as pending} params]
  (if (or input (cancelled-outcome? outcome))
    pending
    (assoc pending :input (or (:arguments params) {}))))

(defn- buffer-tool-cancelled [pending params]
  (if (cancel-blocked? pending)
    pending
    (assoc pending :outcome {:stage :cancelled :reason (:reason params)})))

(defn- buffer-event [{:keys [outcome] :as pending} event params]
  (case event
    :tool-input-partial (buffer-tool-input-partial pending params)
    :tool-input (buffer-tool-input pending params)
    :tool-result (if outcome pending (assoc pending :outcome {:stage :completed :output params}))
    :tool-cancelled (buffer-tool-cancelled pending params)))

(defn receive! [{:keys [state] :as opening} connected? event params]
  (when-not (or (:stopped? @state) (outcome-settled? (:stage (snapshot opening))))
    (vswap! state update :pending buffer-event event params)
    (when connected? (advance! opening))))

(defn stop! [{:keys [state outcome] :as opening} error]
  (when-not (:stopped? @state)
    (let [before (snapshot opening)]
      (when (:connected? before)
        (publish! opening (assoc before :connected? false)))
      (vswap! state assoc :stopped? true)
      (when-not (outcome-settled? (:stage before))
        ((:reject outcome) error)))))
