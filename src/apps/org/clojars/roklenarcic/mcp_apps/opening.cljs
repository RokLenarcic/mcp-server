(ns org.clojars.roklenarcic.mcp-apps.opening
  "State of the tool call that opened a page app, independent of its connection."
  (:require [org.clojars.roklenarcic.mcp-apps.promise :as promise]))

(defn create [on-change]
  {:state (volatile! {:snapshot {:stage :connecting :context nil :host-capabilities nil
                                 :input nil :input-final? false :output nil}})
   :outcome (promise/deferred)
   :on-change on-change})

(defn snapshot [{:keys [state]}]
  (:snapshot @state))

(defn- terminal? [stage]
  (contains? #{:completed :cancelled} stage))

(defn- publish! [{:keys [state outcome on-change] :as opening} after]
  (let [before (snapshot opening)]
    (when (and (not (:stopped? @state)) (not= before after))
      (vswap! state assoc :snapshot after)
      (when on-change
        (try
          (on-change before after)
          (catch :default error
            (js/console.error "MCP Apps state callback failed" error))))
      (when (and (not (terminal? (:stage before))) (terminal? (:stage after)))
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
    (publish! opening (cond-> (assoc before :context context :host-capabilities host-capabilities)
                        (= :connecting (:stage before))
                        (assoc :stage :waiting-for-input :input (get-in @state [:pending :preview]))))
    (advance! opening)))

(defn update-context! [opening patch]
  (publish! opening (update (snapshot opening) :context merge patch)))

(defn- cancelled-outcome? [outcome]
  (= :cancelled (:stage outcome)))

(defn- cancel-blocked? [{:keys [input outcome]}]
  ;; An unmatched result must not prevent cancellation before final input.
  (or (cancelled-outcome? outcome) (boolean (and input outcome))))

(defn- buffer-tool-input [{:keys [input outcome] :as pending} params]
  (if (or input (cancelled-outcome? outcome))
    pending
    (assoc pending :input (or (:arguments params) {}))))

(defn- buffer-tool-cancelled [pending params]
  (if (cancel-blocked? pending)
    pending
    (assoc pending :outcome {:stage :cancelled :reason (:reason params)})))

(defn- buffer-event [{:keys [input outcome] :as pending} event params]
  (case event
    :tool-input-partial (if (or input outcome) pending (assoc pending :preview (:arguments params)))
    :tool-input (buffer-tool-input pending params)
    :tool-result (if outcome pending (assoc pending :outcome {:stage :completed :output params}))
    :tool-cancelled (buffer-tool-cancelled pending params)))

(defn receive! [{:keys [state] :as opening} connected? event params]
  (when-not (or (:stopped? @state) (terminal? (:stage (snapshot opening))))
    (vswap! state update :pending buffer-event event params)
    (when connected? (advance! opening))))

(defn stop! [{:keys [state outcome] :as opening} error]
  (vswap! state assoc :stopped? true)
  (when-not (terminal? (:stage (snapshot opening)))
    ((:reject outcome) error)))
