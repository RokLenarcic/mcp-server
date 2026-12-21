# Runnable MCP server examples

Run these commands from the repository root with the Clojure CLI. For the HTTP
walkthroughs, leave the server running and use `curl` and `jq` in a second shell
(Bash or Zsh). The HTTP servers bind to loopback; stop them with Ctrl-C.

| Command | Source | Demonstrates |
| --- | --- | --- |
| `clojure -X:examples :tool weather` | [weather.clj](example/weather.clj) | [Call a tool over stdio](#weather-over-stdio) |
| `clojure -X:examples :tool modern` | [modern.clj](example/modern.clj) | [Discover tools and stream progress](#modern-discover-and-call-without-a-session) on port 5557 |
| `clojure -X:examples :tool legacy` | [rainfall.clj](example/rainfall.clj) | [Initialize a session and track per-client state](#legacy-initialize-call-and-end-a-session) on port 5556 |
| `clojure -X:examples :tool mrtr` | [mrtr.clj](example/mrtr.clj) | [Ask for input and retry](#mrtr-ask-for-input-and-retry) on port 5558 |
| `clojure -X:examples :tool apps` | [apps.clj](example/apps.clj) | [Build the Melody Practice UI first](#mcp-apps-build-and-open-melody-practice), then launch over stdio |

## Weather over stdio

The `weather` server reads newline-delimited JSON-RPC on stdin and writes it
on stdout. Point an MCP client's stdio configuration at that command and call
`get_current_weather` with `{"location":"Oslo"}`. The weather data is mocked.

To try it without a client, send a single request from Bash or Zsh. Keep the
JSON on one line. The server replies and exits when stdin closes.

```sh
clojure -X:examples :tool weather <<'JSON'
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_current_weather","arguments":{"location":"Oslo"},"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{},"io.modelcontextprotocol/clientInfo":{"name":"shell","version":"1"}}}}
JSON
```

Look for `Weather at location Oslo` in `result.content[0].text`. The bundled
example randomizes the conditions. To test the [Quick Start](../README.md#quick-start)
project instead, run the same block in `weather-demo`, replacing
`clojure -X:examples :tool weather` with `clojure -M -m weather`. That version
always returns `Oslo: sunny, 18°C`.

### Building `weather` as a GraalVM native binary

Set `GRAALVM_HOME` to a GraalVM JDK with `native-image`, or run Clojure with
that JDK. From the repository root, build and test the standalone stdio server:

```sh
clojure -T:build native-test
```

The target AOT-compiles `example.weather` and builds a native executable with
the same JDK. It tests tool discovery, a weather call for Oslo, and clean
shutdown in separate modern and legacy sessions, including the legacy
`initialize` handshake. Point an MCP client directly at `./target/graal/weather`.

To adapt the build to another server, the equivalent manual steps are:

```sh
rm -rf target/graal/classes
mkdir -p target/graal/classes
cp="target/graal/classes:$(clojure -A:native-example -Spath)"
"$GRAALVM_HOME/bin/java" -cp "$cp" \
  -Dclojure.compiler.direct-linking=true \
  -Dclojure.compile.path=target/graal/classes \
  clojure.main -e "(compile 'example.weather)"

"$GRAALVM_HOME/bin/native-image" \
  -cp "$cp" \
  --initialize-at-build-time \
  --no-fallback \
  -o target/graal/weather \
  example.weather
```

## MCP Apps: Build and open Melody Practice

See [MCP Apps](../doc/apps-cljs.md) for how the Clojure server and browser UI connect.

From the repository root, using Node.js 20 or later:

```sh
npm --prefix examples/apps/melody ci
npm --prefix examples/apps/melody run build
```

The example has its own [npm](apps/melody/package.json) and
[Shadow CLJS](apps/melody/shadow-cljs.edn) configuration. It compiles the
[CLJS UI](apps/melody/src/example/melody_ui.cljs) and inlines the bundle into
`target/apps-example/melody.html`. No external assets are needed, and the
generated HTML is not included in the server JAR.

Configure an MCP Apps-capable host to launch this stdio server from the
repository root:

```sh
clojure -X:examples :tool apps
```

Ask the host to call `show_melody`. The tool links to the HTML resource and
returns a short practice phrase in `structuredContent`, plus a text fallback
for hosts without Apps. **Play phrase** plays the notes locally using Web Audio;
**Next phrase** calls `next_melody` through the host. That server tool uses
`apps/app-only-meta`, so Apps-aware hosts don't expose it to the model.

Hosts that discover tools from the iframe can also call `get_practice_state`
with `{"detail":"summary"}` or `{"detail":"notes"}` to read the currently
selected phrase. The app rejects other values before the handler runs, using
its declared JSON Schema and the [cfworker example adapter](apps/melody/src/example/cfworker_schema.cljs).
Melody bundles `@cfworker/json-schema`; the library does not depend on it.
This tool runs entirely in the browser, unlike `next_melody`.

Opening the generated HTML in a regular browser tab won't establish the MCP
connection.

## Legacy: initialize, call, and end a session

Use this walkthrough to see [legacy session state](../doc/session.md#legacy-sessions) in action.

Start `:tool legacy`. This server supports `2025-11-25` and `2025-06-18`; the
walkthrough requests `2025-11-25`. Save the negotiated version and returned
`Mcp-Session-Id` for subsequent requests. After `notifications/initialized`,
tool responses from this server arrive as server-sent events (`data:` lines).

```sh
LEGACY_URL=http://127.0.0.1:5556/
legacy_post() {
  curl -fsS "$LEGACY_URL" -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' "$@"
}

headers=$(mktemp)
init=$(legacy_post -D "$headers" -d '{"jsonrpc":"2.0","id":1,"method":"initialize",
  "params":{"protocolVersion":"2025-11-25","capabilities":{},
            "clientInfo":{"name":"rainfall-demo","version":"1.0"}}}')
version=$(printf '%s\n' "$init" | jq -er '.result.protocolVersion')
session_id=$(awk 'tolower($1) == "mcp-session-id:" {sub(/\r$/, "", $2); print $2}' "$headers")
rm -f "$headers"

legacy_session_post() {
  legacy_post -H "Mcp-Session-Id: $session_id" -H "MCP-Protocol-Version: $version" "$@"
}

legacy_session_post -d '{"jsonrpc":"2.0","method":"notifications/initialized"}'
for id in 2 3; do
  legacy_session_post -d "$(jq -nc --argjson id "$id" \
    '{jsonrpc:"2.0",id:$id,method:"tools/call",params:{name:"get_rainfall",arguments:{location:"Oslo"}}}')" \
    | sed -n 's/^data: //p' | jq -r '.result.content[0].text'
done

curl -fsS -X DELETE "$LEGACY_URL" -H "Mcp-Session-Id: $session_id" \
  -H "MCP-Protocol-Version: $version"
```

The two responses show `session report #1` and `session report #2`. A new
handshake starts the counter over because each client session gets its own
counter from `:session-context-fn`, accessed through `core/session-context`.

## Modern: discover and call without a session

To mount the same transport in your own Ring app, see the [Streamable HTTP guide](../doc/http.md).

Start `:tool modern`. There is no `initialize` and no `Mcp-Session-Id`. The
helper below puts the protocol version, client info, and capabilities into
each request's `params._meta`. The `MCP-Protocol-Version` and `Mcp-Method`
headers also match the request body.

```sh
MODERN_VERSION=2026-07-28
MODERN_URL=http://127.0.0.1:5557/
CLIENT_CAPABILITIES='{}'

modern_post() {
  local id="$1" method="$2" params="$3"
  shift 3
  jq -nc --argjson id "$id" --arg method "$method" --arg version "$MODERN_VERSION" \
    --argjson caps "$CLIENT_CAPABILITIES" --argjson params "$params" \
    '{jsonrpc:"2.0",id:$id,method:$method,params:($params + {
       _meta:(($params._meta // {}) + {
         "io.modelcontextprotocol/protocolVersion":$version,
         "io.modelcontextprotocol/clientCapabilities":$caps,
         "io.modelcontextprotocol/clientInfo":{name:"curl-demo",version:"1.0"}
       })
     })}' \
    | curl -fsS "$MODERN_URL" -H 'Content-Type: application/json' \
        -H 'Accept: application/json, text/event-stream' \
        -H "MCP-Protocol-Version: $MODERN_VERSION" -H "Mcp-Method: $method" "$@" -d @-
}

modern_post 1 server/discover '{}' | jq '.result'
modern_post 2 tools/list '{}' | jq '.result.tools'
modern_post 3 tools/call '{"name":"get_forecast","arguments":{"city":"Oslo"}}' \
  -H 'Mcp-Name: get_forecast' -H 'Mcp-Param-City: Oslo' | jq '.result'
```

`Mcp-Name` matches the tool name. The `city` property's `x-mcp-header`
annotation also requires the argument to be mirrored in `Mcp-Param-City`.
The result text uses the name from `core/client-spec` for this request and
a counter from `core/context` shared across clients.

To opt into progress, add a `progressToken` to `_meta`. This call returns
an SSE stream with a `notifications/progress` event followed by the final
JSON-RPC response. It isn't a long-lived session stream.

```sh
modern_post 4 tools/call \
  '{"name":"get_forecast","arguments":{"city":"Oslo"},"_meta":{"progressToken":"forecast-4"}}' \
  -H 'Mcp-Name: get_forecast' -H 'Mcp-Param-City: Oslo'
```

## MRTR: ask for input and retry

Run `clojure -X:examples :tool mrtr` and copy just the variables and
`modern_post` function from the [modern HTTP walkthrough](#modern-discover-and-call-without-a-session)
into your client shell. Point it at the MRTR server and advertise form elicitation. The
commands below stand in for a client that shows each form and sends back the
user's answers.

```sh
MODERN_URL=http://127.0.0.1:5558/
CLIENT_CAPABILITIES='{"elicitation":{"form":{}}}'
```

### Manual retry: `confirm_forecast`

The first call returns `resultType: "input_required"` and an `inputRequests`
entry named `confirm`. Repeat the tool call with the same arguments and put
the answer under that key in `params.inputResponses`. The handler runs again
and reads the answer with `core/input-responses`; no `requestState` is
needed for this tool.

```sh
modern_post 1 tools/call '{"name":"confirm_forecast","arguments":{"city":"Oslo"}}' \
  -H 'Mcp-Name: confirm_forecast' | jq '.result'

modern_post 2 tools/call '{"name":"confirm_forecast","arguments":{"city":"Oslo"},
  "inputResponses":{"confirm":{"action":"accept","content":{"confirmed":true}}}}' \
  -H 'Mcp-Name: confirm_forecast' | jq '.result'
```

The second response is `complete` with the mock forecast. Try `"confirmed":false`
or `"action":"decline"` (without `content`) to see the cancellation path.

### Continuations: `plan_outing`

This tool suspends twice with `mrtr/=>`: first to choose an activity, then to
confirm it. On each retry, send the original tool name and arguments, the
answers for the latest round, and **that round's** `requestState`. The
continuation keeps the city and selected activity; the client does not resend
earlier answers.

```sh
outing='{"name":"plan_outing","arguments":{"city":"Oslo"}}'
first=$(modern_post 3 tools/call "$outing" -H 'Mcp-Name: plan_outing')
printf '%s\n' "$first" | jq '.result.inputRequests'

second_params=$(printf '%s\n' "$first" | jq -ec --argjson call "$outing" '
  $call + {requestState:(.result.requestState // error("missing requestState")),
           inputResponses:{activity:{action:"accept",content:{kind:"picnic"}}}}')
second=$(modern_post 4 tools/call "$second_params" -H 'Mcp-Name: plan_outing')
printf '%s\n' "$second" | jq '.result.inputRequests'

final_params=$(printf '%s\n' "$second" | jq -ec --argjson call "$outing" '
  $call + {requestState:(.result.requestState // error("missing requestState")),
           inputResponses:{confirm:{action:"accept",content:{confirmed:true}}}}')
modern_post 5 tools/call "$final_params" -H 'Mcp-Name: plan_outing' | jq '.result'
```

The final `complete` result says `Planned a picnic in Oslo (demo only).`
The tokens use `mrtr/handler`'s default in-memory store, so retries must reach
the same running server. See the [MRTR guide](../doc/mrtr.md) for expiry,
replay, and shared storage options.
