(ns org.clojars.roklenarcic.mcp-server.handler.pagination
  "Cursor-based pagination utility for MCP list operations."
  (:require [org.clojars.roklenarcic.mcp-server.core :as c]))

(defn paginate
  "Paginate a collection of items using cursor-based pagination.

   Parameters:
   - items: a seq of maps, already sorted by sort-key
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
      {:items (vec items) :nextCursor nil})

    (nil? cursor)
    (let [page (vec (take page-size items))]
      {:items page
       :nextCursor (when (seq (drop page-size items))
                     (get (peek page) sort-key))})

    :else
    (let [after (drop-while #(not= (get % sort-key) cursor) items)]
      (if (seq after)
        (let [remaining (rest after)
              page (vec (take page-size remaining))]
          {:items page
           :nextCursor (when (seq (drop page-size remaining))
                         (get (peek page) sort-key))})
        (c/invalid-params "Invalid cursor")))))
