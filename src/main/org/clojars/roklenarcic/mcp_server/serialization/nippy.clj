(ns org.clojars.roklenarcic.mcp-server.serialization.nippy
  "Nippy serialization (optional dependency com.taoensso/nippy, add it to your
   project to use this namespace). The binary output is encoded as unpadded
   base64url so it can be used as a string."
  (:require [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [taoensso.nippy :as nippy])
  (:import (java.util Base64)))

(defn serde
  "Creates a Nippy Serialization. freeze-opts and thaw-opts are passed to
   nippy/freeze and nippy/thaw."
  ([] (serde nil nil))
  ([freeze-opts thaw-opts]
   (reify ser/Serialization
     (serialize [_ o]
       (.encodeToString (.withoutPadding (Base64/getUrlEncoder)) ^bytes (nippy/freeze o freeze-opts)))
     (deserialize [_ s]
       (try (nippy/thaw (.decode (Base64/getUrlDecoder) ^String s) thaw-opts)
            (catch Exception e e))))))
