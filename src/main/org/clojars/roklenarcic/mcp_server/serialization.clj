(ns org.clojars.roklenarcic.mcp-server.serialization
  "Generic object <-> string serialization.

   Request-state providers can use any format, e.g. serialization.edn,
   serialization.fast-edn or serialization.nippy. The json.* adapters implement
   this protocol alongside the explicit json-rpc/JSONSerialization protocol used
   by JSON-RPC transports and schema validators."
  (:import (java.io EOFException)))

(defprotocol Serialization
  "Protocol for serialization implementations."
  (serialize [this o] "Serializes an object to a string.")
  (deserialize [this s] "Deserializes a string to Clojure data. Returns an Exception instance on parse error."))

(defn ^:no-doc read-value [parse s]
  (try
    (if (nil? s)
      (EOFException. "Expected a serialized value")
      (parse s))
    (catch Exception e e)))
