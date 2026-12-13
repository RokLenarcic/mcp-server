(ns org.clojars.roklenarcic.mcp-server.schema.json-skema
  "Adapter for com.github.erosb/json-sKema.

  Add to your deps.edn:
    com.github.erosb/json-sKema {:mvn/version \"0.33.0\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema])
    (server/create-server {:server-info info :serde serde :params-validator (skema/validator)})"
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.schema.common :as common])
  (:import (com.github.erosb.jsonsKema IJsonValue JsonParser PrepopulatedSchemaClient SchemaClient
                                       SchemaLoader SchemaLoaderConfig ValidationFailure Validator)
           (java.net URI)))

(def ^:private ^SchemaClient offline-client
  (let [bundled (PrepopulatedSchemaClient.
                 (reify SchemaClient
                   (get [_ uri]
                     (throw (ex-info (str "External JSON Schema URI is not allowed: " uri)
                                     {:uri uri}))))
                 {})]
    (reify SchemaClient
      (get [_ uri]
        ;; The bundled metaschemas are keyed by URI without an empty fragment.
        (.get bundled (if (= "" (.getRawFragment uri))
                        (URI/create (str/replace (str uri) #"#\z" ""))
                        uri))))))

(def ^:private ^SchemaLoaderConfig loader-config (SchemaLoaderConfig. offline-client))

(defn- load-schema [^IJsonValue schema]
  (.load (SchemaLoader. schema loader-config)))

(def ^:private meta-schema
  (delay (load-schema (.getParsed offline-client (URI/create "https://json-schema.org/draft/2020-12/schema")))))

(defn- collect-errors
  "Recursively collects all leaf-level error messages from a ValidationFailure."
  [^ValidationFailure failure]
  (let [causes (.getCauses failure)]
    (if (empty? causes)
      [(str (.. failure getInstance getLocation getPointer) ": " (.getMessage failure))]
      (into [] (mapcat collect-errors causes)))))

(defn validator
  "Creates a SchemaValidator backed by com.github.erosb/json-sKema.

  Uses Draft 2020-12. Only in-document references and bundled metaschemas are
  available; external schemas are never fetched. The session's JSONSerialization
  instance is used to convert the schema and arguments to JSON strings."
  []
  (common/validator
   (fn [^String schema-json]
     (let [schema-val (.parse (JsonParser. schema-json))]
       (when-let [failure (.validate (Validator/forSchema @meta-schema) schema-val)]
         (common/check-schema! (collect-errors failure)))
       (load-schema schema-val)))
   (fn [compiled ^String data-json]
      ;; Validation mutates the visitor, so reuse the schema, not the visitor.
     (when-let [failure (.validate (Validator/forSchema compiled) (.parse (JsonParser. data-json)))]
       (collect-errors failure)))))
