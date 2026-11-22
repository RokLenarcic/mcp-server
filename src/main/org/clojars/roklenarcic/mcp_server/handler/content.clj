(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Conversion of content, resource and message protocol objects to plain
   MCP wire-shaped maps."
  (:require [clojure.java.io :as io]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.util :refer [annotations->wire to-role-list ?assoc]])
  (:import (java.io ByteArrayOutputStream InputStream)
           (java.util Base64)))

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
   - o: resource object implementing ResourceContents protocol
   
   Returns a map in MCP resource format."
  [base-uri o]
  (let [body (p/-res-body o)
        resource (?assoc {}
                         :uri (or (p/-res-uri o) base-uri)
                         :mimeType (p/-res-mime o)
                         :_meta (p/-res-meta o))]
    (cond
      (string? body) (assoc resource :text body)
      (or (bytes? body) (instance? InputStream body)) (assoc resource :blob (base64-encode body))
      :else (do
              (log/error "Cannot convert resource body of type:" (class body))
              (throw (ex-info (format "Cannot convert %s to a resource" (class body)) {}))))))

(defn- content-fields [o]
  (cond
    (satisfies? p/ImageContent o)
    (?assoc {:type "image" :data (base64-encode (p/-con-data o))} :mimeType (p/-con-mime-type o))

    (satisfies? p/AudioContent o)
    (?assoc {:type "audio" :data (base64-encode (p/-aud-data o))} :mimeType (p/-aud-mime-type o))

    (satisfies? p/TextContent o)
    (?assoc {:type "text"} :text (p/-con-text o))

    (satisfies? p/ResourceLinkContent o)
    (assoc (p/-link-resource o) :type "resource_link")

    (satisfies? p/EmbeddedResourceContent o)
    {:type "resource" :resource (proto->resource nil (p/-embedded-resource o))}))

(defn proto->content
  "Converts a protocol content object to MCP wire format.
   
   Parameters:
   - o: content object (Content, ResourceContents, or string)
   
   Returns a map in MCP content format."
  [o]
  (let [o (cond
            (satisfies? p/Content o) o
            (string? o) (c/text-content o)
            (satisfies? p/ResourceContents o) (c/embedded-content o)
            :else (c/text-content (str o)))]
    (when-let [block (content-fields o)]
      (?assoc block :annotations (annotations->wire (p/-con-annotations o)) :_meta (p/-con-meta o)))))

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
