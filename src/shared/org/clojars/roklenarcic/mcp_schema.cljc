(ns org.clojars.roklenarcic.mcp-schema
  "Portable JSON Schema validation protocol for MCP tool arguments
   (Clojure and ClojureScript).")

(defprotocol SchemaValidator
  "Protocol for validating tool arguments against a JSON Schema.

   nil implements this protocol as a no-op validator.

   On the JVM, built-in implementations live in the
   `org.clojars.roklenarcic.mcp-server.schema.*` adapter namespaces (one per
   external JSON Schema library)."
  (-prepare [validator schema]
    "Prepares a tool's input JSON Schema for reuse with this validator.
     Throws for invalid schemas. Validators that can use the schema directly
     may return it unchanged.")
  (-validate [validator prepared-schema data]
    "Validates data against the result of `-prepare` on this validator.

     Parameters:
     - prepared-schema: the validator-specific result of `-prepare`
     - data:   the tool arguments map to validate

     Returns nil if the data is valid, or a non-empty seq of human-readable
     error strings if the data is invalid. Throws for validator failures."))

(extend-protocol SchemaValidator
  nil
  (-prepare [_ _] nil)
  (-validate [_ _ _] nil))
