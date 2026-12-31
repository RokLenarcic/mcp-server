# Tools, Schemas & Results

A tool pairs a name and a description of its inputs with a Clojure function.
The client uses the schema to construct the call. **Server-side schema validation
is [opt-in](#tool-parameter-validation).**

## Register a tool

These examples use the `weather` namespace from the [Quick Start](../README.md#quick-start).
In a REPL, load the server and add the `core` and `server` aliases:

```clojure
(require '[weather :refer [srv get-weather location-schema]]
         '[org.clojars.roklenarcic.mcp-server.core :as core]
         '[org.clojars.roklenarcic.mcp-server.server :as server])

(def tool
  (server/tool "get_current_weather" location-schema get-weather
               :description "Get a mock forecast for a city"
               :title "Current Weather"
               :annotations (server/tool-annotations :read-only-hint true)
               :_meta {"com.example/cost-tier" "free"}))

(server/add-tool srv tool)
```

Pass `:tools [tool]` to `server/create-server` at startup, or use `server/add-tool`
to add or replace a tool by name at runtime. Remove it with
`(server/remove-tool srv "get_current_weather")`. Both operations return the
server and [notify subscribed clients](subscriptions.md#automatic--manual-notifications).
Changes apply to [existing and future sessions](session.md#live-configuration-and-registrations).

`server/tool` accepts these optional keyword arguments:

| Option | Purpose |
|---|---|
| `:description` | Explain what the tool does and when to use it. |
| `:title` | Human-readable display name, preferred over `name`. |
| `:annotations` | Optional display `:title` and advisory hints from `server/tool-annotations`: `:read-only-hint`, `:destructive-hint`, `:idempotent-hint`, `:open-world-hint`. |
| `:output-schema` | Describe the `:structuredContent` in a [structured result](#structured-tool-output). |
| `:_meta` | Attach [metadata](handlers.md#titles-and-metadata) to the tool definition. |
| `:icons` | Vector of icon maps built with `server/icon`. |

Top-level tool keywords in the `org.clojars.roklenarcic.mcp-server` namespace
and its dotted subnamespaces are reserved for server runtime data. `tools/list`
omits those keys and preserves nested schema and metadata maps.

## Tool schemas

`server/tool` and `server/add-tool` require a JSON Schema map for `:inputSchema`,
even when argument validation is disabled. MCP requires `"type": "object"` at
the root. If omitted, the library adds `:type "object"` alongside any existing
keywords, including `:$ref`. Use `:type` or `"type"`. The symbol `'type` is
normalized to `:type`. Supplying more than one spelling or a value other
than `"object"` is rejected. `tools/list` and the argument validator use the
same normalized schema.

For a tool with no arguments, use `(server/obj-schema nil {} [])`.
A tool that takes coordinates could use:

```clojure
{:type "object"
 :description "Location as coordinates"
 :properties {:longitude {:type "number" :minimum -180 :maximum 180}
              :latitude {:type "number" :minimum -90 :maximum 90}}
 :required ["longitude" "latitude"]}
```

Use JSON Schema names such as `:exclusiveMinimum` and `:additionalProperties`
directly. The `server` helpers build the same maps and compose for nested inputs:

```clojure
(def coordinates
  (server/obj-schema "Location as coordinates"
                     {:longitude (server/num-schema nil -180 180 nil nil nil)
                      :latitude (server/num-schema nil -90 90 nil nil nil)}
                     ["longitude" "latitude"]))

(server/obj-schema nil {:location coordinates} ["location"])
```

### HTTP header mirroring

For modern HTTP, `server/mcp-header` tells the client to mirror a string,
integer, or boolean argument in an `Mcp-Param-*` header. For example, a router
can read `Mcp-Param-Region` without parsing the request body:

```clojure
(server/obj-schema nil
                   {:region (server/mcp-header (server/str-schema "Region" nil) "Region")}
                   ["region"])
```

The client must still send the argument in the body. See the
[working HTTP request](../examples/README.md#modern-discover-and-call-without-a-session)
for an example using `Mcp-Param-City`.

## Tool parameter validation

We recommend **NetworkNT** on Java 17+. In our tests, it was usually the
fastest adapter and allocated the least memory when reporting many errors.
Choose **Harrel** if you want to avoid a Jackson dependency.

To check arguments before calling your handler, add a validator dependency
to your project and pass `:params-validator` to `server/create-server` or
`server/configure!`. For example, with NetworkNT:

```clojure
;; Add com.networknt/json-schema-validator {:mvn/version "3.0.9"} to :deps.
(require '[org.clojars.roklenarcic.mcp-server.schema.networknt :as networknt])
(server/configure! srv {:params-validator (networknt/validator)})
```

Now calling `get_current_weather` with `{}` returns a tool result with
`:isError true` and a text explanation because `location` is required.
The handler never runs. Unknown tools and non-object arguments still return
JSON-RPC `-32602` (`Invalid Params`).
Calling `get-weather` directly at the REPL bypasses this check.

The server reports up to 10 argument errors, with at most 1,024 UTF-16 code
units per error and 4,096 for the complete diagnostic. Long paths are
abbreviated to keep the failing field and reason visible. If more errors
exist, the message ends with `Additional validation errors omitted.` These
limits also apply to custom validators and the validation failure debug log.
Schema preparation errors retain their full details.

| Adapter | Dependency | Setup |
|---|---|---|
| NetworkNT (Java 17+) | `com.networknt/json-schema-validator {:mvn/version "3.0.9"}` | `schema.networknt/validator` |
| json-sKema | `com.github.erosb/json-sKema {:mvn/version "0.33.0"}` | `schema.json-skema/validator` |
| Harrel (no Jackson) | `dev.harrel/json-schema {:mvn/version "1.9.1"}` | `schema.harrel/validator` takes your JSON serializer as its argument. |

The namespaces above are relative to `org.clojars.roklenarcic.mcp-server`.

All three adapters support **JSON Schema Draft 2020-12 only**. Omit `$schema`
or set it to `https://json-schema.org/draft/2020-12/schema` (a trailing `#`
is accepted). Other dialects fail during schema preparation. `format` is
an annotation: for example, `{:format "email"}` does not reject an invalid
address. Use a [custom validator](#custom-validators) for another dialect.

Put reusable schemas in `$defs`. A `$ref` into a custom container is not
portable: json-sKema can ignore a `$schema` declaration there. The adapters
convert maps directly to native validator nodes and only resolve in-document
references and bundled metaschemas (no network, file, or classpath fetches).
The server prepares a schema on the first call and reuses it while the tool
and validator remain registered. The adapters report invalid arguments with
JSON Pointer details; schema or validator failures return `-32603`.

json-sKema compares `minimum`/`maximum` bounds via `double`, which loses
precision for integers above 2^53. Harrel and json-sKema normalize equal numbers for
`uniqueItems`, `const` and `enum`. To bound memory use, they reject decimal
exponents that would require appending more than 10,000 zeros to a nonzero
integer.

Harrel builds tool argument paths only when validation needs them, including
for annotations on valid data. It allows up to 4,194,304 UTF-16 code units
across the distinct JSON Pointers rendered in one call. Exceeding this budget
returns a tool error without running the handler. The limit does not apply to
schema references.

**Regex portability.** With the versions above, `{:pattern "^[a-z]+$"}`
accepts `"abc\n"` and `"abc\r\n"` in Harrel and json-sKema. Java's `$` can
match just before a final line terminator. NetworkNT gives `$` ECMAScript
end-of-input semantics and rejects both strings. To require the actual end
of input across all three, use `{:pattern "^[a-z]+(?![\\s\\S])"}`. The
negative lookahead checks that no character remains, including a newline.

### Custom validators

The `SchemaValidator` protocol is shared with [MCP Apps](apps-cljs.md#tools-provided-by-the-app).
`-prepare` can compile the schema or return it unchanged. `-validate` takes the
prepared value and arguments and returns `nil` on success or a sequence of
error strings. This example only checks for missing required keys:

```clojure
(require '[org.clojars.roklenarcic.mcp-schema :as schema])

(def required-keys-validator
  (reify schema/SchemaValidator
    (-prepare [_ schema-map] (:required schema-map))
    (-validate [_ required data]
      (seq (for [k required
                 :when (not (or (contains? data k) (contains? data (keyword k))))]
             (str k " is missing"))))))
```

## Tool return values

Return the value your handler already has. `"Sunny"`, `42`, and `false` each
produce a single text block. A collection can mix scalars, content blocks,
and resources with a `:uri`. Return `nil` for empty content. The same rules
apply to `:content` in a result map and to the value of a `CompletableFuture`
returned directly by the handler.

Use explicit blocks for annotations or metadata. `core/text-content` and
explicit text blocks require a string `:text`. The `core` constructors
return plain maps that you can inspect, compare with `=`, or update with
`assoc` at the REPL.

```clojure
(core/text-content "Sunny")
;; => {:type "text", :text "Sunny"}

[(core/text-content "Sunny"
                    {:annotations (core/content-annotations :priority 0.8 :audience :user)
                     :_meta {"com.example/source" "forecast"}})
 (core/resource-link "weather://reports/oslo" "Oslo report")]
```

Use `core/tool-error` when the tool runs but can't complete its task.
See [error handling](handlers.md#error-handling) for the distinction between
tool failures and JSON-RPC errors.

### Structured tool output

To give the client data it can use without parsing text, return a
`core/tool-result` with `:structured`. Declare the shape of the data with
`:output-schema`. The server advertises this schema; your handler is
responsible for returning data that matches it.

```clojure
(defn forecast [request {:keys [location] :as args}]
  (core/tool-result (get-weather request args)
                    :structured {:location location :temperature 18 :condition "sunny"}
                    :_meta {"com.example/source" "demo"}))

(server/add-tool srv
  (server/tool "get_current_weather" location-schema forecast
               :description "Get a mock forecast for a city"
               :output-schema
               (server/obj-schema "Weather observation"
                                  {:location (server/str-schema "Location" nil)
                                   :temperature (server/num-schema "Temperature in °C")
                                   :condition (server/str-schema "Condition" nil)}
                                  ["location" "temperature" "condition"])))

(:structuredContent (forecast nil {:location "Oslo"}))
;; => {:location "Oslo", :temperature 18, :condition "sunny"}
```

### Media and resources

Images and audio accept a byte array, an `InputStream`, or a base64 string.
Content blocks can carry `:annotations` and `:_meta` in an options map.
Embed a resource to include its contents now, or link to a URI clients
can read later with `resources/read`.

```clojure
(core/image-content (byte-array [1]) "image/jpeg"
                    {:annotations {:priority 0.5 :audience [:user :assistant]}})
(core/audio-content (byte-array [1]) "audio/mpeg")

;; Embedded content requires a non-blank URI.
(core/embedded-content (core/resource "Note" "text/plain" "resource://example/note.txt"))
(core/embedded-content (core/resource (byte-array [1]) "application/octet-stream" "resource://example/bytes"))

(core/resource-link "file:///report.pdf" "report")
(core/resource-link (core/resource-desc "file:///report.pdf" "report"
                                        :description "Quarterly report"
                                        :mime-type "application/pdf"
                                        :title "Q4 Report"
                                        :size 12000))
```
