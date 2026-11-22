(ns example.melody-ui
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-apps :as apps]
            [promesa.core :as p]))

(def ^:private beat-seconds 0.32)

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

(defn init []
  (let [title-el (.getElementById js/document "melody-title")
        notes-el (.getElementById js/document "notes")
        play-button (.getElementById js/document "play")
        next-button (.getElementById js/document "next")
        status (.getElementById js/document "status")
        state (atom {:message "Connecting to MCP host…"})
        audio (volatile! nil)]
    (letfn [(render! []
              (let [{:keys [connection melody busy? message]} @state]
                (set! (.-textContent title-el) (or (:title melody) "Waiting for a phrase"))
                (set! (.-textContent notes-el) (str/join " · " (map :name (:notes melody))))
                (set! (.-textContent status) (or message ""))
                (set! (.-disabled play-button) (or (nil? melody) (true? busy?)))
                (set! (.-disabled next-button) (or (nil? connection) (nil? melody) (true? busy?)))))
            (update! [& kvs]
              (apply swap! state assoc kvs)
              (render!))
            (show-result! [{:keys [isError structuredContent]}]
              (if (and (not isError) (seq (:notes structuredContent)))
                (update! :melody structuredContent :message nil)
                (update! :message "The tool didn't return a phrase.")))
            (complete! [promise failure-message]
              (-> promise
                  (p/catch #(update! :message (str failure-message (ex-message %))))
                  (p/finally (fn [_ _] (update! :busy? false)))))
            (play! [_]
              (let [{:keys [melody busy?]} @state]
                (when (and melody (not busy?))
                  (update! :busy? true :message nil)
                  (complete! (p/let [context (or @audio (vreset! audio (js/AudioContext.)))
                                     _ (.resume ^js context)]
                               (play-phrase! context (:notes melody)))
                             "Could not play the phrase: "))))
            (next! [_]
              (let [{:keys [connection melody busy?]} @state]
                (when (and connection melody (not busy?))
                  (update! :busy? true :message "Getting the next phrase…")
                  (complete! (p/then (apps/call-server-tool! connection "next_melody" {:id (:id melody)})
                                     show-result!)
                             "Could not get the next phrase: "))))
            (close! [_]
              (when-let [connection (:connection @state)]
                (p/catch (apps/disconnect! connection) #(js/console.error "Could not disconnect" %)))
              (when-let [^js context @audio]
                (p/catch (.close context) #(js/console.error "Could not close audio" %))))]
      (.addEventListener play-button "click" play!)
      (.addEventListener next-button "click" next!)
      (.addEventListener js/window "pagehide" close! #js {:once true})
      (render!)
      (if (identical? js/window (.-parent js/window))
        (update! :message "Open the show_melody tool in an MCP Apps host to begin.")
        (p/catch (p/let [connection (apps/connect! {:name "Melody Practice" :version "1.0.0"}
                                                   {:handlers {:tool-result show-result!}})]
                   (update! :connection connection))
                 #(update! :message (str "Could not connect: " (ex-message %))))))))
