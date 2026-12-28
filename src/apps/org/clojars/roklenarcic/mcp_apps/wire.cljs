(ns ^:no-doc org.clojars.roklenarcic.mcp-apps.wire)

(defn ->js [data]
  (clj->js data :keyword-fn #(subs (str %) 1)))

(defn ->clj [data]
  (js->clj data :keywordize-keys true))
