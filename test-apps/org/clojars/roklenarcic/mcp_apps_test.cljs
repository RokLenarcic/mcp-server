(ns org.clojars.roklenarcic.mcp-apps-test
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            ["@modelcontextprotocol/ext-apps/app-bridge" :refer [AppBridge]]
            [cljs.test :refer [async deftest is]]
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

(defn- promise-outcome [^js promise]
  (.then promise (fn [value] [value nil]) (fn [error] [nil (some-> error .-name)])))

(defn- restore-global! [property previous]
  (if (undefined? previous)
    (js-delete js/globalThis property)
    (aset js/globalThis property previous)))

(defn- in-page [f]
  (let [^js page (js/EventTarget.)
        previous-window (aget js/globalThis "window")]
    (aset js/globalThis "window" page)
    (-> (js/Promise.resolve)
        (.then #(f page))
        (.finally #(restore-global! "window" previous-window)))))

(defn- post-host-message! [^js page source message]
  (.dispatchEvent page (js/Object.assign (js/Event. "message") #js {:source source :data message})))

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
               (let [[view-transport host-transport] (transport-pair)
                     ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})
                     called (atom [])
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
                 (await (.connect host host-transport))
                 (try
                   (let [app (apps/connect! {:name "Score Player" :version "1"}
                                            (cond-> {:transport view-transport :tools [tool]}
                                              validate? (assoc :params-validator validator)))]
                     (await (timeout (:connection-promise app)))
                     (try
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
                                 :checked (seq @checked)})))
                       (finally (await (apps/disconnect! app)))))
                   (finally (await (.close host))))))))
          done)))

(deftest app-tool-without-request-signal-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [callback (atom nil)
                   seen (atom nil)
                   request #js {}
                   app #js {:registerTool (fn [_ _ handler] (reset! callback handler))}
                   result (content/tool-result "ok")
                   tool (tools/tool "greet" nil (fn [context _] (reset! seen context) result))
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

(deftest disconnect-without-connection-test
  (async done
         (finish-test!
          (.then (js/Promise.all #js [(apps/disconnect! nil) (apps/disconnect! {})])
                 #(is (= [nil nil] (vec %))))
          done)))

(deftest remote-close-cleans-up-test
  (async done
         (finish-test!
          ((^:async fn []
             (let [[view-transport host-transport] (transport-pair)
                   ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {})
                   previous (aget js/globalThis "ResizeObserver")
                   stopped (atom 0)]
               (await (.connect host host-transport))
               (aset js/globalThis "ResizeObserver" (fn []))
               (try
                 (let [app (apps/connect! {:name "Score Player" :version "1"} {:transport view-transport})]
                   (aset (:app app) "setupSizeChangedNotifications" (fn [] #(swap! stopped inc)))
                   (await (timeout (:connection-promise app)))
                   ((aget view-transport "onclose"))
                   (let [outcome (await (timeout (promise-outcome (apps/initial-tool-result app))))
                         call (await (timeout (promise-outcome (apps/call-server-tool! app "refresh"))))
                         remote-stops @stopped]
                     (await (apps/disconnect! app))
                     (is (= [false [nil "AbortError"] [nil "AbortError"] 1 1]
                            [(:connected? @app) outcome call remote-stops @stopped]))))
                 (finally
                   (restore-global! "ResizeObserver" previous)
                   (await (.close host)))))))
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
           (catch :default error {:message (ex-message error) :data (ex-data error)})))))

(defn- serve-initialization! [page parent message]
  (when (= "ui/initialize" (aget message "method"))
    (post-host-message! page parent
                        #js {:jsonrpc "2.0" :id (aget message "id")
                             :result #js {:protocolVersion "2026-01-26" :hostCapabilities #js {}
                                          :hostInfo #js {:name "Test Host" :version "1"} :hostContext #js {}}})))

(deftest default-connect-and-auto-resize-test
  (async done
         (finish-test!
          (in-page
           (^:async fn [^js page]
             (let [info {:name "Score Player" :version "1"}
                   globals ["ResizeObserver" "requestAnimationFrame" "document"]
                   previous (mapv #(aget js/globalThis %) globals)
                   observed (atom [])
                   disconnected (atom 0)
                   queued (atom [])
                   el #js {:style #js {:height ""} :getBoundingClientRect (fn [] #js {:height 240})}
                   body #js {}
                   messages (atom [])
                   parent #js {}]
               (aset parent "postMessage"
                     (fn [message _]
                       (swap! messages conj message)
                       (serve-initialization! page parent message)))
               (aset page "parent" parent)
               (aset page "innerWidth" 320)
               (aset js/globalThis "document" #js {:documentElement el :body body})
               (aset js/globalThis "requestAnimationFrame" (fn [callback] (swap! queued conj callback) 1))
               (aset js/globalThis "ResizeObserver"
                     (fn [_]
                       #js {:observe #(swap! observed conj %)
                            :disconnect #(swap! disconnected inc)}))
               (try
                 (let [handle (apps/connect! info)]
                   (await (timeout (:connection-promise handle)))
                   (try
                     (is (= [[el body] 1] [@observed (count @queued)]))
                     ((first @queued))
                     (is (= {:width 320 :height 240}
                            (js->clj (aget (last @messages) "params") :keywordize-keys true)))
                     (finally (await (apps/disconnect! handle)))))
                 (let [handle (apps/connect! info {:sdk-options {:autoResize false}})]
                   (await (timeout (:connection-promise handle)))
                   (try
                     (is (= [[el body] 1 1] [@observed (count @queued) @disconnected]))
                     (finally (await (apps/disconnect! handle)))))
                 (is (= 1 @disconnected))
                 (finally (run! (fn [[property value]] (restore-global! property value)) (map vector globals previous)))))))
          done)))
