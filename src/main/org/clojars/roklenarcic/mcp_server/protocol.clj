(ns org.clojars.roklenarcic.mcp-server.protocol
  "Schema validation protocol for MCP tool arguments.")

(defprotocol SchemaValidator
  "Protocol for validating tool arguments against a JSON Schema.

   nil implements this protocol as a no-op validator, returning nil.

   Implementations live in the schema/* adapter namespaces (one per
   external JSON Schema library).  The user brings whichever library
   dependency they prefer and requires the matching adapter.

   See:
     org.clojars.roklenarcic.mcp-server.schema.networknt
     org.clojars.roklenarcic.mcp-server.schema.json-skema
     org.clojars.roklenarcic.mcp-server.schema.harrel"
  (-validate [this json-impl schema data]
    "Validates data against schema.

     Parameters:
     - json-impl: the session's JSONSerialization instance. Adapters that need
                  a JSON string can call (rpc/json-serialize json-impl x).
                  Adapters that can work directly on the Clojure data may
                  ignore this parameter.
     - schema: the JSON Schema as a Clojure map (the tool's :inputSchema)
     - data:   the tool arguments map to validate

     Returns nil if the data is valid, or a non-empty seq of human-readable
     error strings if the data is invalid. Throws for invalid schemas or
     other validator failures."))

(extend-protocol SchemaValidator
  nil
  (-validate [_ _ _ _] nil))
