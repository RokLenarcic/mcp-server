(ns ^:no-doc org.clojars.roklenarcic.mcp-apps.webmcp
  "Optional WebMCP registration for connected MCP Apps."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-apps.lifecycle :as lifecycle]
            [org.clojars.roklenarcic.mcp-apps.wire :refer [->js]]))

(defn- registrar []
  (let [manager (when (exists? js/window) (some-> js/window (aget "toolManager")))]
    (if (fn? (some-> manager (aget "registerTool")))
      [manager :tool-manager]
      (let [context (when (exists? js/document) (some-> js/document (aget "modelContext")))]
        (when (fn? (some-> context (aget "registerTool")))
          [context :model-context])))))

(defn- descriptor [api {:keys [name title description annotations outputSchema] :as tool}]
  (let [properties (assoc (select-keys tool [:title :inputSchema :outputSchema])
                          :description (first (remove str/blank? [description title name])))
        read-only? (:readOnlyHint annotations)]
    (case api
      :tool-manager
      {:name name
       :naturalLanguageProperties
       (cond-> (assoc properties :outputSchema (or outputSchema {}))
         (true? read-only?) (assoc :annotations {:effectHint "none"}))}
      :model-context
      (cond-> (assoc properties :name name)
        (boolean? read-only?) (assoc :annotations {:readOnlyHint read-only?})))))

(defn- public-block [block]
  (cond-> (dissoc block :_meta "_meta")
    (= "resource" (:type block)) (update :resource dissoc :_meta "_meta")))

(defn- error-text [{:keys [type text]}]
  (when (and (= "text" type) (not (str/blank? text))) text))

(defn- public-result [{:keys [isError structuredContent content]}]
  (cond
    isError (throw (js/Error. (or (some error-text content) "Tool failed")))
    (some? structuredContent) (->js structuredContent)
    (and (= 1 (count content)) (= "text" (:type (first content)))) (:text (first content))
    :else (->js (mapv public-block content))))

(defn- ^:async register-tool! [^js manager api ^js signal origins invoke! {:keys [parse-input name] :as tool}]
  (try
    (let [config (->js (descriptor api tool))
          execute (^:async fn [input options]
                    (let [^js call-signal (some-> options (aget "signal"))]
                      (when (or (.-aborted signal) (some-> call-signal .-aborted))
                        (throw (lifecycle/abort-error)))
                      (let [{:keys [value errors]} (parse-input (if (nil? input) #js {} input))]
                        (when errors (throw (js/Error. (str/join "; " errors))))
                        (public-result (await (invoke! tool value call-signal))))))]
      (aset config "execute" execute)
      (case api
        :tool-manager
        (do
          (aset config "signal" signal)
          (when (seq origins)
            (aset config "composedUnderAncestorOrigins" (into-array origins)))
          (await (.registerTool manager config)))
        :model-context
        (await (.registerTool manager config #js {:signal signal}))))
    (catch :default error
      (when-not (.-aborted signal)
        (js/console.warn "WebMCP registration failed for" name error)))))

(defn register-tools! [tools ^js signal origins invoke!]
  (try
    (when-let [[manager api] (registrar)]
      (doseq [tool tools :while (not (.-aborted signal))]
        (register-tool! manager api signal origins invoke! tool)))
    (catch :default error
      (js/console.warn "WebMCP unavailable" error))))
