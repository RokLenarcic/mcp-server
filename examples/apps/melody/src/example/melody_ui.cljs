(ns example.melody-ui
  (:require [clojure.string :as str]
            [example.cfworker-schema :as cfworker]
            [org.clojars.roklenarcic.mcp-apps :as apps]
            [org.clojars.roklenarcic.mcp-tools :as tools]
            [promesa.core :as p]))

(def ^:private beat-seconds 0.32)

(defn- error-message [error]
  (or (not-empty (ex-message error)) (not-empty (str error)) "Unknown error"))

(defn- play-phrase! [^js audio notes]
  (let [start (+ (.-currentTime audio) 0.04)]
    (run! (fn [[index {:keys [hz]}]]
            (let [tone (.createOscillator audio)
                  gain (.createGain audio)
                  volume (.-gain gain)
                  at (+ start (* beat-seconds index))]
              (set! (.. tone -frequency -value) hz)
              (.setValueAtTime volume 0 at)
              (.linearRampToValueAtTime volume 0.15 (+ at 0.02))
              (.linearRampToValueAtTime volume 0 (+ at 0.28))
              (.connect tone gain)
              (.connect gain (.-destination audio))
              (.start tone at)
              (.stop tone (+ at beat-seconds))))
          (map-indexed vector notes))
    (p/delay (* 1000 (+ 0.04 (* beat-seconds (count notes)))))))

(defn- render! [state]
  (let [{:keys [elements app melody busy? message]} @state
        {:keys [stage connected? error]} (when app @app)
        {:keys [^js title ^js notes ^js status ^js play-button ^js next-button]} elements]
    (set! (.-textContent title) (or (:title melody) "Waiting for a phrase"))
    (set! (.-textContent notes) (str/join " · " (map :name (:notes melody))))
    (set! (.-textContent status) (or message
                                     (case stage
                                       :connecting "Connecting to MCP host…"
                                       :disconnecting "Disconnecting from MCP host…"
                                       :disconnected (if error
                                                       (str "Could not connect: " (error-message error))
                                                       "Disconnected from MCP host.")
                                       "")))
    (set! (.-disabled play-button) (or (nil? app) (nil? melody) (true? busy?)))
    (set! (.-disabled next-button) (or (not connected?) (nil? melody) (true? busy?)))))

(defn- update! [state & kvs]
  (apply swap! state assoc kvs)
  (render! state))

(defn- show-result! [state {:keys [isError structuredContent]}]
  (if (and (not isError) (seq (:notes structuredContent)))
    (update! state :melody structuredContent :message nil)
    (update! state :message "The tool didn't return a phrase.")))

(defn- complete! [state promise failure-message]
  (-> promise
      (p/catch #(when-not (= "AbortError" (some-> % .-name))
                  (update! state :message (str failure-message (error-message %)))))
      (p/finally (fn [_ _] (update! state :busy? false)))))

(defn- audio-context! [state]
  (or (:audio @state)
      (let [context (js/AudioContext.)]
        (swap! state assoc :audio context)
        context)))

(defn- close-audio! [state]
  (when-let [^js audio (:audio @state)]
    (swap! state assoc :audio nil)
    (p/catch (.close audio) #(js/console.error "Could not close audio" %))))

(defn- play! [state]
  (let [{:keys [app melody busy?]} @state]
    (when (and app melody (not busy?))
      (update! state :busy? true :message nil)
      (complete! state
                 (p/let [^js context (audio-context! state)]
                   (let [current? #(identical? context (:audio @state))]
                     (-> (p/do (.resume context))
                         (p/then #(when (current?) (play-phrase! context (:notes melody))))
                         (p/catch #(when (current?) (p/rejected %))))))
                 "Could not play the phrase: "))))

(defn- next! [state]
  (let [{:keys [app melody busy?]} @state]
    (when (and app (:connected? @app) melody (not busy?))
      (update! state :busy? true :message "Getting the next phrase…")
      (complete! state
                 (p/then (apps/call-server-tool! app "next_melody" {:id (:id melody)})
                         (partial show-result! state))
                 "Could not get the next phrase: "))))

(defn- practice-state [state _ {:keys [detail]}]
  (let [{:keys [id title notes]} (:melody @state)]
    {:content [{:type "text" :text (or title "No phrase loaded yet.")}]
     :structuredContent (cond-> {:ready (some? id)}
                          id (assoc :id id :title title)
                          (and id (= "notes" detail)) (assoc :notes notes))}))

(defn- practice-state-tool [state]
  (tools/tool "get_practice_state"
              (tools/obj-schema nil {:detail (tools/str-schema nil nil ["summary" "notes"] nil nil nil)} ["detail"])
              (partial practice-state state)
              :description "Read the phrase selected in the practice app, optionally including its notes"
              :annotations (tools/tool-annotations :read-only-hint true)))

(defn- start-app! [state]
  (let [app (apps/connect! {:name "Melody Practice" :version "1.0.0"}
                           {:on-state-change (fn [_ _] (render! state))
                            :on-teardown (fn [_] (p/then (close-audio! state) (constantly {})))
                            :tools [(practice-state-tool state)]
                            :params-validator (cfworker/validator)})]
    (update! state :app app)
    (-> (apps/initial-tool-result app)
        (p/then (fn [{:keys [stage output reason]}]
                  (case stage
                    :completed (show-result! state output)
                    :cancelled (update! state :message (or reason "The opening tool was cancelled.")))))
        (p/catch #(when-not (or (= "AbortError" (some-> % .-name))
                                (:error @app))
                    (update! state :message (str "Could not get the first phrase: " (error-message %))))))))

(defn init []
  (let [^js play-button (.getElementById js/document "play")
        ^js next-button (.getElementById js/document "next")
        state (atom {:elements {:title (.getElementById js/document "melody-title")
                                :notes (.getElementById js/document "notes")
                                :status (.getElementById js/document "status")
                                :play-button play-button
                                :next-button next-button}})]
    (.addEventListener play-button "click" (fn [_] (play! state)))
    (.addEventListener next-button "click" (fn [_] (next! state)))
    (if (identical? js/window (.-parent js/window))
      (update! state :message "Open the show_melody tool in an MCP Apps host to begin.")
      (start-app! state))))
