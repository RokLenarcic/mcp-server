(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Conversion of content, resource and message protocol objects to plain
   MCP wire-shaped maps."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.protocol :as p]
            [org.clojars.roklenarcic.mcp-server.util :refer [annotations->wire to-role-list ?assoc papply]])
  (:import (java.io InputStream)
           (java.util Base64)))

(defn base64-encode
  "Encodes binary content to base64 string.
   
   Parameters:
   - c: content to encode: a string (returned unchanged, assumed to be base64
     already), a byte array, or an InputStream (read fully, then closed).
     Other types throw ex-info.
   
   The optional limit is in raw bytes and applies only to InputStream values.
   Returns base64 encoded string."
  ([c] (base64-encode c nil))
  ([c stream-limit]
   (cond
     (string? c) c
     (bytes? c) (.encodeToString (Base64/getEncoder) c)
     (instance? InputStream c) (with-open [^InputStream in c]
                                 (base64-encode (bounded/read-bytes in mcp/max-content-stream-bytes stream-limit)))
     :else (throw (ex-info "base64-encode accepts a string, byte array or InputStream"
                           {:class (some-> c class .getName)})))))

(defn close-streams!
  "Best-effort closes any `InputStream` values nested inside a handler result
   (tools, prompts, or resources). Used to avoid leaking file descriptors when
   converting a multi-item result fails partway through."
  [x]
  (try
    (cond
      (nil? x) nil
      (instance? InputStream x) (.close ^InputStream x)
      (satisfies? p/ToolErrorResponse x) (close-streams! (p/-err-contents x))
      (satisfies? p/ToolResult x) (close-streams! (p/-result-content x))
      (satisfies? p/PromptResponse x) (close-streams! (p/-prompt-msgs x))
      (satisfies? p/ResourceReadResult x) (close-streams! (p/-read-contents x))
      (satisfies? p/Message x) (close-streams! (p/-msg-content x))
      (satisfies? p/ImageContent x) (close-streams! (p/-con-data x))
      (satisfies? p/AudioContent x) (close-streams! (p/-aud-data x))
      (satisfies? p/EmbeddedResourceContent x) (close-streams! (p/-embedded-resource x))
      (satisfies? p/ResourceContents x)
      (let [body (p/-res-body x)]
        (when-not (identical? body x)
          (close-streams! body)))
      (and (coll? x) (not (map? x))) (run! close-streams! x)
      :else nil)
    (catch Throwable e
      (log/debug e "Failed to clean up unconsumed content streams"))))

(defn convert-result
  "Converts a handler result (possibly a future), closing any unconsumed binary
   streams on failure and turning an over-limit binary stream into a JSON-RPC
   error without swallowing other conversion errors."
  [result convert & args]
  (papply result (fn [response]
                   (try (apply convert response args)
                        (catch Throwable t
                          (close-streams! response)
                          (if (and (instance? clojure.lang.ExceptionInfo t)
                                   (= mcp/max-content-stream-bytes (::bounded/limit-exceeded (ex-data t))))
                            (c/internal-error nil "Binary content stream exceeds the configured size limit")
                            (throw t)))))))

(defn proto->resource
  "Converts a protocol resource object to MCP wire format.
   
   Parameters:
   - base-uri: base URI to use if resource doesn't specify one
   - o: resource object implementing ResourceContents protocol
   
   Returns a map in MCP resource format. Throws ex-info if neither the resource
   nor base-uri provides a non-empty string URI."
  ([base-uri o] (proto->resource base-uri o nil))
  ([base-uri o stream-limit]
   (when-not (satisfies? p/ResourceContents o)
     (throw (ex-info "Resource content must implement ResourceContents" {:type (type o)})))
   (let [body (p/-res-body o)
         uri (or (p/-res-uri o) base-uri)]
     (when-not (and (string? uri) (seq uri))
       (log/error "Embedded or read resource is missing required :uri")
       (throw (ex-info "Resource contents must have a non-empty string :uri" {:uri uri})))
     (let [resource (?assoc {:uri uri}
                            :mimeType (p/-res-mime o)
                            :_meta (p/-res-meta o))]
       (cond
         (string? body) (assoc resource :text body)
         (or (bytes? body) (instance? InputStream body)) (assoc resource :blob (base64-encode body stream-limit))
         :else (do
                 (log/error "Cannot convert resource body of type:" (class body))
                 (throw (ex-info (format "Cannot convert %s to a resource" (class body)) {}))))))))

(defn- content-fields [o stream-limit]
  (cond
    (satisfies? p/ImageContent o)
    (?assoc {:type "image" :data (base64-encode (p/-con-data o) stream-limit)} :mimeType (p/-con-mime-type o))

    (satisfies? p/AudioContent o)
    (?assoc {:type "audio" :data (base64-encode (p/-aud-data o) stream-limit)} :mimeType (p/-aud-mime-type o))

    (satisfies? p/TextContent o)
    (?assoc {:type "text"} :text (p/-con-text o))

    (satisfies? p/ResourceLinkContent o)
    (assoc (p/-link-resource o) :type "resource_link")

    (satisfies? p/EmbeddedResourceContent o)
    {:type "resource" :resource (proto->resource nil (p/-embedded-resource o) stream-limit)}))

(defn proto->content
  "Converts a protocol content object to MCP wire format.
   
   Parameters:
   - o: content object (Content, ResourceContents, or string)
   
   Returns a map in MCP content format."
  ([o] (proto->content o nil))
  ([o stream-limit]
   (let [o (cond
             (satisfies? p/Content o) o
             (string? o) (c/text-content o)
             (satisfies? p/ResourceContents o) (c/embedded-content o)
             :else (c/text-content (str o)))]
     (when-let [block (content-fields o stream-limit)]
       (?assoc block :annotations (annotations->wire (p/-con-annotations o)) :_meta (p/-con-meta o))))))

(defn ->content-vector
  "Converts content objects to a vector of MCP content format.
   
   Parameters:
   - o: content object(s) - can be single object, vector, or ToolErrorResponse
   
   Returns a vector of content maps in MCP format."
  ([o] (->content-vector o nil))
  ([o stream-limit]
   (log/trace "Converting to content vector - input type:" (type o))
   (cond
     (satisfies? p/ToolErrorResponse o) (->content-vector (p/-err-contents o) stream-limit)
     (sequential? o) (mapv #(proto->content % stream-limit) o)
     :else (->content-vector [o] stream-limit))))

(defn proto->message
  "Converts a protocol message object to MCP wire format.
   
   Parameters:
   - o: message object (Message, Content, or ResourceContents)
   
   Returns a map in MCP message format with required :role (defaulting to
   \"user\" when not specified) and :content."
  ([o] (proto->message o nil))
  ([o stream-limit]
   (let [role (when (satisfies? p/Message o) (p/-msg-role o))
         content (if (satisfies? p/Message o) (p/-msg-content o) o)]
     {:role (or (first (to-role-list role)) "user")
      :content (proto->content content stream-limit)})))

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
