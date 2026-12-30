(ns ^:no-doc org.clojars.roklenarcic.mcp-server.schema.harrel.nodes
  (:require [org.clojars.roklenarcic.mcp-server.schema.common :as common]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser])
  (:import (dev.harrel.jsonschema JsonNode JsonNodeFactory SimpleType)
           (java.math BigDecimal)
           (java.net URI)
           (java.util ArrayList LinkedHashMap)
           (java.util.function BiFunction)))

;; Harrel looks up schema pointers by the literal URI fragment. Use the same
;; encoding for schema keys and decoded references, but keep instance paths plain.
(defn encode-fragment ^String [^String fragment]
  (.getRawFragment (URI. nil nil fragment)))

(defn- schema-pointer-token [^String key]
  (encode-fragment (JsonNode/encodeJsonPointer key)))

;; Harrel retains instance pointers in annotations as well as errors. Bound
;; the sum of rendered lengths, not the number or size of the input nodes.
(def max-instance-pointer-chars (* 4 1024 1024))

;; Check the whole input, even when the schema never visits a subtree. Own the
;; containers so we can replace their entries with nodes on first access.
(defn- normalize [x]
  (cond
    ;; Integers are already exact. Convert to BigInteger only for asInteger.
    (or (nil? x) (boolean? x) (string? x) (ident? x) (integer? x)) x
    (number? x) (common/canonical-number x)
    (map? x)
    (reduce-kv (fn [^LinkedHashMap m k v]
                 (let [ks (common/key->string k)]
                   ;; JSON null is stored as nil until the node is requested.
                   (when (.containsKey m ks) (common/duplicate-key! ks))
                   (.put m ks (normalize v))
                   m))
               (LinkedHashMap.) x)
    (common/array-like? x)
    (reduce (fn [^ArrayList a v]
              (.add a (normalize v))
              a)
            (if (counted? x) (ArrayList. (count x)) (ArrayList.)) x)
    :else (common/unsupported-value! x)))

(defn- node-type ^SimpleType [x]
  (cond
    (nil? x) SimpleType/NULL
    (boolean? x) SimpleType/BOOLEAN
    (integer? x) SimpleType/INTEGER
    (instance? BigDecimal x) SimpleType/NUMBER
    (instance? LinkedHashMap x) SimpleType/OBJECT
    (instance? ArrayList x) SimpleType/ARRAY
    :else SimpleType/STRING))

(declare render-pointer wrap-array! wrap-object!)

;; An instance tree belongs to one synchronous validation. A node doubles as
;; its path segment; array indices stay primitive until a pointer is needed.
;; Schema trees are expanded fully before sharing them between threads.
(deftype Node [x t parent ^String token ^int index remaining
               ^:unsynchronized-mutable pointer ^:unsynchronized-mutable expanded]
  JsonNode
  (getJsonPointer [this]
    (when-not pointer (set! pointer (render-pointer this)))
    pointer)
  (getNodeType [_] t)
  (asBoolean [_] (boolean x))
  ;; Harrel also calls asString to print scalar const/enum errors.
  (asString [_] (if (ident? x) (common/ident->string x) (String/valueOf ^Object x)))
  (asInteger [_] (biginteger x))
  (asNumber [_] (bigdec x))
  (asArray [this]
    (when-not expanded
      (wrap-array! this x)
      (set! expanded true))
    x)
  (asObject [this]
    (when-not expanded
      (wrap-object! this x)
      (set! expanded true))
    x))

(defn- check-limit! [^long length ^long limit]
  (when (> length limit)
    (throw (ex-info "Tool arguments exceed the Harrel instance path limit" {:type ::pointer-limit}))))

(defn- append-path! [^Node node ^StringBuilder out ^long limit]
  (when-let [parent (.-parent node)]
    (append-path! parent out limit)
    (.append out \/)
    (if-let [^String token (.-token node)]
      (do
        (check-limit! (+ (.length out) (.length token)) limit)
        (.append out token))
      (.append out (.-index node)))))

(defn- render-pointer ^String [^Node node]
  (let [remaining (.-remaining node)
        out (StringBuilder.)]
    (append-path! node out @remaining)
    (check-limit! (.length out) @remaining)
    (vswap! remaining - (.length out))
    (.toString out)))

(defn- schema-node ^Node [x ptr]
  (let [t (node-type x)
        node (Node. x t nil nil 0 nil ptr false)]
    (cond
      (= t SimpleType/OBJECT) (.asObject node)
      (= t SimpleType/ARRAY) (.asArray node))
    node))

(defn- wrap-array! [^Node parent ^ArrayList xs]
  (dotimes [i (.size xs)]
    (let [v (.get xs i)]
      (.set xs i (if-let [remaining (.-remaining parent)]
                   (Node. v (node-type v) parent nil i remaining nil false)
                   (schema-node v (str (.getJsonPointer parent) "/" i)))))))

(defn- wrap-object! [^Node parent ^LinkedHashMap m]
  (.replaceAll m
               (reify BiFunction
                 (apply [_ k v]
                   (if-let [remaining (.-remaining parent)]
                     (Node. v (node-type v) parent (JsonNode/encodeJsonPointer k) 0 remaining nil false)
                     (schema-node v (str (.getJsonPointer parent) "/" (schema-pointer-token k))))))))

(def ^JsonNode probe-node (schema-node nil ""))

(defn- node-factory ^JsonNodeFactory [serde root-node]
  (reify JsonNodeFactory
    (wrap [_ obj]
      (if (instance? JsonNode obj) obj (root-node (normalize obj))))
    (create [this raw]
      (.wrap this (ser/deserialize serde raw)))))

(defn schema-factory ^JsonNodeFactory [serde]
  (node-factory serde #(schema-node % "")))

(defn instance-factory ^JsonNodeFactory [serde]
  (node-factory serde #(Node. % (node-type %) nil nil 0 (volatile! max-instance-pointer-chars) "" false)))
