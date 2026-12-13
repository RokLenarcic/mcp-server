(ns org.clojars.roklenarcic.mcp-schema
  "Portable JSON Schema validation protocol for MCP tool arguments
   (Clojure and ClojureScript).")

(defprotocol SchemaValidator
  "Protocol for validating tool arguments against a JSON Schema.

   nil implements this protocol as a no-op validator, returning nil.

   On the JVM, built-in implementations live in the
   `org.clojars.roklenarcic.mcp-server.schema.*` adapter namespaces (one per
   external JSON Schema library)."
  (-validate [validator schema data]
    "Validates data against schema.

     Parameters:
     - schema: the JSON Schema as a Clojure/ClojureScript map (the tool's :inputSchema)
     - data:   the tool arguments map to validate

     Returns nil if the data is valid, or a non-empty seq of human-readable
     error strings if the data is invalid. Throws for invalid schemas or
     other validator failures."))

(extend-protocol SchemaValidator
  nil
  (-validate [_ _ _] nil))
