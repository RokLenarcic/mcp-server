(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.common
  (:require [clojure.string :as str]
            [org.clojars.roklenarcic.mcp-schema :as schema]))

(defn ident->string ^String [x]
  (if-let [ns-name (namespace x)]
    (str ns-name "/" (name x))
    (name x)))

(defn key->string ^String [k]
  (cond
    (string? k) k
    (ident? k) (ident->string k)
    :else (str k)))

(defn check-finite! [x]
  (when-not (if (instance? Double x)
              (Double/isFinite ^Double x)
              (Float/isFinite ^Float x))
    (throw (ex-info "Non-finite number cannot be represented in JSON" {:value x})))
  x)

(defn array-like? [x]
  (or (sequential? x) (set? x) (and (some? x) (.isArray (class x)))))

(defn unsupported-value! [x]
  (throw (ex-info (str "Unsupported JSON value: " (type x)) {:value x})))

(defn check-schema! [errors]
  (when (seq errors)
    (throw (ex-info (str "Invalid JSON Schema: " (str/join "; " errors))
                    {::schema-errors errors}))))

(defn validator [compile-schema validate-data]
  (reify schema/SchemaValidator
    (-prepare [_ schema] (compile-schema schema))
    (-validate [_ prepared-schema data] (validate-data prepared-schema data))))
