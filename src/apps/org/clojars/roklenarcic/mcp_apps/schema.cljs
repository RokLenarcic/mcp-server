(ns org.clojars.roklenarcic.mcp-apps.schema
  "Optional validation for tools provided by an MCP App.")

(defprotocol SchemaValidator
  "Validates app tool arguments against a JSON Schema without changing them."
  (-validate [validator schema arguments]
    "Takes a JSON Schema map and an arguments map. Returns nil if valid or a
     non-empty sequence of error strings if invalid."))

(extend-protocol SchemaValidator
  nil
  (-validate [_ _ _] nil))
