(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.diagnostics
  "Bound tool argument diagnostics, including those from custom validators."
  (:require [clojure.string :as str]))

(def ^:private max-errors 10)
(def ^:private max-error-length 1024)
(def ^:private max-message-length 4096)
(def ^:private prefix "Schema validation failed: ")
(def ^:private separator "; ")
(def ^:private omitted "Additional validation errors omitted.")

(defn- abbreviate ^String [^String s limit]
  ;; Preserve both ends (the outer field and the failing leaf for a path).
  ;; Move either cut inward if it would split a UTF-16 surrogate pair.
  (if (<= (.length s) limit)
    s
    (let [left (quot (dec limit) 2)
          right (- (.length s) (- (dec limit) left))]
      (str (subs s 0 (if (Character/isHighSurrogate (.charAt s (dec left))) (dec left) left))
           "…"
           (subs s (if (Character/isLowSurrogate (.charAt s right)) (inc right) right))))))

(defn pointer [segments]
  ;; Bound individual property names before escaping them. Both NetworkNT
  ;; and json-sKema otherwise copy the full path several times in toString.
  (let [out (StringBuilder.)]
    (doseq [segment segments]
      ;; Only the ends can survive location-error's final abbreviation.
      (when (> (.length out) (* 2 max-error-length))
        (.delete out (int max-error-length) (int (- (.length out) max-error-length))))
      (.append out \/)
      (.append out (-> (abbreviate segment max-error-length)
                       (.replace "~" "~0")
                       (.replace "/" "~1"))))
    (.toString out)))

(defn location-error [path reason]
  ;; Share the space after "#: " between the path and the reason. A short
  ;; reason leaves more room for the path, and vice versa.
  (let [available (- max-error-length 3)
        path-limit (max (quot available 2) (- available (count reason)))
        path (abbreviate path path-limit)]
    (str "#" path ": " (abbreviate reason (- available (count path))))))

(defn- mark-omitted [messages space]
  ;; Only make room for the marker once we know there is another error.
  ;; Drop whole diagnostics rather than joining fragments of unrelated ones.
  (if (>= space (count omitted))
    (with-meta messages {::omitted true})
    (recur (pop messages) (+ space (count (peek messages)) (count separator)))))

(defn bounded-errors
  "Format only the errors that can contribute to the tool response. Keep
  the omission flag separate from the validator's sequence of actual errors."
  [format-error errors]
  (loop [xs (seq errors), result [], space (- max-message-length (count prefix))]
    (cond
      (nil? xs) (if (::omitted (meta errors)) (mark-omitted result space) result)
      (or (= max-errors (count result)) (neg? space)) (mark-omitted result space)
      :else
      (let [message (abbreviate (format-error (first xs)) max-error-length)]
        (if (> (count message) space)
          (mark-omitted result space)
          (recur (next xs) (conj result message) (- space (count message) (count separator))))))))

(defn validation-message [errors]
  (let [messages (bounded-errors identity errors)]
    (str prefix (str/join separator (cond-> messages (::omitted (meta messages)) (conj omitted))))))
