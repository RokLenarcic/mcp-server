(ns org.clojars.roklenarcic.mcp-server.server.http-util
  "Ring request/response helpers shared by the HTTP transports."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.io Closeable IOException InputStream OutputStream Reader)
           (java.net URI URISyntaxException)
           (java.nio.charset StandardCharsets)
           (java.util Collection Locale)
           (java.util.concurrent CompletableFuture)))

(def sse-headers
  "Common Ring headers for an SSE response."
  {"Content-Type" "text/event-stream"
   "Cache-Control" "no-cache"
   "X-Accel-Buffering" "no"})

(defmacro stream-io
  "Some servlet adapters throw IllegalStateException after async completion.
   Wrap only OutputStream operations, never dispatch or serialization."
  [& body]
  `(try
     ~@body
     (catch IllegalStateException e#
       (throw (IOException. "SSE output stream unavailable" e#)))))

(defn flush-initial-sse!
  "Commits the SSE headers. Returns false if the stream failed before dispatch."
  [^OutputStream os]
  (try
    (stream-io (.flush os))
    true
    (catch IOException e
      (log/debug e "Initial SSE flush failed")
      false)))

(defn close-stream-quietly!
  "Closes a stream or reader, logging and suppressing exceptions."
  [^Closeable stream msg]
  (when stream
    (try (.close stream)
         (catch Exception e
           (log/debug e msg)))))

(defn dispatch-sse!
  "Deliver an immediate or deferred result to finish!. If dispatch cannot
   hand over stream ownership, release it before propagating the failure."
  [dispatch! finish! close!]
  (let [[result error] (try
                         [(dispatch!) nil]
                         (catch Exception e [nil e])
                         (catch Throwable t
                           (close!)
                           (throw t)))]
    (if (instance? CompletableFuture result)
      (.whenComplete ^CompletableFuture result #(finish! %1 %2))
      (finish! result error))))

(defn respond-async
  "Runs a Ring response producer returning a response or CompletableFuture.
   Only producer failures go to raise; callback failures are left to the caller
   or the dependent future."
  [produce-response respond raise]
  (let [[response error] (try
                           [(produce-response) nil]
                           (catch Throwable error
                             [nil error]))]
    (cond
      error (raise (rpc/unwrap-exception error))
      (instance? CompletableFuture response)
      (let [bindings (get-thread-bindings)]
        (.handle ^CompletableFuture response
                 (fn [response error]
                   (with-bindings bindings
                     (if error
                       (raise (rpc/unwrap-exception error))
                       (respond response))))))
      :else (respond response))))

(defn header
  "Lowercase header lookup."
  [req name]
  (get-in req [:headers name]))

(defn validate-ms
  "Validates an optional millisecond setting and converts it to a long."
  ([option v] (validate-ms option v 1))
  ([option v minimum]
   (when (some? v)
     (when-not (and (integer? v) (<= minimum v Long/MAX_VALUE))
       (throw (ex-info (str option " must be an integer from " minimum " to " Long/MAX_VALUE " or nil")
                       {option v})))
     (long v))))

(defn validate-ms-opt
  "Validates an optional millisecond setting from `opts`, defaulting to `default`."
  [opts k default]
  (validate-ms k (get opts k default)))

(defn validate-collection
  "Validates an optional collection of option values."
  [option values valid-item? description]
  (when (some? values)
    (when-not (and (or (sequential? values) (instance? Collection values))
                   (every? valid-item? values))
      (throw (ex-info (str option " must be a collection of " description " or nil")
                      {option values})))
    values))

(defn- normalize-host [^String hostname]
  (when (and (string? hostname) (not (.isBlank hostname)))
    ;; Adapters differ on whether :server-name retains IPv6 brackets.
    (let [name (if (and (.startsWith hostname "[") (.endsWith hostname "]") (.contains hostname ":"))
                 (.substring hostname 1 (dec (.length hostname)))
                 hostname)]
      (.toLowerCase name Locale/ROOT))))

(defn- host-header-name [^String value]
  (when (string? value)
    (try
      ;; URI rejects underscores in names. Use letters for syntax validation,
      ;; leaving bracketed IPv6 literals (including zone IDs) untouched.
      (let [authority (if (.startsWith value "[") value (.replace value \_ \a))
            uri (URI. (str "http://" authority))
            host (.getHost uri)]
        ;; Host is only a hostname and optional port, never a full URI.
        (when (and host
                   (= authority (.getRawAuthority uri))
                   (nil? (.getRawUserInfo uri))
                   (not (.endsWith value ":"))
                   (<= (.getPort uri) 65535))
          (normalize-host (.substring value 0 (.length host)))))
      (catch URISyntaxException _ nil))))

(defn- allowed-host? [hosts req]
  (and (contains? hosts (normalize-host (:server-name req)))
       (if (contains? (:headers req) "host")
         (contains? hosts (host-header-name (header req "host")))
         ;; Only these protocols can carry :authority instead of Host. For
         ;; HTTP/1.x the adapter may have defaulted :server-name to the listener.
         (contains? #{"HTTP/2" "HTTP/2.0" "HTTP/3" "HTTP/3.0"} (:protocol req)))))

(defn host-origin-check
  "Builds a Ring request predicate from optional hostname and Origin allowlists.
   A configured host list checks :server-name and Host (optional on HTTP/2
   and HTTP/3). An absent Origin always passes."
  [allowed-hosts allowed-origins]
  (let [hosts (when-let [hosts (validate-collection :allowed-hosts allowed-hosts normalize-host "nonblank hostname strings")]
                (into #{} (map normalize-host) hosts))
        origins (some-> (validate-collection :allowed-origins allowed-origins string? "Origin strings") set)]
    (if (and (nil? hosts) (nil? origins))
      (constantly true)
      (fn [req]
        (and (or (nil? hosts) (allowed-host? hosts req))
             (let [origin (header req "origin")]
               (or (nil? origins) (nil? origin) (contains? origins origin))))))))

(defn- normalize-media-type [^String media]
  (.toLowerCase ^String (str/trim media) Locale/ROOT))

(defn- split-header
  "Split an HTTP list or parameter list without splitting quoted values."
  [^String value ^long sep]
  (let [length (.length value)]
    (loop [i 0 start 0 quoted? false parts []]
      (if (>= i length)
        (conj parts (.substring value start))
        (let [c (int (.charAt value i))]
          (cond
            (and quoted? (== c (int \\))) (recur (+ i 2) start quoted? parts)
            (== c (int \")) (recur (inc i) start (not quoted?) parts)
            (and (not quoted?) (== c sep))
            (recur (inc i) (inc i) false (conj parts (.substring value start i)))
            :else (recur (inc i) start quoted? parts)))))))

(defn- quality [params]
  ;; Capture the entire first q value, then allow whitespace only around a number.
  (if-let [value (some #(second (re-matches #"(?is)\s*q\s*=(.*)" %)) params)]
    (if-let [[_ q] (re-matches #"\s*(0(?:\.[0-9]{0,3})?|1(?:\.0{0,3})?)\s*" value)]
      (parse-double q)
      0.0)
    1.0))

(defn- parse-accept [^String accept-header]
  (when (and accept-header (not (.isEmpty accept-header)))
    (reduce (fn [weights ^String part]
              (if (neg? (.indexOf part (int \;)))
                (update weights (normalize-media-type part) (fnil max 0.0) 1.0)
                (let [[media & params] (split-header part (int \;))]
                  (update weights (normalize-media-type media) (fnil max 0.0) (quality params)))))
            {}
            (split-header accept-header (int \,)))))

(defn- weight-positive? [weights mime-type type-range]
  (pos? (double (or (get weights mime-type) (get weights type-range) (get weights "*/*") 0.0))))

(defn accept-flags
  "Returns a bitmask for an Accept header: bit 0 (1) = application/json,
   bit 1 (2) = text/event-stream."
  ^long [^String accept-header]
  (if (or (nil? accept-header) (.isEmpty accept-header))
    0
    (case accept-header
      "application/json" 1
      "text/event-stream" 2
      ("application/json, text/event-stream"
       "text/event-stream, application/json"
       "application/json,text/event-stream"
       "text/event-stream,application/json"
       "*/*") 3
      (let [weights (parse-accept accept-header)]
        (bit-or (if (weight-positive? weights "application/json" "application/*") 1 0)
                (if (weight-positive? weights "text/event-stream" "text/*") 2 0))))))

(defn accepts?
  "True when the most specific matching media range has a nonzero quality.
   An absent Accept header does not advertise support."
  [^String accept-header ^String mime-type]
  (cond
    (or (nil? accept-header) (.isEmpty accept-header)) false
    (.equals "application/json" mime-type) (not (zero? (bit-and (accept-flags accept-header) 1)))
    (.equals "text/event-stream" mime-type) (not (zero? (bit-and (accept-flags accept-header) 2)))
    (.equals "*/*" accept-header) true
    :else
    (let [mime-type (normalize-media-type mime-type)
          slash (.indexOf ^String mime-type (int \/))
          type-range (str (if (neg? slash) mime-type (.substring ^String mime-type 0 slash)) "/*")]
      (weight-positive? (parse-accept accept-header) mime-type type-range))))

(defn- trimmed-ascii-ci=? [^String s ^long end ^String lower-target]
  (let [start (loop [i 0]
                (if (and (< i end) (Character/isWhitespace (.charAt s i)))
                  (recur (unchecked-inc i))
                  i))
        stop (loop [i end]
               (if (and (> i start) (Character/isWhitespace (.charAt s (unchecked-dec i))))
                 (recur (unchecked-dec i))
                 i))
        tlen (.length lower-target)]
    (when (== (unchecked-subtract stop start) tlen)
      (loop [i 0]
        (if (== i tlen)
          true
          (let [c (int (.charAt s (unchecked-add start i)))
                lc (if (and (>= c (int \A)) (<= c (int \Z)))
                     (unchecked-add c 32)
                     c)]
            (if (== lc (int (.charAt lower-target i)))
              (recur (unchecked-inc i))
              false)))))))

(defn json-content-type?
  "True when the request declares Content-Type: application/json."
  [req]
  (boolean
   (when-let [^String ct (header req "content-type")]
     (or (.equals "application/json" ct)
         (let [semi (.indexOf ct (int \;))
               end (if (neg? semi) (.length ct) semi)]
           (trimmed-ascii-ci=? ct end "application/json"))))))

(defn json-resp
  "Builds a Ring response with `body` serialized as JSON."
  [status body serde]
  {:status status
   :body (ser/serialize serde body)
   :headers {"Content-Type" "application/json"}})

(defn internal-error-response
  "Builds a minimal internal-error response without retaining exception data."
  [id error]
  (let [cause (rpc/recoverable-cause error)]
    (log/error cause "Failed to produce JSON-RPC response")
    (rpc/internal-error-response id)))

(defn serialize-response
  "Serializes a response, falling back to a minimal internal error if result
   serialization fails. Both attempts happen before any transport write."
  ([serde response] (serialize-response serde response (:id response)))
  ([serde response id]
   (try
     (ser/serialize serde response)
     (catch Exception e
       (ser/serialize serde (internal-error-response id e))))))

(defn empty-resp [status]
  {:status status :body "" :headers {}})

(defn text-resp
  "Builds a plain-text HTTP response for transport-level failures."
  ([status body] (text-resp status body {}))
  ([status body headers]
   {:status status :body body
    :headers (assoc headers "Content-Type" "text/plain; charset=utf-8")}))

(defn error-resp
  "Builds a JSON Ring response carrying a JSON-RPC error object."
  ([status code message data serde]
   (error-resp status code message data nil serde))
  ([status code message data id serde]
   (json-resp status (rpc/make-error-response code message data id) serde)))

(defn- declared-content-length [req]
  (let [cl (:content-length req)]
    (if (integer? cl)
      (long cl)
      (some-> (header req "content-length") str/trim parse-long))))

(defn parse-body
  ([req serde] (parse-body req serde nil))
  ([req serde limit] (parse-body req serde limit false))
  ([{:keys [body] :as req} serde limit expose-message?]
   (when (and limit (when-let [cl (declared-content-length req)] (> (long cl) (long limit))))
     (when (instance? Closeable body)
       (close-stream-quietly! body "Error closing oversized request body"))
     (throw (ex-info "Input exceeds :max-request-body-bytes"
                     {::bounded/limit-exceeded :max-request-body-bytes :limit limit})))
   (let [msg (cond
               (nil? body) ""

               (string? body)
               (if limit (bounded/check-utf8-size! body :max-request-body-bytes limit) body)

               (instance? InputStream body)
               (with-open [^InputStream in body]
                 (String. (bounded/read-bytes in :max-request-body-bytes limit) StandardCharsets/UTF_8))

               (instance? Reader body)
               (if limit
                 (with-open [^Reader reader body]
                   (bounded/read-utf8-reader reader :max-request-body-bytes limit))
                 (slurp body))

               :else (throw (ex-info "Expected a Ring request body stream, reader, or string" {})))]
     (log/debug "Received message length:" (count msg))
     (rpc/parse-string msg serde expose-message?))))

(defn post-content-type-error [req serde]
  (when-not (json-content-type? req)
    (error-resp 415 parse/INVALID_REQUEST "Invalid Request"
                "Content-Type must be application/json" serde)))

(defn not-acceptable [serde media-types]
  (error-resp 406 parse/INVALID_REQUEST "Not Acceptable"
              (str "Accept must include " media-types) serde))

(defn post-accept-error
  "Validates legacy POST Accept header; returns a Ring error response or nil."
  [req serde]
  (when-not (== 3 (accept-flags (header req "accept")))
    (not-acceptable serde "application/json and text/event-stream")))
