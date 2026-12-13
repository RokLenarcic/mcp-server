(ns org.clojars.roklenarcic.mcp-server.serialization.nippy
  "Nippy serialization (optional dependency com.taoensso/nippy, add it to your
   project to use this namespace). The binary output is encoded as unpadded
   base64url so it can be used as a string."
  (:require [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [taoensso.nippy :as nippy])
  (:import (java.util Base64)))

(defn serde
  "Creates a Nippy Serializer. freeze-opts and thaw-opts are passed to
   nippy/freeze and nippy/thaw. Only deserialize trusted bytes (or bytes whose
   integrity and origin have already been verified). Base64url provides no
   authentication. Keep Nippy's Java serialization allowlist restrictive:
   do not use permissive :serializable-allowlist values in thaw-opts."
  ([] (serde nil nil))
  ([freeze-opts thaw-opts]
   (with-meta
     (reify ser/Serializer
       (serialize [_ o]
         (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) ^bytes (nippy/freeze o freeze-opts)))
       (deserialize [_ s]
         (ser/read-value #(nippy/thaw (.decode (Base64/getUrlDecoder) ^String %) thaw-opts) s)))
     {::ser/format :nippy})))
