(ns org.clojars.roklenarcic.mcp-server.serialization.nippy
  "Nippy serialization (optional dependency com.taoensso/nippy, add it to your
   project to use this namespace). The binary output is encoded as unpadded
   base64url so it can be used as a string."
  (:require [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [taoensso.nippy :as nippy])
  (:import (java.util Base64 Base64$Decoder Base64$Encoder)))

(def ^:private ^Base64$Encoder url-encoder (.withoutPadding (Base64/getUrlEncoder)))
(def ^:private ^Base64$Decoder url-decoder (Base64/getUrlDecoder))

(defn serde
  "Creates a Nippy Serializer. freeze-opts and thaw-opts are passed to
   nippy/freeze and nippy/thaw. Only deserialize trusted bytes (or bytes whose
   integrity and origin have already been verified). Base64url provides no
   authentication. Keep Nippy's Java serialization allowlist restrictive:
   do not use permissive :serializable-allowlist values in thaw-opts."
  ([] (serde nil nil))
  ([freeze-opts thaw-opts]
   (let [read-fn #(nippy/thaw (.decode url-decoder ^String %) thaw-opts)]
     (with-meta
       (reify ser/Serializer
         (serialize [_ o]
           (.encodeToString url-encoder ^bytes (nippy/freeze o freeze-opts)))
         (deserialize [_ s]
           (ser/read-value read-fn s)))
       {::ser/format :nippy}))))
