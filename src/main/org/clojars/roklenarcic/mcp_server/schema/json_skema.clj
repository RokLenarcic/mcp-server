(ns org.clojars.roklenarcic.mcp-server.schema.json-skema
  "Adapter for com.github.erosb/json-sKema.

  Add to your deps.edn:
    com.github.erosb/json-sKema {:mvn/version \"0.33.0\"}

  Usage:
    (require '[org.clojars.roklenarcic.mcp-server.schema.json-skema :as skema])
    (server/create-server {... :params-validator (skema/validator)})"
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-server.schema.common :as common])
  (:import (clojure.lang BigInt Ratio)
           (com.github.erosb.jsonsKema IJsonValue JsonArray JsonBoolean JsonNull JsonNumber
                                       JsonObject JsonPointer JsonString PrepopulatedSchemaClient
                                       SchemaClient SchemaLoader SchemaLoaderConfig SourceLocation
                                       ValidationFailure Validator)
           (java.net URI)
           (java.util ArrayList Collections LinkedHashMap)))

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

(def ^:private ^JsonPointer root-pointer
  (JsonPointer. (Collections/emptyList)))

(def ^:private ^URI empty-uri (URI/create ""))

(defn- location ^SourceLocation [^JsonPointer ptr]
  (SourceLocation. 0 0 ptr empty-uri))

(defn- normalize-number ^Number [x]
  (cond
    (instance? BigInt x) (.toBigInteger ^BigInt x)
    (instance? Double x) (if (Double/isFinite ^Double x)
                           x
                           (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    (instance? Float x) (if (Float/isFinite ^Float x)
                          x
                          (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
    (instance? Ratio x) (double x)
    :else x))

(defn- clj->json-value ^IJsonValue [x ^JsonPointer ptr]
  (let [loc (location ptr)]
    (cond
      (nil? x) (JsonNull. loc)
      (boolean? x) (JsonBoolean. (boolean x) loc)
      (string? x) (JsonString. ^String x loc)
      (ident? x) (JsonString. (common/ident->string x) loc)
      (number? x) (JsonNumber. (normalize-number x) loc)
      (map? x)
      (let [props (LinkedHashMap.)]
        (reduce-kv (fn [^LinkedHashMap m k v]
                     (let [ks (common/key->string k)
                           child-ptr (.plus ptr ks)]
                       (.put m (JsonString. ks (location child-ptr))
                             (clj->json-value v child-ptr))
                       m))
                   props x)
        (JsonObject. props loc))
      (or (sequential? x) (set? x))
      (let [elems (ArrayList.)]
        (loop [i 0, xs (seq x)]
          (when xs
            (.add elems (clj->json-value (first xs) (.plus ptr (str i))))
            (recur (inc i) (next xs))))
        (JsonArray. elems loc))
      (.isArray (class x))
      (clj->json-value (seq x) ptr)
      :else (throw (ex-info (str "Unsupported JSON value: " (type x)) {:value x})))))

(defn validator
  "Creates a SchemaValidator backed by com.github.erosb/json-sKema.

  Uses Draft 2020-12. Only in-document references and bundled metaschemas are
  available; external schemas are never fetched. Converts Clojure schema and
  argument data directly to json-sKema IJsonValue nodes."
  []
  (common/validator
   (fn [schema]
     (let [schema-val (clj->json-value schema root-pointer)]
       (when-let [failure (.validate (Validator/forSchema @meta-schema) schema-val)]
         (common/check-schema! (collect-errors failure)))
       (load-schema schema-val)))
   (fn [compiled data]
     ;; Validation mutates the visitor, so reuse the schema, not the visitor.
     (when-let [failure (.validate (Validator/forSchema compiled) (clj->json-value data root-pointer))]
       (collect-errors failure)))))
