(ns org.clojars.roklenarcic.mcp-server.handler.content
  "Normalization of plain MCP wire maps and ergonomic shorthands to outbound
   MCP wire format, including base64 encoding of binary payloads and cleanup of
   unconsumed InputStreams on failure."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-content :as mc]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.util :refer [get-key lookup-map ordered-array? papply]]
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
      (mc/map-like? x) (let [m (lookup-map x)]
                         (run! #(when-let [v (get-key m %)] (close-streams! v)) stream-holding-keys))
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

(defn- as-items [x]
  (if (ordered-array? x) x [x]))

(defn- field-key [m k]
  (if (contains? m k) k (name k)))

(defn- expand-items [f items]
  ;; Preserve existing wire arrays, including Java arrays, when nothing changes.
  (reduce-kv (fn [out i item]
               (let [expanded (f item)]
                 (if (identical? item expanded) out (assoc (vec out) i expanded))))
             items (vec items)))

(defn- sampling-item [item]
  (when (or (set? item) (ordered-array? item))
    (validate/invalid! "Expected a single sampling content item"))
  (mc/coerce-content-item item))

(defn- wire-item [item]
  ;; Hand-written MRTR blocks are already encoded and may use string keys.
  (let [block (lookup-map item)]
    (if (era/sampling-block-type block) block (sampling-item (or block item)))))

(def ^:private sampling-defaults {:coerce sampling-item :encode identity :map-items mapv})
(def ^:private wire-opts {:coerce wire-item :encode identity :map-items expand-items})

(defn- tool-result-item [item {:keys [coerce encode]}]
  (let [block (coerce item)]
    (when (#{"tool_use" "tool_result"} (era/sampling-block-type block))
      (validate/invalid! "Tool results cannot contain tool calls or other tool results"))
    (encode block)))

(defn- sampling-block [item {:keys [coerce encode map-items] :as opts}]
  (let [block (coerce item)]
    (case (era/sampling-block-type block)
      ("resource" "resource_link")
      (validate/invalid! "Sampling messages may contain resources and resource links only inside tool results")

      "tool_use"
      (do
        (validate/identifier! "Tool use" block (field-key block :id))
        (validate/identifier! "Tool use" block (field-key block :name))
        (when-not (mc/map-like? (get-key block :input))
          (validate/invalid! "Tool use :input must be a map"))
        block)

      "tool_result"
      (do
        (validate/identifier! "Tool result" block (field-key block :toolUseId))
        (when-not (boolean? (get block (field-key block :isError) false))
          (validate/invalid! "Tool result :isError must be a boolean"))
        (update block (field-key block :content)
                #(map-items (fn [x] (tool-result-item x opts)) (as-items %))))

      (encode block))))

(defn- result-block? [block]
  (= "tool_result" (era/sampling-block-type block)))

(defn- normalize-sampling-message [item {:keys [map-items] :as opts}]
  (let [message (lookup-map item)
        role-key (field-key message :role)
        content-key (field-key message :content)]
    (if (and (contains? message role-key) (contains? message content-key))
      (let [role (get message role-key)
            content (get message content-key)
            blocks (if (ordered-array? content)
                     (map-items #(sampling-block % opts) content)
                     (sampling-block content opts))]
        (cond-> message
          (not (string? role)) (assoc role-key (mc/normalize-role role))
          (not (identical? content blocks)) (assoc content-key blocks)))
      {:role "user" :content (sampling-block item opts)})))

(defn sampling-message
  "Creates a sampling message from a role and a block, scalar or ordered
   sequence of items. Arrays and tool blocks require MCP 2025-11-25 or later.
   Resources and resource links are allowed only inside tool results.
   Binary streams are encoded when the sampling request is sent."
  [role content]
  (let [{blocks :content :as message} (normalize-sampling-message {:role role :content content} sampling-defaults)]
    ;; A standalone message has no preceding turn to check against.
    (when (and (vector? blocks) (some result-block? blocks) (not-every? result-block? blocks))
      (validate/invalid! "A sampling message with tool results must contain only tool results"))
    message))

(defn- matching-results? [ids message]
  ;; Results may arrive in any order, but each ID must occur exactly once.
  (let [blocks (as-items (get-key message :content))]
    (and (= "user" (get-key message :role))
         (= (count ids) (count blocks))
         (every? result-block? blocks)
         (= ids (into #{} (map #(get-key % :toolUseId)) blocks)))))

(defn- collect-call-ids [ids block]
  (case (era/sampling-block-type block)
    "tool_result" (validate/invalid! "Sampling tool results require a preceding assistant tool call")
    "tool_use" (let [id (get-key block :id)]
                 (when (contains? ids id)
                   (validate/invalid! "Sampling tool call IDs must be unique within a message"))
                 (conj ids id))
    ids))

(defn- check-history! [messages]
  (loop [items (seq messages)]
    (when items
      (let [message (first items)
            role (get-key message :role)
            ids (reduce collect-call-ids #{} (as-items (get-key message :content)))]
        (when-not (#{"user" "assistant"} role)
          (validate/invalid! "Sampling message role must be user or assistant"))
        (if (empty? ids)
          (recur (next items))
          (do
            (when-not (and (= "assistant" role) (matching-results? ids (second items)))
              (validate/invalid! "Assistant tool calls must be followed by one matching user result per call"))
            (recur (nnext items)))))))
  messages)

(defn expand-sampling-params
  "Normalize and check hand-written MRTR messages without re-encoding binary data."
  [params]
  (let [params (lookup-map params)
        k (field-key params :messages)]
    (if (contains? params k)
      (let [messages (expand-items #(normalize-sampling-message % wire-opts) (as-items (get params k)))]
        (assoc params k (check-history! messages)))
      params)))

(defn- sampling-messages [items stream-limit unsupported?]
  (let [opts (assoc sampling-defaults :encode #(encode-block % stream-limit))
        normalize #(normalize-sampling-message % opts)]
    (cond
      ;; Scanning a lazy history up front can open every stream at once.
      ;; Stop at the first unsupported message and close only the realized tail.
      (and unsupported? (seq? items) (not (counted? items)))
      (loop [acc (transient []) remaining items]
        (if-let [s (seq remaining)]
          (if (unsupported? (first s))
            (close-streams! s)
            (recur (conj! acc (normalize (first s))) (rest s)))
          (persistent! acc)))

      ;; For eager histories we can reject the whole request before reading.
      (and unsupported? (some unsupported? items)) (close-streams! items)
      :else (mapv normalize items))))

(defn sampling-params
  "Normalizes sampling/createMessage params, preserving message boundaries,
   single blocks versus arrays, and extension fields. Returns nil if a legacy
   client's unsupported? predicate rejects a message."
  ([req] (sampling-params req nil))
  ([req stream-limit] (sampling-params req stream-limit nil))
  ([{:keys [messages modelPreferences] :as req} stream-limit unsupported?]
   (try
     (when-let [normalized (sampling-messages (as-items messages) stream-limit unsupported?)]
       (cond-> (assoc req :messages (check-history! normalized))
         (empty? modelPreferences) (dissoc :modelPreferences)
         (nil? (:systemPrompt req)) (dissoc :systemPrompt)
         (nil? (:maxTokens req)) (dissoc :maxTokens)))
     (catch Throwable t
       (close-streams! messages)
       (throw t)))))
