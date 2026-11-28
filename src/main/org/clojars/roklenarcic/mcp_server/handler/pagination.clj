(ns org.clojars.roklenarcic.mcp-server.handler.pagination
  "Cursor-based pagination utility for MCP list operations.")

(defn paginate
  "Paginate a collection of items using cursor-based pagination.

   Parameters:
   - items: a seq of maps, already sorted by sort-key
   - sort-key: keyword to extract the cursor value from each item (e.g. :name, :uri)
   - cursor: the cursor string from the client (or nil for first page)
   - page-size: positive int or nil. When nil, returns all items with nextCursor nil.

   Returns: {:items [...] :nextCursor <string-or-nil>}

   Behaviour:
   - When page-size is nil: returns all items, nextCursor nil.
   - When cursor is nil or stale: returns first page-size items.
   - When cursor matches a sort-key value: returns page-size items AFTER that item,
     which may be none when that item was the last one.
   - Throws when page-size is not a positive integer or nil."
  [items sort-key cursor page-size]
  (cond
    (nil? page-size)
    {:items (vec items) :nextCursor nil}

    (not (pos-int? page-size))
    (throw (ex-info "page-size must be a positive integer or nil" {:page-size page-size}))

    :else
    (let [after (when cursor
                  (drop-while #(not= (get % sort-key) cursor) items))
          items (if (seq after) (rest after) items)
          page  (vec (take page-size items))]
      {:items page
       :nextCursor (when (seq (drop page-size items))
                     (get (peek page) sort-key))})))
