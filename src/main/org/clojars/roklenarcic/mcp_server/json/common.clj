(ns ^:no-doc org.clojars.roklenarcic.mcp-server.json.common
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (java.io EOFException)))

(def ^:private ^:const default-max-key-cache-entries 8192)
(def ^:private ^:const max-keyword-key-length 256)
(def ^:private ^:const max-cache-slots 0x40000000)

(defn- valid-keyword-key? [^String s]
  (let [n (.length s)]
    (when (<= 1 n max-keyword-key-length)
      (let [c0 (int (.charAt s 0))]
        (when (or (and (>= c0 (int \a)) (<= c0 (int \z)))
                  (and (>= c0 (int \A)) (<= c0 (int \Z)))
                  (== c0 (int \_)))
          (loop [i 1]
            (if (== i n)
              true
              (let [c (int (.charAt s i))]
                (if (or (and (>= c (int \a)) (<= c (int \z)))
                        (and (>= c (int \A)) (<= c (int \Z)))
                        (and (>= c (int \0)) (<= c (int \9)))
                        (== c (int \_))
                        (== c (int \-)))
                  (recur (unchecked-inc i))
                  false)))))))))

(defn- key-fn-uncached [s]
  (if (and (string? s) (valid-keyword-key? s))
    (keyword nil s)
    s))

(defn- cache-keyword [^objects slots ^long idx ^String s]
  (if (valid-keyword-key? s)
    (let [k (keyword nil s)]
      (aset slots idx k)
      k)
    s))

(defn safe-key-fn
  "Returns a JSON key-fn that converts simple ASCII identifiers of up to 256
   characters ([A-Za-z_][A-Za-z0-9_-]*) to keywords and leaves other keys as strings.
   Accepted keywords are cached in a bounded fixed-size 4-way set-associative table."
  ([] (safe-key-fn default-max-key-cache-entries))
  ([^long max-entries]
   (if (<= max-entries 0)
     key-fn-uncached
     (let [slots-count (long (Long/highestOneBit (min max-entries max-cache-slots)))
           ways (long (min 4 slots-count))
           way-shift (long (if (== ways 4) 2 (dec ways)))
           way-mask (long (dec ways))
           bucket-mask (long (dec (unsigned-bit-shift-right slots-count way-shift)))
           ^objects slots (object-array slots-count)]
       (fn [s]
         (if (string? s)
           (let [^String s s
                 h (.hashCode s)
                 base (bit-shift-left
                       (bit-and (bit-xor h (unsigned-bit-shift-right h 16)) bucket-mask)
                       way-shift)]
             (loop [off 0]
               (if (== off ways)
                 (cache-keyword slots
                                (unchecked-add base (bit-and (bit-xor h (System/identityHashCode s)) way-mask))
                                s)
                 (let [idx (unchecked-add base off)
                       cached (aget slots idx)]
                   (cond
                     (nil? cached) (cache-keyword slots idx s)
                     (.equals ^String (name cached) s) cached
                     :else (recur (unchecked-inc off)))))))
           s))))))

(defn single-line-json
  "Replace literal CR and LF whitespace for stdio and SSE framing. Escaped
   line breaks in JSON strings are preserved. Copy only on the first change."
  ^String [^String s]
  (let [n (.length s)]
    (loop [i 0 ^chars buffer nil]
      (if (== i n)
        (if buffer (String. buffer) s)
        (let [c (int (.charAt s i))]
          (if (or (== c (int \return)) (== c (int \newline)))
            (let [^chars out (or buffer (.toCharArray s))]
              (aset out i \space)
              (recur (unchecked-inc i) out))
            (recur (unchecked-inc i) buffer)))))))

(defn read-json [parse s]
  (when (or (nil? s) (and (instance? CharSequence s) (str/blank? s)))
    (throw (EOFException. "Expected a JSON value")))
  (ser/read-value parse s "JSON nesting depth exceeded" :json-nesting-depth-exceeded))

(defn json-serializer [write-fn parse-fn]
  (reify ser/Serializer
    (serialize [_ o] (write-fn o))
    (deserialize [_ s] (read-json parse-fn s))))
