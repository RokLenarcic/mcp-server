(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Normalization of plain MCP wire maps and ergonomic shorthands to outbound
   MCP wire format, including base64 encoding of binary payloads and cleanup of
   unconsumed InputStreams on failure."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.util :refer [papply]])
  (:import (java.io InputStream)
           (java.util Base64)))

(defn base64-encode
  "Encodes bytes or an InputStream as base64. Strings pass through unchanged.
   The raw byte limit applies only to streams, which are always closed."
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
    (catch Exception e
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
   (papply result convert-response #(apply convert % a b args))))

(defn- require-resource-uri! [base-uri item-uri]
  (let [uri (if (nil? item-uri) base-uri item-uri)]
    (when-not (and (string? uri) (seq uri))
      (log/error "Embedded or read resource is missing required :uri")
      (throw (ex-info "Resource contents must have a non-empty string :uri" {:uri uri})))
    uri))

(defn- encode-resource [res stream-limit]
  (cond-> res
    (contains? res :blob) (update :blob base64-encode stream-limit)))

(defn normalize-resource
  "Encodes resource contents for the wire. Uses base-uri when the item omits
   its URI; the resulting URI must be a non-empty string."
  ([base-uri o] (normalize-resource base-uri o nil))
  ([base-uri o stream-limit]
   (let [item (mc/coerce-resource-item o)]
     (encode-resource (assoc item :uri (require-resource-uri! base-uri (:uri item))) stream-limit))))

(defn normalize-content
  "Normalizes a content value to outbound MCP wire format.

   Accepts a plain MCP content block map, a ResourceContents map (wrapped as an
   embedded resource), a String, or another non-map scalar (coerced to text via
   str). Unrecognized maps and raw binary values throw ex-info."
  ([o] (normalize-content o nil))
  ([o stream-limit]
   (let [block (mc/coerce-content-item o)]
     (case (:type block)
       ("image" "audio") (update block :data base64-encode stream-limit)
       "resource" (update block :resource encode-resource stream-limit)
       block))))

(defn ->content-vector
  "Normalizes content value(s) to a vector of outbound MCP content block maps."
  ([o] (->content-vector o nil))
  ([o stream-limit]
   (log/trace "Converting to content vector - input type:" (type o))
   (mc/coerce-content-vec o #(normalize-content % stream-limit))))

(defn normalize-message
  "Normalizes a message value (plain Message map, content block map, resource
   contents map, or string) to outbound MCP message wire format."
  ([o] (normalize-message o nil))
  ([o stream-limit]
   (if (mc/message-map? o)
     (assoc o
            :role (mc/normalize-role (:role o))
            :content (normalize-content (:content o) stream-limit))
     {:role "user"
      :content (normalize-content o stream-limit)})))

(defn sampling-params
  "Normalizes a wire-shaped sampling/createMessage params map, converting
   `:messages` items via `normalize-message` and preserving all other wire keys."
  [{:keys [messages modelPreferences] :as req}]
  (try
    (cond-> (assoc req :messages (mapv normalize-message (if (sequential? messages) messages [messages])))
      (empty? modelPreferences) (dissoc :modelPreferences)
      (nil? (:systemPrompt req)) (dissoc :systemPrompt)
      (nil? (:maxTokens req)) (dissoc :maxTokens))
    (catch Throwable t
      (close-streams! messages)
      (throw t))))
