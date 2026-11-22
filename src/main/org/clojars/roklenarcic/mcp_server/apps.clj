(ns org.clojars.roklenarcic.mcp-server.apps
  "Helpers for the MCP Apps extension."
  (:refer-clojure :exclude [meta])
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

(def html-mime-type
  "The MIME type to use for an MCP App HTML resource and its descriptor."
  "text/html;profile=mcp-app")

(defn- check-ui-uri! [uri]
  (when-not (and (string? uri) (str/starts-with? uri "ui://"))
    (throw (ex-info "MCP App resource URI must start with ui://" {:uri uri}))))

(defn meta
  "Creates the :_meta value for a server tool that opens an MCP App.
   Takes the ui:// URI the host reads to render the tool's result."
  [uri]
  (check-ui-uri! uri)
  {:ui {:resourceUri uri}})

(def app-only-meta
  "The :_meta value for a server tool exposed to apps but not to the model.
   This is a host-side visibility rule, not server authorization."
  {:ui {:visibility ["app"]}})

(defn client-supports-apps?
  "True if the client advertised support for MCP App HTML. Takes a modern
   Request or legacy RequestExchange from a handler. This is a capability
   hint, not proof that a particular UI will render or that a call is authorized."
  [request]
  (let [client (if (c/legacy-exchange? request)
                 (c/client-spec request)
                 (modern/client-spec request))
        mime-types (-> (:capabilities client)
                       (era/meta-get "extensions")
                       (era/meta-get "io.modelcontextprotocol/ui")
                       (era/meta-get "mimeTypes"))]
    (and (sequential? mime-types) (boolean (some #{html-mime-type} mime-types)))))

(defn html-resource
  "Creates an MCP App HTML resource payload to return from resources/read.

   Takes a ui:// URI and the HTML as text. Sets the MCP App MIME type and
   puts any supplied CSP settings under _meta.ui.csp on the payload.

   Optional keyword arguments (each a vector of strings):
   - :connect-domains - allowed origins for network requests
   - :resource-domains - allowed origins for static assets, such as scripts and fonts
   - :frame-domains - allowed origins for nested iframes
   - :base-uri-domains - allowed base URIs for the document"
  [uri html & {:keys [connect-domains resource-domains frame-domains base-uri-domains]}]
  (check-ui-uri! uri)
  (let [csp (?assoc {} :connectDomains connect-domains :resourceDomains resource-domains
                    :frameDomains frame-domains :baseUriDomains base-uri-domains)]
    (c/resource html html-mime-type uri :_meta (when (seq csp) {:ui {:csp csp}}))))
