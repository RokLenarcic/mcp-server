(ns org.clojars.roklenarcic.mcp-server.handler.notify
  "Resource change notifications for both protocol eras."
  (:require [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.handler.subscriptions :as subscriptions]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.resources :as l.resources]))

(defn resource-updated
  "Notifies modern listeners subscribed to uri, and the legacy session's
   client if it is subscribed."
  [session uri]
  (subscriptions/notify-resource-updated (::mcp/subscriptions @session) uri)
  (l.resources/notify-changed session uri))

(defn resources-list-changed
  "Notifies modern listeners and the legacy session's client that the list of
   resources has changed."
  [session]
  (subscriptions/notify-list-changed (::mcp/subscriptions @session) :resources)
  (l.resources/notify-changed-list session))
