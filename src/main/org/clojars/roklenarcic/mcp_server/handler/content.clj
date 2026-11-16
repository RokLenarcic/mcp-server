(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Conversion of content, resource and message protocol objects to plain
   MCP wire-shaped maps."
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.util :refer [?assoc]])
  (:import (java.io ByteArrayOutputStream InputStream)
           (java.util Base64)))

(defn to-role-list
  "Converts role keywords to string vectors for MCP protocol.
   
   Parameters:
   - roles: single role keyword or vector of role keywords (:user, :assistant)
   
   Returns a vector of role strings, or nil if roles is nil."
  [roles]
  (when roles
    (mapv #(case %
             :user "user"
             :assistant "assistant"
             (str %))
          (if (sequential? roles) roles [roles]))))

(defn base64-encode
  "Encodes binary content to base64 string.
   
   Parameters:
   - c: content to encode (string, byte array, or InputStream)
   
   Returns base64 encoded string."
  [c]
  (cond
    (string? c) c
    (bytes? c) (.encodeToString (Base64/getEncoder) c)
    :else (let [out (ByteArrayOutputStream.)]
            (io/copy c out)
            (base64-encode (.toByteArray out)))))

(defn proto->resource
  "Converts a protocol resource object to MCP wire format.
   
   Parameters:
   - base-uri: base URI to use if resource doesn't specify one
   - o: resource object implementing ResourceResponse protocol
   
   Returns a map in MCP resource format."
  [base-uri o]
  (let [body (p/-res-body o)
        mime-type (p/-res-mime o)
        uri (p/-res-uri o)]
    (if (string? body)
      (?assoc {}
              :uri (or uri base-uri)
              :mimeType mime-type
              :text body)
      (if (or (bytes? body) (instance? InputStream body))
        (?assoc {}
                :uri (or uri base-uri)
                :mimeType mime-type
                :blob (base64-encode body))
        (do
          (log/error "Cannot convert resource body of type:" (class body))
          (throw (ex-info (format "Cannot convert %s to a resource" (class body)) {})))))))

(defn proto->content
  "Converts a protocol content object to MCP wire format.
   
   Parameters:
   - o: content object (Content, ResourceResponse, or string)
   
   Returns a map in MCP content format."
  [o]
  (let [o (cond
            (satisfies? p/Content o) o
            (string? o) (c/text-content o)
            (satisfies? p/ResourceResponse o) (c/embedded-content o)
            :else (c/text-content (str o)))
        priority (p/-con-priority o)
        audience (p/-con-audience o)
        annotations (?assoc nil
                            :priority priority
                            :audience (to-role-list audience))]
    ;;			@JsonSubTypes.Type(value = EmbeddedResource.class, name = "resource"),
    ;;			@JsonSubTypes.Type(value = ResourceLink.class, name = "resource_link") })
    (cond
      (satisfies? p/ImageContent o) (?assoc {:type "image"}
                                            :annotations annotations
                                            :data (base64-encode (p/-con-data o))
                                            :mimeType (p/-con-mime-type o))
      (satisfies? p/AudioContent o) (?assoc {:type "audio"}
                                            :annotations annotations
                                            :data (base64-encode (p/-aud-data o))
                                            :mimeType (p/-aud-mime-type o))

      (satisfies? p/TextContent o) (?assoc {:type "text"}
                                           :annotations annotations
                                           :text (p/-con-text o))

      (satisfies? p/ResourceLinkContent o) (?assoc {:type "resource_link"
                                                    :uri (p/-link-uri o)
                                                    :name (p/-link-name o)}
                                                   :annotations annotations
                                                   :title (p/-link-title o)
                                                   :description (p/-link-description o)
                                                   :mimeType (p/-link-mime-type o))

      (satisfies? p/ResourceResponse o) (?assoc {:type "resource"}
                                                :annotations annotations
                                                :resource (proto->resource nil o)))))

(defn ->content-vector
  "Converts content objects to a vector of MCP content format.
   
   Parameters:
   - o: content object(s) - can be single object, vector, or ToolErrorResponse
   
   Returns a vector of content maps in MCP format."
  [o]
  (log/trace "Converting to content vector - input type:" (type o))
  (cond
    (satisfies? p/ToolErrorResponse o) (->content-vector (p/-err-contents o))
    (sequential? o) (mapv proto->content o)
    :else (->content-vector [o])))

(defn proto->message
  "Converts a protocol message object to MCP wire format.
   
   Parameters:
   - o: message object (Message or Content)
   
   Returns a map in MCP message format."
  [o]
  (let [role (when (satisfies? p/Message o) (p/-msg-role o))
        content (if (satisfies? p/Message o) (p/-msg-content o) o)]
    (?assoc {:content (proto->content content)}
            :role (first (to-role-list role)))))

(defn sampling-params
  "Converts a sampling request to wire-shaped sampling/createMessage params."
  [{:keys [messages model-preferences system-prompt max-tokens]}]
  (let [{:keys [hints intelligence-priority speed-priority]} model-preferences]
    (?assoc {:messages (mapv proto->message (if (sequential? messages) messages [messages]))}
            :modelPreferences (?assoc nil
                                      :hints hints
                                      :intelligencePriority intelligence-priority
                                      :speedPriority speed-priority)
            :systemPrompt system-prompt
            :maxTokens max-tokens)))
