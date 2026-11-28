(ns org.clojars.roklenarcic.mcp-server.handler.discover
  "Server identity and capabilities, and the server/discover handler (MCP 2026-07-28)."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(defn ->capabilities
  "Builds the server capabilities map from server-info and handlers.

   modern? selects 2026-07-28 semantics: list changes and resource updates are
   delivered via subscriptions/listen, extensions are advertised, and logging
   (deprecated in 2026-07-28, SEP-2577) means honoring the per-request
   _meta logLevel."
  ([server-info handlers] (->capabilities server-info handlers false))
  ([server-info handlers modern?]
   (cond-> {}
     (:logging server-info) (assoc :logging {})
     (or (:def-completion handlers)
         (not-empty (:completions handlers))) (assoc :completions {})
     (not-empty (:prompts handlers)) (assoc :prompts {:listChanged true})
     (not-empty (:tools handlers)) (assoc :tools {:listChanged true})
     (some? (:resources handlers)) (assoc :resources
                                          {:subscribe (boolean (resources/supports-subscriptions? (:resources handlers))),
                                           :listChanged (boolean (resources/supports-list-changed? (:resources handlers)))})
     (and modern? (:extensions server-info)) (assoc :extensions (:extensions server-info)))))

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
             :capabilities (->capabilities server-info handlers true)}
            :instructions (:instructions server-info))))
