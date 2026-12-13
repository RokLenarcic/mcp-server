(ns ^:no-doc org.clojars.roklenarcic.mcp-server.handler.subscriptions.registry
  "Indexed subscription listener registry with lock-free read snapshots.

   Writes serialize on a single ReentrantLock and publish immutable `Object[]`
   bucket snapshots into ConcurrentHashMaps so fan-out reads are lock-free,
   allocation-free, and never block concurrent publishers or churn."
  (:import (java.util Arrays)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.locks ReentrantLock)))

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

(defn- append-listener
  ^objects [^objects arr listener]
  (if (nil? arr)
    (let [next-arr (object-array 1)]
      (aset next-arr 0 listener)
      next-arr)
    (let [len (alength arr)
          next-arr (Arrays/copyOf arr (inc len))]
      (aset next-arr len listener)
      next-arr)))

(defn- index-of-listener
  ^long [^objects arr listener]
  (let [len (alength arr)]
    (loop [i 0]
      (cond
        (>= i len) -1
        (identical? listener (aget arr i)) i
        :else (recur (inc i))))))

(defn- remove-from-array
  [^objects arr listener]
  (let [idx (index-of-listener arr listener)]
    (if (neg? idx)
      arr
      (let [len (alength arr)]
        (when (> len 1)
          (let [next-arr (object-array (dec len))]
            (when (pos? idx)
              (System/arraycopy arr 0 next-arr 0 idx))
            (let [tail (- len idx 1)]
              (when (pos? tail)
                (System/arraycopy arr (inc idx) next-arr idx tail)))
            next-arr))))))

(defn- add-to-index! [^ConcurrentHashMap index index-key listener]
  (.put index index-key (append-listener (.get index index-key) listener)))

(defn- remove-from-index! [^ConcurrentHashMap index index-key listener]
  (when-let [^objects arr (.get index index-key)]
    (let [next-arr (remove-from-array arr listener)]
      (when-not (identical? arr next-arr)
        (if next-arr
          (.put index index-key next-arr)
          (.remove index index-key))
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
  "Returns an immutable `Object[]` snapshot of matching listeners, or nil."
  ^objects [^Registry reg index-name index-key]
  (.get ^ConcurrentHashMap (get reg index-name) index-key))

(defn snapshot-locked!
  "Runs optional `before-snapshot-fn` under the registry lock, then returns
   a vector snapshot of all active listeners."
  [^Registry reg before-snapshot-fn]
  (with-registry-lock reg
    (fn [^Registry r]
      (when before-snapshot-fn (before-snapshot-fn))
      (vec (.values ^ConcurrentHashMap (:entries r))))))
