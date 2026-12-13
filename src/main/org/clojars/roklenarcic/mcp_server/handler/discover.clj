(ns org.clojars.roklenarcic.mcp-server.handler.discover
  "Server identity and capabilities, and the server/discover handler (MCP 2026-07-28)."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn subscriptions-enabled?
  "True unless modern subscriptions/listen has been disabled via
   `mcp/max-subscription-listeners 0`."
  [context]
  (not= 0 (::mcp/max-subscription-listeners context)))

(defn- resources-capabilities [handlers modern? sub?]
  (let [provider (:resources-provider handlers)
        static-res? (boolean (not-empty (:resources handlers)))
        templates? (boolean (not-empty (:resource-templates handlers)))]
    (when (or provider static-res? templates?)
      (if sub?
        {:subscribe (boolean (if provider
                               (if modern?
                                 (resources/subscriptions-supported? provider)
                                 (legacy/legacy-subscriptions-supported? provider))
                               static-res?))
         :listChanged (boolean (if provider
                                 (resources/list-changed-supported? provider)
                                 true))}
        {}))))

(defn ->capabilities
  "Builds the server capabilities map from server-info and handlers.

   modern? selects 2026-07-28 semantics: list changes and resource updates are
   delivered via subscriptions/listen, extensions are advertised, and logging
   (deprecated in 2026-07-28, SEP-2577) means honoring the per-request
   _meta logLevel.

   subscriptions-enabled? controls whether modern subscriptions/listen is
   available (true unless mcp/max-subscription-listeners is 0). When modern?
   is true and subscriptions-enabled? is false, listChanged and subscribe are
   omitted."
  ([server-info handlers] (->capabilities server-info handlers false true))
  ([server-info handlers modern?] (->capabilities server-info handlers modern? true))
  ([server-info handlers modern? subscriptions-enabled?]
   (let [sub? (or (not modern?) (boolean subscriptions-enabled?))
         res-caps (resources-capabilities handlers modern? sub?)]
     (cond-> {}
       (:logging server-info) (assoc :logging {})
       (or (:def-completion handlers)
           (not-empty (:completions handlers))) (assoc :completions {})
       (not-empty (:prompts handlers)) (assoc :prompts (if sub? {:listChanged true} {}))
       (not-empty (:tools handlers)) (assoc :tools (if sub? {:listChanged true} {}))
       res-caps (assoc :resources res-caps)
       (and modern? (:extensions server-info)) (assoc :extensions (:extensions server-info))))))

(defn ->server-info
  "Builds the Implementation map identifying this server."
  [server-info]
  (?assoc {:name (:name server-info) :version (:version server-info)}
          :title (:title server-info)
          :description (:description server-info)
          :icons (when-let [icons (:icons server-info)] icons)
          :websiteUrl (:websiteUrl server-info)))

(defn discover
  "Handles server/discover requests (MCP 2026-07-28)."
  [server-context _req-meta _params]
  (let [{::mcp/keys [server-info handlers] :as context} @server-context]
    (?assoc {:supportedVersions (era/enabled-versions context)
             :capabilities (->capabilities server-info handlers true (subscriptions-enabled? context))}
            :instructions (:instructions server-info))))
