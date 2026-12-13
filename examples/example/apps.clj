(ns example.apps
  "Stdio MCP Apps demo serving a CLJS melody practice UI."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.apps :as apps]
            [org.clojars.roklenarcic.mcp-server.core :as core]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def ^:private ui-uri "ui://demo/melody.html")

(def ^:private frequencies
  {"C4" 261.63 "D4" 293.66 "E4" 329.63 "F4" 349.23
   "G4" 392.0 "A4" 440.0 "C5" 523.25})

(def ^:private melodies
  [{:id "steps" :title "Stepwise warm-up" :notes ["C4" "D4" "E4" "F4" "G4" "F4" "E4" "D4" "C4"]}
   {:id "arpeggio" :title "C major arpeggio" :notes ["C4" "E4" "G4" "C5" "G4" "E4" "C4"]}
   {:id "echo" :title "Call and response" :notes ["C4" "E4" "G4" "E4" "D4" "F4" "A4" "F4" "C4"]}])

(def ^:private id-schema (server/str-schema "Phrase ID" nil))
(def ^:private melody-schema
  (server/obj-schema nil
                     {:id id-schema
                      :title (server/str-schema "Phrase title" nil)
                      :notes (server/arr-schema "Notes to play"
                                                (server/obj-schema nil
                                                                   {:name (server/str-schema "Note name" nil)
                                                                    :hz (server/num-schema "Frequency in hertz")}
                                                                   ["name" "hz"]))}
                     ["id" "title" "notes"]))

(defn- melody-result [{:keys [id title notes]}]
  (core/tool-result (str title ": " (str/join " " notes))
                    :structured {:id id :title title :notes (mapv #(hash-map :name % :hz (frequencies %)) notes)}))

(defn- next-melody [_ {:keys [id]}]
  ;; The iframe holds the selected phrase; the server only supplies the catalog.
  (if-some [index (first (keep-indexed #(when (= id (:id %2)) %1) melodies))]
    (melody-result (nth melodies (mod (inc index) (count melodies))))
    (core/invalid-params {:id id} "Unknown phrase ID")))

(defn start []
  (let [file (io/file "target/apps-example/melody.html")]
    (when-not (.isFile file)
      (throw (ex-info "Build the melody UI first with npm --prefix examples/apps/melody run build"
                      {:file (str file)})))
    (let [html (slurp file :encoding "UTF-8")
          server (-> (server/create-server (server/server-info "Melody Practice" "1.0.0" nil)
                                           (json/serde {}) {})
                     (server/add-resource
                      (server/resource-spec ui-uri "melody"
                                            (fn [_ _] (apps/html-resource ui-uri html))
                                            :description "Melody practice UI"
                                            :mime-type apps/html-mime-type))
                     (server/add-tool
                      (server/tool "show_melody"
                                   (server/obj-schema nil {} [])
                                   (fn [_ _] (melody-result (first melodies)))
                                   :description "Open the melody practice app"
                                   :output-schema melody-schema
                                   :_meta (apps/meta ui-uri)))
                     (server/add-tool
                      (server/tool "next_melody"
                                   (server/obj-schema nil {:id id-schema} ["id"])
                                   next-melody
                                   :description "Get the next practice phrase"
                                   :output-schema melody-schema
                                   :_meta apps/app-only-meta)))]
      (server/start-server-on-streams server System/in System/out {}))))
