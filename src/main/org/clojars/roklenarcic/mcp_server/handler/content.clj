(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Normalization of plain MCP wire maps and ergonomic shorthands to outbound
   MCP wire format, including base64 encoding of binary payloads and cleanup of
   unconsumed InputStreams on failure."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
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

(def ^:private stream-holding-keys
  [:content :messages :contents :resource :data :blob])

(defn close-streams!
  "Best-effort closes any `InputStream` values nested inside a handler result
   (tools, prompts, or resources). Used to avoid leaking file descriptors when
   converting a multi-item result fails partway through."
  [x]
  (try
    (cond
      (nil? x) nil
      (instance? InputStream x) (.close ^InputStream x)
      (map? x) (run! #(when (contains? x %) (close-streams! (get x %))) stream-holding-keys)
      (coll? x) (run! close-streams! x)
      :else nil)
    (catch Throwable e
      (log/debug e "Failed to clean up unconsumed content streams"))))

(defn- handle-convert-error [response t]
  (close-streams! response)
  (if (and (instance? clojure.lang.ExceptionInfo t)
           (= mcp/max-content-stream-bytes (::bounded/limit-exceeded (ex-data t))))
    (c/internal-error "Binary content stream exceeds the configured size limit")
    (throw t)))

(defn- convert-response
  ([response convert]
   (try (convert response)
        (catch Throwable t (handle-convert-error response t))))
  ([response convert a]
   (try (convert response a)
        (catch Throwable t (handle-convert-error response t))))
  ([response convert a b]
   (try (convert response a b)
        (catch Throwable t (handle-convert-error response t)))))

(defn- convert-response-apply [response convert a b args]
  (try (apply convert response a b args)
       (catch Throwable t (handle-convert-error response t))))

(defn convert-result
  "Converts a handler result (possibly a future), closing any unconsumed binary
   streams on failure and turning an over-limit binary stream into a JSON-RPC
   error without swallowing other conversion errors."
  ([result convert]
   (papply result convert-response convert))
  ([result convert a]
   (papply result convert-response convert a))
  ([result convert a b]
   (papply result convert-response convert a b))
  ([result convert a b & args]
   (papply result convert-response-apply convert a b args)))

(defn- require-resource-uri! [base-uri item-uri]
  (let [uri (or item-uri base-uri)]
    (when-not (and (string? uri) (seq uri))
      (log/error "Embedded or read resource is missing required :uri")
      (throw (ex-info "Resource contents must have a non-empty string :uri" {:uri uri})))
    uri))

(defn normalize-resource
  "Normalizes a resource contents value (plain wire map, String, byte array, or
   InputStream) to outbound MCP ResourceContents wire format.

   Parameters:
   - base-uri: fallback URI when the resource map or primitive does not carry one
   - o: resource contents map, String, byte array, or InputStream
   - stream-limit: optional byte limit for InputStream payloads

   Returns a map in MCP wire format. Throws ex-info if neither o nor base-uri
   supplies a non-empty string URI, or if o is not a valid resource payload."
  ([base-uri o] (normalize-resource base-uri o nil))
  ([base-uri o stream-limit]
   (cond
     (string? o)
     {:uri (require-resource-uri! base-uri nil)
      :mimeType "text/plain"
      :text o}

     (or (bytes? o) (instance? InputStream o))
     {:uri (require-resource-uri! base-uri nil)
      :mimeType "application/octet-stream"
      :blob (base64-encode o stream-limit)}

     (and (map? o) (not (contains? o :type)))
     (let [has-text? (contains? o :text)
           has-blob? (contains? o :blob)]
       (cond
         (and has-text? has-blob?)
         (throw (ex-info "Resource contents map cannot contain both :text and :blob" {:keys (keys o)}))

         has-text?
         (let [body (:text o)]
           (when-not (string? body)
             (throw (ex-info "Resource :text must be a string" {:type (type body)})))
           (cond-> (assoc o :uri (require-resource-uri! base-uri (:uri o)))
             (nil? (:mimeType o)) (dissoc :mimeType)
             (nil? (:_meta o)) (dissoc :_meta)))

         has-blob?
         (let [uri (require-resource-uri! base-uri (:uri o))
               encoded (base64-encode (:blob o) stream-limit)]
           (cond-> (assoc o :uri uri :blob encoded)
             (nil? (:mimeType o)) (dissoc :mimeType)
             (nil? (:_meta o)) (dissoc :_meta)))

         :else
         (throw (ex-info "Resource contents map must contain :text or :blob" {:keys (keys o)}))))

     :else
     (throw (ex-info "Resource content must be a resource contents map, string, byte array, or InputStream"
                     {:type (type o)})))))

(defn- normalize-block-meta [block]
  (let [block (if (contains? block :annotations)
                (if-some [a (:annotations block)]
                  (assoc block :annotations (annotations->wire a))
                  (dissoc block :annotations))
                block)]
    (if (and (contains? block :_meta) (nil? (:_meta block)))
      (dissoc block :_meta)
      block)))

(defn- normalize-content-block [o stream-limit]
  (let [block (normalize-block-meta o)]
    (case (:type block)
      ("image" "audio")
      (cond-> (update block :data base64-encode stream-limit)
        (nil? (:mimeType block)) (dissoc :mimeType))

      "resource"
      (update block :resource #(normalize-resource nil % stream-limit))

      "text"
      (cond-> block
        (nil? (:text block)) (dissoc :text))

      "resource_link"
      block)))

(defn normalize-content
  "Normalizes a content value to outbound MCP wire format.

   Accepts a plain MCP content block map, a ResourceContents map (wrapped as an
   embedded resource), a String, or another non-map scalar (coerced to text via
   str). Unrecognized maps and raw binary values throw ex-info."
  ([o] (normalize-content o nil))
  ([o stream-limit]
   (cond
     (mc/content-block? o)
     (normalize-content-block o stream-limit)

     (mc/resource-contents-map? o)
     {:type "resource" :resource (normalize-resource nil o stream-limit)}

     (string? o)
     {:type "text" :text o}

     (mc/map-like? o)
     (throw (ex-info "Content map must be an MCP content block or resource contents map"
                     {:value o}))

     (or (bytes? o) (instance? InputStream o))
     (throw (ex-info "Binary content must be wrapped in image-content, audio-content, or resource with a :uri"
                     {:type (type o)}))

     :else
     {:type "text" :text (str o)})))

(defn ->content-vector
  "Normalizes content value(s) to a vector of outbound MCP content block maps."
  ([o] (->content-vector o nil))
  ([o stream-limit]
   (log/trace "Converting to content vector - input type:" (type o))
   (cond
     (nil? o) []
     (sequential? o) (mapv #(normalize-content % stream-limit) o)
     :else [(normalize-content o stream-limit)])))

(defn normalize-message
  "Normalizes a message value (plain Message map, content block map, resource
   contents map, or string) to outbound MCP message wire format."
  ([o] (normalize-message o nil))
  ([o stream-limit]
   (if (mc/message-map? o)
     (assoc o
            :role (or (first (to-role-list (:role o))) "user")
            :content (normalize-content (:content o) stream-limit))
     {:role "user"
      :content (normalize-content o stream-limit)})))

(defn sampling-params
  "Normalizes a wire-shaped sampling/createMessage params map, converting
   `:messages` items via `normalize-message` and preserving all other wire keys."
  [{:keys [messages modelPreferences] :as req}]
  (cond-> (assoc req :messages (mapv normalize-message (if (sequential? messages) messages [messages])))
    (and (contains? req :modelPreferences) (empty? modelPreferences)) (dissoc :modelPreferences)
    (and (contains? req :systemPrompt) (nil? (:systemPrompt req))) (dissoc :systemPrompt)
    (and (contains? req :maxTokens) (nil? (:maxTokens req))) (dissoc :maxTokens)))
