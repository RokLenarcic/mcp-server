(ns org.clojars.roklenarcic.mcp-server.server-test
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer :all]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.apps :as apps]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io BufferedReader ByteArrayInputStream ByteArrayOutputStream IOException InputStream PipedInputStream PipedOutputStream)
           (java.net SocketTimeoutException)
           (java.util.concurrent CompletableFuture CountDownLatch Executor Executors TimeUnit)))

(defn read-responses
  ([stdout] (map json/read-json (line-seq stdout)))
  ([stdout n] (take n (read-responses stdout))))

(defn write-raw-message [stdin message]
  (doto stdin
    (.write (json/write-json-str message))
    (.write "\n")
    (.flush)))

(defn- call-one
  ([s method params]
   (test-in/print-req (:stdin s) method params)
   (json/read-json (.readLine ^BufferedReader (:stdout s))))
  ([s method params id]
   (test-in/print-req (:stdin s) method params id)
   (json/read-json (.readLine ^BufferedReader (:stdout s)))))

(defn- run-lines
  "Runs `lines` (strings or maps to JSON-encode) synchronously through `streams/run`
  and returns parsed JSON responses."
  ([lines]
   (run-lines (server/create-server
               {:server-info (server/server-info "Test MCP Server" "1.0.0"
                                                 :instructions "Instructions on how to use this server"
                                                 :logging :debug)
                :serde (cheshire/serde {}) :executor nil})
              lines))
  ([session lines]
   (let [payload (str (str/join "\n" (map #(if (string? %) % (json/write-json-str %)) lines)) "\n")
         in (ByteArrayInputStream. (.getBytes payload "UTF-8"))
         out (ByteArrayOutputStream.)]
     (streams/run session in out {})
     (with-open [rdr (io/reader (ByteArrayInputStream. (.toByteArray out)) :encoding "UTF-8")]
       (vec (read-responses rdr))))))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/let} with-stdio-server
  "Creates a piped stdio test server. `opts` may contain :setup (fn [server]),
  :init? (default true), and :caps (initialize capabilities map)."
  [[binding opts] & body]
  `(let [opts# (or ~opts {})
         {:keys [~'stdin ~'stdout ~'server] :as s#} (test-in/create-server)]
     (when-let [setup# (:setup opts#)] (setup# ~'server))
     (when (:init? opts# true)
       (if-let [caps# (:caps opts#)]
         (test-in/initialize s# caps#)
         (test-in/initialize s#)))
     (with-open [_out# ~'stdout
                 _in# ~'stdin]
       (let [~binding s#]
         ~@body))))

(defn add-some-resources [server]
  (server/add-resource server
                       (server/resource-spec "http://resource.txt" "My Resource"
                                             (fn [_ _] "Resource contents")
                                             :description "A big file of works"
                                             :mime-type "text/plain")))

(defn add-some-resource-templates [server]
  (server/add-resource-template server
                                (server/resource-template "file:///{temp}.txt" "General file"
                                                          :description "General file template"
                                                          :mime-type "text/plain"
                                                          :annotations {:audience [:user :assistant]
                                                                        :priority 3.4})))

(deftest pretty-printed-stdio-framing-test
  (let [srv (server/create-server {:server-info (server/server-info "test" "1")
                                   :serde (cheshire/serde {:pretty true})})
        id "first\r\nsecond"]
    (is (= [{"jsonrpc" "2.0" "result" {} "id" id}]
           (run-lines srv [{:jsonrpc "2.0" :method "ping" :params {} :id id}])))))

(deftest jsonrpc-framing-test
  (are [line expected] (match? [expected] (run-lines [line]))
    {:jsonrpc "2.0" :method "ping" :params {} :id 1}
    {"jsonrpc" "2.0" "result" {} "id" 1}

    {:jsonrpc "2.0" :method "ping" :params nil :id 2}
    {"jsonrpc" "2.0" "result" {} "id" 2}

    {:jsonrpc "2.0" :method "ping" :params {} :id 9999999999999}
    {"jsonrpc" "2.0" "result" {} "id" 9999999999999}

    {:jsonrpc "2.0" :method "ping" :params {} :id "string-id"}
    {"jsonrpc" "2.0" "result" {} "id" "string-id"}

    {:jsonrpc "2.0" :method "invalid/method" :params {} :id 3}
    {"jsonrpc" "2.0" "error" {"code" -32601 "message" string?} "id" 3}

    {:method "ping" :id 4}
    {"jsonrpc" "2.0" "error" {"code" -32600 "message" string?} "id" (m/any-of nil? int?)}

    "invalid json{"
    {"jsonrpc" "2.0" "error" {"code" -32700 "message" string?} "id" nil}

    [{:jsonrpc "2.0" :method "ping" :params {} :id 1}
     {:jsonrpc "2.0" :method "tools/list" :params {} :id 2}
     {:jsonrpc "2.0" :method "prompts/list" :params {} :id 3}]
    {"jsonrpc" "2.0"
     "error" {"code" -32600 "message" "Invalid Request" "data" "Batch requests are not supported"}
     "id" nil}

    []
    {"jsonrpc" "2.0"
     "error" {"code" -32600 "message" "Invalid Request" "data" "Batch requests are not supported"}
     "id" nil}))

(deftest initialize-test
  (testing "Initialize negotiates protocol versions and returns server capabilities"
    (are [req-version caps expected-version]
         (match? [{"jsonrpc" "2.0"
                   "result" {"protocolVersion" expected-version
                             "capabilities" map?
                             "serverInfo" {"name" "Test MCP Server"
                                           "version" "1.0.0"}}
                   "id" 1}]
                 (run-lines [{:jsonrpc "2.0" :method "initialize" :id 1
                              :params {:protocolVersion req-version
                                       :capabilities caps
                                       :clientInfo {:name "Test Client" :version "1.0.0"}}}]))
      init/server-protocol-version {} init/server-protocol-version
      "2025-06-18" {} "2025-06-18"
      "invalid-version" {} init/server-protocol-version
      "1999-01-01" {} init/server-protocol-version
      init/server-protocol-version {:tools {} :prompts {} :resources {:subscribe true} :logging {} :sampling {}}
      init/server-protocol-version))

  (testing "Initialize rejects invalid params without initializing session"
    (with-stdio-server [s {:init? false}]
      (are [params expected-msg]
           (match? {"jsonrpc" "2.0"
                    "error" {"code" -32602 "message" expected-msg}
                    "id" int?}
                   (call-one s "initialize" params))
        {:protocolVersion "" :capabilities {} :clientInfo {:name "Test" :version "1"}}
        "Param 'protocolVersion' must be a non-empty string"

        {:protocolVersion 123 :capabilities {} :clientInfo {:name "Test" :version "1"}}
        "Param 'protocolVersion' must be a non-empty string"

        {:protocolVersion init/server-protocol-version :capabilities [] :clientInfo {:name "Test" :version "1"}}
        "Param 'capabilities' must be an object"

        {:protocolVersion init/server-protocol-version :clientInfo {:name "Test" :version "1"}}
        "Param 'capabilities' must be an object"

        {:protocolVersion init/server-protocol-version :capabilities {} :clientInfo {:name "Test"}}
        "Param 'clientInfo' must be an object with string 'name' and 'version'"

        {:protocolVersion init/server-protocol-version :capabilities {} :clientInfo "Test"}
        "Param 'clientInfo' must be an object with string 'name' and 'version'"))))

(deftest initialized-test
  (let [{:keys [stdin stdout]} (test-in/create-server)]
    ;; Invalid initialize does not mark session as initialized
    (is (match? {"error" {"code" -32602 "message" "Param 'capabilities' must be an object"}
                 "id" int? "jsonrpc" "2.0"}
                (call-one {:stdin stdin :stdout stdout} "initialize"
                          {:protocolVersion init/server-protocol-version
                           :capabilities "bad"
                           :clientInfo {:name "Test Client" :version "1.0.0"}})))
    ;; Notifications produce no response; subsequent valid initialize + ping succeed
    (test-in/print-notif stdin "notifications/initialized" {})
    (test-in/print-req stdin "initialize"
                       {:protocolVersion init/server-protocol-version
                        :capabilities {}
                        :clientInfo {:name "Test Client" :version "1.0.0"}})
    (test-in/print-notif stdin "notifications/initialized" {})
    (test-in/print-req stdin "ping" {})
    (.close stdin)
    (is (match? [{"jsonrpc" "2.0" "result" {"protocolVersion" init/server-protocol-version} "id" int?}
                 {"jsonrpc" "2.0" "result" {} "id" int?}]
                (vec (read-responses stdout))))))

(deftest resources-test
  (testing "Without the resources capability, all three resource methods return method-not-found"
    (with-stdio-server [s {}]
      (are [method params expected-msg]
           (match? {"jsonrpc" "2.0" "error" {"code" -32601 "message" expected-msg} "id" int?}
                   (call-one s method params))
        "resources/list" {} "Method 'resources/list' not found."
        "resources/templates/list" {} "Method 'resources/templates/list' not found."
        "resources/read" {:uri "file:///nonexistent.txt"} "Method 'resources/read' not found.")))

  (testing "When resources and templates are configured, list, read, miss, and templates/list work"
    (with-stdio-server [s {:setup #(do (add-some-resources %) (add-some-resource-templates %))}]
      (are [method params expected]
           (match? (assoc expected "jsonrpc" "2.0" "id" int?)
                   (call-one s method params))
        "resources/list" {}
        {"result" {"resources" [{"uri" "http://resource.txt"
                                 "mimeType" "text/plain"
                                 "name" "My Resource"
                                 "description" "A big file of works"}]}}

        "resources/read" {:uri "http://resource.txt"}
        {"result" {"contents" [{"uri" "http://resource.txt"
                                "text" "Resource contents"
                                "mimeType" "text/plain"}]}}

        "resources/read" {:uri "file:///nonexistent.txt"}
        {"error" {"code" -32002 "data" {"uri" "file:///nonexistent.txt"} "message" "Resource Not Found"}}

        "resources/templates/list" {}
        {"result" {"resourceTemplates" [{"annotations" {"audience" ["user" "assistant"] "priority" 3.4}
                                         "description" "General file template"
                                         "mimeType" "text/plain"
                                         "name" "General file"
                                         "uriTemplate" "file:///{temp}.txt"}]}}))))

;; :title, :icons, and :_meta flow through list endpoints verbatim and inbound :_meta
;; is exposed via core/request-meta with string keys.
(deftest metadata-flows-to-wire-test
  (testing "Tool, prompt, resource, and template :title, :icons, :_meta and inbound request-meta"
    (let [captured (atom [])]
      (with-stdio-server [s {:setup (fn [srv]
                                      (server/add-tool
                                       srv (server/tool "echo" (server/obj-schema "P" {} [])
                                                        (fn [ex _] (swap! captured conj (c/request-meta ex)) "ok")
                                                        :description "Echo tool"
                                                        :icons [(server/icon "https://example.com/tool.png"
                                                                             :mime-type "image/png" :sizes ["32x32"])]
                                                        :_meta {:com.example/tag-name "alpha"
                                                                :keep-as-is 1
                                                                :nested {:also-untouched "x"}}))
                                      (server/add-prompt
                                       srv (server/prompt "code_review"
                                                          (fn [_ _] (c/prompt-result "ok" :description "ok"))
                                                          :description "Code review prompt"
                                                          :title "Code Review"
                                                          :icons [(server/icon "https://example.com/prompt.svg"
                                                                               :mime-type "image/svg+xml" :sizes ["any"])]
                                                          :_meta {:com.example/owner "team-a" :keep-as-is true}))
                                      (server/add-resource
                                       srv (server/resource-spec "file:///doc.txt" "doc" (fn [_ _] "hello")
                                                                 :description "Documentation"
                                                                 :mime-type "text/plain"
                                                                 :title "Friendly Docs"))
                                      (server/add-resource-template
                                       srv (server/resource-template "file:///{name}.txt" "general_file"
                                                                     :description "General file"
                                                                     :mime-type "text/plain"
                                                                     :title "General File Template"
                                                                     :icons [(server/icon "https://example.com/folder.png"
                                                                                          :mime-type "image/png" :sizes ["48x48"])]
                                                                     :_meta {:com.example/family "filesystem" :keep-as-is 99})))}]
        (are [method expected] (match? {"result" expected} (call-one s method {}))
          "tools/list"
          {"tools" [{"name" "echo"
                     "icons" [{"src" "https://example.com/tool.png" "mimeType" "image/png" "sizes" ["32x32"]}]
                     "_meta" {"com.example/tag-name" "alpha" "keep-as-is" 1 "nested" {"also-untouched" "x"}}}]}

          "prompts/list"
          {"prompts" [{"name" "code_review"
                       "title" "Code Review"
                       "description" "Code review prompt"
                       "icons" [{"src" "https://example.com/prompt.svg" "mimeType" "image/svg+xml" "sizes" ["any"]}]
                       "_meta" {"com.example/owner" "team-a" "keep-as-is" true}}]}

          "resources/list"
          {"resources" [{"uri" "file:///doc.txt" "name" "doc" "title" "Friendly Docs"
                         "description" "Documentation" "mimeType" "text/plain"}]}

          "resources/templates/list"
          {"resourceTemplates" [{"uriTemplate" "file:///{name}.txt"
                                 "name" "general_file"
                                 "title" "General File Template"
                                 "description" "General file"
                                 "mimeType" "text/plain"
                                 "icons" [{"src" "https://example.com/folder.png" "mimeType" "image/png" "sizes" ["48x48"]}]
                                 "_meta" {"com.example/family" "filesystem" "keep-as-is" 99}}]})
        (let [r1 (call-one s "tools/call" {:name "echo" :arguments {}
                                           :_meta {:com.example/trace-id "abc-123" :other-key "v"}})
              r2 (call-one s "tools/call" {:name "echo" :arguments {}})]
          (is (match? {:responses [{"result" {"content" [{"type" "text" "text" "ok"}] "isError" false}}
                                   {"result" {"content" [{"type" "text" "text" "ok"}] "isError" false}}]
                       :captured [{"com.example/trace-id" "abc-123" "other-key" "v"} nil]}
                      {:responses [r1 r2] :captured @captured}))))))

  (testing "A resource descriptor has the same wire shape in resources/list and as a resource link"
    (let [uri "file:///doc.txt"
          descriptor (c/resource-desc uri "doc" :description "Documentation" :mime-type "text/plain"
                                      :annotations {:audience :user :lastModified "2026-08-01T00:00:00Z"}
                                      :title "Docs" :size 5 :icons [{:src "https://example.com/doc.png"}]
                                      :_meta {:com.example/source "wiki" :keep-as-is "v1"})
          expected {"uri" uri "name" "doc" "title" "Docs"
                    "description" "Documentation" "mimeType" "text/plain" "size" 5
                    "icons" [{"src" "https://example.com/doc.png"}]
                    "annotations" {"audience" ["user"] "lastModified" "2026-08-01T00:00:00Z"}
                    "_meta" {"com.example/source" "wiki" "keep-as-is" "v1"}}]
      (with-stdio-server [s {:setup (fn [srv]
                                      (server/add-resource srv (assoc descriptor :handler (fn [_ _] "hello")))
                                      (server/add-tool srv (server/tool "link" (server/obj-schema nil {} [])
                                                                        (fn [_ _] (c/resource-link descriptor))
                                                                        :description "Link to the docs")))}]
        (is (= [{"resources" [expected]}
                {"content" [(assoc expected "type" "resource_link")] "isError" false}]
               [(get (call-one s "resources/list" {}) "result")
                (get (call-one s "tools/call" {:name "link" :arguments {}}) "result")])))))

  (testing "Apps tool metadata links to an HTML resource with CSP on the payload"
    (let [uri "ui://soundfonts/player.html"
          mime-type "text/html;profile=mcp-app"
          html "<html>Player</html>"
          domains ["https://paulrosen.github.io"]
          schema (server/obj-schema nil {} [])]
      (with-stdio-server [s {:setup (fn [srv]
                                      (server/add-resource
                                       srv (server/resource-spec uri "player"
                                                                 (fn [_ _] (apps/html-resource uri html :connect-domains domains))
                                                                 :description "Soundfont player"
                                                                 :mime-type apps/html-mime-type))
                                      (server/add-tool srv (server/tool "show-player" schema (fn [_ _] "Soundfont player")
                                                                        :description "Open the soundfont player"
                                                                        :_meta (apps/meta uri)))
                                      (server/add-tool srv (server/tool "refresh-player" schema (fn [_ _] "Refreshed")
                                                                        :description "Refresh player data"
                                                                        :_meta apps/app-only-meta)))}]
        (let [listing (call-one s "tools/list" {})
              read-result (call-one s "resources/read" {:uri uri})]
          (is (= {:tools [{"name" "refresh-player" "_meta" {"ui" {"visibility" ["app"]}}}
                          {"name" "show-player" "_meta" {"ui" {"resourceUri" uri}}}]
                  :read {"contents" [{"uri" uri "mimeType" mime-type "text" html
                                      "_meta" {"ui" {"csp" {"connectDomains" domains}}}}]}}
                 {:tools (mapv #(select-keys % ["name" "_meta"]) (get-in listing ["result" "tools"]))
                  :read (get read-result "result")})))))))

(deftest prompts-test
  (with-stdio-server [{:keys [server stdin stdout] :as s} {}]
    (are [method params expected]
         (match? (assoc expected "jsonrpc" "2.0" "id" int?)
                 (call-one s method params))
      "prompts/list" {} {"result" {"prompts" []}}
      "prompts/list" {:cursor "next-page"} {"error" {"code" -32602 "message" "Invalid cursor"}}
      "prompts/get" {:name "non-existent-prompt"} {"error" {"code" -32602 "message" "Prompt non-existent-prompt not found"}})

    (server/add-prompt server
                       (server/prompt "My Prompt"
                                      (fn [_ arguments]
                                        (c/prompt-result [(str arguments)
                                                          (c/image-content (byte-array [1 2 3]) "image/png"
                                                                           {:annotations {:priority 4.5 :audience :user}})]
                                                         :description "Great selection"))
                                      :description "Bigliest prompt, trust me folks"
                                      :arguments [(server/prompt-arg "nuts" :description "Nut type" :required true)
                                                  (server/prompt-arg "bolts" :description "Bolt type" :required false)]))
    (test-in/print-req stdin "prompts/list" {})
    (test-in/print-req stdin "prompts/get" {:name "My Prompt" :arguments {:nuts "Big nut" :bolts "Small bolt"}})
    (.close stdin)
    (is (match? [{"jsonrpc" "2.0" "method" "notifications/prompts/list_changed"}
                 {"id" int? "jsonrpc" "2.0"
                  "result" {"prompts" [{"name" "My Prompt"
                                        "arguments" [{"name" "nuts" "required" true "description" "Nut type"}
                                                     {"name" "bolts" "required" false "description" "Bolt type"}]
                                        "description" "Bigliest prompt, trust me folks"}]}}
                 {"id" int? "jsonrpc" "2.0"
                  "result" {"messages" [{"content" {"text" "{:nuts \"Big nut\", :bolts \"Small bolt\"}"}}
                                        {"content" {"annotations" {"priority" 4.5 "audience" ["user"]}
                                                    "type" "image" "mimeType" "image/png" "data" "AQID"}}]
                            "description" "Great selection"}}]
                (vec (read-responses stdout))))))

(deftest tool-builder-compatibility-test
  (let [handler (fn [_ _] "done")
        icons [{:src "https://example.com/tool.png"}]
        schema (server/obj-schema nil {:ids (server/arr-schema nil (server/int-schema nil 0 nil nil nil nil) false 0 nil)}
                                  ["ids"] false nil)]
    (is (= {:name "ids"
            :inputSchema {:type "object" :required ["ids"] :additionalProperties false
                          :properties {:ids {:type "array" :uniqueItems false :minItems 0
                                             :items {:type "integer" :minimum 0}}}}
            :handler handler
            :annotations {:readOnlyHint false}
            :icons icons}
           (server/tool "ids" schema handler
                        :annotations (server/tool-annotations :read-only-hint false)
                        {:icons icons})))))

(deftest spec-builders-reject-unknown-options-test
  (let [handler (fn [_ _] nil)]
    (are [option form] (= {:unknown [option]}
                          (try form (catch clojure.lang.ExceptionInfo e (ex-data e))))
      :websiteUrl (server/server-info "test" "1" :websiteUrl "https://example.com")
      :mimeType (server/icon "https://example.com/icon.png" {:mimeType "image/png"})
      :required? (server/prompt-arg "arg" :required? false)
      :argument (server/prompt "prompt" handler :argument nil)
      :mimeType (server/resource-spec "file:///a" "a" handler {:mimeType "text/plain"})
      :mimeType (server/resource-template "file:///{path}" "file" :mimeType "text/plain")
      :readOnlyHint (server/tool-annotations :readOnlyHint false)
      :outputSchema (server/tool "tool" {:type "object"} handler :outputSchema {:type "object"}))))

(deftest server-mutations-require-shared-server-test
  (let [srv (test-in/test-server)
        session (runtime/new-session srv {})
        request (legacy/create-req-session (request/create session) nil)
        tool (server/tool "tool" {:type "object"} (constantly "ok"))]
    (doseq [target [nil {} (atom {}) session request]]
      (are [mutate!] (= {:target-type (type target)}
                        (try (mutate! target)
                             (catch clojure.lang.ExceptionInfo e (ex-data e))))
        #(server/add-tool % tool)
        #(server/configure! % {})
        #(server/configure! % {:page-size 2})))
    (is (identical? srv (server/add-tool (c/server request) tool)))))

(deftest tools-test
  (let [sum-tool (server/tool "Sum tool"
                              (server/obj-schema "Params for tool" {:a (server/int-schema "First number")
                                                                    :b (server/int-schema "Second number")}
                                                 ["a" "b"])
                              (fn [_ {:keys [a b]}] (+ a b))
                              :description "Tool that sums two numbers")
        img-tool (server/tool "Show image tool"
                              (server/obj-schema "Params for tool" {:funny? (server/bool-schema "Should the image be funny?")} [])
                              (fn [_ _] (c/image-content (byte-array [1 2 3]) "image/png"
                                                         {:annotations {:priority 0 :audience :user}}))
                              :description "Tool that shows an image")
        err-tool (server/tool "Error tool" (server/obj-schema "Params for tool" {} [])
                              (fn [_ _] (throw (ex-info "A" {})))
                              :description "Tool that has an error")
        coll-tool (server/tool "Coll return tool" (server/obj-schema "Params for tool" {} [])
                               (fn [_ _]
                                 ["A" "C"
                                  (c/text-content "HI" {:annotations {:priority 1.5 :audience :user}})
                                  (c/image-content (byte-array [1]) "image/jpeg" {:annotations {:priority 1.5 :audience [:user :assistant]}})
                                  (c/audio-content (byte-array [1]) "audio/mpeg")
                                  (c/embedded-content (c/resource (byte-array [1]) "application/octet-stream" "resource://example/bytes"))
                                  (c/resource (ByteArrayInputStream. (byte-array [1])) "application/octet-stream" "resource://example/stream")
                                  (c/embedded-content (c/resource "Text as resource" "text/plain" "resource://example/text"))
                                  (c/resource "Text as resource" "text/plain" "resource://example/text-direct")
                                  (c/embedded-content (c/resource "{\"a\": 1}" "text/json" "https://localhost/x.json"
                                                                  :_meta {"com.example/source" "resource"})
                                                      {:_meta {"com.example/source" "block"}})])
                               :description "Tool returns a lot of things")
        err-ret-tool (server/tool "Error return tool" (server/obj-schema "Params for tool" {} [])
                                  (fn [_ _] (c/tool-error "An error happened")))
        bad-embed-tool (server/tool "bad-embed" (server/obj-schema nil {} [])
                                    (fn [_ _] (c/embedded-content (c/resource "missing-uri" nil nil)))
                                    :description "Bad")]
    (with-stdio-server [{:keys [server stdin stdout] :as s}
                        {:setup #(server/add-tool % sum-tool)}]
      (are [method params expected]
           (match? (assoc expected "jsonrpc" "2.0" "id" int?)
                   (call-one s method params))
        "tools/list" {}
        {"result" {"tools" [{"name" "Sum tool"
                             "description" "Tool that sums two numbers"
                             "inputSchema" {"properties" {"a" {"type" "integer" "description" "First number"}
                                                          "b" {"type" "integer" "description" "Second number"}}
                                            "required" ["a" "b"]
                                            "type" "object"
                                            "description" "Params for tool"}}]}}

        "tools/list" {:cursor "page-2"}
        {"error" {"code" -32602 "message" "Invalid cursor"}}

        "tools/call" {:name "non-existent-tool" :arguments {}}
        {"error" {"code" -32602 "message" "Tool non-existent-tool not found"}}

        "tools/call" {:name "Sum tool" :arguments {:a 1 :b 2}}
        {"result" {"content" [{"text" "3"}] "isError" false}})

      ;; Register remaining tools post-init to verify list_changed notification and all tool result shapes
      (doseq [t [img-tool err-tool coll-tool err-ret-tool bad-embed-tool]]
        (server/add-tool server t))
      (doseq [[method params] [["tools/call" {:name "Show image tool" :arguments {:funny? 1}}]
                               ["tools/call" {:name "Error tool" :arguments {}}]
                               ["tools/call" {:name "Coll return tool" :arguments {}}]
                               ["tools/call" {:name "Error return tool" :arguments {}}]
                               ["tools/call" {:name "bad-embed" :arguments {}}]
                               ["ping" {}]]]
        (test-in/print-req stdin method params))
      (.close stdin)
      (let [[notifs replies] (split-at 5 (vec (read-responses stdout)))]
        (is (match? {:notifs (repeat 5 {"jsonrpc" "2.0" "method" "notifications/tools/list_changed"})
                     :replies [{"id" int? "jsonrpc" "2.0"
                                "result" {"content" [{"annotations" {"priority" 0 "audience" ["user"]}
                                                      "mimeType" "image/png" "data" "AQID"}]
                                          "isError" false}}
                               {"id" int? "jsonrpc" "2.0" "error" {"code" -32603 "message" "Internal server error"}}
                               {"id" int? "jsonrpc" "2.0"
                                "result" {"content" [{"text" "A" "type" "text"}
                                                     {"text" "C" "type" "text"}
                                                     {"text" "HI" "annotations" {"priority" 1.5 "audience" ["user"]} "type" "text"}
                                                     {"annotations" {"priority" 1.5 "audience" ["user" "assistant"]}
                                                      "type" "image" "mimeType" "image/jpeg" "data" "AQ=="}
                                                     {"type" "audio" "mimeType" "audio/mpeg" "data" "AQ=="}
                                                     {"resource" {"uri" "resource://example/bytes" "blob" "AQ==" "mimeType" "application/octet-stream"} "type" "resource"}
                                                     {"resource" {"uri" "resource://example/stream" "blob" "AQ==" "mimeType" "application/octet-stream"} "type" "resource"}
                                                     {"resource" {"uri" "resource://example/text" "text" "Text as resource" "mimeType" "text/plain"} "type" "resource"}
                                                     {"resource" {"uri" "resource://example/text-direct" "text" "Text as resource" "mimeType" "text/plain"} "type" "resource"}
                                                     {"resource" {"uri" "https://localhost/x.json" "text" "{\"a\": 1}"
                                                                  "mimeType" "text/json" "_meta" {"com.example/source" "resource"}}
                                                      "_meta" {"com.example/source" "block"} "type" "resource"}]
                                          "isError" false}}
                               {"id" int? "jsonrpc" "2.0"
                                "result" {"content" [{"text" "An error happened" "type" "text"}] "isError" true}}
                               {"id" int? "jsonrpc" "2.0" "error" {"code" -32603 "message" "Internal server error"}}
                               {"id" int? "jsonrpc" "2.0" "result" {}}]}
                    {:notifs notifs :replies replies}))))))

(deftest complete-test
  (let [specific-ctx (atom [])
        general-ctx (atom [])]
    (with-stdio-server [{:keys [server] :as s}
                        {:setup (fn [srv]
                                  (server/add-completion
                                   srv (server/completion :prompt "test-prompt"
                                                          (fn [_ {:keys [context]}]
                                                            (swap! specific-ctx conj context)
                                                            (c/completion-result ["AAAA" "CCC"])))))}]
      (are [params expected] (match? (assoc expected "id" int? "jsonrpc" "2.0")
                                     (call-one s "completion/complete" params))
        {:ref {:type "ref/prompt" :name "test-prompt"}
         :argument {:name "arg1" :value "test"}
         :context {:arguments {:arg0 "v0"}}}
        {"result" {"completion" {"hasMore" false "total" 2 "values" ["AAAA" "CCC"]}}}

        {:ref {:type "ref/prompt" :name "test-prompt"}
         :argument {:name "arg1" :value "test"}}
        {"result" {"completion" {"hasMore" false "total" 2 "values" ["AAAA" "CCC"]}}}

        {:ref {:type "ref/prompt" :name "unknown-prompt"}
         :argument {:name "arg1" :value "test"}}
        {"error" {"code" -32602 "message" "Completion ref/prompt/unknown-prompt not found"}})

      (server/set-completion-handler
       server (fn [_ {:keys [ref argument context]}]
                (swap! general-ctx conj context)
                (c/completion-result [(:type ref) (:name ref) (:name argument) (:value argument)])))

      (are [params expected] (match? (assoc expected "id" int? "jsonrpc" "2.0")
                                     (call-one s "completion/complete" params))
        {:ref {:type "ref/prompt" :name "test-prompt"} :argument {:name "arg1" :value "test"}}
        {"result" {"completion" {"hasMore" false "total" 2 "values" ["AAAA" "CCC"]}}}

        {:ref {:type "ref/prompt" :name "unknown-prompt"}
         :argument {:name "arg1" :value "test"}
         :context {:arguments {:arg1 "v1"}}}
        {"result" {"completion" {"hasMore" false "total" 4 "values" ["ref/prompt" "unknown-prompt" "arg1" "test"]}}}

        {:ref {:type "ref/prompt" :name "unknown-prompt"} :argument {:name "arg1" :value "test"}}
        {"result" {"completion" {"hasMore" false "total" 4 "values" ["ref/prompt" "unknown-prompt" "arg1" "test"]}}})

      (is (= {:specific [{:arguments {:arg0 "v0"}} nil nil]
              :general [{:arguments {:arg1 "v1"}} nil]}
             {:specific @specific-ctx :general @general-ctx})))))

(deftest server-to-client-requests-test
  (testing "Server-initiated roots/list, sampling, form elicitation, and URL elicitation round-trips"
    (let [sreq (legacy/sampling-request "Hello" (legacy/model-preferences [{:name "claude-3"}] nil nil) nil nil)
          elicit-schema {:type "object"
                         :properties {:name {:type "string" :description "User's full name"}}
                         :required ["name"]}]
      (with-stdio-server [s {:caps {:roots {} :sampling {} :elicitation {:form {} :url {}}}
                             :setup (fn [srv]
                                      (doseq [[n f]
                                              [["roots" (fn [ex _] (.thenApply (legacy/list-roots ex) #(str "Roots " %)))]
                                               ["sample" (fn [ex _] (.thenApply (legacy/sampling ex sreq) #(str "Sampling " %)))]
                                               ["elicit" (fn [ex _] (.thenApply (legacy/elicitation ex "Please provide your name" elicit-schema) #(str "Got " %)))]
                                               ["elicit-url" (fn [ex _] (.thenApply (legacy/elicitation-url ex "Please authorize access" "https://auth.example.com/connect" "elicit-123")
                                                                                    #(str "Got " (:action %))))]]]
                                        (server/add-tool srv (server/tool n (server/obj-schema "D" {} []) f :description n))))}]
        (are [tool-name client-resp expected-req expected-text]
             (match? {:req (assoc expected-req "id" int? "jsonrpc" "2.0")
                      :reply {"id" int? "jsonrpc" "2.0"
                              "result" {"content" [{"text" expected-text "type" "text"}] "isError" false}}}
                     (do
                       (test-in/print-req (:stdin s) "tools/call" {:name tool-name :arguments {}})
                       {:req (test-in/get-req-and-resp s client-resp)
                        :reply (json/read-json (.readLine ^BufferedReader (:stdout s)))}))
          "roots"
          {:roots [{:uri "file:///home/user/projects/myproject" :name "My Project"}]}
          {"method" "roots/list"}
          "Roots [{:uri \"file:///home/user/projects/myproject\", :name \"My Project\"}]"

          "sample"
          {:role "assistant" :content {:type "text" :text "The capital of France is Paris."}
           :model "claude-3-sonnet-20240307" :stopReason "endTurn"}
          {"method" "sampling/createMessage"
           "params" {"messages" [{"content" {"text" "Hello" "type" "text"}}]
                     "modelPreferences" {"hints" [{"name" "claude-3"}]}}}
          "Sampling {:role \"assistant\", :content {:type \"text\", :text \"The capital of France is Paris.\"}, :model \"claude-3-sonnet-20240307\", :stopReason \"endTurn\"}"

          "elicit"
          {:action "accept" :content {:name "Ada Lovelace"}}
          {"method" "elicitation/create"
           "params" {"message" "Please provide your name"
                     "requestedSchema" {"type" "object"
                                        "properties" {"name" {"type" "string" "description" "User's full name"}}
                                        "required" ["name"]}}}
          "Got {:action \"accept\", :content {:name \"Ada Lovelace\"}}"

          "elicit-url"
          {:action "accept"}
          {"method" "elicitation/create"
           "params" {"mode" "url" "message" "Please authorize access"
                     "url" "https://auth.example.com/connect" "elicitationId" "elicit-123"}}
          "Got accept"))))

  (testing "Unsupported elicitation capabilities return nil without emitting a client request"
    (are [caps invoke-fn]
         (match? {:reply {"jsonrpc" "2.0" "id" int?
                          "result" {"content" [{"text" "done" "type" "text"}] "isError" false}}
                  :ret nil}
                 (let [tool-result (atom ::unset)]
                   (with-stdio-server [s {:caps caps
                                          :setup #(server/add-tool
                                                   % (server/tool "ask" (server/obj-schema "D" {} [])
                                                                  (fn [ex _] (reset! tool-result (invoke-fn ex)) "done")))}]
                     {:reply (call-one s "tools/call" {:name "ask" :arguments {}})
                      :ret @tool-result})))
      {:roots {} :sampling {}} #(legacy/elicitation % "Name?" {:type "object"})
      {:roots {} :sampling {} :elicitation {:form {}}} #(legacy/elicitation-url % "msg" "https://example.com" "id-1")))

  (testing "listing roots with progress callback"
    (let [callback-results (atom [])]
      (with-stdio-server [{:keys [stdin stdout]}
                          {:setup (fn [srv]
                                    (server/add-tool
                                     srv (server/tool "Test" (server/obj-schema "D" {} [])
                                                      (fn [ex _]
                                                        (.thenApply (legacy/list-roots ex {:progress-callback #(swap! callback-results conj %)})
                                                                    #(str "Here's your roots " %))))))}]
        (test-in/print-req stdin "tools/call" {:name "Test" :arguments {}})
        (let [list-roots-req (json/read-json (.readLine ^BufferedReader stdout))
              progress-token (get-in list-roots-req ["params" "_meta" "progressToken"])]
          (test-in/print-notif stdin "notifications/progress"
                               {:progressToken progress-token :progress 25 :total 100 :message "starting"})
          (test-in/print-notif stdin "notifications/progress"
                               {:progressToken progress-token :progress 100 :total 100 :message "Complete!"})
          (write-raw-message stdin {:jsonrpc "2.0" :id (get list-roots-req "id")
                                    :result {:roots [{:uri "file:///home/user/projects/myproject" :name "My Project"}]}})
          (.close stdin)
          (is (match? {:req {"id" int? "jsonrpc" "2.0" "method" "roots/list"
                             "params" {"_meta" {"progressToken" string?}}}
                       :responses [{"id" int? "jsonrpc" "2.0"
                                    "result" {"content" [{"text" "Here's your roots [{:uri \"file:///home/user/projects/myproject\", :name \"My Project\"}]"
                                                          "type" "text"}]
                                              "isError" false}}]
                       :progress [{:message "starting" :progress 25 :progressToken progress-token :total 100}
                                  {:message "Complete!" :progress 100 :progressToken progress-token :total 100}]}
                      {:req list-roots-req
                       :responses (vec (read-responses stdout))
                       :progress @callback-results}))))))

  (testing "listing roots with cancel emits notifications/cancelled"
    (with-stdio-server [{:keys [stdin stdout]}
                        {:setup #(server/add-tool
                                  % (server/tool "Test" (server/obj-schema "D" {} [])
                                                 (fn [ex _] (.cancel (legacy/list-roots ex) true) "Whatever")))}]
      (test-in/print-req stdin "tools/call" {:name "Test" :arguments {}})
      (.close stdin)
      (let [client-req (vec (read-responses stdout))
            roots-id (get-in client-req [0 "id"])]
        (is (match? [{"id" int? "jsonrpc" "2.0" "method" "roots/list"}
                     {"jsonrpc" "2.0" "method" "notifications/cancelled" "params" {"requestId" roots-id}}
                     {"id" int? "jsonrpc" "2.0"
                      "result" {"content" [{"text" "Whatever" "type" "text"}] "isError" false}}]
                    client-req))))))

(deftest logging-and-error-handling-test
  (with-stdio-server [s {:setup add-some-resources}]
    (are [method params expected]
         (match? (assoc expected "jsonrpc" "2.0" "id" int?)
                 (call-one s method params))
      "logging/setLevel" {:level "debug"} {"result" {}}
      "logging/setLevel" {:level "invalid-level"} {"error" {"code" -32602 "message" "Unsupported logging level invalid-level"}}
      "logging/setLevel" {:level 123} {"error" {"code" -32602 "message" string?}}
      "resources/read" {} {"error" {"code" -32602 "message" "Param 'uri' needs to be a string."}})))

(deftest protocol-flow-test
  (testing "Complete protocol flow and pipelined requests"
    (let [{:keys [stdin stdout server]} (test-in/create-server)]
      (add-some-resources server)
      (test-in/print-req stdin "initialize"
                         {:protocolVersion init/server-protocol-version
                          :capabilities {}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})
      (test-in/print-notif stdin "notifications/initialized" {})
      (doseq [m ["tools/list" "prompts/list" "resources/list" "ping"]]
        (test-in/print-req stdin m {}))
      (.close stdin)
      (let [responses (vec (read-responses stdout))]
        (is (match? {:responses (repeat 5 {"jsonrpc" "2.0" "result" map? "id" int?})
                     :distinct-ids 5}
                    {:responses responses
                     :distinct-ids (count (set (map #(get % "id") responses)))}))))))

(deftest stream-processing-fallback-test
  (let [session (server/create-server {:server-info (server/server-info "Test" "1.0")
                                       :serde (cheshire/serde {})
                                       :expose-error-messages? true})
        conn (streams/connection session)
        failure (ex-info "Transport failure detail" {:private true})
        req-msg "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"
        notif-msg "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"
        run (fn [dispatch msg]
              (with-redefs [rpc/handle-parsed dispatch]
                (let [result (streams/process conn msg)]
                  (if (instance? CompletableFuture result) @result result))))]
    (are [dispatch msg expected] (= expected (run dispatch msg))
      (fn [& _] (throw failure)) req-msg {:jsonrpc "2.0" :id 1 :error {:code -32603 :message "Internal server error"}}
      (fn [& _] (CompletableFuture/failedFuture failure)) req-msg {:jsonrpc "2.0" :id 1 :error {:code -32603 :message "Internal server error"}}
      (fn [& _] (throw failure)) notif-msg nil
      (fn [& _] (CompletableFuture/failedFuture failure)) notif-msg nil)
    (testing "cancellation suppresses a synchronous dispatch failure"
      (let [tracker (cancel/make-tracker)]
        (with-redefs [rpc/handle-parsed (fn [& _]
                                          (cancel/cancel-id! tracker 1)
                                          (throw failure))]
          (is (nil? (streams/process conn req-msg tracker))))))
    (testing "pre-parse exceptions return internal error with nil id"
      (with-redefs [rpc/parse-string (fn [& _] (throw failure))]
        (is (= {:jsonrpc "2.0" :id nil :error {:code -32603 :message "Internal server error"}}
               (streams/process conn req-msg)))))))

(deftest stream-response-serialization-failure-test
  (doseq [async? [false true]
          fallback-fails? [false true]]
    (testing (str {:async? async? :fallback-fails? fallback-fails?})
      (let [delegate (cheshire/serde {})
            serde (reify ser/Serializer
                    (serialize [_ response]
                      (when (and (= "first" (:id response))
                                 (or fallback-fails? (contains? response :result)))
                        (throw (ex-info "Serialization failure detail" {})))
                      (ser/serialize delegate response))
                    (deserialize [_ text] (ser/deserialize delegate text)))
            handler (fn [_ _]
                      (if async? (CompletableFuture/completedFuture {}) {}))
            session (server/create-server {:server-info (server/server-info "Serialize" "1")
                                           :executor nil
                                           :serde serde
                                           :dispatch {"ping" handler}
                                           :expose-error-messages? true})
            expected (cond-> []
                       (not fallback-fails?)
                       (conj {"jsonrpc" "2.0" "id" "first"
                              "error" {"code" -32603 "message" "Internal server error"}})
                       true (conj {"jsonrpc" "2.0" "id" 2 "result" {}}))]
        (is (= expected
               (run-lines session [{:jsonrpc "2.0" :id "first" :method "ping"}
                                   {:jsonrpc "2.0" :id 2 :method "ping"}])))))))

(deftest stream-async-write-failure-logged-test
  (let [failure (IOException. "Broken stdout")
        pending (CompletableFuture.)
        session (server/create-server {:server-info (server/server-info "Log" "1")
                                       :executor nil
                                       :serde (cheshire/serde {})
                                       :dispatch {"ping" (fn [_ _] pending)}})
        input (ByteArrayInputStream. (.getBytes "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n" "UTF-8"))
        failing-os (test-in/failing-os {:write-error failure :flush-error failure})]
    (log-test/with-log
      (let [runner (future (streams/run session input failing-os {}))]
        (.complete pending {})
        (is (= {:runner nil :logged? true}
               {:runner (deref runner 2000 ::timeout)
                :logged? (boolean (some #(and (= :error (:level %))
                                              (identical? failure (:throwable %)))
                                        (log-test/the-log)))}))))))

(deftest cancelled-request-test
  (testing "Tool can detect request cancellation via notifications/cancelled"
    (let [reason (promise)]
      (with-stdio-server [{:keys [stdin stdout]}
                          {:setup (fn [srv]
                                    (server/add-tool
                                     srv (server/tool "test" (server/obj-schema "Parameters" {} [])
                                                      (fn [ex _] (.thenApply (c/cancelled-future ex) #(deliver reason %))))))}]
        (test-in/print-req stdin "tools/call" {:name "test" :arguments {}} "reqid")
        (test-in/print-notif stdin "notifications/cancelled"
                             {:requestId "reqid" :reason "User requested cancellation"})
        (.close stdin)
        (is (= {:responses [] :reason "User requested cancellation"}
               {:responses (vec (read-responses stdout)) :reason @reason}))))))

(deftest cancelled-stdio-request-does-not-hold-eof-test
  (doseq [legacy? [true false]]
    (testing (if legacy? "legacy" "modern")
      (let [pending (CompletableFuture.)
            reason (promise)
            tool (server/tool "wait" (server/obj-schema nil {} [])
                              (fn [request _]
                                (.thenAccept (c/cancelled-future request) #(deliver reason %))
                                pending))]
        (with-stdio-server [{:keys [stdin stdout runner]} {:init? legacy? :setup #(server/add-tool % tool)}]
          (try
            (test-in/print-req stdin "tools/call" (cond-> {:name "wait" :arguments {}}
                                                    (not legacy?) (assoc :_meta (test-in/modern-meta))) 7)
            (test-in/print-notif stdin "notifications/cancelled" {:requestId 7 :reason "stop"})
            (.close stdin)
            (let [stopped (deref runner 2000 ::timeout)
                  completed? (.complete pending "late")]
              (is (= [nil "stop" true []]
                     [stopped (deref reason 2000 ::timeout) completed?
                      (when (realized? runner) (vec (read-responses stdout)))])))
            (finally (.complete pending nil))))))))

(deftest progress-notification-test
  (with-stdio-server [{:keys [stdin stdout]}
                      {:setup #(server/add-tool
                                % (server/tool "Progress Tool" (server/obj-schema "Params" {} [])
                                               (fn [ex _]
                                                 (c/report-progress ex {:progress 25 :total 100 :message "Starting..."})
                                                 (c/report-progress ex {:progress 50 :total 100 :message "Halfway..."})
                                                 (c/report-progress ex {:progress 100 :total 100 :message "Complete!"})
                                                 "Tool execution finished")))}]
    (test-in/print-req stdin "tools/call"
                       {:name "Progress Tool" :arguments {} :_meta {:progressToken "test-progress-123"}} "with-tok")
    (test-in/print-req stdin "tools/call"
                       {:name "Progress Tool" :arguments {}} "no-tok")
    (.close stdin)
    (is (= [{"jsonrpc" "2.0" "method" "notifications/progress"
             "params" {"progressToken" "test-progress-123" "progress" 25 "total" 100 "message" "Starting..."}}
            {"jsonrpc" "2.0" "method" "notifications/progress"
             "params" {"progressToken" "test-progress-123" "progress" 50 "total" 100 "message" "Halfway..."}}
            {"jsonrpc" "2.0" "method" "notifications/progress"
             "params" {"progressToken" "test-progress-123" "progress" 100 "total" 100 "message" "Complete!"}}
            {"jsonrpc" "2.0" "id" "with-tok"
             "result" {"content" [{"text" "Tool execution finished" "type" "text"}] "isError" false}}
            {"jsonrpc" "2.0" "id" "no-tok"
             "result" {"content" [{"text" "Tool execution finished" "type" "text"}] "isError" false}}]
           (vec (read-responses stdout))))))

(deftest resource-subscription-test
  (testing "Subscribe and unsubscribe control resource update delivery"
    (with-stdio-server [{:keys [stdin stdout server] :as s} {:setup add-some-resources}]
      (server/notify-resource-changed server "http://resource.txt")
      (let [sub-resp (call-one s "resources/subscribe" {:uri "http://resource.txt"})
            exchange (legacy/session-exchange server (first (legacy/session-ids server)))
            _ (server/notify-resource-changed exchange "http://resource.txt")
            update-notif (json/read-json (.readLine ^BufferedReader stdout))
            unsub-resp (call-one s "resources/unsubscribe" {:uri "http://resource.txt"})
            subs-after (::mcp/resource-subscriptions @(first (vals (:sessions server))))]
        (server/notify-resource-changed server "http://resource.txt")
        (.close stdin)
        (is (match? {:sub {"id" int? "jsonrpc" "2.0" "result" {}}
                     :notif {"jsonrpc" "2.0" "method" "notifications/resources/updated"
                             "params" {"uri" "http://resource.txt"}}
                     :unsub {"id" int? "jsonrpc" "2.0" "result" {}}
                     :subs #{}
                     :trailing []}
                    {:sub sub-resp :notif update-notif :unsub unsub-resp
                     :subs subs-after :trailing (vec (read-responses stdout))}))))))

(deftest cleanup-test
  (testing "Multiple server instances can be created and cleaned up"
    (let [servers (repeatedly 5 test-in/create-server)]
      (is (match? (repeat 5 {"jsonrpc" "2.0" "result" {} "id" int?})
                  (mapv (fn [{:keys [stdin stdout]}]
                          (test-in/print-req stdin "ping" {})
                          (.close stdin)
                          (json/read-json (first (line-seq stdout))))
                        servers))))))

(deftest legacy-notifications-test
  (let [seen (promise)]
    (with-stdio-server [{:keys [stdin stdout server]} {}]
      (let [session (first (vals (:sessions server)))]
        (swap! session assoc ::mcp/roots (atom []))
        (legacy/set-roots-changed-callback
         server (fn [exchange]
                  (legacy/notify-elicitation-complete exchange "elicitation-123")
                  (deliver seen [(c/server exchange) (contains? @session ::mcp/roots)])))
        (test-in/print-notif stdin "notifications/roots/list_changed" {}))
      (.close stdin)
      (is (= {:roots-cb [server false]
              :sent [{"jsonrpc" "2.0" "method" "notifications/elicitation/complete"
                      "params" {"elicitationId" "elicitation-123"}}]}
             {:roots-cb (deref seen 5000 ::timeout)
              :sent (vec (read-responses stdout))})))))

(deftest plain-dispatch-middleware-test
  (let [handler (fn [_ params] params)
        table {"custom" handler "notifications/cancelled" handler "request" [handler :request]}
        middleware (fn [h] (fn [request params] (h request (assoc params :wrapped true))))
        wrapped (rpc/with-middleware table [middleware])]
    (are [kind] (= {:wrapped true} ((rpc/resolve-method wrapped kind "custom") nil {}))
      :request :notification)
    (is (nil? (rpc/resolve-method wrapped :notification "request")))))

(deftest dispatch-request-and-application-view-test
  (doseq [legacy? [true false]]
    (let [tracker (cancel/make-tracker)
          pending (CompletableFuture.)
          seen (atom nil)
          middleware (fn [handler]
                       (fn [request params]
                         (handler (-> request
                                      (assoc ::private :dispatch-only)
                                      (update :transport-meta assoc :user :alice
                                              ::mcp/submit-callback :internal
                                              ::mcp/validated-meta :internal
                                              ::mcp/validated-tools :internal))
                                  (assoc-in params [:_meta :trace] "updated"))))
          srv (test-in/test-server {:dispatch (server/make-dispatch [middleware])})
          conn (streams/connection srv nil
                                   {:transport-meta {:source :stream ::tenant "acme"
                                                     ::mcp/stream-connection :internal
                                                     ::mcp/send-to-client :internal
                                                     ::mcp/outbound-mailbox :internal
                                                     ::mcp/outbound-batch? true
                                                     ::mcp/cancellation :internal
                                                     ::rpc/application-signal :internal
                                                     ::mcp/cancel-request :internal}})
          params (cond-> {:name "probe" :arguments {}}
                   (not legacy?) (assoc :_meta (test-in/modern-meta)))]
      (swap! conn assoc ::mcp/initialized? true)
      (server/add-tool srv (server/tool "probe" (server/obj-schema nil {} [])
                                        (fn [request _] (reset! seen request) pending)))
      (let [reply (streams/process conn (json/write-json-str {:jsonrpc "2.0" :id 42
                                                              :method "tools/call" :params params}) tracker)
            view @seen]
        (is (= {:public? true :associative? false :legacy? legacy? :scoped? legacy?
                :shared? true :trace "updated"
                :transport {:source :stream ::tenant "acme" :user :alice mcp/request-id 42
                            mcp/operation {:method "tools/call" :name "probe"}}}
               {:public? (satisfies? c/Request view) :associative? (associative? view)
                :legacy? (legacy/legacy-exchange? view) :scoped? (satisfies? c/SessionScoped view)
                :shared? (identical? srv (c/server view)) :trace (get (c/request-meta view) "trace")
                :transport (c/transport-meta view)}))
        (cancel/cancel-id! tracker 42 "stop")
        (is (= ["stop" nil {} true]
               [(deref (c/cancelled-future view) 1000 ::timeout) (deref reply 1000 ::timeout)
                (cancel/in-flight tracker) (.complete pending "late")]))))))

(deftest execution-outside-dispatch-middleware-test
  (let [executor (Executors/newSingleThreadExecutor)
        caller (Thread/currentThread)
        seen (atom [])
        record! #(swap! seen conj [% (identical? caller (Thread/currentThread))])
        middleware (fn [k]
                     (fn [handler]
                       (fn [request params]
                         (record! k)
                         (handler request params))))
        dispatch (-> (server/make-dispatch [(middleware :inner)])
                     (server/assoc-method "test/async" (fn [& _] (record! :handler) {}) :legacy)
                     (rpc/with-middleware [(middleware :outer)]))
        invoke (fn [opts]
                 (let [srv (test-in/test-server (assoc opts :dispatch dispatch))
                       session (doto (streams/connection srv) (swap! assoc ::mcp/initialized? true))]
                   (streams/process session "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"test/async\"}")))]
    (try
      (let [inline (invoke {})
            async (invoke {:executor executor})]
        (is (= [{:jsonrpc "2.0" :id 1 :result {}} true
                [[:outer true] [:inner true] [:handler true]
                 [:outer false] [:inner false] [:handler false]]]
               [inline (= inline (.get ^CompletableFuture async 5 TimeUnit/SECONDS)) @seen])))
      (finally (.shutdownNow executor)))))

(deftest bounded-async-dispatch-control-plane-test
  (testing "1-thread bounded executor does not deadlock on :client-resp or notifications/cancelled"
    (let [executor (Executors/newSingleThreadExecutor)
          sent (promise)
          cancel-started (CountDownLatch. 1)
          cancel-seen (promise)
          progress-thread (promise)
          caller (Thread/currentThread)
          tracker (cancel/make-tracker)
          srv (server/create-server
               {:server-info (server/server-info "Bounded" "1")
                :serde (cheshire/serde {})
                :executor executor})
          session (doto (streams/connection srv)
                    (swap! assoc
                           ::mcp/initialized? true
                           ::mcp/client-capabilities {:roots {}}
                           ::mcp/send-to-client #(deliver sent (json/read-json % :key-fn keyword))))
          proc #(streams/process session (json/write-json-str (assoc % :jsonrpc "2.0")) tracker)]
      (server/add-tool srv
                       (server/tool "needs-roots" (server/obj-schema nil {} [])
                                    (fn [ex _]
                                      (str "roots=" (count (.get ^CompletableFuture (legacy/list-roots ex) 5 TimeUnit/SECONDS))))))
      (server/add-tool srv
                       (server/tool "waits-cancel" (server/obj-schema nil {} [])
                                    (fn [ex _]
                                      (.countDown cancel-started)
                                      (deliver cancel-seen (.get ^CompletableFuture (c/cancelled-future ex) 5 TimeUnit/SECONDS))
                                      "should-be-suppressed")))
      (try
        (let [roots-reply (proc {:id 1 :method "tools/call" :params {:name "needs-roots" :arguments {}}})
              client-req (deref sent 5000 nil)
              resp-return (proc {:id (:id client-req) :result {:roots [{:uri "file:///a" :name "a"}]}})
              roots-result (.get ^CompletableFuture roots-reply 5 TimeUnit/SECONDS)
              cancel-reply (proc {:id 2 :method "tools/call" :params {:name "waits-cancel" :arguments {}}})
              _ (.await cancel-started 5 TimeUnit/SECONDS)
              cancel-return (proc {:method "notifications/cancelled" :params {:requestId 2 :reason "stop"}})
              cancel-result (.get ^CompletableFuture cancel-reply 5 TimeUnit/SECONDS)
              _ (swap! session assoc-in [::mcp/client-progress "tok-1"]
                       (fn [_] (deliver progress-thread (Thread/currentThread))))
              progress-return (proc {:method "notifications/progress" :params {:progressToken "tok-1" :progress 1}})]
          (.get ^CompletableFuture progress-return 5 TimeUnit/SECONDS)
          (is (= {:client-req-method "roots/list"
                  :resp-sync? true
                  :roots-text "roots=1"
                  :cancel-sync? true
                  :cancel-reason "stop"
                  :cancel-suppressed? true
                  :progress-async? true
                  :progress-off-caller? true}
                 {:client-req-method (:method client-req)
                  :resp-sync? (nil? resp-return)
                  :roots-text (get-in roots-result [:result :content 0 :text])
                  :cancel-sync? (nil? cancel-return)
                  :cancel-reason (deref cancel-seen 5000 ::timeout)
                  :cancel-suppressed? (nil? cancel-result)
                  :progress-async? (instance? CompletableFuture progress-return)
                  :progress-off-caller? (not= caller (deref progress-thread 5000 caller))})))
        (finally (.shutdownNow executor))))))

(deftest stream-read-interrupt-test
  (let [srv (server/create-server {:server-info (server/server-info "Interrupt" "1")
                                   :executor nil
                                   :serde (cheshire/serde {})
                                   :dispatch {"ping" (fn [_ _]
                                                       (.interrupt (Thread/currentThread))
                                                       {})}})]
    (testing "An interrupted pipe read stops normally"
      (with-open [pipe (PipedInputStream.)
                  writer (PipedOutputStream. pipe)]
        (let [input (proxy [InputStream] []
                      (read [buf off len]
                        (.interrupt (Thread/currentThread))
                        (.read pipe buf off len)))]
          (is (nil? (streams/run srv input (ByteArrayOutputStream.)))))))
    (testing "An I/O timeout is not a shutdown request"
      (let [input (proxy [InputStream] []
                    (read [_ _ _] (throw (SocketTimeoutException.))))]
        (is (thrown? SocketTimeoutException (streams/run srv input (ByteArrayOutputStream.))))))
    (testing "An interrupt between buffered lines stops dispatch after the current response"
      (try
        (is (= [{"jsonrpc" "2.0" "id" 1 "result" {}}]
               (run-lines srv [{:jsonrpc "2.0" :id 1 :method "ping"}
                               {:jsonrpc "2.0" :id 2 :method "ping"}])))
        (finally (Thread/interrupted))))))

(defn- with-draining-stream
  "Starts `streams/run` on a daemon thread with one in-flight request,
  triggers shutdown via EOF or interrupt, waits for draining, and passes
  {:thread :result :output :stopped :cancel-reason} to `f`."
  [initial-interrupt? serde f]
  (let [read-blocked (CountDownLatch. 1)
        release-read (CountDownLatch. 1)
        stopped (promise)
        draining (promise)
        cancel-reason (promise)
        result (CompletableFuture.)
        msg (ByteArrayInputStream. (.getBytes "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n" "UTF-8"))
        input (proxy [InputStream] []
                (read
                  ([buf off len]
                   (let [n (.read msg buf off len)]
                     (if (neg? n)
                       (do (.countDown read-blocked) (.await release-read) -1)
                       n)))))
        output (ByteArrayOutputStream.)
        dispatch {"ping" (fn [{conn :session :as request} _]
                           (add-watch conn ::draining (fn [_ _ old new]
                                                        (when (and (::mcp/send-to-client old) (not (::mcp/send-to-client new)))
                                                          (deliver draining true))))
                           (when-let [^CompletableFuture cf (:signal request)]
                             (.thenAccept cf #(deliver cancel-reason %)))
                           result)}
        session (server/create-server {:server-info (server/server-info "Drain" "1")
                                       :executor nil
                                       :serde serde
                                       :dispatch dispatch})
        thread (doto (Thread. (fn []
                                (try (streams/run session input output {})
                                     (deliver stopped {:interrupted? (.isInterrupted (Thread/currentThread))
                                                       :output (.toString output "UTF-8")})
                                     (catch Throwable e (deliver stopped e)))))
                 (.setDaemon true))]
    (.start thread)
    (try
      (is (.await read-blocked 5 TimeUnit/SECONDS))
      (if initial-interrupt? (.interrupt thread) (.countDown release-read))
      (is (= true (deref draining 5000 ::timeout)))
      (f {:thread thread :result result :output output :stopped stopped :cancel-reason cancel-reason})
      (finally
        (.countDown release-read)
        (.complete result {})
        (.join thread 5000)))))

(deftest stream-shutdown-drain-test
  (testing "Shutdown drains in-flight response on EOF and interruption"
    (doseq [interrupt? [false true]]
      (with-draining-stream interrupt? (cheshire/serde {})
        (fn [{:keys [result stopped]}]
          (let [stopped-before? (realized? stopped)]
            (.complete result {})
            (let [outcome (deref stopped 5000 ::timeout)]
              (is (= {:stopped-before? false
                      :reply {"jsonrpc" "2.0" "id" 1 "result" {}}}
                     {:stopped-before? stopped-before?
                      :reply (if (map? outcome) (json/read-json (:output outcome)) outcome)}))))))))

  (testing "Interrupt during drain cancels in-flight request and suppresses late completion"
    (doseq [initial-interrupt? [false true]]
      (with-draining-stream initial-interrupt? (cheshire/serde {})
        (fn [{:keys [^Thread thread result ^ByteArrayOutputStream output stopped cancel-reason]}]
          (when (is (test-in/await-waiting? thread) "Stream thread did not park for drain")
            (.interrupt thread)
            (let [outcome (deref stopped 5000 ::timeout)]
              (.complete result {:late true})
              (is (= {:outcome {:interrupted? true :output ""}
                      :cancel-reason "Stream server stopped"
                      :output-after-late-complete ""}
                     {:outcome outcome
                      :cancel-reason (deref cancel-reason 5000 ::timeout)
                      :output-after-late-complete (.toString output "UTF-8")})))))))))

(deftest stream-interrupt-during-serialization-test
  (let [serializing (promise)
        resume (promise)
        delegate (cheshire/serde {})
        serde (reify ser/Serializer
                (serialize [_ response]
                  (deliver serializing true)
                  (deref resume 10000 ::timeout)
                  (ser/serialize delegate response))
                (deserialize [_ text] (ser/deserialize delegate text)))]
    (with-draining-stream false serde
      (fn [{:keys [^Thread thread ^CompletableFuture result ^ByteArrayOutputStream output stopped]}]
        ;; Dispatch has claimed completion before serialization, so cancellation
        ;; alone can no longer prevent this response from reaching the stream.
        (let [finishing (future (.complete result {}))]
          (try
            (is (= true (deref serializing 5000 ::timeout)))
            (.interrupt thread)
            (let [outcome (deref stopped 5000 ::timeout)]
              (deliver resume true)
              (is (= {:outcome {:interrupted? true :output ""}
                      :finished? true
                      :output-after-serialization ""}
                     {:outcome outcome
                      :finished? (deref finishing 5000 ::timeout)
                      :output-after-serialization (.toString output "UTF-8")})))
            (finally (deliver resume true))))))))

;; =============================================================================
;; MCP 2025-11-25 Protocol Tests
;; =============================================================================

(deftest initialize-server-info-metadata-test
  (testing "Extended server-info metadata appears in initialize response"
    (let [session (server/create-server
                   {:server-info (server/server-info "MyServer" "2.0.0"
                                                     :instructions "Help text"
                                                     :logging :debug
                                                     :title "My Cool Server"
                                                     :description "A server for testing"
                                                     :icons [(server/icon "https://example.com/icon.png"
                                                                          :mime-type "image/png"
                                                                          :sizes ["48x48"])]
                                                     :website-url "https://example.com")
                    :serde (cheshire/serde {})})]
      (is (match? [{"result" {"protocolVersion" "2025-11-25"
                              "serverInfo" {"name" "MyServer"
                                            "version" "2.0.0"
                                            "title" "My Cool Server"
                                            "description" "A server for testing"
                                            "icons" [{"src" "https://example.com/icon.png"
                                                      "mimeType" "image/png"
                                                      "sizes" ["48x48"]}]
                                            "websiteUrl" "https://example.com"}}}]
                  (run-lines session [{:jsonrpc "2.0" :id 1 :method "initialize"
                                       :params {:protocolVersion init/server-protocol-version
                                                :capabilities {}
                                                :clientInfo {:name "Test Client" :version "1.0.0"}}}]))))))

(deftest list-omits-nil-optional-fields-test
  (let [schema (server/obj-schema nil {:enabled (server/bool-schema nil)} [])
        handler (constantly nil)]
    (with-stdio-server [s {:setup (fn [srv]
                                    (server/add-tool srv (server/tool "tool" schema handler))
                                    (server/add-prompt srv (server/prompt "prompt" handler))
                                    (server/add-resource-template srv (server/resource-template "file:///{path}" "files")))}]
      (are [method expected] (= expected (get (call-one s method {}) "result"))
        "tools/list" {"tools" [{"name" "tool"
                                "inputSchema" {"type" "object"
                                               "properties" {"enabled" {"type" "boolean"}}
                                               "required" []}}]}
        "prompts/list" {"prompts" [{"name" "prompt"}]}
        "resources/templates/list" {"resourceTemplates" [{"uriTemplate" "file:///{path}" "name" "files"}]}))))

(deftest plain-spec-optional-fields-test
  (let [icon {:src "file:///icon" :mimeType nil :sizes nil :theme nil}
        base {:title nil :description nil :icons [icon] :_meta nil}
        handler (constantly nil)]
    (with-stdio-server [s {:setup (fn [srv]
                                    (server/add-tool srv (assoc base :name "tool" :handler handler
                                                                :inputSchema {:type "object" :default nil}
                                                                :outputSchema nil :_meta {:custom nil}
                                                                :annotations {:title nil :readOnlyHint false}))
                                    (server/add-prompt srv (assoc base :name "prompt" :handler handler
                                                                  :arguments [{:name "arg" :title nil :required false}]))
                                    (server/add-resource-template srv (assoc base :name "files" :uriTemplate "file:///{path}"
                                                                             :mimeType nil :annotations nil)))}]
      (are [method expected] (= expected (get (call-one s method {}) "result"))
        "tools/list" {"tools" [{"name" "tool" "icons" [{"src" "file:///icon"}]
                                "inputSchema" {"type" "object" "default" nil}
                                "annotations" {"readOnlyHint" false} "_meta" {"custom" nil}}]}
        "prompts/list" {"prompts" [{"name" "prompt" "icons" [{"src" "file:///icon"}]
                                    "arguments" [{"name" "arg" "required" false}]}]}
        "resources/templates/list" {"resourceTemplates" [{"name" "files" "uriTemplate" "file:///{path}"
                                                          "icons" [{"src" "file:///icon"}]}]}))))

(deftest spec-validation-test
  (let [handler (constantly "ok")
        schema {:type "object"}
        srv (server/create-server {:server-info (server/server-info "Validation" "1")
                                   :serde (cheshire/serde {})
                                   :tools [(server/tool "existing" schema handler)]})
        before @srv]
    (testing "Builders reject invalid identifiers, input schemas and handlers at construction"
      (are [form field] (thrown-with-msg? clojure.lang.ExceptionInfo field form)
        (server/tool :kw-tool schema handler) #":name"
        (server/tool " \t" schema handler) #":name"
        (server/tool "tool" nil handler) #":inputSchema"
        (server/tool "tool" "object" handler) #":inputSchema"
        (server/tool "tool" {:type "array"} handler) #":inputSchema"
        (server/tool "tool" {"type" nil} handler) #":inputSchema"
        (server/tool "tool" {:type "object" "type" "object"} handler) #"duplicate type"
        (server/tool "tool" schema nil) #":handler"
        (server/prompt "" handler) #":name"
        (server/prompt "prompt" 42) #":handler"
        (server/resource-spec "file:///a" nil handler) #":name"
        (server/resource-spec :uri "resource" handler) #":uri"
        (server/resource-spec "file:///a" "resource" false) #":handler"
        (server/resource-spec "file:///a" "resource" handler :annotations []) #":annotations"
        (server/resource-template "file:///{x}" :template) #":name"
        (server/resource-template "" "template") #":uriTemplate"
        (server/completion :prompt :packing handler) #":name"
        (server/completion :resource nil handler) #":uri"
        (server/completion :resource "file:///{x}" "handler") #":handler"))

    (testing "Optional descriptor fields are validated before normalization"
      (doseq [build [#(server/tool "tool" schema handler %)
                     #(server/prompt "prompt" handler %)
                     #(server/resource-template "file:///{x}" "template" %)]]
        (are [opts field] (thrown-with-msg? clojure.lang.ExceptionInfo field (build opts))
          {:title 1} #":title"
          {:description false} #":description"
          {:icons ["bad"]} #":icons"
          {:icons [{:src "icon" :sizes [32]}]} #":sizes"
          {:_meta []} #":_meta"))
      (are [form field] (thrown-with-msg? clojure.lang.ExceptionInfo field form)
        (server/tool "tool" schema handler :annotations []) #":annotations"
        (server/tool "tool" schema handler :output-schema false) #":outputSchema"
        (server/resource-template "file:///{x}" "template" :mime-type 1) #":mimeType"
        (server/resource-template "file:///{x}" "template" :annotations []) #":annotations"))

    (testing "Hand-written maps cannot introduce uncallable entries or replace a valid handler"
      (are [add! spec field] (thrown-with-msg? clojure.lang.ExceptionInfo field (add! srv spec))
        server/add-tool {:name :kw-tool :handler handler} #":name"
        server/add-tool {:name "existing" :handler handler} #":inputSchema"
        server/add-tool {:name "existing" :inputSchema nil :handler handler} #":inputSchema"
        server/add-tool {:name "existing" :inputSchema [] :handler handler} #":inputSchema"
        server/add-tool {:name "existing" :inputSchema {:type ["object" "null"]} :handler handler} #":inputSchema"
        server/add-tool {:name "existing" :inputSchema schema} #":handler"
        server/add-tool {:name "existing" :inputSchema schema :handler handler :outputSchema []} #":outputSchema"
        server/add-prompt {:name :packing :handler handler} #":name"
        server/add-prompt {:name "packing" :handler false} #":handler"
        server/add-prompt {:name "packing" :handler handler :_meta false} #":_meta"
        server/add-resource {:uri "file:///a" :handler handler} #":name"
        server/add-resource-template {:name "" :uriTemplate "file:///{x}"} #":name"
        server/add-resource-template {:name "template" :uriTemplate :uri} #":uriTemplate"
        server/add-resource-template {:name "template" :uriTemplate " \n"} #":uriTemplate"
        server/add-resource-template {:name "template" :uriTemplate "file:///{x}" :icons ["bad"]} #":icons"
        server/add-completion {:ref {:type "ref/prompt" :name :packing} :handler handler} #":name"
        server/add-completion {:ref {:type "ref/resource" :uri ""} :handler handler} #":uri"
        server/add-completion {:ref {:type "ref/prompt" :name "packing"}} #":handler")
      (is (identical? before @srv)))

    (testing "Every registration rejects non-map specs before destructuring"
      (doseq [add! [server/add-tool server/add-prompt server/add-resource
                    server/add-resource-template server/add-completion]]
        (are [spec] (thrown-with-msg? clojure.lang.ExceptionInfo #"must be a map" (add! srv spec))
          nil
          [:name "packing"]
          (list :name "packing" :ref {:type "ref/prompt" :name "packing"} :handler handler)))
      (is (identical? before @srv)))

    (testing "Prompt builders and registration validate argument declarations"
      (doseq [register! [#(server/prompt "packing" handler :arguments %)
                         #(server/add-prompt srv {:name "packing" :handler handler :arguments %})]]
        (are [arguments field] (thrown-with-msg? clojure.lang.ExceptionInfo field (register! arguments))
          false #":arguments"
          {:name "item"} #":arguments"
          [[:name "item"]] #"Prompt argument must be a map"
          [{}] #":name"
          [{:name :item}] #":name"
          [{:name "  "}] #":name"
          [{:name "item" :required "false"}] #":required"
          [{:name "item" :description []}] #":description"
          [{:name "item" :title 1}] #":title"))
      (is (identical? before @srv))
      (let [argument {:name "item" :required false}
            expected {:name "packing" :handler handler :arguments [argument]}]
        (server/add-prompt srv (assoc expected :arguments (list argument)))
        (is (= expected
               (server/prompt "packing" handler :arguments (list (server/prompt-arg :item :required false)))
               (get-in @srv [:handlers :prompts "packing"])))))))

(deftest remove-handler-watch-test
  (let [srv (test-in/test-server {:prompts [(server/prompt "p" (constantly "ok"))]})
        changes (atom [])]
    (add-watch (:definition srv) ::removed
               (fn [_ _ _ new]
                 (swap! changes conj [(get-in new [:handlers :prompts])
                                      (get-in new [::mcp/wire-lists :prompts])])))
    (server/remove-prompt srv "p")
    (server/remove-prompt srv "p")
    (server/remove-tool srv "missing")
    (server/remove-resource srv "file:///missing")
    (server/remove-resource-template srv "missing")
    (is (= [[{} nil]] @changes))))

(deftest icon-validation-test
  (are [src opts field] (thrown-with-msg? clojure.lang.ExceptionInfo field (server/icon src opts))
    " " {} #":src"
    "icon" {:mime-type 1} #":mimeType"
    "icon" {:sizes "32x32"} #":sizes"
    "icon" {:sizes [32]} #":sizes"
    "icon" {:theme "grey"} #":theme")
  (is (= {:src "icon" :sizes ["any"] :theme "dark"}
         (server/icon "icon" :sizes ["any"] :theme "dark"))))

(deftest server-info-validation-test
  (let [serde (cheshire/serde {})
        info {:name "S" :version "1" :logging "debug"}
        srv (server/create-server {:server-info info :serde serde})
        before @srv]
    (testing "raw logging levels are normalized for both protocol eras"
      (is (= {:server-info (assoc info :logging :debug) ::mcp/logging-level :debug}
             (select-keys before [:server-info ::mcp/logging-level]))))
    (testing "the builder and both configuration paths reject invalid server info"
      (doseq [[label validate] [["server-info" #(server/server-info (:name %) (:version %) (dissoc % :name :version))]
                                ["create-server" #(server/create-server {:server-info % :serde serde})]
                                ["configure!" #(server/configure! srv {:server-info % :page-size 5})]]]
        (testing label
          (are [bad field] (thrown-with-msg? clojure.lang.ExceptionInfo field (validate bad))
            (dissoc info :name) #":name"
            (assoc info :name "  ") #":name"
            (assoc info :version "") #":version"
            (assoc info :version 1) #":version"
            (assoc info :logging false) #":logging"
            (assoc info :instructions []) #":instructions"
            (assoc info :title false) #":title"
            (assoc info :description 1) #":description"
            (assoc info :icons {}) #":icons"
            (assoc info :icons [42]) #":icons"
            (assoc info :icons [{}]) #":src"
            (assoc info :icons [{:src "icon" :theme :dark}]) #":theme"
            (assoc info :extensions {"example" true}) #":extensions"))))
    (is (identical? before @srv))
    (testing "live configuration normalizes logging"
      (let [updated (assoc info :logging "warning")]
        (server/configure! srv {:server-info updated})
        (is (= {:server-info (assoc updated :logging :warning) ::mcp/logging-level :warning}
               (select-keys @srv [:server-info ::mcp/logging-level])))))))

(deftest dispatch-cache-validation-test
  (are [opts field] (thrown-with-msg? clojure.lang.ExceptionInfo field (server/make-dispatch [] opts))
    {:unknown true} #"make-dispatch"
    {:cache-by-method []} #":cache-by-method"
    {:cache-by-method {"tools/call" {}}} #"tools/call"
    {:cache-by-method {"tools/list" false}} #"tools/list"
    {:cache-by-method {"tools/list" {:ttl 60}}} #":ttl"
    {:cache-by-method {"server/discover" {:ttl-ms -1}}} #":ttl-ms"
    {:cache-by-method {"resources/read" {:ttl-ms 1.5}}} #":ttl-ms"
    {:cache-by-method {"resources/list" {:scope :public}}} #":scope"
    {:cache-by-method {"prompts/list" {:scope "shared"}}} #":scope"))

(deftest create-server-options-and-validation-test
  (let [info (server/server-info "Opts" "1.0" :instructions "hi")
        serde (cheshire/serde {})
        base {:server-info info :serde serde}]
    (testing "missing required options and unknown option keys fail fast"
      (are [opts] (thrown? clojure.lang.ExceptionInfo (server/create-server opts))
        nil
        {}
        {:server-info info}
        {:serde serde}
        (assoc base :server-info "not-a-map")
        (assoc base :serde :not-a-serde)
        (assoc base :unknown-opt 123)
        (assoc base :page-size 0)
        (assoc base :page-size -1)
        (assoc base :params-validator :not-a-validator)
        (assoc base :expose-error-messages? "true")
        (assoc base :auto-notify-list-changes? nil)
        (assoc base :subscriptions? nil)
        (assoc base :session-context-fn 123)
        (assoc base :executor false)
        (assoc base :executor nil :scheduling {})
        (assoc base :scheduled-executor (reify java.util.concurrent.Executor (execute [_ _])))
        (assoc base :maintenance-executor nil)
        (assoc base :outbound-executor false)
        (assoc base :default-completion-handler false)
        (assoc base :resources-provider false)
        (assoc base :state {})))

    (testing "Only nil unsets the default completion handler or resources provider"
      (let [provider (reify resources/Resources (read-resource [_ _ _] nil))
            handler (constantly [])
            srv (server/create-server (assoc base :default-completion-handler handler :resources-provider provider))
            before @srv]
        (are [setter field] (thrown-with-msg? clojure.lang.ExceptionInfo field (setter srv false))
          server/set-completion-handler #"Default completion handler"
          server/set-resources-provider #"Resources provider")
        (is (identical? before @srv))
        (server/set-completion-handler srv nil)
        (server/set-resources-provider srv nil)
        (is (= {} (select-keys (:handlers @srv) [:def-completion :resources-provider])))))

    (testing "declarative registrations populate all handler categories and mcp/* vars match plain keywords"
      (let [t (server/tool "t1" (server/obj-schema nil {} []) (fn [_ _] "ok"))
            p (server/prompt "p1" (fn [_ _] "ok"))
            r (server/resource-spec "file:///a" "a" (fn [_ _] "ok"))
            rt (server/resource-template "file:///{x}" "tpl")
            comp-spec (server/completion :prompt "p1" (fn [_ _] ["x"]))
            def-comp (fn [_ _] ["default"])
            srv (server/create-server
                 {mcp/server-info info
                  mcp/serde serde
                  mcp/page-size 25
                  mcp/tools [t]
                  mcp/prompts [p]
                  mcp/resources [r]
                  mcp/resource-templates [rt]
                  mcp/completions [comp-spec]
                  mcp/default-completion-handler def-comp
                  mcp/context {:db :conn}})]
        (is (= {:page-size 25
                :context {:db :conn}
                :tools #{"t1"}
                :prompts #{"p1"}
                :resources #{"file:///a"}
                :templates #{"tpl"}
                :completions #{["ref/prompt" "p1"]}
                :has-def-comp? true}
               {:page-size (:page-size @srv)
                :context (server/context srv)
                :tools (set (keys (get-in @srv [:handlers :tools])))
                :prompts (set (keys (get-in @srv [:handlers :prompts])))
                :resources (set (keys (get-in @srv [:handlers :resources])))
                :templates (set (keys (get-in @srv [:handlers :resource-templates])))
                :completions (set (keys (get-in @srv [:handlers :completions])))
                :has-def-comp? (identical? def-comp (get-in @srv [:handlers :def-completion]))}))))

    (testing ":resources and :resources-provider remain mutually exclusive"
      (let [provider (reify resources/Resources (read-resource [_ _ _] nil))]
        (is (thrown? clojure.lang.ExceptionInfo
                     (server/create-server
                      (assoc base
                             :resources-provider provider
                             :resources [(server/resource-spec "file:///a" "a" (fn [_ _] "ok"))]))))))))

(def ^:private init-params
  {:protocolVersion "2025-11-25" :capabilities {} :clientInfo {:name "Test" :version "1"}})

(deftest out-of-band-legacy-exchange-test
  (let [sent (atom [])
        saved (atom {})
        remember (fn [req _]
                   (swap! saved assoc (:source (c/transport-meta req)) (legacy/session-id req))
                   "ok")
        srv (server/create-server {:server-info (server/server-info "Streams" "1")
                                   :executor nil
                                   :serde (cheshire/serde {})
                                   :tools [(server/tool "remember" {:type "object"} remember)]})
        open! (fn [source]
                (let [conn (streams/connection srv #(swap! sent conj [source (json/read-json %)])
                                               {:transport-meta {:source source}})
                      tracker (cancel/make-tracker)
                      send! #(streams/process conn (json/write-json-str (assoc % :jsonrpc "2.0")) tracker)]
                  (send! {:id 1 :method "initialize" :params init-params})
                  (send! {:method "notifications/initialized"})
                  (send! {:id 2 :method "tools/call" :params {:name "remember" :arguments {}
                                                              :_meta {:progressToken "original"}}})
                  conn))
        a (open! :a)
        b (open! :b)
        id (:b @saved)
        exchange (legacy/session-exchange srv id)]
    (try
      (is (= {:ids (set (vals @saved)) :count 2 :strings? true :unknown nil}
             {:ids (set (legacy/session-ids srv)) :count (count (legacy/session-ids srv))
              :strings? (every? string? (vals @saved)) :unknown (legacy/session-exchange srv "unknown")}))
      (is (= {:id id :client init-params :transport {} :meta nil :cancel nil
              :state nil :responses nil :progress false}
             {:id (legacy/session-id exchange) :client (c/client-spec exchange)
              :transport (c/transport-meta exchange) :meta (c/request-meta exchange)
              :cancel (c/cancelled-future exchange) :state (c/request-state exchange)
              :responses (c/input-responses exchange)
              :progress (c/report-progress exchange {:progress 1})}))
      (legacy/notify-elicitation-complete exchange "login")
      (server/notify-list-changed exchange :tools)
      (streams/close-connection! b)
      (legacy/notify-elicitation-complete exchange "too-late")
      (is (= {:remaining [(:a @saved)] :closed nil
              :sent [[:b {"jsonrpc" "2.0" "method" "notifications/elicitation/complete"
                          "params" {"elicitationId" "login"}}]
                     [:b {"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}]]}
             {:remaining (legacy/session-ids srv) :closed (legacy/session-exchange srv id)
              :sent @sent}))
      (finally
        (streams/close-connection! a)
        (streams/close-connection! b)))))

(deftest shared-definition-and-session-context-test
  (let [context (Object.)
        created (atom 0)
        srv (server/create-server {:server-info (server/server-info "Contexts" "1")
                                   :executor nil
                                   :outbound-executor nil
                                   :serde (cheshire/serde {})
                                   :context context
                                   :session-context-fn #(atom (swap! created inc))})
        open! (fn []
                (let [ss (l.http/create-session srv)
                      session (:session ss)]
                  (init/initialize-handler (request/create session) init-params)
                  (is (nil? (legacy/session-exchange srv (::mcp/id @session))))
                  (init/init-notify-handler (request/create session) {})
                  ss))
        a (open!)
        b (open!)
        sessions [(:session a) (:session b)]
        requests (mapv #(legacy/session-exchange srv (::mcp/id @%)) [(:session a) (:session a) (:session b)])]
    (init/initialize-handler (request/create (:session a)) init-params)
    (swap! (c/session-context (first requests)) + 10)
    (is (thrown? clojure.lang.ExceptionInfo (server/configure! (:session a) {:page-size 1})))
    (server/add-tool srv (server/tool "new" {:type "object"} (constantly "ok")))
    (let [list-tools #(test-in/dispatch % (rpc/dispatch-for (:dispatch @srv) false)
                                        {:item-type :request :id 1 :method "tools/list"})]
      (is (= {:created 2 :session-values [11 11 2] :shared true
              :listed [["new"] ["new"]] :queued [1 1]}
             {:created @created
              :session-values (mapv #(deref (c/session-context %)) requests)
              :shared (every? #(and (identical? srv (c/server %))
                                    (identical? context (c/context %))) requests)
              :listed (mapv #(mapv :name (get-in (list-tools %) [:result :tools])) sessions)
              :queued (mapv #(count (:q %)) [a b])})))))

(deftest initialized-precedes-queued-requests-test
  (let [tasks (atom [])
        executor (reify Executor (execute [_ task] (swap! tasks conj task)))
        srv (server/create-server {:server-info (server/server-info "Async" "1")
                                   :serde (cheshire/serde {})
                                   :executor executor})
        conn (streams/connection srv)
        send! #(streams/process conn (json/write-json-str (assoc % :jsonrpc "2.0")))
        initialized (send! {:id 1 :method "initialize" :params init-params})]
    (.run ^Runnable (first @tasks))
    (is (= "2025-11-25" (get-in @initialized [:result :protocolVersion])))
    (reset! tasks [])
    (send! {:method "notifications/initialized"})
    (let [listing (send! {:id 2 :method "tools/list"})]
      ;; Run the last task first: a queued initialized notification would lose.
      (.run ^Runnable (peek @tasks))
      (is (= [1 {:tools []}] [(count @tasks) (:result @listing)])))))

(deftest stdio-final-response-follows-active-notification-test
  (let [base (cheshire/serde {})
        entered (promise)
        release (promise)
        serde (reify ser/Serializer
                (serialize [_ msg]
                  ;; A write is active before the line writer's lock is taken.
                  (when (= "notifications/tools/list_changed" (:method msg))
                    (deliver entered true)
                    (deref release 5000 nil))
                  (ser/serialize base msg))
                (deserialize [_ s] (ser/deserialize base s)))
        srv (test-in/test-server {:serde serde :tools [(server/tool "t" {:type "object"} (constantly "ok"))]})
        {:keys [stdin stdout runner] :as stream} (test-in/create-server srv {})]
    (try
      (call-one stream "subscriptions/listen" {:_meta (test-in/modern-meta)
                                               :notifications {:toolsListChanged true}} 7)
      ;; Ensure the read loop has attached the subscription response callback.
      (call-one stream "ping" {} 8)
      (let [publishing (future (server/notify-list-changed srv :tools))]
        (is (deref entered 2000 false))
        (server/notify-list-changed srv :tools)
        (server/stop-subscriptions srv)
        (.close stdin)
        (deliver release true)
        (is (not= ::timeout (deref publishing 2000 ::timeout)))
        (is (nil? (deref runner 2000 ::timeout)))
        (is (match? [{"method" "notifications/tools/list_changed"}
                     {"id" 7 "result" {"resultType" "complete"}}]
                    (vec (read-responses stdout)))))
      (finally
        (deliver release true)
        (.close stdin)
        (.close stdout)))))

(deftest simultaneous-streams-share-definition-but-own-their-listeners-test
  (let [srv (server/create-server {:server-info (server/server-info "Streams" "1")
                                   :serde (cheshire/serde {})
                                   :tools [(server/tool "initial" {:type "object"} (constantly "ok"))]})
        open! #(test-in/create-server srv {:transport-meta {:source %}})
        a (open! :a)
        b (open! :b)
        listen! #(call-one % "subscriptions/listen" {:_meta (test-in/modern-meta)
                                                     :notifications {:toolsListChanged true}} 7)
        sources #(mapv (comp :source c/transport-meta :request) (server/subscription-listeners srv))
        eof! (fn [{:keys [stdin runner stdout]}]
               (.close stdin)
               (when-not (= ::timeout (deref runner 3000 ::timeout))
                 (mapv #(get % "method") (read-responses stdout))))]
    (try
      (is (= (repeat 2 "notifications/subscriptions/acknowledged")
             (mapv #(get (listen! %) "method") [a b])))
      (let [both (set (sources))
            _ (server/remove-tool srv "initial")
            first-frames (eof! a)
            remaining (sources)
            _ (server/add-tool srv (server/tool "next" {:type "object"} (constantly "ok")))
            second-frames (eof! b)
            changed "notifications/tools/list_changed"]
        (is (= [#{:a :b} [changed nil] [:b] [changed changed nil] []]
               [both first-frames remaining second-frames (sources)])))
      (finally
        (doseq [{:keys [stdin stdout]} [a b]]
          (.close stdin)
          (.close stdout))))))

(deftest configure-live-server-test
  (let [srv (server/create-server {:server-info (server/server-info "Cfg" "1.0")
                                   :serde (cheshire/serde {})})]
    (server/configure! srv {:page-size 10
                            :expose-error-messages? true
                            :subscriptions? false
                            :auto-notify-list-changes? false
                            :server-info (server/server-info "Cfg" "2.0" :logging :warning)})
    (is (= {:page-size 10
            :expose-error-messages? true
            :subscriptions? false
            :auto-notify-list-changes? false
            :version "2.0"
            :logging-level :warning}
           {:page-size (:page-size @srv)
            :expose-error-messages? (:expose-error-messages? @srv)
            :subscriptions? (:subscriptions? @srv)
            :auto-notify-list-changes? (:auto-notify-list-changes? @srv)
            :version (get-in @srv [:server-info :version])
            :logging-level (::mcp/logging-level @srv)}))
    (server/configure! srv {:auto-notify-list-changes? true :page-size nil})
    (is (= {:page-size nil :auto-notify-list-changes? true}
           (select-keys @srv [:page-size :auto-notify-list-changes?])))
    (are [bad-opts] (thrown? clojure.lang.ExceptionInfo (server/configure! srv bad-opts))
      {:context {}}
      {:session-context-fn identity}
      {:executor nil}
      {:scheduling nil}
      {:scheduled-executor nil}
      {:outbound-executor nil}
      {:tools []}
      {:unknown true}
      {:page-size 0}
      {:subscriptions? "no"})))

(deftest custom-dispatch-registration-validation-test
  (let [dispatch (server/make-dispatch)
        handler (constantly nil)]
    (doseq [register [server/assoc-method server/assoc-notification]]
      (are [method] (thrown-with-msg? clojure.lang.ExceptionInfo #"Method must be a string or :client-resp"
                                      (register dispatch method handler))
        nil :custom/method 42)
      (are [invalid-handler] (thrown-with-msg? clojure.lang.ExceptionInfo #"Handler must be callable"
                                               (register dispatch "x/method" invalid-handler :modern))
        nil false "handler"))
    (testing ":client-resp is a legacy notification only"
      (are [register args] (thrown-with-msg? clojure.lang.ExceptionInfo #":client-resp"
                                             (apply register dispatch :client-resp handler args))
        server/assoc-method []
        server/assoc-method [:legacy]
        server/assoc-method [:modern]
        server/assoc-notification [:modern])
      (doseq [args [[] [:legacy]]]
        (let [{:keys [legacy modern]} (apply server/assoc-notification dispatch :client-resp handler args)]
          (is (not (contains? modern :client-resp)))
          (are [reply] (let [{:keys [item-type method]} (parse/parse-request reply)]
                         (= handler (rpc/resolve-method legacy item-type method)))
            {:jsonrpc "2.0" :id 1 :result {}}
            {:jsonrpc "2.0" :id 2 :error {:code -32603 :message "Internal error"}}))))))

(deftest custom-notification-test
  (let [calls (atom [])
        tag (fn [handler era]
              (fn [request params]
                (handler (assoc request :era era) params)))
        handler (fn [request params]
                  (swap! calls conj [(:era request) (mcp/operation (:transport-meta request)) params])
                  {:ignored true})
        dispatch (-> (server/make-dispatch)
                     (rpc/with-middleware [[tag :legacy]] :legacy)
                     (rpc/with-middleware [[tag :modern]] :modern)
                     (server/assoc-notification "x/updated" handler)
                     (server/assoc-notification "x/extra" handler :modern))
        srv (server/create-server {:server-info (server/server-info "Notifications" "1")
                                   :executor nil
                                   :serde (cheshire/serde {})
                                   :dispatch dispatch})
        session (streams/connection srv)
        notify (fn [era method]
                 (test-in/dispatch (if (= era :modern) srv session) (get dispatch era)
                                   (parse/->notification method {:value 42})))]
    (testing "legacy handlers require initialization"
      (is (nil? (notify :legacy "x/updated")))
      (is (empty? @calls))
      (swap! session assoc ::mcp/initialized? true))
    (testing "requests are rejected without invoking the notification handler"
      (are [era target] (= -32600 (get-in (test-in/dispatch target (get dispatch era)
                                                            (parse/->request "x/updated" 1))
                                          [:error :code]))
        :legacy session
        :modern srv)
      (is (empty? @calls)))
    (testing "notifications inherit middleware, accept params without _meta and never reply"
      (are [era method] (nil? (notify era method))
        :legacy "x/updated"
        :modern "x/updated"
        :legacy "x/extra"
        :modern "x/extra")
      (is (= [[:legacy {:method "x/updated"} {:value 42}]
              [:modern {:method "x/updated"} {:value 42}]
              [:modern {:method "x/extra"} {:value 42}]]
             @calls)))))

(deftest dispatch-middleware-retention-test
  (let [tag (fn [label]
              (fn [handler]
                (fn [request params]
                  (update (handler request params) :trace (fnil conj []) label))))
        base-handler (fn [_ _] {:trace [:handler]})
        call-era (fn [dispatch era]
                   (let [srv (server/create-server {:server-info (server/server-info "MW" "1.0")
                                                    :executor nil
                                                    :serde (cheshire/serde {})
                                                    :dispatch dispatch})
                         target (if (= era :modern) srv (atom {::mcp/server srv ::mcp/initialized? true}))
                         table (rpc/dispatch-for (:dispatch @srv) (= era :modern))
                         params (if (= era :modern) {:_meta (test-in/modern-meta)} {})]
                     (:trace (get-in (test-in/dispatch target table
                                                       {:item-type :request :id 1 :method "x/op" :params params})
                                     [:result]))))]
    (testing "assoc-method automatically receives middleware passed to make-dispatch and with-middleware in identical order"
      (let [before (-> (server/make-dispatch [(tag :m1) (tag :m2)])
                       (rpc/with-middleware [(tag :m0)])
                       (server/assoc-method "x/op" base-handler))
            after (-> (server/make-dispatch)
                      (server/assoc-method "x/op" base-handler)
                      (rpc/with-middleware [(tag :m1) (tag :m2)])
                      (rpc/with-middleware [(tag :m0)]))
            mixed (-> (server/make-dispatch [(tag :m2)])
                      (server/assoc-method "x/op" base-handler)
                      (rpc/with-middleware [(tag :m0) (tag :m1)]))
            era-specific (-> (server/make-dispatch [(tag :both)])
                             (rpc/with-middleware [(tag :leg)] :legacy)
                             (rpc/with-middleware [(tag :mod)] :modern)
                             (server/assoc-method "x/op" base-handler))]
        (is (= {:before-legacy [:handler :m2 :m1 :m0]
                :before-modern [:handler :m2 :m1 :m0]
                :after-legacy [:handler :m2 :m1 :m0]
                :after-modern [:handler :m2 :m1 :m0]
                :mixed-legacy [:handler :m2 :m1 :m0]
                :mixed-modern [:handler :m2 :m1 :m0]
                :era-legacy [:handler :both :leg]
                :era-modern [:handler :both :mod]}
               {:before-legacy (call-era before :legacy)
                :before-modern (call-era before :modern)
                :after-legacy (call-era after :legacy)
                :after-modern (call-era after :modern)
                :mixed-legacy (call-era mixed :legacy)
                :mixed-modern (call-era mixed :modern)
                :era-legacy (call-era era-specific :legacy)
                :era-modern (call-era era-specific :modern)}))))))
