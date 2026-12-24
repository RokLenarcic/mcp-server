# Prompts & Completions

Use a prompt to give the user a reusable message template. A completion
handler can suggest values as the user fills in a prompt argument or a
[resource template](resource-lookup.md#resource-templates).

## Prompts

Add a packing-list prompt to the [Quick Start](../README.md#quick-start)
server. In your project's REPL:

```clojure
(require '[weather :refer [srv]]
         '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(defn packing-list [_ {:keys [location]}]
  (str "Check the weather in " location " and suggest what to pack."))

(def packing-prompt
  (server/prompt "packing" packing-list
                 :description "Plan what to pack for a trip"
                 :title "Packing List"
                 :arguments [(server/prompt-arg "location" :required true
                                                :title "Destination"
                                                :description "City to visit")]
                 :_meta {"com.example/category" "travel"}))

(server/add-prompt srv packing-prompt)

(packing-list nil {:location "Oslo"})
;; => "Check the weather in Oslo and suggest what to pack."
```

You can also pass `:prompts [packing-prompt]` to `server/create-server`.
`server/prompt` accepts `:description`, `:arguments`, `:title`, `:_meta`,
and `:icons`. To remove the prompt, call `(server/remove-prompt srv "packing")`.

### Returning messages

The server turns a string into a user message. Use `core/prompt-result`
to include a description or result metadata, or `core/message` to choose
a role explicitly:

```clojure
(core/prompt-result
  [(core/message :user (core/text-content "Check the weather in Oslo."))
   (core/message :assistant "Are you planning a trip?")]
  :description "Travel planning"
  :_meta {"com.example/version" "v2"})
```

`core/prompt-result` also accepts a single string, a content block, or a
vector of strings or blocks. These default to the `:user` role.

## Completions

Register a handler for the prompt by name. `:argument` holds the field name
and partial value. `:context` can contain a map of previously entered string
values under `:arguments`. For example, use `(get-in context [:arguments :country])`
in a multi-field prompt.

```clojure
(require '[clojure.string :as str])

(defn suggest-city [_ {:keys [argument]}]
  (if (= "location" (:name argument))
    (filterv #(str/starts-with? % (:value argument)) ["Bergen" "Oslo" "Paris"])
    []))

(server/add-completion srv (server/completion :prompt "packing" suggest-city))

(suggest-city nil {:argument {:name "location" :value "Os"}})
;; => ["Oslo"]
```

Return a sequence of strings or a full `{:completion {:values [...]}}`
result. Use `core/completion-result` to supply a total or metadata:

```clojure
(core/completion-result ["Oslo"] :total 12 :_meta {:source "cities"})
;; => {:completion {:values ["Oslo"] :total 12 :hasMore true} :_meta {:source "cities"}}
```

The server sends at most 100 suggestions and sets `:hasMore` to `true` when
it truncates a page. For lazy sequences, the builder and sequence shorthand
check for a 101st suggestion and omit the total if the sequence continues.
Pass `:total` if you already know the count.

For a resource template, use `:resource` and the template URI
instead of `:prompt` and the prompt name:

```clojure
(server/add-completion srv
  (server/completion :resource "weather://forecast/{location}" suggest-city))
```

Use `:completions` for initial registrations. A targeted handler takes
precedence over the fallback set via `:default-completion-handler` or
`(server/set-completion-handler srv suggest-city)`. Remove a target with
`(server/remove-completion srv :prompt "packing")` and clear the fallback
with `(server/set-completion-handler srv nil)`.
