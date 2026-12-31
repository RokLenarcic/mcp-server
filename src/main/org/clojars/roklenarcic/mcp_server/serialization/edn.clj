(ns org.clojars.roklenarcic.mcp-server.serialization.edn
  "EDN serialization using clojure.edn (no extra dependencies)."
  (:require [clojure.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.util Collection Map)))

(defn- readable-identifier? [read-fn x]
  ;; Avoid constructing a reader for every ordinary keyword in a map.
  ;; Check other names in isolation, without invoking application tag readers.
  (let [s (str x)]
    (or (and (keyword? x) (re-matches #":[A-Za-z_][A-Za-z0-9_-]*" s))
        (and (not (re-find #"[\s,;()\[\]{}\"\\]|^#" s))
             (try (= x (read-fn {} s)) (catch Exception _ false))))))

(defn- readable-tag? [read-fn tag]
  ;; A valid symbol can become a dispatch macro after '#', e.g. #_ discards
  ;; the next form. Probe the actual tag syntax with our own reader.
  (and (symbol? tag)
       (readable-identifier? read-fn tag)
       (try
         (= [tag] (read-fn {:readers {tag (constantly tag)}} (str "[#" tag " nil]")))
         (catch Exception _ false))))

(defn- check-identifiers! [read-fn x]
  ;; pr-str writes names verbatim. An ambiguous name can change the enclosing EDN.
  (cond
    (ident? x)
    (when-not (readable-identifier? read-fn x)
      (throw (ex-info "Cannot serialize an ambiguous EDN identifier" {:type (type x)})))

    (instance? Map x)
    (doseq [[k v] x]
      (check-identifiers! read-fn k)
      (check-identifiers! read-fn v))

    (or (coll? x) (instance? Collection x))
    (run! #(check-identifiers! read-fn %) x)

    (tagged-literal? x)
    (do
      (when-not (readable-tag? read-fn (:tag x))
        (throw (ex-info "Cannot serialize an ambiguous EDN identifier as a tag" {:type (type x)})))
      (check-identifiers! read-fn (:form x)))))

(defn ^:no-doc write-edn
  ([value] (write-edn edn/read-string value))
  ([read-fn value]
   (binding [*print-length* nil *print-level* nil
             *print-readably* true *print-dup* false
             *print-meta* false *print-namespace-maps* false]
     (check-identifiers! read-fn value)
     (pr-str value))))

(defn ^:no-doc reader-serde [read-fn opts]
  (when-not (or (nil? opts) (map? opts))
    (throw (ex-info "EDN reader options must be a map or nil" {:opts opts})))
  (let [parse (partial read-fn (or opts {}))]
    (with-meta
      (reify ser/Serializer
        (serialize [_ o] (write-edn read-fn o))
        (deserialize [_ s] (ser/read-value parse s)))
      {::ser/format :edn})))

(defn serde
  "Creates an EDN Serializer. Pass nil or a map of clojure.edn/read-string
   options (e.g. :readers). Serialize only EDN data or tagged values with matching
   readers. Keywords and symbols must print as a single readable identifier.
   Arbitrary JVM objects (including functions) may print as unreadable
   #object forms and will not round-trip. Metadata is not preserved."
  ([] (serde {}))
  ([opts] (reader-serde edn/read-string opts)))
