(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Normalization of plain MCP wire maps and ergonomic shorthands to outbound
   MCP wire format, including base64 encoding of binary payloads and cleanup of
   unconsumed InputStreams on failure."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key ordered-array? papply]]
            [org.clojars.roklenarcic.mcp-spec-validation :as validate])
  (:import (clojure.lang IPending Repeat)
           (java.io InputStream)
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
  "Best-effort closes streams in a discarded result or sampling request.
   Only visits the realized prefix of a lazy sequence."
  [x]
  (try
    (cond
      (nil? x) nil
      (instance? InputStream x) (.close ^InputStream x)
      (map? x) (run! #(when (contains? x %) (close-streams! (get x %))) stream-holding-keys)
      (seq? x)
      (loop [xs x]
        ;; Check before seq, and use rest rather than next to avoid forcing the tail.
        (when-not (and (instance? IPending xs) (not (realized? xs)))
          (when-let [s (seq xs)]
            (close-streams! (first s))
            ;; A repeat contains just one distinct value and may be infinite.
            (when-not (instance? Repeat s)
              (recur (rest s))))))
      (or (coll? x) (ordered-array? x)) (run! close-streams! x)
      :else nil)
    (catch Exception e
      (log/debug e "Failed to clean up unconsumed content streams"))))

(defn- handle-convert-error [response t]
  (close-streams! response)
  (if (and (instance? clojure.lang.ExceptionInfo t)
           (= mcp/max-content-stream-bytes (::bounded/limit-exceeded (ex-data t))))
    (c/internal-error "Binary content stream exceeds the configured size limit")
    (throw t)))

(defn- convert-response [response lifecycle convert]
  (if (cancel/stop-processing? lifecycle)
    (close-streams! response)
    (try (convert response)
         (catch Throwable t (handle-convert-error response t)))))

(defn convert-result
  "Converts a handler result (possibly a future). If processing has stopped
   when it arrives, close streams without reading them. Conversion failures
   close unconsumed streams and overflow becomes a JSON-RPC error."
  ([result lifecycle convert]
   (papply result convert-response lifecycle convert))
  ([result lifecycle convert a]
   (convert-result result lifecycle #(convert % a)))
  ([result lifecycle convert a b]
   (convert-result result lifecycle #(convert % a b)))
  ([result lifecycle convert a b & args]
   (convert-result result lifecycle #(apply convert % a b args))))

(defn- encode-resource [res stream-limit]
  (cond-> res
    (contains? res :blob) (update :blob base64-encode stream-limit)))

(defn normalize-resource
  "Encodes resource contents for the wire. Uses base-uri when the item omits
   its URI; the resulting URI must be a non-blank string."
  ([base-uri o] (normalize-resource base-uri o nil))
  ([base-uri o stream-limit]
   (let [item (mc/coerce-resource-item o)
         item (if (contains? item :uri) item (assoc item :uri base-uri))]
     (validate/identifier! "Resource contents" item :uri)
     (encode-resource item stream-limit))))

(defn- encode-block [block stream-limit]
  (case (:type block)
    ("image" "audio") (update block :data base64-encode stream-limit)
    "resource" (update block :resource encode-resource stream-limit)
    block))

(defn normalize-content
  "Normalizes a content value to outbound MCP wire format.

   Accepts a plain MCP content block map, a ResourceContents map (wrapped as an
   embedded resource), a String, or another non-map scalar (coerced to text via
   str). Unrecognized maps, raw binary values and futures throw ex-info."
  ([o] (normalize-content o nil))
  ([o stream-limit]
   (encode-block (mc/coerce-content-item o) stream-limit)))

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
            :content (encode-block (mc/coerce-message-content (:content o)) stream-limit))
     {:role "user"
      :content (normalize-content o stream-limit)})))

(defn- tool-result-item [item]
  (let [block (mc/coerce-message-content item)]
    (when (#{"tool_use" "tool_result"} (:type block))
      (throw (ex-info "Tool results cannot contain tool calls or other tool results" {})))
    block))

(defn- sampling-block [block encode]
  (case (:type block)
    "tool_use"
    (do
      (validate/identifier! "Tool use" block :id)
      (validate/identifier! "Tool use" block :name)
      (when-not (map? (:input block))
        (throw (ex-info "Tool use :input must be a map" {})))
      block)

    "tool_result"
    (do
      (validate/identifier! "Tool result" block :toolUseId)
      (when-not (ordered-array? (:content block))
        (throw (ex-info "Tool result :content must be a sequence of content blocks" {})))
      (when (and (contains? block :isError) (not (boolean? (:isError block))))
        (throw (ex-info "Tool result :isError must be a boolean" {})))
      (update block :content #(mapv (comp encode tool-result-item) %)))

    (encode block)))

(defn- sampling-content [content encode]
  (let [normalize #(sampling-block (mc/coerce-message-content %) encode)]
    (if (ordered-array? content)
      (let [blocks (mapv normalize content)
            result? #(= "tool_result" (:type %))]
        (when (and (some result? blocks) (not-every? result? blocks))
          (throw (ex-info "A sampling message with tool results must contain only tool results" {})))
        blocks)
      (normalize content))))

(defn- normalize-sampling-message [item encode]
  (if (mc/message-map? item)
    (assoc item
           :role (mc/normalize-role (:role item))
           :content (sampling-content (:content item) encode))
    {:role "user" :content (sampling-block (mc/coerce-content-item item) encode)}))

(defn sampling-message
  "Creates a sampling message from a role and a single block, string or
   sequence of blocks. Arrays and tool blocks require MCP 2025-11-25 or later.
   Binary streams are encoded when the sampling request is sent."
  [role content]
  (normalize-sampling-message {:role role :content content} identity))

(defn- message-blocks [message]
  (let [content (get-key message :content)]
    (if (ordered-array? content) content [content])))

(defn- matching-results? [ids message]
  ;; Results may arrive in any order, but each ID must occur exactly once.
  (let [blocks (message-blocks message)]
    (and (#{"user" :user} (get-key message :role))
         (= (count ids) (count blocks))
         (every? #(= "tool_result" (get-key % :type)) blocks)
         (= ids (into #{} (map #(get-key % :toolUseId)) blocks)))))

(defn sampling-history-error
  "Checks complete sampling histories, including hand-written MRTR wire maps."
  [messages]
  (loop [items (seq (if (or (nil? messages) (ordered-array? messages)) messages [messages]))]
    (when items
      (let [message (first items)
            role (get-key message :role)
            blocks (message-blocks message)
            calls (filter #(= "tool_use" (get-key % :type)) blocks)]
        (cond
          (not (#{"user" :user "assistant" :assistant} role))
          "Sampling message role must be user or assistant"

          (some #(= "tool_result" (get-key % :type)) blocks)
          "Sampling tool results require a preceding assistant tool call"

          (empty? calls) (recur (next items))
          (#{"user" :user} role) "Sampling tool calls require an assistant message"

          :else
          (let [ids (into #{} (map #(get-key % :id)) calls)]
            (cond
              (not-every? #(and (string? %) (not (str/blank? %))) ids)
              "Sampling tool calls require non-blank string IDs"
              (not= (count calls) (count ids)) "Sampling tool call IDs must be unique within a message"
              (not (matching-results? ids (second items)))
              "Sampling tool calls must be followed immediately by a user message with one matching result per call"
              :else (recur (nnext items)))))))))

(defn sampling-params
  "Normalizes sampling/createMessage params, preserving message boundaries,
   single blocks versus arrays, and extension fields."
  ([req] (sampling-params req nil))
  ([{:keys [messages modelPreferences] :as req} stream-limit]
   (try
     (let [items (if (ordered-array? messages) messages [messages])
           encode #(encode-block % stream-limit)
           normalized (mapv #(normalize-sampling-message % encode) items)]
       (when-let [error (sampling-history-error normalized)]
         (throw (ex-info error {})))
       (cond-> (assoc req :messages normalized)
         (empty? modelPreferences) (dissoc :modelPreferences)
         (nil? (:systemPrompt req)) (dissoc :systemPrompt)
         (nil? (:maxTokens req)) (dissoc :maxTokens)))
     (catch Throwable t
       (close-streams! messages)
       (throw t)))))
