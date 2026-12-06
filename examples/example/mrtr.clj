(ns example.mrtr
  "Two ways to collect client input with modern Multi Round-Trip Requests."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.adapter.jetty :refer [run-jetty]]))

(def city-schema
  (server/obj-schema nil {:city (server/str-schema "City" nil)} ["city"]))

(def confirmation-schema
  (server/obj-schema nil {:confirmed (server/bool-schema "Confirm")} ["confirmed"]))

(defn confirmed? [answer]
  (and (= "accept" (:action answer)) (true? (get-in answer [:content :confirmed]))))

(defn confirm-forecast [request {:keys [city]}]
  ;; In the low-level API the same handler runs again on retry. Charred reads
  ;; JSON object keys as keywords. No requestState is needed for this single step.
  (if-let [answers (modern/input-responses request)]
    (if (confirmed? (:confirm answers))
      (str "Mock forecast for " city ": sunny.")
      "Forecast cancelled.")
    (modern/input-required
     {"confirm" (modern/elicitation-input (str "Show the forecast for " city "?") confirmation-schema)})))

(mrtr/defn plan-outing [_request {:keys [city]}]
  ;; Each => ends the current request. On retry it evaluates to the answers;
  ;; code and locals from earlier rounds don't need to be reconstructed.
  (let [{:keys [activity]}
        (mrtr/=> {:activity (modern/elicitation-input
                             (str "What would you like to do in " city "?")
                             (server/obj-schema nil
                                                {:kind (server/str-schema "Activity" nil ["walk" "picnic"] nil nil nil)}
                                                ["kind"]))})
        kind (get-in activity [:content :kind])]
    (if (and (= "accept" (:action activity)) (#{"walk" "picnic"} kind))
      (let [{:keys [confirm]}
            (mrtr/=> {:confirm (modern/elicitation-input
                                (format "Plan a %s in %s?" kind city) confirmation-schema)})]
        (if (confirmed? confirm)
          (format "Planned a %s in %s (demo only)." kind city)
          "Outing cancelled."))
      "No outing planned.")))

(defn start []
  (let [context (-> (server/make-session
                     (server/server-info "MRTR Demo" "1.0.0" "Demonstrates form elicitation")
                     (json/serde {})
                     {mcp/supported-versions #{"2026-07-28"}})
                    (server/add-tool (server/tool "confirm_forecast" "Ask before showing the forecast"
                                                  city-schema confirm-forecast))
                    ;; Wrap once at registration; the in-memory store survives across retries.
                    (server/add-tool (server/tool "plan_outing" "Choose and confirm an activity"
                                                  city-schema (mrtr/wrap-mrtr plan-outing))))]
    (run-jetty (http/ring-handler context nil
                                  {:allowed-hosts ["127.0.0.1" "localhost"]
                                   :allowed-origins []})
               {:host "127.0.0.1" :port 5558})))
