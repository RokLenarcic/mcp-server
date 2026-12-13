(ns org.clojars.roklenarcic.mcp-server.serialization
  "Object <-> string serialization protocol used by JSON-RPC transports,
   request-state providers, and schema validators.

   The `json.*` adapters implement JSON serialization; `serialization.edn`,
   `serialization.fast-edn`, and `serialization.nippy` implement non-JSON
   formats for request-state providers."
  (:import (java.io EOFException)))

(defprotocol Serializer
  "Protocol for serialization implementations."
  (serialize [this o] "Serializes an object to a string.")
  (deserialize [this s] "Deserializes a string to Clojure data. Throws an Exception on parse error."))

(defn ^:no-doc read-value [parse s]
  (try
    (if (nil? s)
      (throw (EOFException. "Expected a serialized value"))
      (parse s))
    (catch Error e
      ;; Babashka does not resolve StackOverflowError as a catch type.
      (if (= "java.lang.StackOverflowError" (.getName (class e)))
        (throw (ex-info "Maximum nesting depth exceeded" {:type :nesting-depth-exceeded} e))
        (throw e)))))

(defn ^:no-doc check-json-serializer!
  "Validates that `serde` satisfies `Serializer` and is not tagged as a
   non-JSON format (such as EDN or Nippy)."
  [serde label]
  (when-not (satisfies? Serializer serde)
    (throw (ex-info (str label " must satisfy serialization/Serializer") {:serde serde})))
  (when-let [fmt (::format (meta serde))]
    (when-not (= :json fmt)
      (throw (ex-info (str label " must be a JSON serializer, got " fmt)
                      {:serde serde :format fmt}))))
  serde)
