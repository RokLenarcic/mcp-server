(ns org.clojars.roklenarcic.mcp-server.bounded-io
  "Bounds for inputs that are buffered before parsing or encoding."
  (:import (java.io BufferedInputStream ByteArrayOutputStream InputStream Reader)
           (java.nio.charset StandardCharsets)))

(defn- valid-limit? [limit min-val]
  (and (integer? limit) (<= min-val limit Integer/MAX_VALUE)))

(defn validate-limit
  ([option limit] (validate-limit option limit 1))
  ([option limit min-val]
   (when (some? limit)
     (when-not (valid-limit? limit min-val)
       (let [kind (if (zero? min-val) "a non-negative" "a positive")]
         (throw (ex-info (str option " must be nil or " kind " integer up to " Integer/MAX_VALUE)
                         {option limit})))))
   (some-> limit int)))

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

(defn- exceeds-utf8-limit? [^String s limit]
  (let [length (.length s)]
    (or (> length limit)
        (and (> (* 3 (long length)) limit)
             (> (alength (.getBytes s StandardCharsets/UTF_8)) limit)))))

(defn check-utf8-size!
  "Returns the string if it fits within limit UTF-8 bytes; otherwise throws."
  [^String s option limit]
  (when (exceeds-utf8-limit? s limit)
    (too-large! option limit))
  s)

(defn read-utf8-reader
  "For Ring integrations that provide decoded characters instead of a byte stream.
   Bounds the initial character buffer before checking the UTF-8 byte length."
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
    (check-utf8-size! (.toString text) option limit)))

(defn utf8-line-reader
  "Returns a bounded UTF-8 readLine function. Recognizes LF, CRLF, and CR;
   terminators don't count toward limit. Does not close the stream."
  [^InputStream in limit]
  (let [in (BufferedInputStream. in)
        skip-lf? (volatile! false)]
    (fn []
      (let [out (ByteArrayOutputStream. (int (min limit 256)))
            first-byte (.read in)
            first-byte (if (and @skip-lf? (= first-byte 10)) (.read in) first-byte)]
        (vreset! skip-lf? false)
        (loop [b first-byte n 0]
          (cond
            (= b -1) (when (pos? n) (.toString out StandardCharsets/UTF_8))
            (= b 10) (.toString out StandardCharsets/UTF_8)
            (= b 13) (do (vreset! skip-lf? true) (.toString out StandardCharsets/UTF_8))
            (= n limit) (too-large! :max-line-bytes limit)
            :else (do (.write out (int b)) (recur (.read in) (inc n)))))))))
