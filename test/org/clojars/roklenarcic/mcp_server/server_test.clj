(ns org.clojars.roklenarcic.mcp-server.server-test
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.test :refer :all]
            [clojure.tools.logging.test :as log-test]
            [matcher-combinators.matchers :as m]
            [matcher-combinators.test]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.apps :as apps]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.legacy.server.http :as l.http]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.io ByteArrayInputStream ByteArrayOutputStream IOException InputStream OutputStream PipedInputStream PipedOutputStream)
           (java.util.concurrent CompletableFuture ConcurrentHashMap CountDownLatch
                                 ExecutionException ExecutorService Executors TimeUnit TimeoutException)))

;; Helper function to read multiple responses
(defn read-responses
  ([stdout] (map json/read-json (line-seq stdout)))
  ([stdout n]
   (take n (read-responses stdout))))

;; Helper function to write a batch request
(defn write-batch [stdin requests]
  (doto stdin
    (.write (json/write-json-str requests))
    (.write "\n")
    (.flush)))

;; Helper function to write a raw JSON-RPC message (for notifications)
(defn write-raw-message [stdin message]
  (doto stdin
    (.write (json/write-json-str message))
    (.write "\n")
    (.flush)))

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

;; Helper function to perform a single request and read the response
(defn request-and-read
  ([method params] (request-and-read method params false))
  ([method params init?]
   (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
     (add-some-resources server)
     (add-some-resource-templates server)
     (when init? (test-in/initialize s))
     (test-in/print-req stdin method params)
     (.close stdin)
     (json/read-json (first (line-seq stdout))))))

;; Helper function to perform a request with custom message and read response
(defn raw-request-and-read [message]
  (let [{:keys [stdin stdout]} (test-in/create-server)]
    (write-raw-message stdin message)
    (.close stdin)
    (json/read-json (first (line-seq stdout)))))

;; Ping test
(deftest ping-test
  (is (match? {"jsonrpc" "2.0" "result" {} "id" int?}
              (request-and-read "ping" {}))))

;; Initialize test
(deftest initialize-test
  (testing "Initialize request"
    (is (match? {"jsonrpc" "2.0"
                 "result" {"protocolVersion" init/server-protocol-version
                           "capabilities" map?
                           "serverInfo" {"name" "Test MCP Server"
                                         "version" "1.0.0"}}
                 "id" int?}
                (request-and-read "initialize"
                                  {:protocolVersion init/server-protocol-version
                                   :capabilities {}
                                   :clientInfo {:name "Test Client" :version "1.0.0"}}))))

  (testing "Initialize with unknown legacy protocol version negotiates server version"
    (is (match? {"jsonrpc" "2.0"
                 "result" {"protocolVersion" init/server-protocol-version
                           "capabilities" map?
                           "serverInfo" {"name" "Test MCP Server"
                                         "version" "1.0.0"}}
                 "id" int?}
                (request-and-read "initialize"
                                  {:protocolVersion "invalid-version"
                                   :capabilities {}
                                   :clientInfo {:name "Test Client" :version "1.0.0"}}))))

  (testing "Initialize rejects invalid params"
    (are [params expected-msg] (match? {"jsonrpc" "2.0"
                                        "error" {"code" -32602 "message" expected-msg}
                                        "id" int?}
                                       (request-and-read "initialize" params))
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
      "Param 'clientInfo' must be an object with string 'name' and 'version'")))
;; Initialized notification test
(deftest initialized-test
  (let [{:keys [stdin stdout server]} (test-in/create-server)]
    ;; Invalid initialize does not mark session as initialized
    (test-in/print-req stdin "initialize"
                       {:protocolVersion init/server-protocol-version
                        :capabilities "bad"
                        :clientInfo {:name "Test Client" :version "1.0.0"}})
    ;; Read initialize response
    (is (match? {"error" {"code" -32602
                          "message" "Param 'capabilities' must be an object"}
                 "id" int?
                 "jsonrpc" "2.0"}
                (json/read-json (first (line-seq stdout)))))

    ;; Send initialized notification (no id field for notifications)
    (write-raw-message stdin {:jsonrpc "2.0" :method "notifications/initialized" :params {}})

    (test-in/print-req stdin "initialize"
                       {:protocolVersion init/server-protocol-version
                        :capabilities {}
                        :clientInfo {:name "Test Client" :version "1.0.0"}})

    ;; Send initialized notification (no id field for notifications)
    (write-raw-message stdin {:jsonrpc "2.0" :method "notifications/initialized" :params {}})

    ;; Send a ping to verify server is still responsive
    (test-in/print-req stdin "ping" {})
    (.close stdin)

    ;; Should get initialize response and ping response (no response for notification)
    (let [responses (read-responses stdout)]
      (is (match? [{"jsonrpc" "2.0" "result" {"protocolVersion" init/server-protocol-version} "id" int?}
                   {"jsonrpc" "2.0" "result" {} "id" int?}]
                  responses)))))

;; List resources test
(deftest list-resources-test
  (testing "List resources when none configured"
    (let [{:keys [stdin stdout] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (test-in/print-req stdin "resources/list" {})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32601
                            "message" "Method 'resources/list' not found."}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))
  (testing "List resources when some are available"
    (is (match? {"jsonrpc" "2.0"
                 "result" {"resources"
                           [{"uri" "http://resource.txt",
                             "mimeType" "text/plain",
                             "name" "My Resource",
                             "description" "A big file of works"}]}
                 "id" int?}
                (request-and-read "resources/list" {} true)))))

;; Read resource test
(deftest read-resource-test
  (testing "Read when resources unsupported"
    (let [{:keys [stdin stdout] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (test-in/print-req stdin "resources/read" {:uri "file:///nonexistent.txt"})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32601
                            "message" "Method 'resources/read' not found."}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))
  (testing "Read non-existent resource"
    (is (match? {"jsonrpc" "2.0"
                 "error" {"code" -32002
                          "data" {"uri" "file:///nonexistent.txt"}
                          "message" "Resource Not Found"}
                 "id" int?}
                (request-and-read "resources/read" {:uri "file:///nonexistent.txt"} true))))
  (testing "Read text resource"
    (is (match? {"jsonrpc" "2.0"
                 "result" {"contents"
                           [{"uri" "http://resource.txt",
                             "text" "Resource contents",
                             "mimeType" "text/plain"}]}
                 "id" int?}
                (request-and-read "resources/read" {:uri "http://resource.txt"} true)))))

;; List resource templates test
(deftest list-resource-templates-test
  (is (match? {"id" int?
               "jsonrpc" "2.0"
               "result" {"resourceTemplates" [{"annotations" {"audience" ["user"
                                                                          "assistant"]
                                                              "priority" 3.4}
                                               "description" "General file template"
                                               "mimeType" "text/plain"
                                               "name" "General file"
                                               "uriTemplate" "file:///{temp}.txt"}]}}
              (request-and-read "resources/templates/list" {} true))))

;; :title (MCP 2025-06-18) flows through prompts/list, resources/list,
;; resources/templates/list and is preserved end-to-end on the wire.
(deftest title-flows-to-wire-test
  (testing "Prompt :title appears in prompts/list"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (server/add-prompt server (server/prompt "code_review"
                                               (fn [_ _] (c/prompt-result "ok" :description "ok"))
                                               :description "Code review prompt"
                                               :title "Code Review"))
      (test-in/print-req stdin "prompts/list" {})
      (.close stdin)
      (let [responses (mapv json/read-json (line-seq stdout))]
        (is (match? (m/embeds [{"result"
                                {"prompts" [{"name" "code_review"
                                             "title" "Code Review"
                                             "description" "Code review prompt"}]}}])
                    responses)))))

  (testing "Resource :title appears in resources/list"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (server/add-resource server
                           (server/resource-spec "file:///doc.txt" "doc"
                                                 (fn [_ _] "hello")
                                                 :description "Documentation"
                                                 :mime-type "text/plain"
                                                 :title "Friendly Docs"))
      (test-in/initialize s)
      (test-in/print-req stdin "resources/list" {})
      (.close stdin)
      (is (match? {"result"
                   {"resources" [{"uri" "file:///doc.txt"
                                  "name" "doc"
                                  "title" "Friendly Docs"
                                  "description" "Documentation"
                                  "mimeType" "text/plain"}]}}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "Resource template :title appears in resources/templates/list"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (server/add-resource-template server
                                    (server/resource-template "file:///{name}.txt" "general_file"
                                                              :description "General file"
                                                              :mime-type "text/plain"
                                                              :title "General File Template"))
      (test-in/initialize s)
      (test-in/print-req stdin "resources/templates/list" {})
      (.close stdin)
      (is (match? {"result"
                   {"resourceTemplates" [{"uriTemplate" "file:///{name}.txt"
                                          "name" "general_file"
                                          "title" "General File Template"
                                          "description" "General file"
                                          "mimeType" "text/plain"}]}}
                  (json/read-json (first (line-seq stdout))))))))

;; :_meta (MCP 2025-06-18) attached to spec items flows through the wire
;; verbatim — keys inside :_meta must NOT be camelCased.
(deftest meta-flows-to-wire-test
  (testing "Tool :_meta flows through tools/list verbatim"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (server/add-tool server (server/tool "echo"
                                           (server/obj-schema "P" {} [])
                                           (fn [_ _] "ok")
                                           :description "Echo tool"
                                           :_meta {:com.example/tag-name "alpha"
                                                   :keep-as-is 1
                                                   :nested {:also-untouched "x"}}))
      (test-in/initialize s)
      (test-in/print-req stdin "tools/list" {})
      (.close stdin)
      (let [responses (mapv json/read-json (line-seq stdout))]
        (is (match? (m/embeds [{"result"
                                {"tools" [{"name" "echo"
                                           "_meta" {"com.example/tag-name" "alpha"
                                                    "keep-as-is" 1
                                                    "nested" {"also-untouched" "x"}}}]}}])
                    responses)))))

  (testing "Prompt :_meta flows through prompts/list verbatim"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (server/add-prompt server (server/prompt "named_prompt"
                                               (fn [_ _] (c/prompt-result "ok" :description "ok"))
                                               :description "desc"
                                               :_meta {:com.example/owner "team-a"
                                                       :keep-as-is true}))
      (test-in/print-req stdin "prompts/list" {})
      (.close stdin)
      (let [responses (mapv json/read-json (line-seq stdout))]
        (is (match? (m/embeds [{"result"
                                {"prompts" [{"name" "named_prompt"
                                             "_meta" {"com.example/owner" "team-a"
                                                      "keep-as-is" true}}]}}])
                    responses)))))

  (testing "A resource descriptor has the same wire shape in resources/list and as a resource link"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          uri "file:///doc.txt"
          descriptor (c/resource-desc uri "doc" :description "Documentation" :mime-type "text/plain"
                                      :annotations {:audience :user :lastModified "2026-08-01T00:00:00Z"}
                                      :title "Docs" :size 5 :icons [{:src "https://example.com/doc.png"}]
                                      :_meta {:com.example/source "wiki" :keep-as-is "v1"})]
      (server/add-resource server (assoc descriptor :handler (fn [_ _] "hello")))
      (server/add-tool server (server/tool "link" (server/obj-schema nil {} [])
                                           (fn [_ _] (c/resource-link descriptor))
                                           :description "Link to the docs"))
      (test-in/initialize s)
      (test-in/print-req stdin "resources/list" {})
      (test-in/print-req stdin "tools/call" {:name "link" :arguments {}})
      (.close stdin)
      (let [[listing call] (mapv json/read-json (line-seq stdout))
            expected {"uri" uri "name" "doc" "title" "Docs"
                      "description" "Documentation" "mimeType" "text/plain" "size" 5
                      "icons" [{"src" "https://example.com/doc.png"}]
                      "annotations" {"audience" ["user"] "lastModified" "2026-08-01T00:00:00Z"}
                      "_meta" {"com.example/source" "wiki" "keep-as-is" "v1"}}]
        (is (= [{"resources" [expected]} {"content" [(assoc expected "type" "resource_link")] "isError" false}]
               (mapv #(get % "result") [listing call]))))))

  (testing "Apps tool metadata links to an HTML resource with CSP on the payload"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          uri "ui://soundfonts/player.html"
          mime-type "text/html;profile=mcp-app"
          html "<html>Player</html>"
          domains ["https://paulrosen.github.io"]
          schema (server/obj-schema nil {} [])]
      (server/add-resource server
                           (server/resource-spec uri "player"
                                                 (fn [_ _] (apps/html-resource uri html :connect-domains domains))
                                                 :description "Soundfont player"
                                                 :mime-type apps/html-mime-type))
      (server/add-tool server (server/tool "show-player" schema
                                           (fn [_ _] "Soundfont player")
                                           :description "Open the soundfont player"
                                           :_meta (apps/meta uri)))
      (server/add-tool server (server/tool "refresh-player" schema
                                           (fn [_ _] "Refreshed")
                                           :description "Refresh player data"
                                           :_meta apps/app-only-meta))
      (test-in/initialize s)
      (test-in/print-req stdin "tools/list" {})
      (test-in/print-req stdin "resources/read" {:uri uri})
      (.close stdin)
      (let [[listing read-result] (mapv json/read-json (line-seq stdout))]
        (is (= [{"name" "refresh-player" "_meta" {"ui" {"visibility" ["app"]}}}
                {"name" "show-player" "_meta" {"ui" {"resourceUri" uri}}}]
               (mapv #(select-keys % ["name" "_meta"]) (get-in listing ["result" "tools"]))))
        (is (= {"contents" [{"uri" uri
                             "mimeType" mime-type
                             "text" html
                             "_meta" {"ui" {"csp" {"connectDomains" domains}}}}]}
               (get read-result "result"))))))

  (testing "Resource template :_meta flows through resources/templates/list verbatim"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (server/add-resource-template server
                                    (server/resource-template "file:///{name}.txt" "general_file"
                                                              :description "General file"
                                                              :mime-type "text/plain"
                                                              :_meta {:com.example/family "filesystem"
                                                                      :keep-as-is 99}))
      (test-in/initialize s)
      (test-in/print-req stdin "resources/templates/list" {})
      (.close stdin)
      (is (match? {"result"
                   {"resourceTemplates" [{"uriTemplate" "file:///{name}.txt"
                                          "_meta" {"com.example/family" "filesystem"
                                                   "keep-as-is" 99}}]}}
                  (json/read-json (first (line-seq stdout))))))))

;; List prompts test
(deftest list-prompts-test
  (testing "List prompts when none configured"
    (let [{:keys [stdin stdout] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (test-in/print-req stdin "prompts/list" {})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"prompts" []}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "List prompts with invalid cursor"
    (let [{:keys [stdin stdout] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (test-in/print-req stdin "prompts/list" {:cursor "next-page"})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32602 "message" "Invalid cursor"}
                   "id" int?}
                  (json/read-json (first (line-seq stdout))))))))

;; Get prompt test
(deftest get-prompt-test
  (testing "Get non-existent prompt"
    (is (match? {"jsonrpc" "2.0"
                 "error" {"code" int?
                          "message" string?}
                 "id" int?}
                (request-and-read "prompts/get" {:name "non-existent-prompt"}))))
  (testing "Call prompt test"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)

      (server/add-prompt server (server/prompt "My Prompt"
                                               (fn [_ arguments]
                                                 (c/prompt-result [(str arguments) (c/image-content (byte-array [1 2 3])
                                                                                                    "image/png"
                                                                                                    {:annotations {:priority 4.5 :audience :user}})]
                                                                  :description "Great selection"))
                                               :description "Bigliest prompt, trust me folks"
                                               :arguments [(server/prompt-arg "nuts" :description "Nut type" :required true)
                                                           (server/prompt-arg "bolts" :description "Bolt type" :required false)]))
      (test-in/print-req stdin "prompts/list" {})
      (test-in/print-req stdin "prompts/get" {:name "My Prompt" :arguments {:nuts "Big nut" :bolts "Small bolt"}})
      (.close stdin)
      (is (match? [{"jsonrpc" "2.0" "method" "notifications/prompts/list_changed"}
                   {"id" int?,
                    "jsonrpc" "2.0",
                    "result"
                    {"prompts"
                     [{"name" "My Prompt",
                       "arguments"
                       [{"name" "nuts", "required" true, "description" "Nut type"}
                        {"name" "bolts", "required" false, "description" "Bolt type"}],
                       "description" "Bigliest prompt, trust me folks"}]}}
                   {"id" int?,
                    "jsonrpc" "2.0",
                    "result"
                    {"messages" [{"content" {"text" "{:nuts \"Big nut\", :bolts \"Small bolt\"}"}}
                                 {"content"
                                  {"annotations" {"priority" 4.5, "audience" ["user"]},
                                   "type" "image",
                                   "mimeType" "image/png",
                                   "data" "AQID"}}],
                     "description" "Great selection"}}]
                  (mapv json/read-json (line-seq stdout)))))))

(def tool1 (server/tool "Sum tool"
                        (server/obj-schema "Params for tool" {:a (server/int-schema "First number")
                                                              :b (server/int-schema "Second number")}
                                           ["a" "b"])
                        (fn [_ params]
                          (+ (:a params) (:b params)))
                        :description "Tool that sums two numbers"))

(def tool2 (server/tool "Show image tool"
                        (server/obj-schema "Params for tool"
                                           {:funny? (server/bool-schema "Should the image be funny?")}
                                           [])
                        (fn [_ {:keys [funny?]}]
                          (c/image-content (byte-array (range 400)) "image/png"
                                           {:annotations {:priority 0 :audience :user}}))
                        :description "Tool that shows an image"))

(def tool3 (server/tool "Error tool"
                        (server/obj-schema "Params for tool" {} [])
                        (fn [_ _]
                          (throw (ex-info "A" {})))
                        :description "Tool that has an error"))

(def tool4 (server/tool "Coll return tool"
                        (server/obj-schema "Params for tool" {} [])
                        (fn [_ _]
                          ["A"
                           "C"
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
                        :description "Tool returns a lot of things"))

(def tool5 (server/tool "Error return tool"
                        (server/obj-schema "Params for tool" {} [])
                        (fn [_ _] (c/tool-error "An error happened"))))

;; List tools test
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
                        :icons icons)))))

(deftest list-tools-test
  (testing "List tools"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (server/add-tool server tool1)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/list" {})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"tools" [{"name" "Sum tool",
                                       "description" "Tool that sums two numbers",
                                       "inputSchema"
                                       {"properties"
                                        {"a"
                                         {"type" "integer",
                                          "description" "First number"},
                                         "b"
                                         {"type" "integer",
                                          "description" "Second number"}},
                                        "required" ["a" "b"],
                                        "type" "object",
                                        "description" "Params for tool"}}]}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "List tools with invalid cursor"
    (let [{:keys [stdin stdout] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (test-in/print-req stdin "tools/list" {:cursor "page-2"})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32602 "message" "Invalid cursor"}
                   "id" int?}
                  (json/read-json (first (line-seq stdout))))))))

;; Call tool test
(deftest call-tool-test
  (testing "Call non-existent tool"
    (is (match? {"jsonrpc" "2.0"
                 "error" {"code" int?
                          "message" string?}
                 "id" int?}
                (request-and-read "tools/call"
                                  {:name "non-existent-tool"
                                   :arguments {}}))))
  (testing "Call tool test"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)

      (server/add-tool server tool1)
      (server/add-tool server tool2)
      (server/add-tool server tool3)
      (server/add-tool server tool4)
      (server/add-tool server tool5)
      (test-in/print-req stdin "tools/call" {:name "Sum tool"
                                             :arguments {:a 1 :b 2}})
      (test-in/print-req stdin "tools/call" {:name "Show image tool"
                                             :arguments {:funny? 1}})
      (test-in/print-req stdin "tools/call" {:name "Error tool"
                                             :arguments {}})
      (test-in/print-req stdin "tools/call" {:name "Coll return tool"
                                             :arguments {}})
      (test-in/print-req stdin "tools/call" {:name "Error return tool"
                                             :arguments {}})
      (.close stdin)
      (is (match? [{"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}
                   {"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}
                   {"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}
                   {"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}
                   {"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}
                   {"id" int?
                    "jsonrpc" "2.0"
                    "result" {"content" [{"text" "3"}]
                              "isError" false}}
                   {"id" int?,
                    "jsonrpc" "2.0",
                    "result"
                    {"content"
                     [{"annotations" {"priority" 0, "audience" ["user"]}
                       "mimeType" "image/png",
                       "data"
                       "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0+P0BBQkNERUZHSElKS0xNTk9QUVJTVFVWV1hZWltcXV5fYGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn+AgYKDhIWGh4iJiouMjY6PkJGSk5SVlpeYmZqbnJ2en6ChoqOkpaanqKmqq6ytrq+wsbKztLW2t7i5uru8vb6/wMHCw8TFxsfIycrLzM3Oz9DR0tPU1dbX2Nna29zd3t/g4eLj5OXm5+jp6uvs7e7v8PHy8/T19vf4+fr7/P3+/wABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4fICEiIyQlJicoKSorLC0uLzAxMjM0NTY3ODk6Ozw9Pj9AQUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVpbXF1eX2BhYmNkZWZnaGlqa2xtbm9wcXJzdHV2d3h5ent8fX5/gIGCg4SFhoeIiYqLjI2Ojw=="}],
                     "isError" false}}
                   {"error" {"code" -32603
                             "message" "Internal server error"}
                    "id" int?
                    "jsonrpc" "2.0"}
                   {"id" int?,
                    "jsonrpc" "2.0",
                    "result"
                    {"content"
                     [{"text" "A", "type" "text"}
                      {"text" "C", "type" "text"}
                      {"text" "HI",
                       "annotations" {"priority" 1.5, "audience" ["user"]},
                       "type" "text"}
                      {"annotations" {"priority" 1.5, "audience" ["user" "assistant"]},
                       "type" "image", "mimeType" "image/jpeg", "data" "AQ=="}
                      {"type" "audio", "mimeType" "audio/mpeg", "data" "AQ=="}
                      {"resource" {"uri" "resource://example/bytes", "blob" "AQ==", "mimeType" "application/octet-stream"}, "type" "resource"}
                      {"resource" {"uri" "resource://example/stream", "blob" "AQ==", "mimeType" "application/octet-stream"}, "type" "resource"}
                      {"resource" {"uri" "resource://example/text", "text" "Text as resource", "mimeType" "text/plain"}, "type" "resource"}
                      {"resource" {"uri" "resource://example/text-direct", "text" "Text as resource", "mimeType" "text/plain"}, "type" "resource"}
                      {"resource"
                       {"uri" "https://localhost/x.json",
                        "text" "{\"a\": 1}",
                        "mimeType" "text/json",
                        "_meta" {"com.example/source" "resource"}},
                       "_meta" {"com.example/source" "block"},
                       "type" "resource"}],
                     "isError" false}}
                   {"id" int?,
                    "jsonrpc" "2.0",
                    "result"
                    {"content" [{"text" "An error happened", "type" "text"}],
                     "isError" true}}]
                  (mapv json/read-json (line-seq stdout))))))

  (testing "Embedded resource without URI returns internal error without breaking stdio"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (server/add-tool server (server/tool "bad-embed" (server/obj-schema nil {} [])
                                           (fn [_ _] (c/embedded-content "missing-uri"))
                                           :description "Bad"))
      (test-in/print-req stdin "tools/call" {:name "bad-embed" :arguments {}})
      (test-in/print-req stdin "ping" {})
      (.close stdin)
      (is (match? [{"jsonrpc" "2.0" "method" "notifications/tools/list_changed"}
                   {"jsonrpc" "2.0" "id" int? "error" {"code" -32603 "message" "Internal server error"}}
                   {"jsonrpc" "2.0" "id" int? "result" {}}]
                  (mapv json/read-json (line-seq stdout)))))))

;; Complete completion test
(deftest complete-test
  (testing "Completion request"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (server/add-completion server (server/completion :prompt "test-prompt"
                                                       (fn [_ _]
                                                         (c/completion-result ["AAAA" "CCC"]))))
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "test-prompt"}
                          :argument {:name "arg1" :value "test"}})
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "unknown-prompt"}
                          :argument {:name "arg1" :value "test"}})
      (.close stdin)
      (is (match?
           [{"id" int?
             "jsonrpc" "2.0"
             "result" {"completion" {"hasMore" false
                                     "total" 2
                                     "values" ["AAAA" "CCC"]}}}
            {"error" {"code" -32602
                      "message" "Completion ref/prompt/unknown-prompt not found"}
             "id" int?
             "jsonrpc" "2.0"}] (mapv json/read-json (line-seq stdout))))))
  (testing "Completion request with defaults"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (test-in/initialize s)
      (server/add-completion server (server/completion :prompt "test-prompt"
                                                       (fn [_ _]
                                                         (c/completion-result ["AAAA" "CCC"]))))
      (server/set-completion-handler server
                                     (fn [_ {:keys [ref argument]}]
                                       (c/completion-result [(:type ref) (:name ref) (:name argument) (:value argument)])))
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "test-prompt"}
                          :argument {:name "arg1" :value "test"}})
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "unknown-prompt"}
                          :argument {:name "arg1" :value "test"}})
      (.close stdin)
      (is (match?
           [{"id" int?
             "jsonrpc" "2.0"
             "result" {"completion" {"hasMore" false
                                     "total" 2
                                     "values" ["AAAA" "CCC"]}}}
            {"result" {"completion" {"hasMore" false
                                     "total" 4
                                     "values" ["ref/prompt" "unknown-prompt" "arg1" "test"]}}
             "id" int?
             "jsonrpc" "2.0"}] (mapv json/read-json (line-seq stdout))))))
  (testing "Completion :context is passed to specific handler in params map"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          captured (atom [])]
      (test-in/initialize s)
      (server/add-completion server (server/completion :prompt "ctx-prompt"
                                                       (fn [_ {:keys [context]}]
                                                         (swap! captured conj context)
                                                         (c/completion-result ["X"]))))
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "ctx-prompt"}
                          :argument {:name "arg2" :value "v2"}
                          :context {:arguments {:arg1 "v1"}}})
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "ctx-prompt"}
                          :argument {:name "arg1" :value "v1"}})
      (.close stdin)
      (is (match? [{"id" int? "jsonrpc" "2.0" "result" {"completion" {"values" ["X"]}}}
                   {"id" int? "jsonrpc" "2.0" "result" {"completion" {"values" ["X"]}}}]
                  (mapv json/read-json (line-seq stdout))))
      (is (= [{:arguments {:arg1 "v1"}} nil] @captured))))
  (testing "Completion :context is passed to general handler in params map"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          captured (atom [])]
      (test-in/initialize s)
      (server/set-completion-handler server
                                     (fn [_ {:keys [context]}]
                                       (swap! captured conj context)
                                       (c/completion-result ["G"])))
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "any"}
                          :argument {:name "arg2" :value "v2"}
                          :context {:arguments {:arg1 "v1"}}})
      (test-in/print-req stdin "completion/complete"
                         {:ref {:type "ref/prompt" :name "any"}
                          :argument {:name "arg1" :value "v1"}})
      (.close stdin)
      (is (match? [{"id" int? "jsonrpc" "2.0" "result" {"completion" {"values" ["G"]}}}
                   {"id" int? "jsonrpc" "2.0" "result" {"completion" {"values" ["G"]}}}]
                  (mapv json/read-json (line-seq stdout))))
      (is (= [{:arguments {:arg1 "v1"}} nil] @captured))))
  (testing "Inbound request :_meta is exposed via core/request-meta with consistent string keys"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          captured (atom [])
          tool (server/tool "echo-meta"
                            (server/obj-schema "Args" {} [])
                            (fn [exchange _]
                              (swap! captured conj (c/request-meta exchange))
                              "ok")
                            :description "Captures inbound :_meta")]
      (server/add-tool server tool)
      (test-in/initialize s)
      ;; Call with custom :_meta (all top-level keys become strings)
      (test-in/print-req stdin "tools/call"
                         {:name "echo-meta"
                          :arguments {}
                          :_meta {:com.example/trace-id "abc-123"
                                  :other-key "v"}})
      ;; Call without :_meta — request-meta should return nil
      (test-in/print-req stdin "tools/call"
                         {:name "echo-meta"
                          :arguments {}})
      (.close stdin)
      (is (match? [{"id" int? "jsonrpc" "2.0"
                    "result" {"content" [{"type" "text" "text" "ok"}] "isError" false}}
                   {"id" int? "jsonrpc" "2.0"
                    "result" {"content" [{"type" "text" "text" "ok"}] "isError" false}}]
                  (mapv json/read-json (line-seq stdout))))
      (is (= [{"com.example/trace-id" "abc-123" "other-key" "v"} nil] @captured)))))

;; List roots test
(deftest list-roots-test
  (testing "listing roots"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          tool (server/tool "Test"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (-> (legacy/list-roots exchange)
                                  (.thenApply (fn [roots]
                                                (str "Here's your roots " roots)))))
                            :description "Desc")]
      (server/add-tool server tool)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/call" {:name "Test" :arguments {}})

      (is (match? {"id" int?
                   "jsonrpc" "2.0"
                   "method" "roots/list"}
                  (test-in/get-req-and-resp s {:roots [{:uri "file:///home/user/projects/myproject"
                                                        :name "My Project"}]})))
      (.close stdin)
      (is (match? [{"id" int?
                    "jsonrpc" "2.0"
                    "result" {"content" [{"text" "Here's your roots [{:uri \"file:///home/user/projects/myproject\", :name \"My Project\"}]"
                                          "type" "text"}]
                              "isError" false}}]
                  (mapv json/read-json (line-seq stdout))))))
  (testing "listing roots with progress callback"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          callback-results (atom [])
          tool (server/tool "Test"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (-> (legacy/list-roots exchange (fn [notif]
                                                                (swap! callback-results conj notif)))
                                  (.thenApply (fn [roots] (str "Here's your roots " roots)))))
                            :description "Desc")]
      (server/add-tool server tool)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/call" {:name "Test" :arguments {}})
      (let [[list-roots-req] (read-responses stdout)
            progress-token (get-in list-roots-req ["params" "_meta" "progressToken"])]
        (is (match? {"id" int?
                     "jsonrpc" "2.0"
                     "method" "roots/list"
                     "params" {"_meta" {"progressToken" string?}}}
                    list-roots-req))
        (write-raw-message stdin
                           {:jsonrpc "2.0"
                            :method "notifications/progress"
                            :params {:progressToken progress-token
                                     :progress 25
                                     :total 100
                                     :message "starting"}})
        (write-raw-message stdin
                           {:jsonrpc "2.0"
                            :method "notifications/progress"
                            :params {:progressToken progress-token
                                     :progress 100
                                     :total 100
                                     :message "Complete!"}})
        (write-raw-message stdin
                           {:jsonrpc "2.0" :result {:roots [{:uri "file:///home/user/projects/myproject"
                                                             :name "My Project"}]} :id (get list-roots-req "id")})
        (.close stdin)
        (let [responses (read-responses stdout)]
          (is (match? [{"id" int?
                        "jsonrpc" "2.0"
                        "result" {"content" [{"text" "Here's your roots [{:uri \"file:///home/user/projects/myproject\", :name \"My Project\"}]"
                                              "type" "text"}]
                                  "isError" false}}] responses))
          (is (= [{:message "starting"
                   :progress 25
                   :progressToken progress-token
                   :total 100}
                  {:message "Complete!"
                   :progress 100
                   :progressToken progress-token
                   :total 100}]
                 @callback-results))))))
  (testing "listing roots with cancel"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          tool (server/tool "Test"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (.cancel (legacy/list-roots exchange) true)
                              "Whatever")
                            :description "Desc")]
      (server/add-tool server tool)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/call" {:name "Test" :arguments {}})
      (.close stdin)
      (let [client-req (vec (read-responses stdout))
            roots-id (get-in client-req [0 "id"])]
        (is (match? [{"id" int?
                      "jsonrpc" "2.0"
                      "method" "roots/list"}
                     {"jsonrpc" "2.0"
                      "method" "notifications/cancelled"
                      "params" {"requestId" roots-id}}
                     {"id" int?
                      "jsonrpc" "2.0"
                      "result" {"content" [{"text" "Whatever"
                                            "type" "text"}]
                                "isError" false}}]
                    client-req))))))

;; Logging test
(deftest logging-test
  (testing "Set log level"
    (is (match? {"jsonrpc" "2.0"
                 "result" {}
                 "id" int?}
                (request-and-read "logging/setLevel" {:level "debug"} true))))

  (testing "Invalid log level"
    (is (match? {"jsonrpc" "2.0"
                 "error" {"code" int?
                          "message" string?}
                 "id" int?}
                (request-and-read "logging/setLevel" {:level "invalid-level"} true)))))

;; Sampling test
(deftest sampling-test
  (testing "Create message"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          sreq (legacy/sampling-request "Hello" (legacy/model-preferences [{:name "claude-3"}] nil nil) nil nil)
          tool (server/tool "Test"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (-> (legacy/sampling exchange sreq)
                                  (.thenApply (fn [sampling]
                                                (str "Here's your sampling " sampling)))))
                            :description "Desc")]
      (server/add-tool server tool)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/call" {:name "Test" :arguments {}})
      (is (match? {"id" int?
                   "jsonrpc" "2.0"
                   "method" "sampling/createMessage"
                   "params" {"messages" [{"content" {"text" "Hello" "type" "text"}}]
                             "modelPreferences" {"hints" [{"name" "claude-3"}]}}}
                  (test-in/get-req-and-resp s {:role "assistant",
                                               :content {:type "text",
                                                         :text "The capital of France is Paris."},
                                               :model "claude-3-sonnet-20240307",
                                               :stopReason "endTurn"})))
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"content"
                             [{"text"
                               "Here's your sampling {:role \"assistant\", :content {:type \"text\", :text \"The capital of France is Paris.\"}, :model \"claude-3-sonnet-20240307\", :stopReason \"endTurn\"}",
                               "type" "text"}],
                             "isError" false}
                   "id" int?}
                  (json/read-json (first (line-seq stdout))))))))

;; Elicitation test
(deftest elicitation-test
  (testing "Client supports elicitation: server forwards elicitation/create and returns the user's response"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          schema {:type "object"
                  :properties {:name {:type "string"
                                      :description "User's full name"}}
                  :required ["name"]}
          tool (server/tool "AskName"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (-> (legacy/elicitation exchange "Please provide your name" schema)
                                  (.thenApply (fn [resp]
                                                (str "Got " resp)))))
                            :description "Ask the user for their name")]
      (server/add-tool server tool)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/call" {:name "AskName" :arguments {}})
      (is (match? {"id" int?
                   "jsonrpc" "2.0"
                   "method" "elicitation/create"
                   "params" {"message" "Please provide your name"
                             "requestedSchema" {"type" "object"
                                                "properties" {"name" {"type" "string"
                                                                      "description" "User's full name"}}
                                                "required" ["name"]}}}
                  (test-in/get-req-and-resp s {:action "accept"
                                               :content {:name "Ada Lovelace"}})))
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"content"
                             [{"text" "Got {:action \"accept\", :content {:name \"Ada Lovelace\"}}"
                               "type" "text"}]
                             "isError" false}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "Client without elicitation capability: handler call returns nil"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          tool-result (atom ::unset)
          tool (server/tool "AskName"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (reset! tool-result
                                      (legacy/elicitation exchange "Please provide your name" {:type "object"}))
                              "done")
                            :description "Ask the user for their name")]
      (server/add-tool server tool)
       ;; Initialize with capabilities that omit :elicitation
      (test-in/initialize s {:roots {} :sampling {}})
      (test-in/print-req stdin "tools/call" {:name "AskName" :arguments {}})
      (.close stdin)
      ;; Tool should still complete (with nil from elicitation), no client request emitted
      (is (match? {"jsonrpc" "2.0"
                   "result" {"content" [{"text" "done" "type" "text"}]
                             "isError" false}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))
      (is (nil? @tool-result)))))

;; Invalid method test
(deftest invalid-method-test
  (is (match? {"jsonrpc" "2.0"
               "error" {"code" -32601 ; Method not found
                        "message" string?}
               "id" int?}
              (request-and-read "invalid/method" {}))))

;; Invalid JSON-RPC test
(deftest invalid-jsonrpc-test
  (testing "Missing jsonrpc field"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (doto stdin
        (.write (json/write-json-str {:method "ping" :id 1}))
        (.write "\n")
        (.flush)
        (.close))
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32600 ; Invalid Request
                            "message" string?}
                   "id" (m/any-of nil? int?)}
                  (json/read-json (first (line-seq stdout)))))))
  (testing "Invalid JSON"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (doto stdin
        (.write "invalid json{")
        (.write "\n")
        (.flush)
        (.close))
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32700 ; Parse error
                            "message" string?}
                   "id" nil}
                  (json/read-json (first (line-seq stdout))))))))

;; Batch request rejection test
(deftest batch-request-test
  (testing "Batch requests are rejected with a single Invalid Request error"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (write-batch stdin
                   [{:jsonrpc "2.0" :method "ping" :params {} :id 1}
                    {:jsonrpc "2.0" :method "tools/list" :params {} :id 2}
                    {:jsonrpc "2.0" :method "prompts/list" :params {} :id 3}])
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32600
                            "message" "Invalid Request"
                            "data" "Batch requests are not supported"}
                   "id" nil}
                  (json/read-json (first (line-seq stdout))))))))

;; Protocol flow test
(deftest protocol-flow-test
  (testing "Complete protocol flow"
    (let [{:keys [stdin stdout server]} (test-in/create-server)]
      (add-some-resources server)
      ;; Initialize
      (test-in/print-req stdin "initialize"
                         {:protocolVersion init/server-protocol-version
                          :capabilities {}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})

      ;; Send initialized notification
      (write-raw-message stdin {:jsonrpc "2.0" :method "notifications/initialized" :params {}})

      ;; Make several requests
      (test-in/print-req stdin "tools/list" {})
      (test-in/print-req stdin "prompts/list" {})
      (test-in/print-req stdin "resources/list" {})
      (test-in/print-req stdin "ping" {})

      (.close stdin)

      ;; Should get responses for all requests except notification
      (let [responses (read-responses stdout)]
        (is (= 5 (count responses)))
        (is (every? #(contains? % "result") responses))))))

;; Error handling tests
(deftest error-handling-test
  (testing "Missing required parameters"
    (is (match? {"jsonrpc" "2.0"
                 "error" {"code" -32602 ; Invalid params
                          "message" string?}
                 "id" int?}
                (request-and-read "resources/read" {})))) ; Missing uri parameter

  (testing "Wrong parameter types"
    (is (match? {"jsonrpc" "2.0"
                 "error" {"code" int?
                          "message" string?}
                 "id" int?}
                (request-and-read "logging/setLevel" {:level 123} true))))) ; Should be string

(deftest stream-processing-fallback-test
  (let [session (server/create-server {:server-info (server/server-info "Test" "1.0")
                                       :serde (cheshire/serde {})
                                       :expose-error-messages? true})
        failure (ex-info "Transport failure detail" {:private true})
        req-msg "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"
        notif-msg "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"
        run (fn [dispatch msg]
              (with-redefs [rpc/handle-parsed dispatch]
                (let [result (streams/process session msg)]
                  (if (instance? CompletableFuture result) @result result))))]
    (are [dispatch msg expected] (= expected (run dispatch msg))
      (fn [& _] (throw failure)) req-msg {:jsonrpc "2.0" :id 1 :error {:code -32603 :message "Internal server error"}}
      (fn [& _] (CompletableFuture/failedFuture failure)) req-msg {:jsonrpc "2.0" :id 1 :error {:code -32603 :message "Internal server error"}}
      (fn [& _] (throw failure)) notif-msg nil
      (fn [& _] (CompletableFuture/failedFuture failure)) notif-msg nil)
    (testing "pre-parse exceptions return internal error with nil id"
      (with-redefs [rpc/parse-string (fn [& _] (throw failure))]
        (is (= {:jsonrpc "2.0" :id nil :error {:code -32603 :message "Internal server error"}}
               (streams/process session req-msg)))))))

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
            handler (fn [_ _ _]
                      (if async? (CompletableFuture/completedFuture {}) {}))
            dispatch (server/assoc-method (server/make-dispatch) "test/result" handler :legacy)
            session (doto (server/create-server {:server-info (server/server-info "Serialize" "1")
                                                 :serde serde
                                                 :dispatch dispatch
                                                 :expose-error-messages? true})
                      (swap! assoc ::mcp/initialized? true))
            input (ByteArrayInputStream.
                   (.getBytes (str "{\"jsonrpc\":\"2.0\",\"id\":\"first\",\"method\":\"test/result\"}\n"
                                   "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}\n") "UTF-8"))
            output (ByteArrayOutputStream.)
            expected (cond-> []
                       (not fallback-fails?)
                       (conj {"jsonrpc" "2.0" "id" "first"
                              "error" {"code" -32603 "message" "Internal server error"}})
                       true (conj {"jsonrpc" "2.0" "id" 2 "result" {}}))]
        (streams/run session input output {})
        (with-open [reader (io/reader (ByteArrayInputStream. (.toByteArray output)) :encoding "UTF-8")]
          (is (= expected (vec (read-responses reader)))))))))

(deftest stream-async-write-failure-logged-test
  (let [failure (IOException. "Broken stdout")
        pending (CompletableFuture.)
        dispatch (server/assoc-method (server/make-dispatch) "test/pending" (fn [_ _ _] pending) :legacy)
        session (server/create-server {:server-info (server/server-info "Log" "1")
                                       :serde (cheshire/serde {})
                                       :dispatch dispatch})
        input (ByteArrayInputStream. (.getBytes "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"test/pending\"}\n" "UTF-8"))
        failing-os (proxy [OutputStream] []
                     (write
                       ([_] (throw failure))
                       ([_ _ _] (throw failure)))
                     (flush [] (throw failure)))]
    (swap! session assoc ::mcp/initialized? true)
    (log-test/with-log
      (let [runner (future (streams/run session input failing-os {}))]
        (.complete pending {})
        (is (nil? (deref runner 2000 ::timeout)))
        (is (some #(and (= :error (:level %))
                        (identical? failure (:throwable %)))
                  (log-test/the-log)))))))

;; Cancelled request test
(deftest cancelled-request-test
  (testing "Tool can detect request cancellation via notifications/cancelled"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          reason (promise)
          slow-tool (server/tool "test"
                                 (server/obj-schema "Parameters" {} [])
                                 (fn [exchange _]
                                   (.thenApply (c/cancelled-future exchange)
                                               #(deliver reason %)))
                                 :description "Tool that runs slowly and checks for cancellation")]

      (server/add-tool server slow-tool)
      (test-in/initialize s)

      (let [request-id "reqid"]
        (test-in/print-req stdin "tools/call" {:name "test" :arguments {}} request-id)
        (write-raw-message stdin {:jsonrpc "2.0"
                                  :method "notifications/cancelled"
                                  :params {:requestId request-id
                                           :reason "User requested cancellation"}}))
      (.close stdin)
      (let [responses (read-responses stdout)]
        (is (= [] responses)))
      (is (= "User requested cancellation" @reason)))))

(deftest progress-notification-test
  (testing "Progress notifications during tool execution with progress token"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          progress-tool (server/tool "Progress Tool"
                                     (server/obj-schema "Parameters for progress tool" {} [])
                                     (fn [exchange _]
                                       (c/report-progress exchange {:progress 25 :total 100 :message "Starting..."})
                                       (c/report-progress exchange {:progress 50 :total 100 :message "Halfway..."})
                                       (c/report-progress exchange {:progress 100 :total 100 :message "Complete!"})
                                       "Tool execution finished")
                                     :description "Tool that reports progress")]
      (server/add-tool server progress-tool)
      (test-in/initialize s)

      (test-in/print-req stdin "tools/call" {:name "Progress Tool"
                                             :arguments {}
                                             :_meta {:progressToken "test-progress-123"}}
                         "test-id")
      (.close stdin)
      ;; Should get progress notifications followed by tool response
      (let [responses (read-responses stdout)]
        (is (= [{"jsonrpc" "2.0"
                 "method" "notifications/progress"
                 "params" {"progressToken" "test-progress-123"
                           "progress" 25
                           "total" 100
                           "message" "Starting..."}}
                {"jsonrpc" "2.0"
                 "method" "notifications/progress"
                 "params" {"progressToken" "test-progress-123"
                           "progress" 50
                           "total" 100
                           "message" "Halfway..."}}
                {"jsonrpc" "2.0"
                 "method" "notifications/progress"
                 "params" {"progressToken" "test-progress-123"
                           "progress" 100
                           "total" 100
                           "message" "Complete!"}}
                {"jsonrpc" "2.0"
                 "result" {"content" [{"text" "Tool execution finished"
                                       "type" "text"}]
                           "isError" false}
                 "id" "test-id"}] responses)))))

  (testing "Tool execution without progress token should not send progress notifications"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          progress-tool (server/tool "Progress Tool"
                                     (server/obj-schema "Parameters for progress tool" {} [])
                                     (fn [exchange _]
                                       (c/report-progress exchange {:progress 50 :total 100 :message "Progress..."})
                                       (c/report-progress exchange {:progress 100 :total 100 :message "Done!"})
                                       "Tool execution finished")
                                     :description "Tool that reports progress")]

      (server/add-tool server progress-tool)
      (test-in/initialize s)

      ;; Send tool call without progress token
      (test-in/print-req stdin "tools/call" {:name "Progress Tool" :arguments {}} "test-id")
      (.close stdin)

      ;; Should only get tool response, no progress notifications
      (is (= [{"id" "test-id"
               "jsonrpc" "2.0"
               "result" {"content" [{"text" "Tool execution finished"
                                     "type" "text"}]
                         "isError" false}}]
             (read-responses stdout))))))

;; Resource subscription test
(deftest resource-subscription-test
  (testing "Subscribe to resource updates"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (add-some-resources server)
      (test-in/initialize s)
      (server/notify-resource-changed server "http://resource.txt")
      (test-in/print-req stdin "resources/subscribe" {:uri "http://resource.txt"})
      (is (match? {"id" int?
                   "jsonrpc" "2.0"
                   "result" {}}
                  (json/read-json (.readLine stdout))))
      (server/notify-resource-changed server "http://resource.txt")
      (is (= {"jsonrpc" "2.0"
              "method" "notifications/resources/updated"
              "params" {"uri" "http://resource.txt"}}
             (json/read-json (.readLine stdout))))
      (test-in/print-req stdin "resources/unsubscribe" {:uri "http://resource.txt"})
      (is (match? {"id" int?
                   "jsonrpc" "2.0"
                   "result" {}}
                  (json/read-json (.readLine stdout))))
      (is (= #{} (::mcp/resource-subscriptions @server)))
      (server/notify-resource-changed server "http://resource.txt")
      (.close stdin)

      (is (= [] (mapv json/read-json (line-seq stdout)))))))

;; Multiple concurrent requests test
(deftest concurrent-requests-test
  (testing "Multiple requests sent before reading responses"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (add-some-resources server)
      (test-in/initialize s)
      ;; Send multiple requests
      (test-in/print-req stdin "ping" {})
      (test-in/print-req stdin "tools/list" {})
      (test-in/print-req stdin "prompts/list" {})
      (test-in/print-req stdin "resources/list" {})
      (.close stdin)

      ;; Read all responses
      (let [responses (read-responses stdout)]
        (is (= 4 (count responses)))
        (is (every? #(= "2.0" (get % "jsonrpc")) responses))
        (is (every? #(contains? % "result") responses))
        ;; Check that all request IDs are present
        (let [response-ids (set (map #(get % "id") responses))]
          (is (= 4 (count response-ids))))))))

;; Server capabilities test
(deftest server-capabilities-test
  (testing "Server advertises correct capabilities"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (test-in/print-req stdin "initialize"
                         {:protocolVersion init/server-protocol-version
                          :capabilities {:tools {}
                                         :prompts {}
                                         :resources {:subscribe true}
                                         :logging {}
                                         :sampling {}}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})
      (.close stdin)

      (let [response (json/read-json (first (line-seq stdout)))]
        (is (match? {"jsonrpc" "2.0"
                     "result" {"protocolVersion" init/server-protocol-version
                               "capabilities" map?
                               "serverInfo" {"name" "Test MCP Server"
                                             "version" "1.0.0"}}
                     "id" int?}
                    response))
        ;; Check specific capabilities if needed
        (when-let [caps (get-in response ["result" "capabilities"])]
          (is (map? caps)))))))

;; Edge cases test
(deftest edge-cases-test
  (testing "Empty batch request"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (doto stdin
        (.write (json/write-json-str []))
        (.write "\n")
        (.flush)
        (.close))
      (is (match? {"jsonrpc" "2.0"
                   "error" {"code" -32600 ; Invalid Request
                            "message" "Invalid Request"
                            "data" "Batch requests are not supported"}
                   "id" nil}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "Null params"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (test-in/print-req stdin "ping" nil)
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "Very large request ID"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (doto stdin
        (.write (json/write-json-str {:jsonrpc "2.0"
                                      :method "ping"
                                      :params {}
                                      :id 9999999999999}))
        (.write "\n")
        (.flush)
        (.close))
      (is (match? {"jsonrpc" "2.0"
                   "result" {}
                   "id" 9999999999999}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "String request ID"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (doto stdin
        (.write (json/write-json-str {:jsonrpc "2.0"
                                      :method "ping"
                                      :params {}
                                      :id "string-id"}))
        (.write "\n")
        (.flush)
        (.close))
      (is (match? {"jsonrpc" "2.0"
                   "result" {}
                   "id" "string-id"}
                  (json/read-json (first (line-seq stdout))))))))

(deftest protocol-version-test
  (testing "Server accepts supported protocol version"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (test-in/print-req stdin "initialize"
                         {:protocolVersion init/server-protocol-version
                          :capabilities {}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})
      (.close stdin)

      (let [response (json/read-json (first (line-seq stdout)))]
        (is (= init/server-protocol-version (get-in response ["result" "protocolVersion"]))))))

  (testing "Server negotiates latest legacy protocol version for unknown versions"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (test-in/print-req stdin "initialize"
                         {:protocolVersion "1999-01-01"
                          :capabilities {}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"protocolVersion" init/server-protocol-version}
                   "id" int?}
                  (json/read-json (first (line-seq stdout))))))))

;; Log message notification test
(deftest log-message-test
  (testing "Server can send log messages"
    (let [{:keys [stdin stdout] :as s} (test-in/create-server)]
      (test-in/initialize s)
      ;; Set log level to debug to potentially trigger log messages
      (test-in/print-req stdin "logging/setLevel" {:level "debug"})

      ;; Make a request that might generate logs
      (test-in/print-req stdin "tools/list" {})
      (.close stdin)

      ;; Read responses - might include log notifications
      (let [responses (read-responses stdout)]
        (is (>= (count responses) 2))
        ;; At least the two request responses should be present
        (is (some #(contains? % "result") responses))))))

;; Test cleanup and resource management
(deftest cleanup-test
  (testing "Multiple server instances can be created and cleaned up"
    (let [servers (repeatedly 5 test-in/create-server)]
      (doseq [{:keys [stdin stdout]} servers]
        (test-in/print-req stdin "ping" {})
        (.close stdin)
        (is (match? {"jsonrpc" "2.0" "result" {} "id" int?}
                    (json/read-json (first (line-seq stdout)))))))))

;; Test request timeout behavior
(deftest request-timeout-test
  (let [pending (ConcurrentHashMap.)
        session (server/create-server {:server-info (server/server-info "Timeout" "1")
                                       :serde (cheshire/serde {})})
        key (l.rpc/client-req-key session 99)
        result (CompletableFuture.)
        input (ByteArrayInputStream. (.getBytes "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n" "UTF-8"))]
    ;; Seed an unanswered request older than the configured timeout but
    ;; younger than the default. Processing the next message triggers cleanup.
    (.put pending key (l.rpc/->PendingRequest result (- (System/currentTimeMillis) 1000) nil))
    (with-redefs [l.rpc/client-req-pending pending l.rpc/last-cleanup (atom 0)]
      (streams/run session input (ByteArrayOutputStream.) {:client-req-timeout-ms 100}))
    (is (= {:cause TimeoutException :pending? false}
           {:cause (try (.get result 1 TimeUnit/SECONDS)
                        (catch ExecutionException e (class (.getCause e))))
            :pending? (.containsKey pending key)}))))

(deftest roots-changed-callback-test
  (let [{:keys [stdin server] :as s} (test-in/create-server)
        seen (promise)]
    (with-open [_ stdin]
      (test-in/initialize s)
      (swap! server assoc ::mcp/roots (delay []))
      (legacy/set-roots-changed-callback
       server (fn [exchange]
                (deliver seen [(c/server exchange) (contains? @server ::mcp/roots)])))
      (test-in/print-notif stdin "notifications/roots/list_changed" {})
      (is (= [server false] (deref seen 5000 ::timeout))))))

(deftest elicitation-complete-notification-test
  (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
    (with-open [_ stdin]
      (test-in/initialize s)
      (legacy/notify-elicitation-complete server "elicitation-123")
      (.close stdin)
      (is (= [{"jsonrpc" "2.0" "method" "notifications/elicitation/complete"
               "params" {"elicitationId" "elicitation-123"}}]
             (vec (read-responses stdout)))))))

(deftest add-async-to-dispatch-validation-test
  (let [executor (Executors/newSingleThreadExecutor)
        handled-on (promise)
        caller (Thread/currentThread)
        handler (fn [_ _ _] (deliver handled-on (Thread/currentThread)) {})]
    (try
      (testing "requires an explicit Executor (no 1-arity, rejects nil and non-executors)"
        (is (thrown? clojure.lang.ArityException (server/add-async-to-dispatch (server/make-dispatch))))
        (are [bad] (thrown? clojure.lang.ExceptionInfo
                            (server/add-async-to-dispatch (server/make-dispatch) bad))
          nil
          :not-an-executor
          (fn [r] (.run ^Runnable r))))
      (testing "custom methods added after add-async-to-dispatch also run on the executor"
        (let [dispatch (-> (server/make-dispatch)
                           (server/add-async-to-dispatch executor)
                           (server/assoc-method "test/async" handler :legacy))
              session (doto (server/create-server {:server-info (server/server-info "Async" "1")
                                                   :serde (cheshire/serde {})
                                                   :dispatch dispatch})
                        (swap! assoc ::mcp/initialized? true))
              reply (streams/process session "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"test/async\"}")]
          (is (instance? CompletableFuture reply))
          (is (= {:id 1 :result {}} (select-keys (.get ^CompletableFuture reply 5 TimeUnit/SECONDS) [:id :result])))
          (is (not= caller @handled-on))))
      (finally (.shutdownNow executor)))))

(deftest bounded-async-dispatch-control-plane-test
  (testing "1-thread bounded executor does not deadlock on :client-resp or notifications/cancelled"
    (let [executor (Executors/newSingleThreadExecutor)
          dispatch (server/add-async-to-dispatch (server/make-dispatch) executor)
          sent (promise)
          cancel-started (CountDownLatch. 1)
          cancel-seen (promise)
          progress-thread (promise)
          caller (Thread/currentThread)
          tracker (cancel/make-tracker)
          session (doto (server/create-server
                         {:server-info (server/server-info "Bounded" "1")
                          :serde (cheshire/serde {})
                          :dispatch dispatch})
                    (swap! assoc
                           ::mcp/initialized? true
                           ::mcp/client-capabilities {:roots {}}
                           ::mcp/send-to-client #(deliver sent (json/read-json % :key-fn keyword))))]
      (server/add-tool session
                       (server/tool "needs-roots"
                                    (server/obj-schema nil {} [])
                                    (fn [ex _]
                                      (let [roots (.get ^CompletableFuture (legacy/list-roots ex) 5 TimeUnit/SECONDS)]
                                        (str "roots=" (count roots))))
                                    :description "Blocks waiting for list-roots"))
      (server/add-tool session
                       (server/tool "waits-cancel"
                                    (server/obj-schema nil {} [])
                                    (fn [ex _]
                                      (.countDown cancel-started)
                                      (deliver cancel-seen
                                               (.get ^CompletableFuture (c/cancelled-future ex) 5 TimeUnit/SECONDS))
                                      "should-be-suppressed")
                                    :description "Blocks waiting for cancellation"))
      (try
        ;; 1. Saturate the single worker thread with a handler waiting on :client-resp.
        (let [roots-reply (streams/process session
                                           (json/write-json-str {:jsonrpc "2.0" :id 1 :method "tools/call"
                                                                 :params {:name "needs-roots" :arguments {}}})
                                           tracker)
              client-req (deref sent 5000 nil)
              resp-return (streams/process session
                                           (json/write-json-str {:jsonrpc "2.0" :id (:id client-req)
                                                                 :result {:roots [{:uri "file:///a" :name "a"}]}})
                                           tracker)
              roots-result (.get ^CompletableFuture roots-reply 5 TimeUnit/SECONDS)
              ;; 2. Saturate the single worker thread with a handler waiting on notifications/cancelled.
              cancel-reply (streams/process session
                                            (json/write-json-str {:jsonrpc "2.0" :id 2 :method "tools/call"
                                                                  :params {:name "waits-cancel" :arguments {}}})
                                            tracker)
              _ (.await cancel-started 5 TimeUnit/SECONDS)
              cancel-return (streams/process session
                                             (json/write-json-str {:jsonrpc "2.0" :method "notifications/cancelled"
                                                                   :params {:requestId 2 :reason "stop"}})
                                             tracker)
              cancel-result (.get ^CompletableFuture cancel-reply 5 TimeUnit/SECONDS)
              ;; 3. notifications/progress remains wrapped on executor (runs off caller thread).
              _ (swap! session assoc-in [::mcp/client-progress "tok-1"]
                       (fn [_] (deliver progress-thread (Thread/currentThread))))
              progress-return (streams/process session
                                               (json/write-json-str {:jsonrpc "2.0" :method "notifications/progress"
                                                                     :params {:progressToken "tok-1" :progress 1}})
                                               tracker)]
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

(deftest stream-shutdown-drains-in-flight-response-test
  (doseq [interrupt? [false true]]
    (testing (if interrupt? "Interruption" "EOF")
      (let [read-blocked (CountDownLatch. 1)
            release-read (CountDownLatch. 1)
            stopped (promise)
            draining (promise)
            result (CompletableFuture.)
            msg (ByteArrayInputStream. (.getBytes "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"test/pending\"}\n" "UTF-8"))
            input (proxy [InputStream] []
                    (read
                      ([buf off len]
                       (let [n (.read msg buf off len)]
                         (if (neg? n)
                           (do (.countDown read-blocked) (.await release-read) -1)
                           n)))))
            output (ByteArrayOutputStream.)
            dispatch (server/assoc-method (server/make-dispatch) "test/pending" (fn [_ _ _] result) :legacy)
            session (server/create-server {:server-info (server/server-info "Drain" "1")
                                           :serde (cheshire/serde {})
                                           :dispatch dispatch})
            thread (Thread. (fn []
                              (try (streams/run session input output {})
                                   (deliver stopped (.toString output "UTF-8"))
                                   (catch Throwable e (deliver stopped e)))))]
        (swap! session assoc ::mcp/initialized? true)
        (add-watch session ::draining (fn [_ _ old new]
                                        (when (and (::mcp/send-to-client old) (not (::mcp/send-to-client new)))
                                          (deliver draining true))))
        (.setDaemon thread true)
        (.start thread)
        (try
          (is (.await read-blocked 5 TimeUnit/SECONDS))
          (if interrupt? (.interrupt thread) (.countDown release-read))
          (is (= true (deref draining 5000 ::timeout)))
          (is (not (realized? stopped)) "The server is still draining the pending response")
          (.complete result {})
          (let [written (deref stopped 5000 ::timeout)]
            (is (= {"jsonrpc" "2.0" "id" 1 "result" {}}
                   (if (string? written) (json/read-json written) written))))
          (finally
            (.countDown release-read)
            (.complete result {})
            (.join thread 5000)
            (remove-watch session ::draining)))))))

(deftest stream-shutdown-interrupt-during-drain-cancels-in-flight-test
  (doseq [initial-interrupt? [false true]]
    (testing (if initial-interrupt? "Second interrupt aborts drain" "Interrupt during EOF drain")
      (let [read-blocked (CountDownLatch. 1)
            release-read (CountDownLatch. 1)
            stopped (promise)
            draining (promise)
            cancel-reason (promise)
            result (CompletableFuture.)
            msg (ByteArrayInputStream. (.getBytes "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"test/pending\"}\n" "UTF-8"))
            input (proxy [InputStream] []
                    (read
                      ([buf off len]
                       (let [n (.read msg buf off len)]
                         (if (neg? n)
                           (do (.countDown read-blocked) (.await release-read) -1)
                           n)))))
            output (ByteArrayOutputStream.)
            dispatch (server/assoc-method (server/make-dispatch)
                                          "test/pending"
                                          (fn [_ req-meta _]
                                            (when-let [^CompletableFuture cf (rpc/cancelled-future req-meta)]
                                              (.thenAccept cf #(deliver cancel-reason %)))
                                            result)
                                          :legacy)
            session (server/create-server {:server-info (server/server-info "DrainAbort" "1")
                                           :serde (cheshire/serde {})
                                           :dispatch dispatch})
            thread (Thread. (fn []
                              (try (streams/run session input output {})
                                   (deliver stopped {:interrupted? (.isInterrupted (Thread/currentThread))
                                                     :output (.toString output "UTF-8")})
                                   (catch Throwable e (deliver stopped e)))))]
        (swap! session assoc ::mcp/initialized? true)
        (add-watch session ::draining (fn [_ _ old new]
                                        (when (and (::mcp/send-to-client old) (not (::mcp/send-to-client new)))
                                          (deliver draining true))))
        (.setDaemon thread true)
        (.start thread)
        (try
          (is (.await read-blocked 5 TimeUnit/SECONDS))
          (if initial-interrupt? (.interrupt thread) (.countDown release-read))
          (is (= true (deref draining 5000 ::timeout)))
          ;; Wait briefly so the server thread enters awaitAdvanceInterruptibly, then interrupt the drain.
          (loop [n 0]
            (when (and (< n 50) (not (#{Thread$State/WAITING Thread$State/TIMED_WAITING} (.getState thread))))
              (Thread/sleep 10)
              (recur (inc n))))
          (.interrupt thread)
          (let [outcome (deref stopped 5000 ::timeout)]
            ;; Late completion after drain was aborted must be suppressed and not written to output.
            (.complete result {:late true})
            (is (= {:outcome {:interrupted? true :output ""}
                    :cancel-reason "Stream server stopped"
                    :output-after-late-complete ""}
                   {:outcome outcome
                    :cancel-reason (deref cancel-reason 5000 ::timeout)
                    :output-after-late-complete (.toString output "UTF-8")})))
          (finally
            (.countDown release-read)
            (.complete result {})
            (.join thread 5000)
            (remove-watch session ::draining)))))))

;; Test notification handling
(deftest notification-handling-test
  (testing "Server processes notifications without responding"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      ;; Send notification (no id field)
      (doto stdin
        (.write (json/write-json-str {:jsonrpc "2.0"
                                      :method "notifications/initialized"
                                      :params {}}))
        (.write "\n")
        (.flush))

      ;; Send a request to verify server is still working
      (test-in/print-req stdin "ping" {})
      (.close stdin)

      ;; Should only get ping response, not notification response
      (let [responses (read-responses stdout)]
        (is (= 1 (count responses)))
        (is (match? {"jsonrpc" "2.0" "result" {} "id" int?}
                    (first responses)))))))

;; =============================================================================
;; MCP 2025-11-25 Protocol Tests
;; =============================================================================

(deftest protocol-version-2025-06-18-still-accepted-test
  (testing "Server still accepts 2025-06-18 for backwards compatibility"
    (let [{:keys [stdin stdout]} (test-in/create-server)]
      (test-in/print-req stdin "initialize"
                         {:protocolVersion "2025-06-18"
                          :capabilities {}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})
      (.close stdin)
      (let [response (json/read-json (first (line-seq stdout)))]
        (is (= "2025-06-18" (get-in response ["result" "protocolVersion"])))))))

(deftest server-info-ext-test
  (testing "Extended server-info metadata appears in initialize response"
    (let [pipe-in (PipedInputStream.)
          os (PipedOutputStream. pipe-in)
          os2 (PipedOutputStream.)
          out (PipedInputStream. os2)
          session (server/create-server
                   {:server-info (server/server-info "MyServer" "2.0.0"
                                                     :instructions "Help text"
                                                     :logging :debug
                                                     :title "My Cool Server"
                                                     :description "A server for testing"
                                                     :icons [(server/icon "https://example.com/icon.png"
                                                                          :mime-type "image/png"
                                                                          :sizes ["48x48"])]
                                                     :website-url "https://example.com")
                    :serde (cheshire/serde {})})
          stdin (clojure.java.io/writer os)
          ^java.io.BufferedReader stdout (clojure.java.io/reader out)]
      (future (try (streams/run session pipe-in os2 {})
                   (catch Exception _)
                   (finally (.close os2))))
      (test-in/print-req stdin "initialize"
                         {:protocolVersion init/server-protocol-version
                          :capabilities {}
                          :clientInfo {:name "Test Client" :version "1.0.0"}})
      (.close stdin)
      (let [response (json/read-json (.readLine stdout))]
        (is (= "2025-11-25" (get-in response ["result" "protocolVersion"])))
        (is (= "MyServer" (get-in response ["result" "serverInfo" "name"])))
        (is (= "2.0.0" (get-in response ["result" "serverInfo" "version"])))
        (is (= "My Cool Server" (get-in response ["result" "serverInfo" "title"])))
        (is (= "A server for testing" (get-in response ["result" "serverInfo" "description"])))
        (is (= [{"src" "https://example.com/icon.png"
                 "mimeType" "image/png"
                 "sizes" ["48x48"]}]
               (get-in response ["result" "serverInfo" "icons"])))
        (is (= "https://example.com" (get-in response ["result" "serverInfo" "websiteUrl"])))))))

(deftest list-omits-nil-optional-fields-test
  (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
        schema (server/obj-schema nil {:enabled (server/bool-schema nil)} [])
        handler (constantly nil)]
    (with-open [out stdout
                in stdin]
      (server/add-tool server (server/tool "tool" schema handler))
      (server/add-prompt server (server/prompt "prompt" handler))
      (server/add-resource-template server (server/resource-template "file:///{path}" "files"))
      (test-in/initialize s)
      (are [method expected] (= expected (do (test-in/print-req in method {})
                                             (get (first (read-responses out 1)) "result")))
        "tools/list" {"tools" [{"name" "tool"
                                "inputSchema" {"type" "object"
                                               "properties" {"enabled" {"type" "boolean"}}
                                               "required" []}}]}
        "prompts/list" {"prompts" [{"name" "prompt"}]}
        "resources/templates/list" {"resourceTemplates" [{"uriTemplate" "file:///{path}" "name" "files"}]}))))

(deftest icons-on-tools-test
  (testing "Icons appear in tools/list response"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          tool (server/tool "my-tool"
                            (server/obj-schema "params" {} [])
                            (fn [_ _] "ok")
                            :description "A tool"
                            :icons [(server/icon "https://example.com/tool.png"
                                                 :mime-type "image/png"
                                                 :sizes ["32x32"])])]
      (server/add-tool server tool)
      (test-in/initialize s)
      (test-in/print-req stdin "tools/list" {})
      (.close stdin)
      (is (match? {"result" {"tools" [{"name" "my-tool"
                                       "icons" [{"src" "https://example.com/tool.png"
                                                 "mimeType" "image/png"
                                                 "sizes" ["32x32"]}]}]}}
                  (json/read-json (first (line-seq stdout))))))))

(deftest icons-on-prompts-test
  (testing "Icons appear in prompts/list response"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          p (server/prompt "my-prompt"
                           (fn [_ _] (c/prompt-result [(c/text-content "hello")] :description "desc"))
                           :description "A prompt"
                           :icons [(server/icon "https://example.com/prompt.svg"
                                                :mime-type "image/svg+xml"
                                                :sizes ["any"])])]
      (server/add-prompt server p)
      (test-in/initialize s)
      (test-in/print-req stdin "prompts/list" {})
      (.close stdin)
      (is (match? {"result" {"prompts" [{"name" "my-prompt"
                                         "icons" [{"src" "https://example.com/prompt.svg"
                                                   "mimeType" "image/svg+xml"
                                                   "sizes" ["any"]}]}]}}
                  (json/read-json (first (line-seq stdout))))))))

(deftest icons-on-resource-templates-test
  (testing "Icons appear in resources/templates/list response"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)]
      (server/add-resource-template server
                                    (server/resource-template "file:///{path}" "Files"
                                                              :description "Project files"
                                                              :mime-type "application/octet-stream"
                                                              :icons [(server/icon "https://example.com/folder.png"
                                                                                   :mime-type "image/png"
                                                                                   :sizes ["48x48"])]))
      (test-in/initialize s)
      (test-in/print-req stdin "resources/templates/list" {})
      (.close stdin)
      (is (match? {"result" {"resourceTemplates"
                             [{"name" "Files"
                               "icons" [{"src" "https://example.com/folder.png"
                                         "mimeType" "image/png"
                                         "sizes" ["48x48"]}]}]}}
                  (json/read-json (first (line-seq stdout))))))))

(deftest elicitation-url-mode-test
  (testing "URL-mode elicitation sends correct params and returns client response"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          tool (server/tool "ConnectAPI"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (-> (legacy/elicitation-url exchange
                                                          "Please authorize access"
                                                          "https://auth.example.com/connect"
                                                          "elicit-123")
                                  (.thenApply (fn [resp]
                                                (str "Got " (:action resp))))))
                            :description "Connect to external API")]
      (server/add-tool server tool)
       ;; Initialize with URL-mode elicitation support
      (test-in/initialize s {:roots {} :sampling {} :elicitation {:form {} :url {}}})

      (test-in/print-req stdin "tools/call" {:name "ConnectAPI" :arguments {}})
      ;; Server should send elicitation/create with URL mode params
      (is (match? {"id" int?
                   "jsonrpc" "2.0"
                   "method" "elicitation/create"
                   "params" {"mode" "url"
                             "message" "Please authorize access"
                             "url" "https://auth.example.com/connect"
                             "elicitationId" "elicit-123"}}
                  (test-in/get-req-and-resp s {:action "accept"})))
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"content" [{"text" "Got accept" "type" "text"}]
                             "isError" false}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))))

  (testing "URL-mode elicitation returns nil when client doesn't support URL mode"
    (let [{:keys [stdin stdout server] :as s} (test-in/create-server)
          tool-result (atom ::unset)
          tool (server/tool "ConnectAPI"
                            (server/obj-schema "D" {} [])
                            (fn [exchange _]
                              (reset! tool-result
                                      (legacy/elicitation-url exchange "msg" "https://example.com" "id-1"))
                              "done")
                            :description "Connect to external API")]
      (server/add-tool server tool)
       ;; Initialize with only form-mode elicitation (no :url sub-key)
      (test-in/initialize s {:roots {} :sampling {} :elicitation {:form {}}})
      (test-in/print-req stdin "tools/call" {:name "ConnectAPI" :arguments {}})
      (.close stdin)
      (is (match? {"jsonrpc" "2.0"
                   "result" {"content" [{"text" "done" "type" "text"}]
                             "isError" false}
                   "id" int?}
                  (json/read-json (first (line-seq stdout)))))
      (is (nil? @tool-result)))))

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
        (assoc base :state "not-map-or-atom")))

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
                  mcp/state {:db :conn}})]
        (is (= {:page-size 25
                :state {:db :conn}
                :tools #{"t1"}
                :prompts #{"p1"}
                :resources #{"file:///a"}
                :templates #{"tpl"}
                :completions #{["ref/prompt" "p1"]}
                :has-def-comp? true}
               {:page-size (:page-size @srv)
                :state @(server/state srv)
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

(deftest state-separation-and-legacy-cloning-test
  (let [info (server/server-info "State" "1.0")
        serde (cheshire/serde {})]
    (testing "map :state is pure user data, safe to reset!, and cloned per legacy HTTP session"
      (let [srv (server/create-server {:server-info info :serde serde :state {:count 0}})
            ss1 (l.http/create-session @srv)
            ss2 (l.http/create-session @srv)
            st1 (c/state (legacy/exchange (:session ss1)))
            st2 (c/state (legacy/exchange (:session ss2)))]
        (swap! st1 update :count inc)
        (reset! st2 {:replaced true})
        (is (= {:template {:count 0}
                :s1 {:count 1}
                :s2 {:replaced true}
                :distinct? true
                :internals-intact? true}
               {:template @(server/state srv)
                :s1 @st1
                :s2 @st2
                :distinct? (and (not (identical? (server/state srv) st1))
                                (not (identical? st1 st2)))
                :internals-intact? (= info (:server-info @(:session ss2)))}))))

    (testing "user-supplied atom :state is shared across legacy HTTP sessions"
      (let [shared (atom {:count 10})
            srv (server/create-server {:server-info info :serde serde :state shared})
            ss1 (l.http/create-session @srv)
            ss2 (l.http/create-session @srv)
            st1 (c/state (legacy/exchange (:session ss1)))
            st2 (c/state (legacy/exchange (:session ss2)))]
        (swap! st1 update :count inc)
        (is (= {:same? true :value {:count 11}}
               {:same? (and (identical? shared st1) (identical? shared st2))
                :value @shared}))))))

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
            :logging-level :warning
            :watch-present? false}
           {:page-size (:page-size @srv)
            :expose-error-messages? (:expose-error-messages? @srv)
            :subscriptions? (:subscriptions? @srv)
            :auto-notify-list-changes? (:auto-notify-list-changes? @srv)
            :version (get-in @srv [:server-info :version])
            :logging-level (::mcp/logging-level @srv)
            :watch-present? (contains? (.getWatches srv) ::server/subscriptions)}))
    (server/configure! srv {:auto-notify-list-changes? true :page-size nil})
    (is (= {:page-size nil :watch-present? true}
           {:page-size (:page-size @srv)
            :watch-present? (contains? (.getWatches srv) ::server/subscriptions)}))
    (are [bad-opts] (thrown? clojure.lang.ExceptionInfo (server/configure! srv bad-opts))
      {:state {}}
      {:tools []}
      {:unknown true}
      {:page-size 0}
      {:subscriptions? "no"})))

(deftest dispatch-middleware-retention-test
  (let [tag (fn [label]
              (fn [handler]
                (fn [ctx req-meta params]
                  (update (handler ctx req-meta params) :trace (fnil conj []) label))))
        base-handler (fn [_ _ _] {:trace [:handler]})
        meta* {"io.modelcontextprotocol/protocolVersion" "2026-07-28"
               "io.modelcontextprotocol/clientCapabilities" {}}
        call-era (fn [dispatch era]
                   (let [srv (doto (server/create-server {:server-info (server/server-info "MW" "1.0")
                                                          :serde (cheshire/serde {})
                                                          :dispatch dispatch})
                               (swap! assoc ::mcp/initialized? true))
                         table (rpc/dispatch-for (:dispatch @srv) (= era :modern))
                         params (if (= era :modern) {:_meta meta*} {})]
                     (:trace (get-in (rpc/handle-parsed {:item-type :request :id 1 :method "x/op" :params params}
                                                        table srv {})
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
