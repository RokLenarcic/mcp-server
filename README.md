# MCP Server

Version 1.0 contains breaking Clojure API changes compared with previous versions.
See the [Version Migration Guide](doc/version-migration.md) for upgrade details.

A lightweight Clojure library for building MCP (Model Context Protocol) servers. This library prioritizes flexibility and minimal dependencies, allowing you to integrate with your existing technology stack.

The library is currently in beta stage with features being added incrementally.

The JVM library requires Clojure 1.12+ and Java 15+. Clojure 1.12 supplies Java functional-interface conversion, and Java 15 supplies the Ed25519 provider used by `request-state/ed25519-provider`. Optional adapters may have higher minimums; the NetworkNT 3.x adapter and the full JVM test suite require Java 17+.

[![Clojars Project](https://img.shields.io/clojars/v/org.clojars.roklenarcic/mcp-server.svg)](https://clojars.org/org.clojars.roklenarcic/mcp-server)

```clojure
;; deps.edn
org.clojars.roklenarcic/mcp-server {:mvn/version "1.0.68"}
```

## Table of Contents

- [Why Use This Library?](#why-use-this-library)
- [Quick Start](#quick-start)
- [Tools](#tools)
- [Prompts](#prompts)
- [Resources & Completions](#resources--completions)
- [HTTP & Stdio Setup](#http--stdio-setup)
- [Validation, Request Context & Errors](#validation-request-context--errors)
- [Advanced Guides](#advanced-guides)
- [License](#license)

## Why Use This Library?

Existing MCP server implementations often force specific technology choices on you — they bundle JSON parsers, web servers, loggers, and synchronous/asynchronous patterns. This library takes a different approach by letting you choose your own components.

<details>
<summary>Why I Built This Instead of Using Existing Solutions</summary>

I initially tried wrapping the official Java MCP server from https://github.com/modelcontextprotocol/java-sdk, but encountered several issues:

- **Heavy dependencies**: Jackson, Reactor, and other large libraries
- **Integration problems**: Couldn't get Jackson working properly with records
- **Forced logging**: Uses SLF4J with no alternative options
- **Complex async patterns**: Uses Reactive streams, which are difficult to debug
- **Always async**: Even "sync" servers use async internally
- **Framework assumptions**: Designed for Spring integration, not useful in Clojure

The complexity didn't match the value. If you want to build a simple STDIO MCP server with basic tools, why should you need to bundle a web server and deal with reactive flows?

</details>

## Quick Start

First, choose a JSON serializer and add it to your dependencies. This example uses Charred:

```clojure
;; Add to deps.edn
com.cnuernber/charred {:mvn/version "1.044"}
```

Here's a complete weather service over STDIO:

```clojure
(ns example.weather
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def server-info
  (server/server-info "Weather Service"
                      "1.0.0"
                      :instructions "This service provides various weather data"))

(defn get-weather [request {:keys [location]}]
  (format "Weather at location %s is %s, temperature is %s degrees"
          location
          (rand-nth ["sunny" "cloudy" "snowing" "rainy" "hailstorm"])
          (- 20 (rand-int 60))))

(def tool
  (server/tool
    "get_current_weather"
    (server/obj-schema nil
                       {:location (server/str-schema "Location of interest" nil)}
                       ["location"])
    get-weather
    :description "Reports current weather based on the location"))

(defn start []
  (let [srv (server/create-server
              {:server-info server-info
               :serde (json/serde {})
               :tools [tool]})]
    ;; Start STDIO server
    (server/start-server-on-streams srv System/in System/out)))
```

Every application handler (tools, prompts, static resources, and completions) uses the same 2-arity signature `(fn [request params] ...)`, and can return either a plain value or a `CompletableFuture`. Function arguments are kebab-case; MCP data maps use protocol field names (camelCase) unconverted in both directions.

The primary namespaces for most servers are:

```clojure
[org.clojars.roklenarcic.mcp-server.server :as server] ; create-server, spec builders, registration, transports
[org.clojars.roklenarcic.mcp-server.core :as core]     ; Request protocol, content/result builders, errors, MRTR
```

See the [runnable examples](examples/README.md) for stdio, Streamable HTTP, Multi Round-Trip Requests (MRTR), and MCP Apps walkthroughs.

## Tools

Build tool specs with `server/tool` and pass them to `server/create-server` (via `:tools`), or add and remove them dynamically at runtime (subscribed clients are notified automatically):

```clojure
(defn get-weather [request {:keys [location]}] ...)

(def tool
  (server/tool
    "get_current_weather"
    (server/obj-schema nil
                       {:location (server/str-schema "Location of interest" nil)}
                       ["location"])
    get-weather
    :description "Reports current weather based on the location"
    :title "Current Weather"
    :annotations (server/tool-annotations :read-only-hint true)
    :_meta {"com.example/cost-tier" "premium"}))

;; Add or remove dynamically (returns the server context atom)
(server/add-tool srv tool)
(server/remove-tool srv "get_current_weather")
```

`server/tool` accepts optional keyword arguments:

- `:description` — human-readable description of what the tool does.
- `:title` — human-readable display name; clients SHOULD prefer it over `name`.
- `:annotations` — advisory behavior hints (`:readOnlyHint`, `:destructiveHint`, `:idempotentHint`, `:openWorldHint`) via `server/tool-annotations`.
- `:output-schema` — JSON Schema for `:structuredContent` (see [Structured Tool Output](#structured-tool-output)).
- `:_meta` — map of arbitrary metadata preserved verbatim on the wire.
- `:icons` — vector of icon maps (see `server/icon`).

### Tool Schemas

Parameter schemas are plain JSON Schema maps. The `server` namespace provides helper functions for common patterns:

```clojure
(server/obj-schema nil
                   {:location (server/obj-schema
                                "Location as coordinates"
                                {:longitude (server/num-schema "Longitude" -180.0 180.0 nil nil nil)
                                 :latitude (server/num-schema "Latitude" -180.0 180.0 nil nil nil)}
                                ["longitude" "latitude"])}
                   ["location"])
```

<details>
<summary>Using Raw Schema Maps & HTTP Header Mirroring</summary>

You can supply plain JSON Schema maps directly (using JSON Schema spelling such as `:exclusiveMinimum`, `:additionalProperties`):

```clojure
{:description "Location as coordinates"
 :properties {:longitude {:description "Longitude" :minimum -180.0 :maximum 180.0 :type "number"}
              :latitude {:description "Latitude" :minimum -180.0 :maximum 180.0 :type "number"}}
 :required ["longitude" "latitude"]
 :type "object"}
```

For modern HTTP, wrap a top-level string, integer, or boolean property with `server/mcp-header` to mirror it to an `Mcp-Param-*` HTTP header (for example, routing by region):

```clojure
(server/obj-schema nil
  {:region (server/mcp-header (server/str-schema "Region" nil) "Region")}
  ["region"])
```

</details>

### Tool Return Values

Tools return plain MCP wire-shaped maps (or shorthands like strings, numbers, or vectors of content blocks). All constructors in `core` (`text-content`, `image-content`, `audio-content`, `embedded-content`, `resource`, `resource-link`, `tool-result`, `tool-error`) return plain maps that can be inspected at the REPL, compared with `=`, or updated with `assoc`.

Content constructors accept an optional options map with `:annotations` (built with `core/content-annotations`) and `:_meta`:

```clojure
;; Simple text responses (shorthand or plain wire map)
"ABC"
["ABC"]
{:type "text" :text "ABC"}

;; Text with annotations and block metadata
(core/text-content "ABC"
  {:annotations (core/content-annotations :priority 0.8 :audience :user)
   :_meta {"com.example/source" "generated"}})

;; Binary media (byte[], InputStream, or base64 String)
(core/image-content (byte-array [1]) "image/jpeg"
                    {:annotations {:priority 1.5 :audience [:user :assistant]}})
(core/audio-content (byte-array [1]) "audio/mpeg")

;; Embedded resources (must carry a non-empty URI via core/resource)
(core/embedded-content (core/resource "Text as resource" "text/plain" "resource://example/note.txt"))
(core/embedded-content (core/resource (byte-array [1]) "application/octet-stream" "resource://example/bytes"))

;; Resource links (lightweight pointers clients can fetch via resources/read)
(core/resource-link "file:///report.pdf" "report")
(core/resource-link (core/resource-desc "file:///report.pdf" "report"
                                        :description "Quarterly report"
                                        :mime-type "application/pdf"
                                        :title "Q4 Report"
                                        :size 12000))

;; Tool-level errors (sets :isError true)
(core/tool-error "Something went wrong")
```

### Structured Tool Output

When a tool declares `:output-schema`, return both displayable content and a structured payload with `core/tool-result`:

```clojure
(def weather-tool
  (server/tool
    "get_current_weather"
    location-schema
    (fn [request {:keys [location]}]
      (let [result {:location location :temperature 18 :condition "sunny"}]
        (core/tool-result
          (format "Weather at %s: %s, %d°C"
                  location (:condition result) (:temperature result))
          :structured result
          :_meta {"com.example/source" "weather.com"})))
    :description "Reports current weather based on the location"
    :output-schema (server/obj-schema
                     "Weather observation"
                     {:location (server/str-schema "Location" nil)
                      :temperature (server/num-schema "Temperature in °C" -100 100 nil nil nil)
                      :condition (server/str-schema "Condition" nil)}
                     ["location" "temperature" "condition"])))
```

You only need `core/tool-result` when sending `:structuredContent` or attaching `:_meta` to the result envelope.

## Prompts

Build wire-shaped prompt specs with `server/prompt` and `server/prompt-arg`, and pass them via `:prompts` in `server/create-server` or register them with `server/add-prompt`:

```clojure
(defn code-review [request {:keys [code]}]
  (core/prompt-result
    [(core/message :user (core/text-content (str "Please review:\n" code)))]
    :description "Code review prompt"))

(def prompt
  (server/prompt "code_review" code-review
                 :description "Request Code Review"
                 :title "Code Review"
                 :arguments [(server/prompt-arg "code"
                                                :description "Code to review"
                                                :required true
                                                :title "Source Code")]
                 :_meta {"com.example/category" "engineering"}))

(server/add-prompt srv prompt)
(server/remove-prompt srv "code_review")
```

`server/prompt` accepts `:description`, `:arguments`, `:title`, `:_meta`, and `:icons`.

`core/prompt-result` also accepts simplified forms — a single string, content block, or vector of strings/blocks (defaulting to role `:user`), plus optional `:description` and `:_meta`:

```clojure
(core/prompt-result "Here's the prompt"
                    :description "Our special review prompt"
                    :_meta {"com.example/version" "v2"})
```

## Resources & Completions

### Static Resources

Static resources work out of the box with `server/resource-spec` and `server/add-resource` (or `:resources` in `server/create-server`), advertising `{:subscribe true :listChanged true}` automatically:

```clojure
(server/add-resource srv
                     (server/resource-spec "file:///report.pdf" "report"
                                           (fn [request {:keys [uri]}]
                                             (core/resource (slurp-report uri) "application/pdf" uri))
                                           :description "Quarterly report"
                                           :mime-type "application/pdf"
                                           :title "Q4 Report"
                                           :_meta {"com.example/owner" "finance"}))

(server/remove-resource srv "file:///report.pdf")
```

A resource handler can return a `String`, `byte[]`, `InputStream`, a plain resource map from `core/resource`, a collection of them, or `(core/resource-result items :_meta {...})` to attach envelope metadata.

For dynamic backends (databases, filesystems, external APIs), implement the composable protocols in `org.clojars.roklenarcic.mcp-server.resources` (`Resources`, optional `ResourceListing`, optional `ResourceSubscriptions`) and install the provider with `(server/set-resources-provider srv my-provider)` (mutually exclusive with static resources). See [Static Resources & Custom Resource Providers](doc/resource-lookup.md).

### Resource Templates

Define URI templates with `server/resource-template` and register with `server/add-resource-template` (or `:resource-templates` in `server/create-server`). Adding a template with an existing `:name` replaces it:

```clojure
(server/add-resource-template srv
                              (server/resource-template "file:///{temp}.txt" "general_file"
                                                        :description "General file template"
                                                        :mime-type "text/plain"
                                                        :title "General File"
                                                        :annotations {:audience [:user :assistant]
                                                                      :priority 3.4}
                                                        :_meta {"com.example/category" "filesystem"}))

(server/remove-resource-template srv "general_file")
```

### Completions

Completion handlers use the same 2-arity `(fn [request {:keys [ref argument context]}] ...)` signature for both targeted completions (`server/completion` + `server/add-completion`) and a default fallback (`server/set-completion-handler`):

```clojure
(defn city-completion [request {:keys [argument context]}]
  (let [country (get-in context [:arguments :country])]
    (core/completion-result (cities-in country (:value argument)))))

;; Target a :prompt or :resource by name/URI
(server/add-completion srv (server/completion :prompt "travel-plan" city-completion))
(server/remove-completion srv :prompt "travel-plan")

;; Or set a fallback for unmatched completion requests
(server/set-completion-handler srv city-completion)
```

### MCP Apps

To render an interactive HTML UI inside compliant hosts, register a `ui://` resource with `apps/html-mime-type`, return `apps/html-resource` from its read handler, and link a server tool with `apps/meta`:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.apps :as apps])

(def player-uri "ui://soundfonts/player.html")

(apps/html-resource player-uri html
  :connect-domains ["https://paulrosen.github.io"])

(server/tool "show_player"
  (server/obj-schema nil {} [])
  (fn [_ _] "Soundfont player") ; text fallback for clients without Apps
  :description "Open the soundfont player"
  :_meta (apps/meta player-uri))
```

Use `:_meta apps/app-only-meta` for follow-up tools exposed to the app UI but hidden from the model (a host-side visibility hint, not server authorization), and `(apps/client-supports-apps? request)` when a fallback needs different behavior. For the browser iframe side, see the [ClojureScript MCP Apps Guide](doc/apps-cljs.md).

## HTTP & Stdio Setup

### Stdio

Pass your server context atom and input/output streams to `server/start-server-on-streams`:

```clojure
(server/start-server-on-streams srv System/in System/out)
```

Your application manages server shutdown (see how clients such as [Claude Code](https://code.claude.com/docs/en/mcp#how-claude-code-stops-a-stdio-server) stop stdio servers).

### Streamable HTTP

Mount `http/ring-handler` in any Ring-compatible server (supports both 1-arity sync and 3-arity async Ring):

```clojure
(ns example.http-server
  (:require [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]))

(defn start []
  (let [srv (server/create-server
              {:server-info (server/server-info "My Service" "1.0.0" :instructions "Description")
               :serde (json/serde {})
               :supported-versions #{"2026-07-28"}
               :tools [my-tool]})
        handler (http/ring-handler srv
                                   {:allowed-hosts ["127.0.0.1" "localhost"]
                                    :allowed-origins []})]
    ;; Mount `handler` in a Ring-compatible server bound to 127.0.0.1.
    handler))
```

> [!IMPORTANT]
> **Choose HTTP protections based on how clients reach your server.** By default, `ring-handler` does not filter destination hosts or origins.
>
> - **Loopback, private-network, or IP-restricted endpoints:** Reject unexpected hostnames with `:allowed-hosts` (if your Ring adapter puts the requested hostname in `:server-name`, otherwise at the HTTP server or reverse proxy) to prevent browser DNS rebinding.
> - **Public HTTPS endpoints:** [Authenticate and authorize](#authentication) every MCP request. If you use browser cookies, protect against CSRF separately.
> - **Browser `Origin` validation:** Set `:allowed-origins` to your known web frontends, or `:allowed-origins []` to reject any present `Origin` header while still allowing non-browser clients that omit it.

By default, `server/create-server` enables both modern (`2026-07-28`) and legacy (`2025-11-25`, `2025-06-18`) MCP versions. Pass `:supported-versions #{"2026-07-28"}` for a stateless modern-only server (skipping the legacy HTTP session store automatically). See [Legacy 2025 Support](doc/legacy.md) if you also serve `2025-*` clients.

<details>
<summary>Ring handler options</summary>

All limit/buffer/interval options follow one rule: **omitted = default; `nil` = disabled / unlimited; positive integer = active bound/interval**.

- `:allowed-hosts` — allowed destination hostnames (case-insensitive against Ring's `:server-name`, without ports); `nil` disables, otherwise missing/unlisted returns `403`.
- `:allowed-origins` — allowed `Origin` header values (exact match); `nil` disables, `[]` rejects any present `Origin`.
- `:max-request-body-bytes` — HTTP POST body limit (default: `4 MiB`; `nil` disables; excess returns `413`). For a decoded Ring `Reader` body, the read limit counts UTF-16 code units. Configure the HTTP server to enforce the wire byte limit.
- `:prefer-sse?` — prefer request-scoped SSE over JSON for modern requests when the client accepts both (default: `false`).
- `:sse-keep-alive-ms` — keep-alive comment interval on modern SSE responses (default: `15000`; `nil` disables).
- `:sse-executor` — optional `java.util.concurrent.Executor` to drain modern SSE writes asynchronously (default: `nil`, inline). Recommended for remote deployments — see [Denial of Service Mitigation](doc/dos-mitigation.md).
- `:sse-buffer-size` — max queued outbound events per modern SSE stream when `:sse-executor` is set (default: `256`; `nil` = unlimited; overflow cancels and closes the stream).
- `:register-cancel` — `(fn [ring-request cancel] ...)`, called before every modern request handler so your HTTP adapter's disconnect callback can cancel JSON and SSE requests.
- `:legacy-sessions`, `:client-req-timeout-ms`, `:sse-queue-capacity`, `:sse-replay-capacity` — legacy `2025-*` HTTP options (see [Legacy 2025 Support](doc/legacy.md)).

</details>

### Authentication

Supply HTTP authentication (such as OAuth bearer validation) via Ring middleware. Attach the verified principal to the Ring request map and read it in handlers through `core/transport-meta` (never trust client-supplied `params._meta` or store request identity in shared server state):

```clojure
(require '[org.clojars.roklenarcic.mcp-server.core :as core])

(defn wrap-oauth [handler authenticate]
  (let [unauthorized {:status 401 :headers {"WWW-Authenticate" "Bearer"} :body "Unauthorized"}]
    (fn
      ([request]
       (if-let [principal (authenticate request)]
         (handler (assoc request ::principal principal))
         unauthorized))
      ([request respond raise]
       (if-let [principal (authenticate request)]
         (handler (assoc request ::principal principal) respond raise)
         (respond unauthorized))))))

(defn wrap-admin [handler]
  (fn [request arguments]
    (if (contains? (get-in (core/transport-meta request) [::principal :roles]) :admin)
      (handler request arguments)
      (core/tool-error "Administrator access required"))))

;; Mount wrapped handler in your Ring server:
(wrap-oauth (http/ring-handler srv) authenticate)
```

### JSON Serializers

Provide any JSON adapter implementing `org.clojars.roklenarcic.mcp-server.serialization/Serializer` (`serialize` / `deserialize`, throwing on parse failure) as `:serde`:

- `org.clojars.roklenarcic.mcp-server.json.charred/serde` — fastest option, good default for JVM Clojure
- `org.clojars.roklenarcic.mcp-server.json.cheshire/serde` — widely used in the Clojure ecosystem
- `org.clojars.roklenarcic.mcp-server.json.jsonista/serde` — fast, Metosin ecosystem
- `org.clojars.roklenarcic.mcp-server.json.babashka/serde` — compatible with Babashka
- `org.clojars.roklenarcic.mcp-server.json.clj-data/serde` — `clojure.data.json`, Clojure contrib only

On decode, simple ASCII identifier keys (`[A-Za-z_][A-Za-z0-9_-]*`) are converted to keywords while reverse-DNS `_meta` keys (`"com.example/trace-id"`), URLs, and other non-identifier keys stay strings so decoded maps remain valid EDN. On encode, qualified keywords/symbols serialize as `"namespace/name"`.

### Server Context, Application State & Pagination

`server/create-server` returns a server context atom whose `:state` holds your separate application state atom (accessed via `core/state` inside handlers and `server/state` outside):

```clojure
(def srv
  (server/create-server
    {:server-info info
     :serde (json/serde {})
     :page-size 50           ; optional cursor pagination for */list (default nil)
     :state {:calls 0}}))

(defn count-call [request _arguments]
  (str (:calls (swap! (core/state request) update :calls (fnil inc 0)))))
```

- Inside handlers, pass `(core/server request)` to server operations (`server/add-tool`, `server/configure!`, etc.).
- Update server options at runtime with `(server/configure! srv {:page-size 25})`.
- All option keys are plain `:kebab-case` keywords (also exported as documented Vars in [`org.clojars.roklenarcic.mcp-server`](src/main/org/clojars/roklenarcic/mcp_server.clj)).
- See the [Session & State Guide](doc/session.md) for how state is scoped across modern HTTP, stdio, and legacy sessions.

## Validation, Request Context & Errors

### Tool Parameter Validation

Server-side argument validation against each tool's `:inputSchema` is **opt-in** (disabled by default). Pass a `SchemaValidator` as `:params-validator` to `server/create-server` (or `server/configure!`):

| Adapter | Dependency | Setup |
|---|---|---|
| **NetworkNT** *(recommended, Java 17+)* | `com.networknt/json-schema-validator {:mvn/version "3.0.9"}` | `(org.clojars.roklenarcic.mcp-server.schema.networknt/validator)` (Draft 2020-12 default; `{:draft :draft-07}` optional) |
| **json-sKema** | `com.github.erosb/json-sKema {:mvn/version "0.33.0"}` | `(org.clojars.roklenarcic.mcp-server.schema.json-skema/validator)` (Draft 2020-12) |
| **Harrel** *(no Jackson)* | `dev.harrel/json-schema {:mvn/version "1.9.1"}` | `(org.clojars.roklenarcic.mcp-server.schema.harrel/validator serde)` |

Each adapter converts Clojure maps directly to native validator nodes without a JSON string round-trip. A tool's input schema is prepared on its first call and reused while the tool and validator remain registered. Invalid arguments return JSON-RPC `-32602` (`Invalid Params`) with JSON Pointer details without invoking the handler; schema/validator failures return `-32603`.

Top-level tool keywords in the `org.clojars.roklenarcic.mcp-server` namespace and its dotted subnamespaces are reserved for server runtime data. `tools/list` omits those keys and preserves nested schema and metadata maps.

You can also implement the portable `org.clojars.roklenarcic.mcp-schema/SchemaValidator` protocol directly (shared with `mcp-apps`):

```clojure
(require '[org.clojars.roklenarcic.mcp-schema :as schema])

(def my-validator
  (reify schema/SchemaValidator
    (-prepare [_ schema-map] schema-map)
    (-validate [_ prepared-schema data]
      ;; Return nil if valid, or a seq of error strings
      (when-not (contains? data :required-field)
        ["required-field is missing"]))))
```

`-prepare` can compile the input schema or return it unchanged. `-validate` receives that prepared value and the tool arguments. Existing custom validators that work directly with the raw schema can implement `-prepare` as shown above and keep their validation logic.

### Error Handling

Return JSON-RPC error objects from handlers using `core` helpers (`([message] [message data])`):

```clojure
(core/invalid-params "Size should be one of S, M, L, XL")
(core/internal-error "Service temporarily unavailable")
(core/resource-not-found "file:///missing.txt")
(core/invalid-request "Request format not understood")
(core/->JSONRPCError -32123 "Application specific error" {:detail "more info"})
```

Uncaught handler exceptions are logged via `clojure.tools.logging` and returned to clients as `-32603` (`Internal server error`) with no exception details. In trusted development environments, pass `:expose-error-messages? true` to `server/create-server` to include uncaught exception messages (leave off in production).

### Request Context (`core/Request`)

Every handler receives a `core/Request` providing era-neutral operations:

- **Progress reporting:** `(core/report-progress request {:progress 50 :total 100 :message "Halfway..."})` — returns `true` if sent, `false` if the client didn't supply a progress token or no notification channel is open.
- **Client cancellation:** `core/cancelled-future` returns a `CompletableFuture` that completes with a cancellation reason when the client cancels (or `nil` if unavailable, e.g. modern HTTP JSON without `:register-cancel`):
  ```clojure
  (when-let [cancelled (core/cancelled-future request)]
    (.thenAccept cancelled (fn [reason] (println "Client cancelled:" reason))))
  ```
- **Inbound request `:_meta`:** `(core/request-meta request)` returns `params._meta` with top-level keys normalized to strings (or `nil` when absent). Use `(core/meta-get m "com.example/trace-id")` for string/keyword lookup on any metadata or wire map.
- **Client info & transport metadata:** `(core/client-spec request)` (`{:clientInfo ... :capabilities ... :protocolVersion ...}`), `(core/protocol-version request)`, and `(core/transport-meta request)`.

<details>
<summary>Where `:title` and `:_meta` are supported</summary>

No keys are rewritten on the way to the wire, and `:_meta` maps are copied through verbatim:

| Spec item / envelope | Helper | `:title` | `:_meta` |
|---|---|---|---|
| Tool definition | `server/tool` | yes | yes |
| Prompt definition | `server/prompt` | yes | yes |
| Resource description / spec | `core/resource-desc` / `server/resource-spec` | yes | yes |
| Resource template | `server/resource-template` | yes | yes |
| Resource link content | `core/resource-link` | yes | yes |
| Content blocks & resource items | `core/*-content`, `core/resource` | n/a | yes |
| Result envelopes | `core/tool-result`, `core/tool-error`, `core/prompt-result`, `core/resource-result`, `core/completion-result` | n/a | yes |

</details>

### Multi Round-Trip Requests (MRTR)

Under MCP `2026-07-28`, handlers ask the client for additional input (such as elicitation) by pausing and resuming across retries. Write multi-step flows directly as ordinary Clojure functions with `mrtr/defn`, `mrtr/=>`, and `mrtr/handler`:

```clojure
(require '[org.clojars.roklenarcic.mcp-server.mrtr :as mrtr]
         '[org.clojars.roklenarcic.mcp-server.core :as core])

(mrtr/defn confirm [{:keys [amount]}]
  (let [{:keys [answer]} (mrtr/=> {:answer (core/elicitation-input "Proceed?" confirm-schema)})]
    (process-answer amount answer)))

(def confirm-handler (mrtr/handler confirm))
```

Or handle single-step flows explicitly with `core/input-required` and `core/input-responses`. See the [MRTR Continuations & Request State Guide](doc/mrtr.md) for stateless encrypted/signed tokens, key rotation, caller binding, and control-flow rules.

## Advanced Guides

| Guide | Topics |
|---|---|
| [Version Migration Guide](doc/version-migration.md) | 1.0 breaking changes across `mcp-server` and `mcp-apps` |
| [Legacy 2025 Support & Dual-Era Handlers](doc/legacy.md) | `:supported-versions`, `legacy/legacy-exchange?`, legacy `sampling`/`elicitation`/`list-roots`, `legacy/exchange`, HTTP session stores, SEP-2577 deprecations |
| [Server Context, Application State & Legacy Sessions](doc/session.md) | State scoping across HTTP/stdio/legacy, runtime `configure!`, dynamic user-specific tools |
| [Static Resources & Custom Resource Providers](doc/resource-lookup.md) | Built-in static resources and composable `Resources` / `ResourceListing` / `ResourceSubscriptions` protocols |
| [MRTR Continuations & Request State](doc/mrtr.md) | `mrtr/defn`, `mrtr/=>`, `request-state` providers (AES-GCM, HMAC, Ed25519, KV), key rotation, caller binding, EDN/Nippy serializers |
| [Subscriptions, Notifications & ACL Hooks](doc/subscriptions.md) | `subscriptions/listen`, `notify-resource-changed`, `notify-list-changed`, `filter-subscriptions`, `:on-subscribe`, `:can-receive-event?` |
| [WebSocket Transport (Beta)](doc/websocket.md) | `server.websocket` & `server.websocket.ring`, mailboxes, per-connection backpressure and limits |
| [Synchronous & Asynchronous Execution](doc/async.md) | Returning `CompletableFuture`, `server/add-async-to-dispatch`, transport async options |
| [Denial of Service Mitigation & Resource Limits](doc/dos-mitigation.md) | When to stay sync vs. go async, executor tuning, hardening checklist, full resource limits table |
| [Custom JSON-RPC Dispatch & Middleware](doc/dispatch-and-middleware.md) | `:dispatch` vs. `:handlers`, `server/make-dispatch`, `server/assoc-method`, `json-rpc/with-middleware`, modern `:extensions` |
| [Lazy Handlers (Fast Startup)](doc/lazy-handlers.md) | `server/lazy-handler` deferred loading and per-server background warmup |
| [ClojureScript MCP Apps Helpers](doc/apps-cljs.md) | Browser `org.clojars.roklenarcic/mcp-apps` library, `connect!`, snapshots, app-provided tools |
| [Runnable Examples](examples/README.md) | Weather (stdio), Legacy & Modern HTTP, MRTR, and Melody Practice MCP App |

## License

This project is licensed under the [MIT License](LICENSE).

Copyright (c) 2025-2026 Rok Lenarčič
