(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.resource-registry
  "Resolves resource providers against an immutable server definition."
  (:require [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.resources :as res]))

(deftype Registry [definition resources]
  res/Resources
  (read-resource [_ request uri]
    (when-let [spec (get resources uri)]
      ((:handler spec) request {:uri uri})))

  res/ResourceListing
  (list-resources [_ _ cursor]
    (common/paginated-handler-list definition :resources cursor))
  (supports-list-changed? [_] true)

  res/ResourceSubscriptions
  (supports-subscriptions? [_] (boolean (seq resources)))
  (filter-subscriptions [_ _ uris] uris)

  legacy/LegacyResourceSubscriptions
  (subscribe [_ _ uri]
    (when-not (contains? resources uri)
      (c/resource-not-found uri)))
  (unsubscribe [_ _ _] nil))

(defn provider
  "Keep an empty static registry available after the last removal so clients
   can refresh their lists in response to a list-change notification."
  [{:keys [handlers] :as definition}]
  (or (:resources-provider handlers)
      (when (or (contains? handlers :resources) (contains? handlers :resource-templates))
        (Registry. definition (:resources handlers)))))
