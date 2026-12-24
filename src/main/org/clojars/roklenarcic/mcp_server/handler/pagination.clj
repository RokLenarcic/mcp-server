(ns org.clojars.roklenarcic.mcp-server.handler.pagination
  "Cursor-based pagination utility for MCP list operations."
  (:require [org.clojars.roklenarcic.mcp-server.core :as c]))

(defn- lower-bound
  "Returns the index of the first element in sorted vector `v` whose `sort-key`
   equals `cursor`, or -1 when absent."
  ^long [v sort-key ^String cursor]
  (let [n (long (count v))]
    (loop [lo 0
           hi n]
      (if (< lo hi)
        (let [mid (unsigned-bit-shift-right (+ lo hi) 1)
              k (get (nth v mid) sort-key)
              cmp (cond
                    (string? k) (.compareTo ^String k cursor)
                    (nil? k) -1
                    :else (compare k cursor))]
          (if (< cmp 0)
            (recur (inc mid) hi)
            (recur lo mid)))
        (if (and (< lo n) (= cursor (get (nth v lo) sort-key)))
          lo
          -1)))))

(defn- paginate-vec [v sort-key cursor ^long page-size]
  (let [n (long (count v))
        start (if (nil? cursor)
                0
                (let [idx (lower-bound v sort-key cursor)]
                  (if (neg? idx) -1 (inc idx))))]
    (cond
      (neg? start) (c/invalid-params "Invalid cursor")
      (>= start n) {:items [] :nextCursor nil}
      :else (let [end (if (<= (- n start) page-size) n (+ start page-size))]
              {:items (if (and (zero? start) (== end n)) v (subvec v start end))
               :nextCursor (when (< end n)
                             (get (nth v (dec end)) sort-key))}))))

(defn- take-page [coll sort-key ^long page-size]
  (if (== page-size Long/MAX_VALUE)
    {:items (vec coll) :nextCursor nil}
    (let [chunk (vec (take (inc page-size) coll))]
      (if (> (count chunk) page-size)
        (let [page (pop chunk)]
          {:items page
           :nextCursor (get (peek page) sort-key)})
        {:items chunk
         :nextCursor nil}))))

(defn paginate
  "Returns {:items [...] :nextCursor string-or-nil} for maps sorted by sort-key.
   A string cursor starts the page after the matching item; nil starts at the
   beginning. Invalid or stale cursors return Invalid Params (-32602).

   page-size must be a positive integer or nil. Nil returns all items and
   rejects any supplied cursor."
  [items sort-key cursor page-size]
  (cond
    (and (some? page-size) (not (pos-int? page-size)))
    (throw (ex-info "page-size must be a positive integer or nil" {:page-size page-size}))

    (and (some? cursor) (not (string? cursor)))
    (c/invalid-params "Invalid cursor")

    (nil? page-size)
    (if (some? cursor)
      (c/invalid-params "Invalid cursor")
      {:items (if (vector? items) items (vec items))
       :nextCursor nil})

    (vector? items)
    (paginate-vec items sort-key cursor (long page-size))

    (nil? cursor)
    (take-page items sort-key (long page-size))

    :else
    (let [after (drop-while #(not= (get % sort-key) cursor) items)]
      (if (seq after)
        (take-page (rest after) sort-key (long page-size))
        (c/invalid-params "Invalid cursor")))))
