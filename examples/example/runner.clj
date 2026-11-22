(ns example.runner
  "Entry point for `clojure -X:examples :tool <example>`.")

(defn start
  "Select weather or apps (stdio), legacy/rainfall, modern, or mrtr (HTTP)."
  [{:keys [tool]}]
  (let [entry (case tool
                apps 'example.apps/start
                weather 'example.weather/start
                (legacy rainfall) 'example.rainfall/start
                modern 'example.modern/start
                mrtr 'example.mrtr/start
                (throw (ex-info "Choose an example with :tool apps, weather, legacy, modern, or mrtr"
                                {:tool tool})))]
    ((requiring-resolve entry))))
