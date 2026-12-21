(ns user
  (:require [clojure.tools.logging :as logging]
            [clojure.tools.logging.impl :as log-impl])
  (:import (java.util.logging Level Logger SimpleFormatter)))
(System/setProperty "java.util.logging.SimpleFormatter.format" "[%4$-7s] %3$s: %5$s %n")

(alter-var-root #'logging/*logger-factory*
                (fn [_] (log-impl/jul-factory)))

(let [root (Logger/getLogger "")]
  (.setLevel root Level/FINEST)
  (when-let [handler (first (.getHandlers root))]
    (.setFormatter handler (SimpleFormatter.))
    (.setLevel handler Level/FINEST)))

(println "Dev loaded")
