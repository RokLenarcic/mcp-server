(ns org.clojars.roklenarcic.mcp-apps-test
  (:require ["@modelcontextprotocol/ext-apps" :refer [App]]
            ["@modelcontextprotocol/ext-apps/app-bridge" :refer [AppBridge]]
            [cljs.test :refer [async deftest is]]
            [org.clojars.roklenarcic.mcp-apps :as apps]
            [org.clojars.roklenarcic.mcp-apps.promise :as promise]
            [org.clojars.roklenarcic.mcp-apps.schema :as schema]
            [org.clojars.roklenarcic.mcp-content :as content]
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

(defn- page-event! [^js page type persisted?]
  (.dispatchEvent page (js/Object.assign (js/Event. type) #js {:persisted persisted?})))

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

(defn- opening-tool-in-page [notifications f]
  (in-page
   (^:async fn [^js page]
     (let [initialize (promise/deferred)
           raw-events (atom [])
           changes (atom [])
           context-update (promise/deferred)
           raw-ready (promise/deferred)
           handlers (into {} (for [[event] notifications]
                               [event (fn [params]
                                        (when (= (count notifications)
                                                 (count (swap! raw-events conj [event params])))
                                          ((:resolve raw-ready))))]))
           parent #js {:postMessage (fn [message _]
                                      (when (= "ui/initialize" (aget message "method"))
                                        ((:resolve initialize) (aget message "id"))))}
           send (fn [message]
                  (post-host-message! page parent message))
           notify (fn [method params]
                    (send #js {:jsonrpc "2.0" :method (str "ui/notifications/" method) :params (clj->js params)}))]
       (aset page "parent" parent)
       (let [app (apps/start-page-app! {:name "Score Player" :version "1"}
                                       {:sdk-options {:autoResize false}
                                        :handlers handlers
                                        :on-state-change (fn [before after]
                                                           (swap! changes conj [before after])
                                                           (when (= "dark" (get-in after [:context :theme]))
                                                             ((:resolve context-update))))})]
         (try
           (let [id (await (timeout (:promise initialize)))]
             (run! (fn [[_ method payload]] (notify method payload)) notifications)
             (await (timeout (:promise raw-ready)))
             (is (= {:stage :connecting :context nil :host-capabilities nil
                     :input nil :input-final? false :output nil} @app))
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
                   events (atom [])]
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
                 (let [connecting (apps/connect! {:name "Score Player" :version "1"}
                                                 {:transport view-transport
                                                  :handlers {:tool-input #(swap! events conj %)
                                                             :tool-result #(swap! events conj %)}})
                       connection (await connecting)]
                   (is (instance? js/Promise connecting))
                   (try
                     (await @sent)
                     (let [refreshed (await (apps/call-server-tool! connection "refresh" {:example.org/id 2}))
                           missing (await (apps/call-server-tool! connection "not-found"))
                           error-message (await (.catch (apps/call-server-tool! connection "bad-request") ex-message))]
                       (is (= [{:arguments {:id 1}} {:content [] :structuredContent {:id 1}}] @events))
                       (is (= {:content [] :structuredContent {:example.org/id 2}} refreshed))
                       (is (= {:content [] :isError true} missing))
                       (is (re-find #"Unknown tool" (or error-message ""))))
                     (finally
                       (let [closed (apps/disconnect! connection)]
                         (is (identical? closed (apps/disconnect! connection)))
                         (await closed)))))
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
                                 (-validate [_ schema {:keys [name] :as arguments}]
                                   (swap! checked conj [schema arguments])
                                   (when-not (string? name) ["Expected name to be a string"])))]
                 (await (.connect host host-transport))
                 (try
                   (let [connection (await (timeout (apps/connect! {:name "Score Player" :version "1"}
                                                                   (cond-> {:transport view-transport :tools [tool]}
                                                                     validate? (assoc :params-validator validator)))))]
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
                                 :checked (when validate? [[(:inputSchema descriptor) {:name "Ada"}]
                                                           [(:inputSchema descriptor) {:name 42}]])}
                                {:capabilities (js->clj (.getAppCapabilities host) :keywordize-keys true)
                                 :tools (js->clj (aget list-result "tools") :keywordize-keys true)
                                 :valid (js->clj valid :keywordize-keys true)
                                 :invalid invalid
                                 :called @called
                                 :checked (seq @checked)})))
                       (finally (await (apps/disconnect! connection)))))
                   (finally (await (.close host))))))))
          done)))

(deftest shared-content-constructors-test
  (is (= {:text {:type "text" :text "hi" :annotations {:audience ["user"] :priority 0.5}}
          :image {:type "image" :data "AQ==" :mimeType "image/png"}
          :resource {:uri "ui://demo/a.html" :mimeType "text/html" :text "<p>hi</p>"}
          :embedded {:type "resource" :resource {:uri "ui://demo/a.html" :mimeType "text/html" :text "<p>hi</p>"}}
          :link {:type "resource_link" :uri "file:///a" :name "a"}
          :message {:role "assistant" :content {:type "text" :text "hi"}}
          :tool-error {:content [{:type "text" :text "boom"}] :isError true :_meta {:code "E1"}}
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
          :prompt (content/prompt-result "hi" :description "d")
          :res-result (content/resource-result "hi" :_meta {:k 1})
          :completion (content/completion-result ["a" "b"] :_meta {:k 2})})))

(deftest disconnect-without-connection-test
  (async done
         (finish-test!
          (.then (js/Promise.all #js [(apps/disconnect! nil) (apps/disconnect! {})])
                 #(is (= [nil nil] (vec %))))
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
                 (let [handle (apps/start-connection! {:name "Score Player" :version "1"}
                                                      {:transport view-transport
                                                       :handlers {:tool-result (fn [result]
                                                                                 (swap! events conj result)
                                                                                 ((:resolve first-result)))}})
                       outcome (promise-outcome (:connection-promise handle))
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
                         (is (= {:outcome [nil "AbortError"] :events [{:content [] :structuredContent {:id 1}}] :closes 1}
                                {:outcome (await outcome) :events @events :closes @closed}))))
                     (finally (await (apps/disconnect! handle)))))
                 (finally (await (.close host)))))))
          done)))

(deftest disconnect-before-transport-start-test
  (async done
         (let [started (atom false)
               transport #js {:start #(do (reset! started true) (js/Promise.resolve nil))}
               handle (apps/start-connection! {:name "Score Player" :version "1"} {:transport transport})
               stopped (apps/disconnect! handle)
               outcome (promise-outcome (:connection-promise handle))]
           (finish-test! (-> stopped
                             (.then (fn [] outcome))
                             (.then #(is (= [[nil "AbortError"] false] [% @started]))))
                         done))))

(deftest failed-connection-cleanup-test
  (async done
         (let [[view-transport _] (transport-pair)
               close (aget view-transport "close")
               failure (js/Error. "Transport startup failed")
               delivered (atom [])
               closed (atom 0)]
           (aset view-transport "start" #(js/Promise.reject failure))
           (aset view-transport "close" (fn [] (swap! closed inc) (close)))
           (let [handle (apps/start-connection! {:name "Score Player" :version "1"}
                                                {:transport view-transport
                                                 :handlers {:tool-result #(swap! delivered conj %)}})]
             (finish-test!
              ((^:async fn []
                 (let [outcome (await (.then (:connection-promise handle) #(vector % nil) #(vector nil %)))]
                   ((aget view-transport "onmessage")
                    #js {:jsonrpc "2.0" :method "ui/notifications/tool-result" :params #js {:content #js []}})
                   (await (apps/disconnect! handle))
                   (is (= [[nil failure] [] 1] [outcome @delivered @closed])))))
              done)))))

(deftest page-app-lifecycle-test
  (async done
         (finish-test!
          (in-page
           (^:async fn [^js page]
             (let [^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {:serverTools #js {} :openLinks #js {}})
                   initial-reply (promise/deferred)
                   restored-reply (promise/deferred)
                   pending-call (promise/deferred)
                   late-result (promise/deferred)
                   statuses (atom [])
                   changes (atom [])
                   calls (atom [])
                   handshakes (atom [])
                   host-transport #js {:start #(js/Promise.resolve nil)}
                   parent #js {:postMessage (fn [message _] ((aget host-transport "onmessage") message))}
                   send (fn [message]
                          (.dispatchEvent page (js/Object.assign (js/Event. "message") #js {:source parent :data message}))
                          (js/Promise.resolve nil))]
               (aset page "parent" parent)
               (aset host-transport "close" (fn [] ((aget host-transport "onclose")) (js/Promise.resolve nil)))
               (aset host-transport "send"
                     (fn [message]
                       (if (some? (some-> (aget message "result") (aget "protocolVersion")))
                         (let [ids (swap! handshakes conj (aget message "id"))]
                           ((:resolve (if (= 1 (count ids)) initial-reply restored-reply)) message)
                           (js/Promise.resolve nil))
                         (send message))))
               (set! (.-oncalltool host)
                     (fn [params]
                       (let [name (aget params "name")]
                         (swap! calls conj name)
                         (if (= "pending" name)
                           (do ((:resolve pending-call)) (:promise late-result))
                           #js {:content #js [] :structuredContent #js {:name name}}))))
               (await (.connect host host-transport))
               (try
                 (let [app (apps/start-page-app! {:name "Score Player" :version "1"}
                                                 {:sdk-options {:autoResize false}
                                                  :tools [{:name "read_state"
                                                           :handler (fn [_ arguments]
                                                                      {:content [] :structuredContent arguments})}]
                                                  :on-connection-state #(swap! statuses conj (:status %))
                                                  :on-state-change (fn [before after]
                                                                     (swap! changes conj (mapv (juxt :stage :host-capabilities)
                                                                                               [before after])))})
                       sdk-app (:app app)]
                   (try
                     (is (instance? App sdk-app) "The SDK App is available before the handshake")
                     (is (= ::missing (get app :unknown ::missing)))
                     (let [initial (apps/call-server-tool! app "initial")
                           reply (await (timeout (:promise initial-reply)))
                           _ (is (empty? @calls) "Tool calls wait for the handshake")
                           _ (await (send reply))
                           first-result (await (timeout initial))
                           interrupted (promise-outcome (apps/call-server-tool! app "pending"))
                           _ (await (timeout (:promise pending-call)))
                           _ (page-event! page "pagehide" true)
                           hidden (await (promise-outcome (apps/call-server-tool! app "while-hidden")))
                           suspended-capabilities (:host-capabilities @app)
                           _ (page-event! page "pageshow" false)
                           _ (is (= [:connecting :connected :suspended] @statuses))
                           _ (page-event! page "pageshow" true)
                           restored (apps/call-server-tool! app "restored")
                           reply (await (timeout (:promise restored-reply)))
                           _ (aset (aget reply "result") "hostCapabilities" #js {:serverTools #js {:listChanged true}})
                           _ ((:resolve late-result) #js {:content #js []})
                           _ (await (send reply))
                           result (await (timeout restored))
                           _ (is (identical? sdk-app (:app app)) "Reconnecting keeps the same SDK App")
                           app-result (await (timeout (.callTool host #js {:name "read_state"})))
                           aborted (await (timeout interrupted))
                           _ (await (apps/disconnect! app))
                           _ (page-event! page "pageshow" true)
                           opening (await (promise-outcome (apps/initial-tool-result app)))
                           stopped (await (promise-outcome (apps/call-server-tool! app "after-stop")))]
                       (is (= {:first {:name "initial"}
                               :restored {:name "restored"}
                               :app-result {:content [] :structuredContent {}}
                               :statuses [:connecting :connected :suspended :connecting :connected]
                               :calls ["initial" "pending" "restored"]
                               :stage :waiting-for-input
                               :aborted (repeat 4 [nil "AbortError"])}
                              {:first (:structuredContent first-result)
                               :restored (:structuredContent result)
                               :app-result (js->clj app-result :keywordize-keys true)
                               :statuses @statuses
                               :calls @calls
                               :stage (:stage @app)
                               :aborted [hidden aborted stopped opening]}))
                       (let [initial-capabilities {:serverTools {} :openLinks {}}
                             restored-capabilities {:serverTools {:listChanged true}}]
                         (is (= {:suspended initial-capabilities
                                 :restored restored-capabilities
                                 :transitions [[[:connecting nil] [:waiting-for-input initial-capabilities]]
                                               [[:waiting-for-input initial-capabilities]
                                                [:waiting-for-input restored-capabilities]]]}
                                {:suspended suspended-capabilities
                                 :restored (:host-capabilities @app)
                                 :transitions @changes})))
                       (is (apply < @handshakes) "Restoring does not reuse request IDs"))
                     (finally (await (apps/disconnect! app)))))
                 (finally (await (.close host)))))))
          done)))

(deftest page-app-opening-stages-test
  (async done
         (finish-test!
          (opening-tool-in-page
           [[:tool-input-partial "tool-input-partial" {:arguments {:city "Pa" :extra true}}]
            [:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-input "tool-input" {:arguments {:city "Paris"}}]
            [:tool-result "tool-result" {:content [] :isError true}]
            [:tool-cancelled "tool-cancelled" {:reason "late cancellation"}]]
           (^:async fn [app changes notify context-update]
             (let [result (apps/initial-tool-result app)
                   outcome (await (timeout result))]
               (is (instance? js/Promise result))
               (let [base {:context {:theme "light" :locale "en"} :host-capabilities {}
                           :input-final? false :output nil}
                     waiting (assoc base :stage :waiting-for-input :input {:city "Par"})
                     finalized (assoc waiting :stage :inputs-finalized :input {:city "Paris"} :input-final? true)
                     completed (assoc finalized :stage :completed :output {:content [] :isError true})]
                 (is (= {:transitions [[(assoc base :stage :connecting :context nil :host-capabilities nil :input nil) waiting]
                                       [waiting finalized] [finalized completed]]
                         :outcome completed :deref completed}
                        {:transitions @changes :outcome outcome :deref @app}))
                 (notify "host-context-changed" {:theme "dark"})
                 (await (timeout context-update))
                 (is (= [completed (assoc-in completed [:context :theme] "dark")]
                        [(await (apps/initial-tool-result app)) @app]))))))
          done)))

(deftest page-app-opening-cancelled-test
  (async done
         (finish-test!
          (opening-tool-in-page
           [[:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-cancelled "tool-cancelled" {:reason "user action"}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[:waiting-for-input :cancelled]
                       {:stage :cancelled :context {:theme "light" :locale "en"} :host-capabilities {} :input {:city "Par"}
                        :input-final? false :output nil :reason "user action"}]
                      [(mapv (comp :stage second) @changes) outcome])))))
          done)))

(deftest page-app-cancels-after-unmatched-tool-result-test
  (async done
         (finish-test!
          (opening-tool-in-page
           [[:tool-input-partial "tool-input-partial" {:arguments {:city "Par"}}]
            [:tool-result "tool-result" {:content []}]
            [:tool-cancelled "tool-cancelled" {:reason "user action"}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))
                   cancelled {:stage :cancelled :context {:theme "light" :locale "en"} :host-capabilities {}
                              :input {:city "Par"} :input-final? false :output nil :reason "user action"}]
               (is (= [[:waiting-for-input :cancelled] cancelled cancelled]
                      [(mapv (comp :stage second) @changes) outcome @app])))))
          done)))

(deftest page-app-early-host-context-test
  (async done
         (finish-test!
          (opening-tool-in-page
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

(deftest page-app-no-arguments-test
  (async done
         (finish-test!
          (opening-tool-in-page
           [[:tool-input "tool-input" {}]
            [:tool-result "tool-result" {:content []}]]
           (^:async fn [app changes _ _]
             (let [outcome (await (timeout (apps/initial-tool-result app)))]
               (is (= [[[:waiting-for-input nil] [:inputs-finalized {}] [:completed {}]]
                       {:stage :completed :context {:theme "light" :locale "en"} :host-capabilities {} :input {}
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

(deftest page-app-reconnects-after-close-rejection-test
  (async done
         (finish-test!
          (in-page
           (^:async fn [^js page]
             (let [parent #js {}
                   connected (promise/deferred)
                   restored (promise/deferred)
                   statuses (atom [])
                   errors (atom [])
                   console-error (.-error js/console)
                   failure (js/Error. "Close failed")]
               (aset parent "postMessage" #(serve-initialization! page parent %))
               (aset page "parent" parent)
               (let [app (apps/start-page-app! {:name "Score Player" :version "1"}
                                               {:sdk-options {:autoResize false}
                                                :on-connection-state
                                                (fn [{:keys [status]}]
                                                  (swap! statuses conj status)
                                                  (when (#{:connected :failed} status)
                                                    (let [outcome (if (some #{:suspended} @statuses) restored connected)]
                                                      ((:resolve outcome)))))})
                     ^js sdk-app (:app app)
                     close (.-close sdk-app)]
                 (set! (.-error js/console) (fn [message error] (swap! errors conj [message error])))
                 (try
                   (await (timeout (:promise connected)))
                   (set! (.-close sdk-app)
                         (fn []
                           (set! (.-close sdk-app) close)
                           (.then (.call close sdk-app) #(throw failure))))
                   (page-event! page "pagehide" true)
                   (page-event! page "pageshow" true)
                   (await (timeout (:promise restored)))
                   (is (= [[:connecting :connected :suspended :connecting :connected]
                           [["Could not disconnect MCP app" failure]]]
                          [@statuses @errors]))
                   (finally
                     (set! (.-error js/console) console-error)
                     (await (apps/disconnect! app))))))))
          done)))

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
                 (let [connection (await (timeout (apps/connect! info)))]
                   (try
                     (is (= [[el body] 1] [@observed (count @queued)]))
                     ((first @queued))
                     (is (= {:width 320 :height 240}
                            (js->clj (aget (last @messages) "params") :keywordize-keys true)))
                     (finally (await (apps/disconnect! connection)))))
                 (let [connection (await (timeout (apps/connect! info {:sdk-options {:autoResize false}})))]
                   (try
                     (is (= [[el body] 1 1] [@observed (count @queued) @disconnected]))
                     (finally (await (apps/disconnect! connection)))))
                 (is (= 1 @disconnected))
                 (finally (run! (fn [[property value]] (restore-global! property value)) (map vector globals previous)))))))
          done)))
