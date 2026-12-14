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
  (let [n (long (count v))]
    (if (nil? cursor)
      (if (<= n page-size)
        {:items v :nextCursor nil}
        {:items (subvec v 0 page-size)
         :nextCursor (get (nth v (dec page-size)) sort-key)})
      (let [idx (lower-bound v sort-key cursor)]
        (if (neg? idx)
          (c/invalid-params "Invalid cursor")
          (let [start (inc idx)]
            (if (>= start n)
              {:items [] :nextCursor nil}
              (let [remaining (- n start)
                    end (if (<= remaining page-size) n (+ start page-size))]
                {:items (subvec v start end)
                 :nextCursor (when (< end n)
                               (get (nth v (dec end)) sort-key))}))))))))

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
  "Paginate a collection of items using cursor-based pagination.

   Parameters:
   - items: a seq or vector of maps, already sorted by sort-key
   - sort-key: keyword to extract the cursor value from each item (e.g. :name, :uri)
   - cursor: the cursor string from the client (or nil for first page)
   - page-size: positive int or nil. When nil, returns all items with nextCursor nil.

   Returns: {:items [...] :nextCursor <string-or-nil>}, or a JSON-RPC Invalid
   Params (-32602) error when cursor is invalid or stale.

   Behaviour:
   - Throws when page-size is not a positive integer or nil.
   - When cursor is non-nil and not a string, or pagination is disabled
     (page-size is nil), returns Invalid Params (-32602).
   - When page-size is nil and cursor is nil: returns all items, nextCursor nil.
   - When cursor is nil: returns first page-size items.
   - When cursor matches a sort-key value: returns page-size items AFTER that item,
     which may be none when that item was the last one.
   - When cursor does not match any item: returns Invalid Params (-32602)."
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
