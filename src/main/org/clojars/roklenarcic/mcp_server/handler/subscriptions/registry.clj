(ns ^:no-doc org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry
  "Indexed subscription listener registry with lock-free reads.

   Writes serialize on a single ReentrantLock. List kinds (keywords) and resource
   URIs (strings) share one index. Each bucket is a persistent map of listener
   IDs to listeners, so a single lookup snapshots membership at publication."
  (:require [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.locks ReentrantLock)))

(def ^:private list-changed-filters
  {:tools "toolsListChanged"
   :prompts "promptsListChanged"
   :resources "resourcesListChanged"})

(defrecord Registry [^ReentrantLock lock
                     ^ConcurrentHashMap entries
                     ^ConcurrentHashMap index])

(defn registry []
  (->Registry (ReentrantLock.) (ConcurrentHashMap.) (ConcurrentHashMap.)))

(defn- for-each-subscription! [{:keys [accepted]} f]
  (let [filters @accepted]
    (doseq [[kind filter-key] list-changed-filters
            :when (get filters filter-key)]
      (f kind))
    (run! f (get filters "resourceSubscriptions"))))

(defn index-add-locked!
  "Register a fresh listener while holding the registry lock."
  [{:keys [^ConcurrentHashMap entries ^ConcurrentHashMap index]} {:keys [id] :as listener}]
  (.put entries id listener)
  ;; Reuse one immutable bucket even when thousands of URIs have no other listeners.
  (let [singleton {id listener}]
    (for-each-subscription!
     listener
     (fn [k]
       (.put index k (if-let [bucket (.get index k)]
                       (assoc bucket id listener)
                       singleton))))))

(defn- remove-from-index! [^ConcurrentHashMap index k id]
  (let [bucket (.get index k)]
    (when (contains? bucket id)
      (if (= 1 (count bucket))
        (.remove index k)
        (.put index k (dissoc bucket id)))
      true)))

(defn remove-listener! [{:keys [lock ^ConcurrentHashMap entries index]} id]
  ;; Keys are unique Objects never re-inserted; skip the writer lock if already gone.
  (when (.containsKey entries id)
    (util/with-lock lock
      (when-let [listener (.remove entries id)]
        (for-each-subscription! listener #(remove-from-index! index % id))
        listener))))

(defn- without-subscription [accepted k]
  (if (keyword? k)
    (dissoc accepted (list-changed-filters k))
    (update accepted "resourceSubscriptions" disj k)))

;; Unsubscribe affects future registry matches only. A publisher that already
;; matched this listener may still be waiting on its fan-out executor or mailbox.
;; Don't recheck membership at enqueue or evict pending events: delivery timing
;; isn't an unsubscribe boundary. Only closing the stream can drop its backlog.
(defn remove-subscription! [{:keys [lock ^ConcurrentHashMap entries index]} id k]
  (util/with-lock lock
    (when-let [listener (.get entries id)]
      (when (remove-from-index! index k id)
        (vswap! (:accepted listener) without-subscription k)))))

(defn entries-count ^long [^Registry reg]
  (.size ^ConcurrentHashMap (:entries reg)))

(defn listeners
  "Returns a snapshot vector of currently registered listeners."
  [^Registry reg]
  (vec (.values ^ConcurrentHashMap (:entries reg))))

(defn matching-listeners
  "Returns the membership snapshot for a list kind or resource URI, or nil."
  [^Registry reg k]
  (.get ^ConcurrentHashMap (:index reg) k))

(defn drain-all!
  "Detach all listeners under the registry lock for completion outside it."
  [^Registry reg]
  (util/with-lock (:lock reg)
    (let [snapshot (listeners reg)]
      (.clear ^ConcurrentHashMap (:entries reg))
      (.clear ^ConcurrentHashMap (:index reg))
      snapshot)))
