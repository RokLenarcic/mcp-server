(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.harrel.nodes
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (dev.harrel.jsonschema JsonNode JsonNodeFactory SimpleType)
           (java.math BigDecimal)
           (java.net URI)
           (java.util LinkedHashMap)))

;; Harrel looks up schema pointers by the literal URI fragment. Use the same
;; encoding for schema keys and decoded references, but keep instance paths plain.
(defn encode-fragment ^String [^String fragment]
  (.getRawFragment (URI. nil nil fragment)))

(defn- schema-pointer-token [^String key]
  (encode-fragment (JsonNode/encodeJsonPointer key)))

(defn- node-type ^SimpleType [x]
  (cond
    (nil? x) SimpleType/NULL
    (boolean? x) SimpleType/BOOLEAN
    (or (string? x) (ident? x)) SimpleType/STRING
    (integer? x) SimpleType/INTEGER
    (instance? BigDecimal x) SimpleType/NUMBER
    (map? x) SimpleType/OBJECT
    (common/array-like? x) SimpleType/ARRAY
    :else (common/unsupported-value! x)))

(declare wrap-node)

(defn- object-children [x ptr encode-token]
  (reduce-kv (fn [m k v]
               (let [ks (common/key->string k)
                     child (wrap-node v (str ptr "/" (encode-token ks)) encode-token)]
                 (common/put-child! m ks child ks)))
             (LinkedHashMap.) x))

(defn- wrap-node ^JsonNode [x ^String ptr encode-token]
  (let [x (if (number? x) (common/canonical-number x) x)
        t (node-type x)
        children (cond
                   (= t SimpleType/OBJECT) (object-children x ptr encode-token)
                   (= t SimpleType/ARRAY) (common/array-children x #(wrap-node %2 (str ptr "/" %1) encode-token)))]
    (reify JsonNode
      (getJsonPointer [_] ptr)
      (getNodeType [_] t)
      (asBoolean [_] (boolean x))
      ;; Harrel also calls asString to print scalar const/enum errors.
      (asString [_] (if (ident? x) (common/ident->string x) (String/valueOf ^Object x)))
      (asInteger [_] x)
      (asNumber [_] (bigdec x))
      (asArray [_] children)
      (asObject [_] children))))

(def ^JsonNode probe-node (wrap-node nil "" JsonNode/encodeJsonPointer))

(defn- node-factory ^JsonNodeFactory [serde encode-token]
  (reify JsonNodeFactory
    (wrap [_ obj]
      (if (instance? JsonNode obj) obj (wrap-node obj "" encode-token)))
    (create [this raw]
      (.wrap this (ser/deserialize serde raw)))))

(defn schema-factory ^JsonNodeFactory [serde]
  (node-factory serde schema-pointer-token))

(defn instance-factory ^JsonNodeFactory [serde]
  (node-factory serde JsonNode/encodeJsonPointer))
