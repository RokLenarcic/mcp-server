(ns ^:no-doc org.clojars.roklenarcic.mcp-server.server.tool-registry
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]))

(defn without-internal-keys
  "Removes top-level tool keys reserved for MCP server runtime data."
  [tool]
  (reduce-kv (fn [tool k _]
               (if (and (qualified-keyword? k)
                        (let [ns-name (namespace k)]
                          (or (= ns-name "org.clojars.roklenarcic.mcp-server")
                              (str/starts-with? ns-name "org.clojars.roklenarcic.mcp-server."))))
                 (dissoc tool k)
                 tool))
             tool
             tool))

(defn tool->wire
  "Returns the wire descriptor for a registered tool, stripping internal keys
   and `:handler`."
  [tool]
  (dissoc (without-internal-keys tool) :handler))

(defn tools-changed? [old-tools new-tools]
  (and (not= old-tools new-tools)
       (not= (some-> old-tools (update-vals without-internal-keys))
             (some-> new-tools (update-vals without-internal-keys)))))

(defn with-preparation [validator {:keys [inputSchema] :as tool}]
  (if (and (some? validator) (some? inputSchema))
    (assoc tool ::mcp/prepared-input-schema
           {:validator validator
            :schema inputSchema
            :pending (atom (delay (schema/-prepare validator inputSchema)))})
    (dissoc tool ::mcp/prepared-input-schema)))

(defn refresh-preparations [{:keys [params-validator] :as server}]
  (if-let [tools (get-in server [:handlers :tools])]
    (assoc-in server [:handlers :tools] (update-vals tools (partial with-preparation params-validator)))
    server))

(defn- prepare-input [validator input-schema {:keys [pending] :as preparation}]
  (if (and pending
           (identical? validator (:validator preparation))
           (identical? input-schema (:schema preparation)))
    (let [attempt @pending]
      (try
        @attempt
        (catch Exception e
          ;; Only replace the failed attempt; another call may already be retrying it.
          (compare-and-set! pending attempt (delay (schema/-prepare validator input-schema)))
          (throw e))))
    (schema/-prepare validator input-schema)))

(defn validate-arguments
  [validator {:keys [inputSchema ::mcp/prepared-input-schema]} arguments]
  (when (and (some? validator) (some? inputSchema))
    (schema/-validate validator (prepare-input validator inputSchema prepared-input-schema) arguments)))
