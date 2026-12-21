(ns org.clojars.roklenarcic.mcp-apps-test
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            ["@modelcontextprotocol/ext-apps/app-bridge" :refer [AppBridge]]
            [cljs.test :refer [are async deftest is]]
            [org.clojars.roklenarcic.mcp-apps :as apps]
            [org.clojars.roklenarcic.mcp-apps.promise :as promise]
            [org.clojars.roklenarcic.mcp-content :as content]
            [org.clojars.roklenarcic.mcp-schema :as schema]
            [org.clojars.roklenarcic.mcp-tools :as tools]))

(defn- timeout [promise]
  (let [timer (volatile! nil)
        deadline (js/Promise. (fn [_ reject]
                                (vreset! timer (js/setTimeout #(reject (js/Error. "Test promise timed out")) 2000))))]
    (.finally (js/Promise.race #js [promise deadline]) #(js/clearTimeout @timer))))

(defn- finish-test! [^js promise done]
  (-> promise
      (.catch #(is false (str %)))
      (.finally done)))

(defn- transport-pair []
  (let [view #js {}
        host #js {}]
    (run! (fn [[sender receiver]]
            (aset sender "start" #(js/Promise.resolve nil))
            (aset sender "send" (fn [message]
                                  (when-let [receive (aget receiver "onmessage")]
                                    (receive message))
                                  (js/Promise.resolve nil)))
            (aset sender "close" (fn []
                                   (when-let [close (aget sender "onclose")] (close))
                                   (js/Promise.resolve nil))))
          [[view host] [host view]])
    [view host]))

(defn- with-connected-app [opts f]
  ((^:async fn []
     (let [[view-transport host-transport] (transport-pair)
           ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})]
       (await (.connect host host-transport))
       (try
         (let [app (apps/connect! {:name "Score Player" :version "1"} (assoc opts :transport view-transport))]
           (try
             (await (timeout (:connection-promise app)))
             (await (f host))
             (finally (await (apps/disconnect! app)))))
         (finally (await (.close host))))))))

(defn- rpc-error [result]
  (.then (timeout result) (constantly nil) #(vector (aget % "code") (ex-message %))))

(defn- promise-outcome [^js promise]
  (.then promise (fn [value] [value nil]) (fn [error] [nil (some-> error .-name)])))

(defn- restore-global! [property previous]
  (if (undefined? previous)
    (js-delete js/globalThis property)
    (aset js/globalThis property previous)))

(defn- in-page [f]
  (let [^js page (js/EventTarget.)
        previous-window (aget js/globalThis "window")]
    (aset page "parent" page)
    (aset js/globalThis "window" page)
    (-> (js/Promise.resolve)
        (.then #(f page))
        (.finally #(restore-global! "window" previous-window)))))

(defn- post-host-message! [^js page source message]
  (.dispatchEvent page (js/Object.assign (js/Event. "message") #js {:source source :data message})))

(defn- with-silenced-console-error [f]
  (let [original js/console.error
        errors (atom [])]
    (set! js/console.error (fn [& args] (swap! errors conj (vec args))))
    (-> (js/Promise.resolve)
        (.then #(f errors))
        (.finally #(set! js/console.error original)))))

(defn- with-resize-page
  ([f] (with-resize-page {} f))
  ([{:keys [document observe]} f]
   (in-page
    (fn [page]
      (let [globals ["ResizeObserver" "requestAnimationFrame" "cancelAnimationFrame" "document"]
            previous (mapv #(aget js/globalThis %) globals)
            observed (atom [])
            disconnected (atom 0)
            frames (atom {})
            next-id (atom 0)
            element #js {:style #js {:height ""} :getBoundingClientRect (fn [] #js {:height 240})}
            body #js {}
            doc (or document #js {:documentElement element :body body})]
        (aset page "innerWidth" 320)
        (when (undefined? (aget doc "documentElement"))
          (aset doc "documentElement" element))
        (aset js/globalThis "document" doc)
        (aset js/globalThis "requestAnimationFrame"
              (fn [callback]
                (let [id (swap! next-id inc)]
                  (swap! frames assoc id callback)
                  id)))
        (aset js/globalThis "cancelAnimationFrame" #(swap! frames dissoc %))
        (aset js/globalThis "ResizeObserver"
              (fn [_]
                #js {:observe (fn [target]
                                (swap! observed conj target)
                                (when observe (observe target)))
                     :disconnect #(swap! disconnected inc)}))
        (-> (js/Promise.resolve)
            (.then #(f page {:observed observed :disconnected disconnected
                             :frames frames :element element :body body :document doc}))
            (.finally #(run! (fn [[property value]] (restore-global! property value))
                             (map vector globals previous)))))))))

(defn- opening-tool-flow [notifications f]
  ((^:async fn []
     (let [[view-transport host-transport] (transport-pair)
           initialize (promise/deferred)
           raw-events (atom [])
           changes (atom [])
           context-update (promise/deferred)
           raw-ready (promise/deferred)
           handlers (into {} (for [[event] notifications]
                               [event (fn [params]
                                        (when (= (count notifications)
                                                 (count (swap! raw-events conj [event params])))
                                          ((:resolve raw-ready))))]))
           send (fn [message] ((aget host-transport "send") message))
           notify (fn [method params]
                    (send #js {:jsonrpc "2.0" :method (str "ui/notifications/" method) :params (clj->js params)}))]
       (aset host-transport "onmessage"
             (fn [message]
               (when (= "ui/initialize" (aget message "method"))
                 ((:resolve initialize) (aget message "id")))))
       (let [app (apps/connect! {:name "Score Player" :version "1"}
                                {:transport view-transport
                                 :sdk-options {:autoResize false}
                                 :handlers handlers
                                 :on-state-change (fn [before after]
                                                    (swap! changes conj [before after])
                                                    (when (= "dark" (get-in after [:context :theme]))
                                                      ((:resolve context-update))))})]
         (try
           (let [id (await (timeout (:promise initialize)))]
             (run! (fn [[_ method payload]] (notify method payload)) notifications)
             (await (timeout (:promise raw-ready)))
             (is (= {:stage :connecting :connected? false :error nil
                     :context nil :host-capabilities nil
                     :input nil :input-final? false :output nil}
                    @app))
             (is (empty? @changes) "Only raw handlers see events before initialization")
             (is (= (mapv (fn [[event _ params]] [event params]) notifications) @raw-events))
             (send #js {:jsonrpc "2.0" :id id :result #js {:protocolVersion "2026-01-26"
                                                           :hostCapabilities #js {}
                                                           :hostInfo #js {:name "Test Host" :version "1"}
                                                           :hostContext #js {:theme "light" :locale "en"}}})
             (await (f app changes notify (:promise context-update))))
           (finally (await (apps/disconnect! app)))))))))

(deftest app-round-trip-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [[view-transport host-transport] (transport-pair)
                   ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {:serverTools #js {}})
                   sent (volatile! nil)
                   events (atom [])
                   teardown-called (atom [])]
               (.addEventListener host "initialized"
                                  (fn [_]
                                    (vreset! sent (.then (.sendToolInput host #js {:arguments #js {:id 1}})
                                                         #(.sendToolResult host #js {:content #js []
                                                                                     :structuredContent #js {:id 1}})))))
               (set! (.-oncalltool host)
                     (fn [params]
                       (case (aget params "name")
                         "refresh" #js {:content #js [] :structuredContent (aget params "arguments")}
                         "not-found" #js {:content #js [] :isError true}
                         (throw (js/Error. "Unknown tool")))))
               (await (.connect host host-transport))
               (try
                 (let [handle (apps/connect! {:name "Score Player" :version "1"}
                                             {:transport view-transport
                                              :on-teardown (fn [params]
                                                             (swap! teardown-called conj params)
                                                             nil)
                                              :handlers {:tool-input #(swap! events conj %)
                                                         :tool-result #(swap! events conj %)}})
                       connection-promise (:connection-promise handle)]
                   (is (instance? App (:app handle)) "SDK App is available before handshake")
                   (is (instance? js/Promise connection-promise))
                   (is (= ::missing (get handle :unknown ::missing)))
                   (try
                     ;; Tool calls made before handshake finishes wait for connection-promise
                     (let [queued-call (apps/call-server-tool! handle "refresh" {:example.org/id 2})
                           resolved (await connection-promise)]
                       (is (identical? handle resolved))
                       (await @sent)
                       (let [refreshed (await queued-call)
                             missing (await (apps/call-server-tool! handle "not-found"))
                             error-message (await (.catch (apps/call-server-tool! handle "bad-request") ex-message))
                             teardown-res (await (timeout (.teardownResource host #js {})))]
                         (is (= {:events [{:arguments {:id 1}} {:content [] :structuredContent {:id 1}}]
                                 :refreshed {:content [] :structuredContent {:example.org/id 2}}
                                 :missing {:content [] :isError true}
                                 :teardown-called [{}]
                                 :teardown-res {}
                                 :connected? true
                                 :stage :completed}
                                {:events @events
                                 :refreshed refreshed
                                 :missing missing
                                 :teardown-called @teardown-called
                                 :teardown-res (js->clj teardown-res :keywordize-keys true)
                                 :connected? (:connected? @handle)
                                 :stage (:stage @handle)}))
                         (is (re-find #"Unknown tool" (or error-message "")))))
                     (finally
                       (let [closed (apps/disconnect! handle)]
                         (is (identical? closed (apps/disconnect! handle)))
                         (await closed)
                         (is (false? (:connected? @handle)))
                         (is (= [nil "AbortError"]
                                (await (promise-outcome (apps/call-server-tool! handle "after-close")))))))))
                 (finally (await (.close host)))))))
          done)))

(deftest app-provided-tools-test
  (async done
         (finish-test!
          ((^:async fn []
             (doseq [validate? [false true]]
               (let [called (atom [])
                     checked (atom [])
                     prepared (atom [])
                     descriptor {:name "greet" :title "Greeting" :description "Greet by name"
                                 :inputSchema {:type "object" :properties {:name {:type "string"}} :required ["name"]
                                               :additionalProperties false}
                                 :outputSchema {:type "object" :properties {:greeting {:type "string"}}}
                                 :annotations {:readOnlyHint true :openWorldHint false}
                                 :_meta {:example.org/source "iframe"}}
                     tool (tools/tool "greet"
                                      (tools/obj-schema nil {:name (tools/str-schema nil nil)} ["name"] false nil)
                                      (fn [{:keys [signal]} {:keys [name] :as arguments}]
                                        (swap! called conj [(instance? js/AbortSignal signal) arguments])
                                        (js/Promise.resolve (content/tool-result "Hello" :structured {:greeting (str name)})))
                                      :description "Greet by name"
                                      :title "Greeting"
                                      :output-schema (tools/obj-schema nil {:greeting (tools/str-schema nil nil)} nil)
                                      :annotations (tools/tool-annotations :read-only-hint true :open-world-hint false)
                                      :_meta {:example.org/source "iframe"})
                     validator (reify schema/SchemaValidator
                                 (-prepare [_ input-schema]
                                   (swap! prepared conj input-schema)
                                   (:required input-schema))
                                 (-validate [_ required {:keys [name] :as arguments}]
                                   (swap! checked conj [required arguments])
                                   (when-not (string? name) ["Expected name to be a string"])))]
                 (await
                  (with-connected-app
                    (cond-> {:tools [tool]} validate? (assoc :params-validator validator))
                    (^:async fn [^js host]
                      (let [list-result (await (timeout (.listTools host #js {})))
                            valid (await (timeout (.callTool host #js {:name "greet" :arguments #js {:name "Ada"}})))
                            invalid (await (timeout (.then (.callTool host #js {:name "greet" :arguments #js {:name 42}})
                                                           #(aget % "structuredContent" "greeting")
                                                           #(re-find #"Expected name to be a string" (ex-message %)))))]
                        (is (= {:capabilities {:tools {:listChanged true}}
                                :tools [descriptor]
                                :valid {:content [{:type "text" :text "Hello"}] :isError false :structuredContent {:greeting "Ada"}}
                                :invalid (if validate? "Expected name to be a string" "42")
                                :called (cond-> [[true {:name "Ada"}]] (not validate?) (conj [true {:name 42}]))
                                :prepared (if validate? [(:inputSchema descriptor)] [])
                                :checked (when validate? [[["name"] {:name "Ada"}]
                                                          [["name"] {:name 42}]])}
                               {:capabilities (js->clj (.getAppCapabilities host) :keywordize-keys true)
                                :tools (js->clj (aget list-result "tools") :keywordize-keys true)
                                :valid (js->clj valid :keywordize-keys true)
                                :invalid invalid
                                :called @called
                                :prepared @prepared
                                :checked (seq @checked)}))))))))))
          done)))

(deftest app-binary-tool-result-test
  (let [bytes (.subarray (js/Uint8Array. #js [0 251 255 0]) 1 3)
        image (content/image-content bytes "image/png")
        audio (content/audio-content bytes "audio/wav")
        resource (content/resource bytes nil "file:///test.bin")
        expected {:content [{:type "image" :data "+/8=" :mimeType "image/png"}
                            {:type "audio" :data "+/8=" :mimeType "audio/wav"}
                            {:type "resource" :resource {:blob "+/8=" :uri "file:///test.bin"
                                                         :mimeType "application/octet-stream"}}]
                  :isError false}
        tool (tools/tool "binary" {:type "object"} (fn [_ _] (content/tool-result [image audio resource])))]
    (is (= (:content expected) [image audio {:type "resource" :resource resource}]))
    (is (= expected (content/tool-result [(assoc image :data bytes) audio
                                          {:type "resource" :resource (assoc resource :blob bytes)}])))
    (async done
           (finish-test!
            (with-connected-app {:tools [tool]}
              (^:async fn [^js host]
                (let [result (await (timeout (.callTool host #js {:name "binary" :arguments #js {}})))]
                  (is (= expected (js->clj result :keywordize-keys true))))))
            done))))

(deftest app-provided-tool-handler-errors-test
  (let [schema {:type "object"}
        tools [(tools/tool "throws" schema (fn [_ _] (throw (js/Error. "Handler threw"))))
               (tools/tool "rejects" schema (fn [_ _] (js/Promise.reject (js/Error. "Handler rejected"))))
               (tools/tool "fails" schema (fn [_ _] (content/tool-error "Tool failed")))]]
    (async done
           (finish-test!
            (with-connected-app {:tools tools}
              (^:async fn [^js host]
                (let [call #(.callTool host #js {:name % :arguments #js {}})
                      [throw-code throw-message] (await (rpc-error (call "throws")))
                      [reject-code reject-message] (await (rpc-error (call "rejects")))
                      failure (await (timeout (call "fails")))]
                  (is (= [-32603 -32603 {:content [{:type "text" :text "Tool failed"}] :isError true}]
                         [throw-code reject-code (js->clj failure :keywordize-keys true)]))
                  (is (re-find #"Handler threw" (or throw-message "")))
                  (is (re-find #"Handler rejected" (or reject-message ""))))))
            done))))

(deftest teardown-map-and-promise-test
  (let [seen (atom [])
        started (promise/deferred)
        deferred (promise/deferred)
        teardown (fn [params]
                   (if (= 1 (count (swap! seen conj params)))
                     {:closed true}
                     (do ((:resolve started)) (:promise deferred))))]
    (async done
           (finish-test!
            (with-connected-app {:on-teardown teardown}
              (^:async fn [^js host]
                (let [immediate (await (timeout (.teardownResource host #js {})))
                      pending (.teardownResource host #js {})]
                  (await (timeout (:promise started)))
                  ((:resolve deferred) {:closed true :released ["audio"]})
                  (is (= [[{} {}] {:closed true} {:closed true :released ["audio"]}]
                         [@seen (js->clj immediate :keywordize-keys true)
                          (js->clj (await (timeout pending)) :keywordize-keys true)])))))
            done))))

(deftest app-tool-validation-test
  (let [register-tool! #'apps/register-app-tool!
        spec {:name "greet" :handler identity}
        app #js {:registerTool (fn [_ config _]
                                 (js->clj ((aget config "inputSchema" "~standard" "jsonSchema" "input"))
                                          :keywordize-keys true))}]
    (is (= {:type "object" :properties {}} (register-tool! app nil spec)))
    (is (thrown-with-msg? js/Error #":name" (tools/tool " \t" {} identity)))
    (is (thrown-with-msg? js/Error #":inputSchema" (register-tool! app nil (assoc spec :inputSchema nil))))
    (is (thrown-with-msg? js/Error #":inputSchema" (tools/tool "greet" nil identity)))))

(deftest app-tool-without-request-signal-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [callback (atom nil)
                   seen (atom nil)
                   request #js {}
                   app #js {:registerTool (fn [_ _ handler] (reset! callback handler))}
                   result (content/tool-result "ok")
                   tool (tools/tool "greet" {:type "object"} (fn [context _] (reset! seen context) result))
                   register-tool! #'apps/register-app-tool!]
               (register-tool! app nil tool)
               (let [response (await (@callback {} request))]
                 (is (= [{:app app :signal nil :sdk-context request} result]
                        [@seen (js->clj response :keywordize-keys true)]))))))
          done)))

(deftest shared-content-constructors-test
  (is (= {:text {:type "text" :text "hi" :annotations {:audience ["user"] :priority 0.5}}
          :image {:type "image" :data "AQ==" :mimeType "image/png"}
          :resource {:uri "ui://demo/a.html" :mimeType "text/html" :text "<p>hi</p>"}
          :embedded {:type "resource" :resource {:uri "ui://demo/a.html" :mimeType "text/html" :text "<p>hi</p>"}}
          :link {:type "resource_link" :uri "file:///a" :name "a"}
          :message {:role "assistant" :content {:type "text" :text "hi"}}
          :tool-error {:content [{:type "text" :text "boom"}] :isError true :_meta {:code "E1"}}
          :tool-error-map {:content [{:type "text" :text "x"}] :isError true :structuredContent {:foo 1}}
          :prompt {:messages [{:role "user" :content {:type "text" :text "hi"}}] :description "d"}
          :res-result {:contents [{:text "hi" :mimeType "text/plain"}] :_meta {:k 1}}
          :completion {:completion {:values ["a" "b"] :total 2 :hasMore false} :_meta {:k 2}}}
         {:text (content/text-content "hi" {:annotations {:audience :user :priority 0.5}})
          :image (content/image-content "AQ==" "image/png")
          :resource (content/resource "<p>hi</p>" "text/html" "ui://demo/a.html")
          :embedded (content/embedded-content (content/resource "<p>hi</p>" "text/html" "ui://demo/a.html"))
          :link (content/resource-link "file:///a" "a")
          :message (content/message :assistant "hi")
          :tool-error (content/tool-error "boom" :_meta {:code "E1"})
          :tool-error-map (content/tool-error "x" {:structured {:foo 1} :error? false})
          :prompt (content/prompt-result "hi" :description "d")
          :res-result (content/resource-result "hi" :_meta {:k 1})
          :completion (content/completion-result ["a" "b"] :_meta {:k 2})})))

(deftest shared-builders-validate-options-test
  (are [option form] (= {:unknown [option]}
                        (try form (catch cljs.core/ExceptionInfo e (ex-data e))))
    :outputSchema (tools/tool "greet" {:type "object"} identity :outputSchema {:type "object"})
    :lastModified (content/content-annotations {:lastModified "2026-08-01T00:00:00Z"})
    :metadata (content/text-content "hi" {:metadata {}})
    :isError (content/tool-error "oops" {:isError true})
    :sdkOptions (apps/connect! {:name "Test App" :version "1"} {:sdkOptions {:autoResize false}}))
  (is (= {:completion {:values ["a"] :hasMore false}}
         (content/completion-result ["a"] {:total nil :has-more? false}))))

(deftest shared-content-coercion-test
  (is (= {:content [] :isError false} (content/tool-result nil)))
  (is (= #{{:type "text" :text "a"} {:type "text" :text "b"}}
         (set (:content (content/tool-result #{"a" "b"})))))
  (are [form] (thrown? cljs.core/ExceptionInfo form)
    (content/text-content "hi" false)
    (content/text-content "hi" {:annotations []})
    (content/image-content [1 2] "image/png")
    (content/audio-content (js/Uint8Array. 1) nil)
    (content/resource-link {:uri "file:///a"})
    (content/embedded-content {:text "hi"})
    (content/tool-result {:blob "AQ=="})
    (content/tool-result {:type "image" :data "AQ=="})
    (content/tool-result [nil])
    (content/tool-result {:type "resource" :resource {:uri "file:///a" :text nil}})
    (content/resource-result [{:blob nil}])
    (content/embedded-content {:blob nil}))
  (is (= {:type "text" :text "hi" :annotations {:priority 0.5}}
         (content/text-content "hi" {:annotations {:audience nil :priority 0.5}}))))

(deftest disconnect-without-connection-test
  (async done
         (finish-test!
          (.then (js/Promise.all #js [(apps/disconnect! nil) (apps/disconnect! {})])
                 #(is (= [nil nil] (vec %))))
          done)))

(deftest remote-close-cleans-up-test
  (async done
         (finish-test!
          (with-resize-page
            (^:async fn [_ {:keys [disconnected frames]}]
              (let [[view-transport host-transport] (transport-pair)
                    ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})]
                (await (.connect host host-transport))
                (try
                  (let [app (apps/connect! {:name "Score Player" :version "1"} {:transport view-transport})]
                    (await (timeout (:connection-promise app)))
                    ((aget view-transport "onclose"))
                    (let [outcome (await (timeout (promise-outcome (apps/initial-tool-result app))))
                          call (await (timeout (promise-outcome (apps/call-server-tool! app "refresh"))))
                          remote-stops @disconnected]
                      (await (apps/disconnect! app))
                      (is (= [false [nil "AbortError"] [nil "AbortError"] 1 1 {}]
                             [(:connected? @app) outcome call remote-stops @disconnected @frames]))))
                  (finally (await (.close host)))))))
          done)))

(deftest remote-close-failure-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [[view-transport host-transport] (transport-pair)
                   ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})
                   failure (js/Error. "Close failed")]
               (await (.connect host host-transport))
               (try
                 (let [app (apps/connect! {:name "Test App" :version "1"} {:transport view-transport})
                       ^js sdk-app (:app app)]
                   (await (timeout (:connection-promise app)))
                   (set! (.-close sdk-app) #(js/Promise.reject failure))
                   ;; The remote callback handles cleanup failures; explicit callers still see them.
                   (await (.onclose sdk-app))
                   (let [closed (apps/disconnect! app)]
                     (is (= [false true failure]
                            [(:connected? @app) (identical? closed (apps/disconnect! app))
                             (await (.catch closed identity))]))))
                 (finally (await (.close host)))))))
          done)))

(deftest disconnect-with-in-flight-server-tool-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [[view-transport host-transport] (transport-pair)
                   ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {:serverTools #js {}})
                   started (promise/deferred)
                   reply (promise/deferred)
                   messages (atom {})
                   send (aget view-transport "send")]
               (aset view-transport "send"
                     (fn [message]
                       (swap! messages assoc (aget message "method") (js->clj message :keywordize-keys true))
                       (send message)))
               (set! (.-oncalltool host) (fn [params]
                                           ((:resolve started) (aget params "name"))
                                           (:promise reply)))
               (await (.connect host host-transport))
               (let [app (apps/connect! {:name "Score Player" :version "1"} {:transport view-transport})]
                 (try
                   (await (timeout (:connection-promise app)))
                   (let [outcome (promise-outcome (apps/call-server-tool! app "slow"))
                         name (await (timeout (:promise started)))]
                     (await (timeout (apps/disconnect! app)))
                     (let [request-id (get-in @messages ["tools/call" :id])
                           cancelled-id (get-in @messages ["notifications/cancelled" :params :requestId])]
                       (is (= ["slow" [nil "AbortError"] true]
                              [name (await (timeout outcome)) (and (some? request-id) (= request-id cancelled-id))]))))
                   (finally
                     ((:resolve reply) #js {:content #js []})
                     (await (apps/disconnect! app))
                     (await (.close host))))))))
          done)))

(deftest disconnect-during-handshake-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [[view-transport host-transport] (transport-pair)
                   ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})
                   send (aget host-transport "send")
                   close (aget view-transport "close")
                   initialize-reply (promise/deferred)
                   first-result (promise/deferred)
                   events (atom [])
                   closed (atom 0)]
               (aset host-transport "send"
                     (fn [message]
                       (if (aget message "result")
                         (do ((:resolve initialize-reply) message) (js/Promise.resolve nil))
                         (send message))))
               (aset view-transport "close" (fn [] (swap! closed inc) (close)))
               (await (.connect host host-transport))
               (try
                 (let [handle (apps/connect! {:name "Score Player" :version "1"}
                                             {:transport view-transport
                                              :handlers {:tool-result (fn [result]
                                                                        (swap! events conj result)
                                                                        ((:resolve first-result)))}})
                       outcome (promise-outcome (:connection-promise handle))
                       opening (promise-outcome (apps/initial-tool-result handle))
                       settled? (volatile! false)]
                   (.then outcome #(vreset! settled? true))
                   (try
                     (let [reply (await (timeout (:promise initialize-reply)))]
                       (await (.sendToolResult host #js {:content #js [] :structuredContent #js {:id 1}}))
                       (await (timeout (:promise first-result)))
                       (is (not @settled?) "Events are delivered without waiting for the handshake")
                       (let [stopped (apps/disconnect! handle)]
                         (is (identical? stopped (apps/disconnect! handle)))
                         (await (timeout stopped))
                         (await (send reply))
                         (await (.sendToolResult host #js {:content #js [] :structuredContent #js {:id 2}}))
                         (is (= {:outcome [nil "AbortError"]
                                 :opening [nil "AbortError"]
                                 :events [{:content [] :structuredContent {:id 1}}]
                                 :closes 1}
                                {:outcome (await outcome)
                                 :opening (await opening)
                                 :events @events
                                 :closes @closed}))))
                     (finally (await (apps/disconnect! handle)))))
                 (finally (await (.close host)))))))
          done)))

(deftest disconnect-before-transport-start-test
  (async done
         (let [started (atom false)
               transport #js {:start #(do (reset! started true) (js/Promise.resolve nil))}
               handle (apps/connect! {:name "Score Player" :version "1"} {:transport transport})
               stopped (apps/disconnect! handle)
               outcome (promise-outcome (:connection-promise handle))]
           (finish-test! (-> stopped
                             (.then (fn [] outcome))
                             (.then #(is (= [[nil "AbortError"] false] [% @started]))))
                         done))))

(deftest failed-connection-cleanup-and-state-test
  (async done
         (let [[view-transport _] (transport-pair)
               close (aget view-transport "close")
               failure (js/Error. "Transport startup failed")
               delivered (atom [])
               changes (atom [])
               closed (atom 0)]
           (aset view-transport "start" #(js/Promise.reject failure))
           (aset view-transport "close" (fn [] (swap! closed inc) (close)))
           (let [handle (apps/connect! {:name "Score Player" :version "1"}
                                       {:transport view-transport
                                        :on-state-change #(swap! changes conj [(:stage %1) (:stage %2) (:error %2)])
                                        :handlers {:tool-result #(swap! delivered conj %)}})]
             (finish-test!
              ((^:async fn []
                 (let [outcome (await (.then (:connection-promise handle) #(vector % nil) #(vector nil %)))
                       opening (await (.then (apps/initial-tool-result handle) #(vector % nil) #(vector nil %)))]
                   ((aget view-transport "onmessage")
                    #js {:jsonrpc "2.0" :method "ui/notifications/tool-result" :params #js {:content #js []}})
                   (await (apps/disconnect! handle))
                   (is (= {:outcome [nil failure]
                           :opening [nil failure]
                           :snapshot {:stage :failed :connected? false :error failure
                                      :context nil :host-capabilities nil
                                      :input nil :input-final? false :output nil}
                           :changes [[:connecting :failed failure]]
                           :delivered []
                           :closes 1}
                          {:outcome outcome
                           :opening opening
                           :snapshot @handle
                           :changes @changes
                           :delivered @delivered
                           :closes @closed})))))
              done)))))

(deftest opening-stages-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:tool-input-partial "tool-input-partial" {:arguments {:city "Pa" :extra true}}]
            [:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-input "tool-input" {:arguments {:city "Paris"}}]
            [:tool-result "tool-result" {:content [] :isError true}]
            [:tool-cancelled "tool-cancelled" {:reason "late cancellation"}]]
           (^:async fn [app changes notify context-update]
             (let [result (apps/initial-tool-result app)
                   outcome (await (timeout result))]
               (is (instance? js/Promise result))
               (let [base {:connected? true :error nil
                           :context {:theme "light" :locale "en"} :host-capabilities {}
                           :input-final? false :output nil}
                     initial (assoc base :stage :connecting :connected? false
                                    :context nil :host-capabilities nil :input nil)
                     waiting (assoc base :stage :waiting-for-input :input {:city "Par"})
                     finalized (assoc waiting :stage :inputs-finalized :input {:city "Paris"} :input-final? true)
                     completed (assoc finalized :stage :completed :output {:content [] :isError true})]
                 (is (= {:transitions [[initial waiting] [waiting finalized] [finalized completed]]
                         :outcome completed :deref completed}
                        {:transitions @changes :outcome outcome :deref @app}))
                 (notify "host-context-changed" {:theme "dark"})
                 (await (timeout context-update))
                 (is (= [completed (assoc-in completed [:context :theme] "dark")]
                        [(await (apps/initial-tool-result app)) @app]))))))
          done)))

(deftest opening-preview-after-early-result-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:tool-result "tool-result" {:content []}]
            [:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-input "tool-input" {:arguments {:city "Paris"}}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[[:waiting-for-input {:city "Par"}]
                        [:inputs-finalized {:city "Paris"}]
                        [:completed {:city "Paris"}]]
                       {:content []}]
                      [(mapv (fn [[_ after]] ((juxt :stage :input) after)) @changes)
                       (:output outcome)])))))
          done)))

(deftest opening-cancelled-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-cancelled "tool-cancelled" {:reason "user action"}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[:waiting-for-input :cancelled]
                       {:stage :cancelled :connected? true :error nil
                        :context {:theme "light" :locale "en"} :host-capabilities {} :input {:city "Par"}
                        :input-final? false :output nil :reason "user action"}]
                      [(mapv (comp :stage second) @changes) outcome])))))
          done)))

(deftest cancels-after-unmatched-tool-result-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-result "tool-result" {:content []}]
            [:tool-cancelled "tool-cancelled" {:reason "user action"}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))
                   cancelled {:stage :cancelled :connected? true :error nil
                              :context {:theme "light" :locale "en"} :host-capabilities {}
                              :input {:city "Par"} :input-final? false :output nil :reason "user action"}]
               (is (= [[:waiting-for-input :cancelled] cancelled cancelled]
                      [(mapv (comp :stage second) @changes) outcome @app])))))
          done)))

(deftest early-host-context-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:host-context-changed "host-context-changed" {:displayMode "fullscreen"}]
            [:tool-input "tool-input" {}]
            [:tool-cancelled "tool-cancelled" {}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[:waiting-for-input :inputs-finalized :cancelled]
                       {:theme "light" :locale "en" :displayMode "fullscreen"}
                       {}]
                      [(mapv (comp :stage second) @changes) (:context outcome) (:input outcome)])))))
          done)))

(deftest no-arguments-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:tool-input "tool-input" {}]
            [:tool-result "tool-result" {:content []}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[[:waiting-for-input nil] [:inputs-finalized {}] [:completed {}]]
                       {:stage :completed :connected? true :error nil
                        :context {:theme "light" :locale "en"} :host-capabilities {} :input {}
                        :input-final? true :output {:content []}}]
                      [(mapv (fn [[_ after]] ((juxt :stage :input) after)) @changes) outcome])))))
          done)))

(deftest unknown-event-test
  (is (= {:message "Unknown MCP Apps event" :data {:event :unknown}}
         (try
           (apps/connect! {:name "Score Player" :version "1"} {:handlers {:unknown identity}})
           (catch :default error {:message (ex-message error) :data (ex-data error)}))))
  (are [opts] (thrown? cljs.core/ExceptionInfo (apps/connect! {:name "Score Player" :version "1"} opts))
    false
    [:handlers]
    {:handlers [:tool-result]}
    {:handlers false}
    {:handlers {:tool-result "not-a-fn"}}
    {:handlers {:tool-input 42}}
    {:handlers {:tool-cancelled false}})
  (let [handle (apps/connect! {:name "Score Player" :version "1"} {:handlers {:tool-result nil}})]
    (is (some? (:app handle)))
    (apps/disconnect! handle)))

(deftest capabilities-and-teardown-errors-test
  (let [calls (atom 0)
        capabilities {:availableDisplayModes ["inline" "fullscreen"]}
        teardown (fn [_]
                   (if (= 1 (swap! calls inc))
                     (throw (js/Error. "Teardown threw"))
                     (js/Promise.reject (js/Error. "Teardown rejected"))))]
    (async done
           (finish-test!
            (with-connected-app {:capabilities capabilities :on-teardown teardown}
              (^:async fn [^js host]
                (let [teardown-error #(rpc-error (.teardownResource host #js {}))
                      [throw-code throw-msg] (await (teardown-error))
                      [reject-code reject-msg] (await (teardown-error))]
                  (is (= [capabilities -32603 -32603]
                         [(js->clj (.getAppCapabilities host) :keywordize-keys true) throw-code reject-code]))
                  (is (re-find #"Teardown threw" (or throw-msg "")))
                  (is (re-find #"Teardown rejected" (or reject-msg ""))))))
            done))))

(deftest failed-handshake-disconnect-and-tool-calls-test
  (async done
         (finish-test!
          ((^:async fn []
             (doseq [trigger [:on-state-change :initial-tool-result]]
               (let [[view-transport _] (transport-pair)
                     close (aget view-transport "close")
                     failure (js/Error. (str "Handshake failed: " (name trigger)))
                     closed (atom 0)
                     handle-ref (volatile! nil)]
                 (aset view-transport "start" #(js/Promise.reject failure))
                 (aset view-transport "close" (fn [] (swap! closed inc) (close)))
                 (let [handle (apps/connect! {:name "Score Player" :version "1"}
                                             {:transport view-transport
                                              :on-state-change (fn [_ after]
                                                                 (when (and (= trigger :on-state-change)
                                                                            (= :failed (:stage after)))
                                                                   (apps/disconnect! @handle-ref)))})
                       _ (vreset! handle-ref handle)
                       queued-call (.then (apps/call-server-tool! handle "refresh") #(vector % nil) #(vector nil %))
                       opening-promise (apps/initial-tool-result handle)]
                   (when (= trigger :initial-tool-result)
                     (.catch opening-promise (fn [_] (apps/disconnect! handle))))
                   (let [conn-err (await (timeout (.then (:connection-promise handle) #(vector % nil) #(vector nil %))))
                         opening-err (await (timeout (.then opening-promise #(vector % nil) #(vector nil %))))
                         queued-err (await (timeout queued-call))
                         after-err (await (timeout (.then (apps/call-server-tool! handle "after-fail")
                                                          #(vector % nil) #(vector nil %))))]
                     (await (apps/disconnect! handle))
                     (is (= {:connection [nil failure]
                             :opening [nil failure]
                             :queued [nil failure]
                             :after [nil failure]
                             :closes 1}
                            {:connection conn-err
                             :opening opening-err
                             :queued queued-err
                             :after after-err
                             :closes @closed}))))))))
          done)))

(deftest reentrant-disconnect-and-throwing-state-callback-test
  (async done
         (finish-test!
          (with-silenced-console-error
            (^:async fn [console-errors]
              (let [[view-transport host-transport] (transport-pair)
                    ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})
                    handle-ref (volatile! nil)
                    reentrant-promise (volatile! nil)
                    seen (atom [])]
                (await (.connect host host-transport))
                (try
                  (let [handle (apps/connect! {:name "Score Player" :version "1"}
                                              {:transport view-transport
                                               :on-state-change
                                               (fn [_ after]
                                                 (swap! seen conj [(:stage after) (:connected? after)])
                                                 (when (= :waiting-for-input (:stage after))
                                                   (throw (js/Error. "Callback blew up")))
                                                 (when (and (= :completed (:stage after)) (false? (:connected? after)))
                                                   (vreset! reentrant-promise (apps/disconnect! @handle-ref))))})]
                    (vreset! handle-ref handle)
                    (await (timeout (:connection-promise handle)))
                    (await (.sendToolInput host #js {:arguments #js {:n 1}}))
                    (await (.sendToolResult host #js {:content #js []}))
                    (let [outcome (await (timeout (apps/initial-tool-result handle)))
                          stopped (apps/disconnect! handle)]
                      (await (timeout stopped))
                      (is (= {:stage :completed
                              :input {:n 1}
                              :seen [[:waiting-for-input true] [:inputs-finalized true]
                                     [:completed true] [:completed false]]
                              :same-promise? true
                              :logged-errors 1}
                             {:stage (:stage outcome)
                              :input (:input outcome)
                              :seen @seen
                              :same-promise? (identical? stopped @reentrant-promise)
                              :logged-errors (count @console-errors)}))))
                  (finally (await (.close host)))))))
          done)))

(deftest partial-input-without-arguments-preserves-preview-test
  (async done
         (finish-test!
          (opening-tool-flow
           [[:tool-input-partial "tool-input-partial" {}]
            [:tool-input-partial "tool-input-partial" {:arguments {:city "Pa"}}]
            [:tool-input-partial "tool-input-partial" {}]]
           (^:async fn [app changes notify _]
             (await (timeout (:connection-promise app)))
             (notify "tool-input-partial" {})
             (notify "tool-input-partial" {:arguments {}})
             (notify "tool-input-partial" {})
             (notify "tool-input" {:arguments {:city "Paris"}})
             (notify "tool-result" {:content []})
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[[:waiting-for-input {:city "Pa"}]
                        [:waiting-for-input {}]
                        [:inputs-finalized {:city "Paris"}]
                        [:completed {:city "Paris"}]]
                       {:city "Paris"}]
                      [(mapv (fn [[_ after]] ((juxt :stage :input) after)) @changes)
                       (:input outcome)])))))
          done)))

(defn- serve-initialization! [page parent message]
  (when (= "ui/initialize" (aget message "method"))
    (post-host-message! page parent
                        #js {:jsonrpc "2.0" :id (aget message "id")
                             :result #js {:protocolVersion "2026-01-26" :hostCapabilities #js {}
                                          :hostInfo #js {:name "Test Host" :version "1"} :hostContext #js {}}})))

(deftest default-connect-outside-iframe-test
  (async done
         (finish-test!
          (in-page
           (^:async fn [page]
             (let [messages (atom [])]
               (aset page "postMessage" (fn [message _] (swap! messages conj message)))
               (let [handle (apps/connect! {:name "Test App" :version "1"})]
                 (try
                   (let [failure (await (timeout (.catch (:connection-promise handle) identity)))
                         opening (await (timeout (.catch (apps/initial-tool-result handle) identity)))]
                     (is (re-find #"requires an iframe" (.-message failure)))
                     (is (= [:failed false failure failure []]
                            [(:stage @handle) (:connected? @handle) (:error @handle) opening @messages])))
                   (finally (await (apps/disconnect! handle))))))))
          done)))

(deftest auto-resize-without-body-and-failure-cleanup-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [doc (js/EventTarget.)]
               (aset doc "body" nil)
               (await
                (with-resize-page {:document doc}
                  (^:async fn [page {:keys [observed disconnected frames element body]}]
                    (let [parent #js {}]
                      (aset parent "postMessage" (fn [message _] (serve-initialization! page parent message)))
                      (aset page "parent" parent)
                      ;; Connect before <body> exists, then observe body on DOMContentLoaded.
                      (let [handle (apps/connect! {:name "Score Player" :version "1"})]
                        (try
                          (await (timeout (:connection-promise handle)))
                          (let [before-ready [@observed (count @frames) (:connected? @handle)]]
                            (aset doc "body" body)
                            (.dispatchEvent doc (js/Event. "DOMContentLoaded"))
                            (is (= {:before [[element] 1 true]
                                    :after [element body]}
                                   {:before before-ready
                                    :after @observed})))
                          (finally (await (apps/disconnect! handle)))))
                      ;; Disconnecting before DOMContentLoaded removes the listener.
                      (aset doc "body" nil)
                      (reset! observed [])
                      (let [handle (apps/connect! {:name "Score Player" :version "1"})]
                        (await (timeout (:connection-promise handle)))
                        (await (apps/disconnect! handle))
                        (aset doc "body" body)
                        (.dispatchEvent doc (js/Event. "DOMContentLoaded"))
                        (is (= [[element] {} 2] [@observed @frames @disconnected]))))))))
             ;; A failing ResizeObserver cleans up without aborting the handshake.
             (await
              (with-silenced-console-error
                (^:async fn [console-errors]
                  (let [calls (atom 0)]
                    (await
                     (with-resize-page {:observe (fn [_]
                                                   (when (= 2 (swap! calls inc))
                                                     (throw (js/Error. "Observe failed"))))}
                       (^:async fn [page {:keys [disconnected]}]
                         (let [parent #js {}]
                           (aset parent "postMessage" (fn [message _] (serve-initialization! page parent message)))
                           (aset page "parent" parent)
                           (let [handle (apps/connect! {:name "Score Player" :version "1"})]
                             (try
                               (await (timeout (:connection-promise handle)))
                               (is (= [true :waiting-for-input 1 1]
                                      [(:connected? @handle) (:stage @handle) @disconnected (count @console-errors)]))
                               (finally (await (apps/disconnect! handle)))))))))))))))
          done)))

(deftest default-connect-and-auto-resize-test
  (async done
         (finish-test!
          (with-resize-page
            (^:async fn [page {:keys [observed disconnected frames element body]}]
              (let [info {:name "Score Player" :version "1"}
                    messages (atom [])
                    parent #js {}]
                (aset parent "postMessage"
                      (fn [message _]
                        (swap! messages conj message)
                        (serve-initialization! page parent message)))
                (aset page "parent" parent)
                (let [handle (apps/connect! info)]
                  (try
                    (await (timeout (:connection-promise handle)))
                    (is (= [[element body] 1] [@observed (count @frames)]))
                    (let [[id resize] (first @frames)]
                      (swap! frames dissoc id)
                      (resize))
                    (is (= {:width 320 :height 240}
                           (js->clj (aget (last @messages) "params") :keywordize-keys true)))
                    (finally (await (apps/disconnect! handle)))))
                (let [handle (apps/connect! info {:sdk-options {:autoResize false}})]
                  (try
                    (await (timeout (:connection-promise handle)))
                    (is (= [[element body] {} 1] [@observed @frames @disconnected]))
                    (finally (await (apps/disconnect! handle)))))
                (let [handle (apps/connect! info)]
                  (try
                    (await (timeout (:connection-promise handle)))
                    (is (= 1 (count @frames)) "The initial resize has been queued")
                    (finally (await (apps/disconnect! handle))))
                  (is (= [{} 2] [@frames @disconnected]))
                  (is (= 1 (count (filter #(= "ui/notifications/size-changed" (aget % "method")) @messages))))))))
          done)))
