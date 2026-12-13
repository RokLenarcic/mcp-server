(ns org.clojars.roklenarcic.mcp-server.handler.discover
  "Server identity and capabilities, and the server/discover handler (MCP 2026-07-28)."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn subscriptions-enabled?
  "True unless modern subscriptions/listen has been disabled via
   `mcp/max-subscription-listeners 0`."
  [context]
  (not= 0 (::mcp/max-subscription-listeners context)))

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
         resources (:resources handlers)
         templates? (boolean (seq (:resource-templates handlers)))]
     (cond-> {}
       (:logging server-info) (assoc :logging {})
       (or (:def-completion handlers)
           (not-empty (:completions handlers))) (assoc :completions {})
       (not-empty (:prompts handlers)) (assoc :prompts (if sub? {:listChanged true} {}))
       (not-empty (:tools handlers)) (assoc :tools (if sub? {:listChanged true} {}))
       (or (some? resources) templates?)
       (assoc :resources
              (if sub?
                {:subscribe (boolean (and resources (resources/supports-subscriptions? resources)))
                 :listChanged (boolean (if resources
                                         (resources/supports-list-changed? resources)
                                         true))}
                {}))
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
  [rpc-session _req-meta _params]
  (let [{::mcp/keys [server-info handlers] :as context} @rpc-session]
    (?assoc {:supportedVersions (era/enabled-versions context)
             :capabilities (->capabilities server-info handlers true (subscriptions-enabled? context))}
            :instructions (:instructions server-info))))
