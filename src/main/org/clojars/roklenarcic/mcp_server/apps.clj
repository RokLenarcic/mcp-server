(ns org.clojars.roklenarcic.mcp-server.apps
  "Helpers for the MCP Apps extension."
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]]))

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
  (when-not (and (string? uri) (str/starts-with? uri "ui://"))
    (throw (ex-info "MCP App resource URI must start with ui://" {:uri uri})))
  (let [csp (?assoc {} :connectDomains connect-domains :resourceDomains resource-domains
                    :frameDomains frame-domains :baseUriDomains base-uri-domains)]
    (c/resource html "text/html;profile=mcp-app" uri
                :_meta (when (seq csp) {:ui {:csp csp}}))))
