(ns org.clojars.roklenarcic.mcp-server.apps
  "Helpers for the MCP Apps extension."
  (:refer-clojure :exclude [meta])
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate]))

(def html-mime-type
  "The MIME type to use for an MCP App HTML resource and its descriptor."
  "text/html;profile=mcp-app")

(defn- check-ui-uri! [uri]
  (when-not (and (string? uri) (str/starts-with? uri "ui://")
                 (not (str/blank? (subs uri (count "ui://")))))
    (throw (ex-info "MCP App resource URI must start with ui:// followed by a non-blank identifier" {:uri uri}))))

(defn meta
  "Creates the :_meta value for a server tool that opens an MCP App.
   Takes the ui:// URI the host reads to render the tool's result."
  [uri]
  (check-ui-uri! uri)
  {:ui {:resourceUri uri}})

(def app-only-meta
  "The :_meta value for a server tool exposed to apps but not to the model.
   To link a UI as well, use `(merge-with merge (meta uri) app-only-meta)`.
   This is a host-side visibility rule, not server authorization."
  {:ui {:visibility ["app"]}})

(defn client-supports-apps?
  "True if the client advertised support for MCP App HTML. Takes a
   `core/Request` from a handler (either protocol era). This is a capability
   hint, not proof that a particular UI will render or that a call is authorized."
  [request]
  (let [client (c/client-spec request)
        mime-types (-> (:capabilities client)
                       (era/meta-get "extensions")
                       (era/meta-get "io.modelcontextprotocol/ui")
                       (era/meta-get "mimeTypes"))]
    (and (sequential? mime-types) (boolean (some #{html-mime-type} mime-types)))))

(defn- non-blank-string? [s]
  (and (string? s) (not (str/blank? s))))

(defn- check-domains! [option domains]
  (when (some? domains)
    (when-not (and (sequential? domains) (every? non-blank-string? domains))
      (throw (ex-info (str "MCP App " option " must be a sequential collection of non-blank strings or nil")
                      {:option option :value domains})))
    (vec domains)))

(defn- check-permissions! [permissions]
  (when (some? permissions)
    (when-not (and (map? permissions) (every? map? (vals permissions)))
      (throw (ex-info "MCP App :permissions must be a map of permission names to maps or nil"
                      {:permissions permissions})))
    permissions))

(defn- check-domain! [domain]
  (when (some? domain)
    (when-not (non-blank-string? domain)
      (throw (ex-info "MCP App :domain must be a non-blank string or nil"
                      {:domain domain})))
    domain))

(defn- check-prefers-border! [prefers-border]
  (when (some? prefers-border)
    (when-not (boolean? prefers-border)
      (throw (ex-info "MCP App :prefers-border must be a boolean or nil"
                      {:prefers-border prefers-border})))
    prefers-border))

(defn html-resource
  "Creates an MCP App HTML resource payload to return from resources/read.

   Takes a ui:// URI and the HTML as text. Sets the MCP App MIME type and
   puts any supplied UI resource metadata under _meta.ui on the payload.

   Optional keyword arguments:
   - :connect-domains - sequential collection of allowed origins for network requests
   - :resource-domains - sequential collection of allowed origins for static assets
   - :frame-domains - sequential collection of allowed origins for nested iframes
   - :base-uri-domains - sequential collection of allowed base URIs for the document
   - :permissions - map of sandbox permission requests (e.g. {:microphone {} :camera {}})
   - :domain - dedicated sandbox origin string requested by the view
   - :prefers-border - boolean requesting whether the host renders a border and background"
  [uri html & {:keys [connect-domains resource-domains frame-domains base-uri-domains
                      permissions domain prefers-border] :as opts}]
  (validate/check-unknown-keys! opts #{:connect-domains :resource-domains :frame-domains :base-uri-domains
                                       :permissions :domain :prefers-border}
                                "apps/html-resource")
  (check-ui-uri! uri)
  (when-not (string? html)
    (throw (ex-info "MCP App HTML must be a string" {:type (type html)})))
  (let [csp (?assoc {}
                    :connectDomains (check-domains! :connect-domains connect-domains)
                    :resourceDomains (check-domains! :resource-domains resource-domains)
                    :frameDomains (check-domains! :frame-domains frame-domains)
                    :baseUriDomains (check-domains! :base-uri-domains base-uri-domains))
        ui (?assoc {}
                   :csp (when (seq csp) csp)
                   :permissions (check-permissions! permissions)
                   :domain (check-domain! domain)
                   :prefersBorder (check-prefers-border! prefers-border))]
    (c/resource html html-mime-type uri :_meta (when (seq ui) {:ui ui}))))
