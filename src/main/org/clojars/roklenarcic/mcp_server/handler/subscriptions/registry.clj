(ns ^:no-doc org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry
  "Indexed subscription listener registry with lock-free reads.

   Writes serialize on a single ReentrantLock. Each index bucket stores a single
   listener directly and promotes to a ConcurrentHashMap keyed by listener `:id`
   when a second listener joins, so joins/leaves are O(1), 1-listener URI keys
   incur no bucket allocation, and fan-out reads run lock-free."
  (:import (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.locks ReentrantLock)
           (java.util.function Consumer)))

(def list-changed
  {:tools ["toolsListChanged" "notifications/tools/list_changed"]
   :prompts ["promptsListChanged" "notifications/prompts/list_changed"]
   :resources ["resourcesListChanged" "notifications/resources/list_changed"]})

(defrecord Registry [^ReentrantLock lock
                     ^ConcurrentHashMap entries
                     ^ConcurrentHashMap by-list-kind
                     ^ConcurrentHashMap by-uri])

(defn with-registry-lock [^Registry reg f]
  (let [^ReentrantLock lock (:lock reg)]
    (.lock lock)
    (try (f reg)
         (finally (.unlock lock)))))

(defn- add-to-index! [^ConcurrentHashMap index index-key listener]
  (let [existing (.get index index-key)]
    (cond
      (nil? existing)
      (.put index index-key listener)

      (instance? ConcurrentHashMap existing)
      (.put ^ConcurrentHashMap existing (:id listener) listener)

      (identical? existing listener)
      nil

      :else
      (let [bucket (ConcurrentHashMap. 4)]
        (.put bucket (:id existing) existing)
        (.put bucket (:id listener) listener)
        (.put index index-key bucket)))))

(defn- remove-from-index! [^ConcurrentHashMap index index-key listener]
  (when-let [existing (.get index index-key)]
    (if (instance? ConcurrentHashMap existing)
      (let [^ConcurrentHashMap bucket existing]
        (when (some? (.remove bucket (:id listener)))
          (when (.isEmpty bucket)
            (.remove index index-key))
          true))
      (when (identical? existing listener)
        (.remove index index-key)
        true))))

(defn- listener-filter [listener]
  (let [flt (:filter listener)]
    (if (instance? clojure.lang.IDeref flt) @flt flt)))

(defn index-add-locked! [^Registry reg key listener]
  (let [^ConcurrentHashMap entries (:entries reg)
        ^ConcurrentHashMap by-list (:by-list-kind reg)
        ^ConcurrentHashMap by-uri (:by-uri reg)
        flt (listener-filter listener)]
    (when-let [prev (.put entries key listener)]
      (when-not (identical? prev listener)
        (let [prev-flt (listener-filter prev)]
          (run! (fn [[kind [filter-key _]]]
                  (when (get prev-flt filter-key)
                    (remove-from-index! by-list kind prev)))
                list-changed)
          (run! #(remove-from-index! by-uri % prev) (get prev-flt "resourceSubscriptions")))))
    (run! (fn [[kind [filter-key _]]]
            (when (get flt filter-key)
              (add-to-index! by-list kind listener)))
          list-changed)
    (run! #(add-to-index! by-uri % listener) (get flt "resourceSubscriptions"))))

(defn index-remove-locked! [^Registry reg key]
  (when-let [listener (.remove ^ConcurrentHashMap (:entries reg) key)]
    (let [^ConcurrentHashMap by-list (:by-list-kind reg)
          ^ConcurrentHashMap by-uri (:by-uri reg)
          flt (listener-filter listener)]
      (run! (fn [[kind [filter-key _]]]
              (when (get flt filter-key)
                (remove-from-index! by-list kind listener)))
            list-changed)
      (run! #(remove-from-index! by-uri % listener) (get flt "resourceSubscriptions")))
    listener))

(defn remove-listener! [^Registry reg key]
  ;; Keys are unique Objects never re-inserted; skip the writer lock if already gone.
  (when (.containsKey ^ConcurrentHashMap (:entries reg) key)
    (with-registry-lock reg #(index-remove-locked! % key))))

(defn remove-subscription! [^Registry reg key [index-name index-key] update-listener!]
  (when (.containsKey ^ConcurrentHashMap (:entries reg) key)
    (with-registry-lock reg
      (fn [^Registry r]
        (when-let [listener (.get ^ConcurrentHashMap (:entries r) key)]
          (when (remove-from-index! (get r index-name) index-key listener)
            (update-listener! listener)))))))

(defn entries-count ^long [^Registry reg]
  (.size ^ConcurrentHashMap (:entries reg)))

(defn listeners
  "Returns a snapshot vector of currently registered listeners."
  [^Registry reg]
  (vec (.values ^ConcurrentHashMap (:entries reg))))

(defn matching-listeners
  "Returns the matching bucket (a single listener or ConcurrentHashMap) for
   `index-name` / `index-key`, or nil."
  [^Registry reg index-name index-key]
  (.get ^ConcurrentHashMap (get reg index-name) index-key))

(defn for-each-listener!
  "Invokes `(f listener)` for each listener in a bucket returned by
   `matching-listeners`. Lock-free and safe under concurrent registry churn."
  [bucket f]
  (when bucket
    (if (instance? ConcurrentHashMap bucket)
      (.forEachValue ^ConcurrentHashMap bucket Long/MAX_VALUE
                     (reify Consumer (accept [_ listener] (f listener))))
      (f bucket))))

(defn drain-all-locked!
  "Runs optional `before-drain-fn` under the registry lock, snapshots all active
   listeners, and clears the registry maps in bulk before releasing the lock."
  [^Registry reg before-drain-fn]
  (with-registry-lock reg
    (fn [^Registry r]
      (when before-drain-fn (before-drain-fn))
      (let [^ConcurrentHashMap entries (:entries r)]
        (if (.isEmpty entries)
          []
          (let [snapshot (vec (.values entries))]
            (.clear entries)
            (.clear ^ConcurrentHashMap (:by-list-kind r))
            (.clear ^ConcurrentHashMap (:by-uri r))
            snapshot))))))
