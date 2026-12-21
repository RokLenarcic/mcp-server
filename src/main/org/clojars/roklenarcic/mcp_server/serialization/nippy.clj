(ns org.clojars.roklenarcic.mcp-server.serialization.nippy
  "Nippy serialization (optional dependency com.taoensso/nippy, add it to your
   project to use this namespace). The binary output is encoded as unpadded
   base64url so it can be used as a string."
  (:require [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [taoensso.nippy :as nippy])
  (:import (java.util Base64 Base64$Decoder Base64$Encoder)))

(def ^:private ^Base64$Encoder url-encoder (.withoutPadding (Base64/getUrlEncoder)))
(def ^:private ^Base64$Decoder url-decoder (Base64/getUrlDecoder))

(defn- check-opts-map! [opts label]
  (when (and (some? opts) (not (map? opts)))
    (throw (ex-info (str label " must be a map or nil")
                    {:option label :value opts}))))

(defn- resolve-freeze-opts [freeze-opts thaw-opts]
  (check-opts-map! freeze-opts "freeze-opts")
  (check-opts-map! thaw-opts "thaw-opts")
  (let [freeze-has? (contains? freeze-opts :serializable-allowlist)
        thaw-has? (contains? thaw-opts :serializable-allowlist)]
    (when (and freeze-has?
               (not (and thaw-has?
                         (= (:serializable-allowlist freeze-opts)
                            (:serializable-allowlist thaw-opts)))))
      (throw (ex-info (str "Configure :serializable-allowlist in thaw-opts "
                           "(it is applied to both freeze and thaw); "
                           "freeze-opts cannot specify a conflicting allowlist")
                      {:freeze-allowlist (:serializable-allowlist freeze-opts)
                       :thaw-allowlist (if thaw-has?
                                         (:serializable-allowlist thaw-opts)
                                         ::default)})))
    (if thaw-has?
      (constantly (assoc freeze-opts :serializable-allowlist (:serializable-allowlist thaw-opts)))
      #(assoc freeze-opts :serializable-allowlist nippy/*thaw-serializable-allowlist*))))

(defn serde
  "Creates a Nippy Serializer. freeze-opts and thaw-opts are passed to
   nippy/freeze and nippy/thaw. The :serializable-allowlist in thaw-opts
   (or taoensso.nippy/*thaw-serializable-allowlist* when omitted) governs both
   freezing and thawing; passing a conflicting :serializable-allowlist in
   freeze-opts throws an ExceptionInfo. Because Nippy checks only the outer
   class on freeze and the full Java object graph on thaw, an allowlisted
   Serializable class holding disallowed nested objects can still thaw as a
   {:nippy/unthawable ...} map. Only deserialize trusted bytes (or bytes whose
   integrity and origin have already been verified). Base64url provides no
   authentication. Keep Nippy's Java serialization allowlist restrictive: do not
   use permissive :serializable-allowlist values in thaw-opts."
  ([] (serde nil nil))
  ([freeze-opts thaw-opts]
   (let [freeze-opts-fn (resolve-freeze-opts freeze-opts thaw-opts)
         read-fn #(nippy/thaw (.decode url-decoder ^String %) thaw-opts)]
     (with-meta
       (reify ser/Serializer
         (serialize [_ o]
           (.encodeToString url-encoder ^bytes (nippy/freeze o (freeze-opts-fn))))
         (deserialize [_ s]
           (ser/read-value read-fn s)))
       {::ser/format :nippy}))))
