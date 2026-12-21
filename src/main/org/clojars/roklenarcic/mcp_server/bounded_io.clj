(ns org.clojars.roklenarcic.mcp-server.bounded-io
  "Bounds for inputs that are buffered before parsing or encoding."
  (:import (java.io InputStream Reader)
           (java.nio ByteBuffer CharBuffer)
           (java.nio.charset CodingErrorAction StandardCharsets)))

(defn validate-limit [option limit]
  (when (some? limit)
    (when-not (and (integer? limit) (<= 1 limit Integer/MAX_VALUE))
      (throw (ex-info (str option " must be nil or a positive integer up to " Integer/MAX_VALUE)
                      {option limit})))
    (int limit)))

(defn validate-limit-opt
  "Validates an optional integer limit key `k` from `opts`, defaulting to `default`."
  [opts k default]
  (validate-limit k (get opts k default)))

(defn- too-large! [option limit]
  (throw (ex-info (str "Input exceeds " option) {::limit-exceeded option :limit limit})))

(defn read-bytes
  "Reads at most limit + 1 bytes; the extra byte distinguishes exact fit from overflow.
   The caller owns the input stream. A nil limit reads to EOF."
  ^bytes [^InputStream in option limit]
  (if (nil? limit)
    (.readAllBytes in)
    (let [data (.readNBytes in (int limit))]
      (when (and (= (alength data) limit) (not= -1 (.read in)))
        (too-large! option limit))
      data)))

(defn- exceeds-utf8-budget?
  "Count in bounded chunks using the JDK's fast array encoder. Reserve one
   byte per UTF-16 unit up front, charging only the extra bytes per chunk."
  [^String s ^long extra]
  (let [length (.length s)
        size (min 4096 length)
        input (CharBuffer/allocate size)
        output (ByteBuffer/allocate (* 3 size))
        ;; Match String.getBytes(UTF_8) for unpaired surrogates.
        encoder (doto (.newEncoder StandardCharsets/UTF_8)
                  (.onMalformedInput CodingErrorAction/REPLACE))]
    (loop [i 0 remaining extra]
      (let [end (min length (+ i size))]
        (.getChars s i end (.array input) 0)
        (.clear input)
        (.limit input (- end i))
        (.clear output)
        (.encode encoder input output (== end length))
        ;; A high surrogate at a chunk boundary is left for the next chunk.
        (let [consumed (.position input)
              left (- remaining (- (.position output) consumed))]
          (or (neg? left)
              (and (< end length) (recur (+ i consumed) left))))))))

(defn exceeds-utf8-limit?
  "True if `s` exceeds `limit` UTF-8 bytes."
  [^String s limit]
  (let [limit (long limit)
        length (.length s)]
    (or (> length limit)
        (and (> (* 3 (long length)) limit)
             (exceeds-utf8-budget? s (- limit length))))))

(defn check-utf8-size!
  "Returns the string if it fits within limit UTF-8 bytes; otherwise throws."
  [^String s option limit]
  (when (exceeds-utf8-limit? s limit)
    (too-large! option limit))
  s)

(defn read-utf8-reader
  "Reads at most limit UTF-16 code units from a decoded Reader, probing one
   extra unit to distinguish exact fit from overflow. The caller owns the reader."
  [^Reader reader option limit]
  (let [buf (char-array (min limit 8192))
        text (StringBuilder.)]
    (loop [remaining limit]
      (let [n (when (pos? remaining)
                (.read reader buf 0 (int (min remaining (alength buf)))))]
        (cond
          (nil? n) (when-not (= -1 (.read reader)) (too-large! option limit))
          (= -1 n) nil
          :else (do (.append text buf 0 (int n))
                    (recur (- remaining (long n)))))))
    (.toString text)))
