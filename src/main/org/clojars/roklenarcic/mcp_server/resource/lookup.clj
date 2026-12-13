(ns org.clojars.roklenarcic.mcp-server.resource.lookup
  "Implementation of Resources protocol with different use-cases.
   
   This implementation stores resources in a map within the session, making it
   suitable for scenarios where resources can be dynamically added and removed
   at runtime. It supports both subscription-based and polling-based resource
   access patterns."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.notify :as notify]
            [org.clojars.roklenarcic.mcp-server.handler.pagination :as pagination]
            [org.clojars.roklenarcic.mcp-server.modern :as m]
            [org.clojars.roklenarcic.mcp-server.resources :as res]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (org.clojars.roklenarcic.mcp_server.core JSONRPCError)))

(defn- session-of
  "Session map of a legacy exchange or a modern request."
  [exchange]
  (if (c/legacy-exchange? exchange)
    @(c/get-session exchange)
    @(m/context exchange)))

(defrecord LookupMapResources [support-subscriptions?]
  res/Resources
  (supports-list-changed? [this] true)
  (supports-subscriptions? [this] support-subscriptions?)
  (list-resources [this exchange cursor]
    (let [session-val (session-of exchange)
          page-size   (mcp/page-size session-val)
          resources   (sort-by :uri
                               (mapv #(dissoc % :handler)
                                     (vals (::mcp/resource-list session-val))))
          result      (pagination/paginate resources :uri cursor page-size)]
      (if (instance? JSONRPCError result)
        result
        (?assoc {:resources (:items result)} :nextCursor (:nextCursor result)))))
  (get-resource [this exchange uri]
    (get-in (session-of exchange) [::mcp/resource-list uri]))
  (subscribe [this exchange uri]
    (swap! (c/get-session exchange) update ::mcp/resource-subscriptions (fnil conj #{}) uri)
    this)
  (unsubscribe [this exchange uri]
    (swap! (c/get-session exchange) update ::mcp/resource-subscriptions disj uri)
    this)
  (subscribed? [this exchange uri]
    (contains? (::mcp/resource-subscriptions (session-of exchange)) uri)))

(defn lookup-map
  "Creates a lookup map resources implementation.
   
   This implementation stores resources in the session's ::mcp/resource-list map
   and optionally supports subscriptions for change notifications.
   
   Parameters:
   - support-subscriptions?: boolean indicating whether to enable subscription support
   
   Returns a LookupMapResources instance.

   Usage:
   (lookup-map true)   ; Enable subscriptions
   (lookup-map false)  ; Disable subscriptions"
  [support-subscriptions?]
  (->LookupMapResources support-subscriptions?))

(defn- notify-list-change! [session state]
  (when (get state mcp/auto-notify-list-changes? true)
    (notify/resources-list-changed session)
    (log/debug "Resource list change notification sent")))

(defn add-resource
  "Adds a resource to the session's resource list.

   This function assumes you're using the lookup-map resources implementation.
   Clients are notified of the change unless mcp/auto-notify-list-changes? is disabled.
   
   Parameters:
   - session: the session atom
   - resource: resource description map (should include :uri, :name, :description, etc.)
   - handler: resource handler function (fn [exchange uri] ...)
   
   Returns the updated session atom.
   
   The handler function will be called when clients request the resource content.
   It can return a resource contents map (or String/byte[]/InputStream), a
   collection of them, or a resource-result map ({:contents [...] :_meta ...}).
   
   Example:
   (add-resource session
     {:uri \"file://example.txt\"
      :name \"Example File\"
      :description \"A sample text file\"
      :mimeType \"text/plain\"}
     (fn [exchange uri]
       \"Hello, World!\"))"
  [session resource handler]
  (let [uri (:uri resource)]
    (log/info "Adding resource to session:" uri)
    (log/trace "Resource details:" (dissoc resource :handler))

    (when-not uri
      (throw (ex-info "Resource must have a :uri" {:resource resource})))

    (let [res (assoc resource :handler handler)
          state (swap! session update ::mcp/resource-list assoc uri res)]
      (log/trace "Resource added to session map")
      (notify-list-change! session state)
      session)))

(defn remove-resource
  "Removes a resource from the session's resource list.

   This function assumes you're using the lookup-map resources implementation.
   Clients are notified only if the resource was present and
   mcp/auto-notify-list-changes? is enabled (the default).
   
   Parameters:
   - session: the session atom
   - uri: URI of the resource to remove
   
   Returns the updated session atom.
   
   Example:
   (remove-resource session \"file://example.txt\")"
  [session uri]
  (log/info "Removing resource from session:" uri)

  (let [[before after] (swap-vals! session
                                   (fn [state]
                                     (if (contains? (::mcp/resource-list state) uri)
                                       (update state ::mcp/resource-list dissoc uri)
                                       state)))]
    (if (identical? before after)
      (log/warn "Attempted to remove non-existent resource:" uri)
      (do (log/trace "Resource removed from session map")
          (notify-list-change! session after)))
    session))
