(ns org.clojars.roklenarcic.mcp-server.legacy-handler-client-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.bounded-io :as bounded]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.common :as common]
            [org.clojars.roklenarcic.mcp-server.handler.notify :as notify]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json-rpc.parse :as parse]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.client :as client]
            [org.clojars.roklenarcic.mcp-server.legacy.json-rpc :as l.rpc]
            [org.clojars.roklenarcic.mcp-server.resources :as resources]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.cancel :as cancel]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.runtime :as runtime]
            [org.clojars.roklenarcic.mcp-server.test-inputs :as test-in])
  (:import (java.io ByteArrayInputStream IOException InputStream)
           (java.util.concurrent CancellationException CompletableFuture CountDownLatch ExecutionException Executor ForkJoinPool RejectedExecutionException ScheduledExecutorService ScheduledFuture TimeUnit TimeoutException)))

(def ^:private serde (charred/serde {}))

(deftest change-watcher-continues-after-send-failure-test
  (let [attempted (atom [])
        observed (atom nil)
        session (atom {::mcp/initialized? true
                       :auto-notify-list-changes? true
                       :serde serde
                       ::mcp/send-to-client (fn [message]
                                              (let [method (:method (ser/deserialize serde message))]
                                                (swap! attempted conj method)
                                                (when (= "notifications/tools/list_changed" method)
                                                  (throw (IOException. "Broken pipe")))))})
        handlers {:tools {"tool" {}} :prompts {"prompt" {}} :resource-templates {"template" {}}}]
    (add-watch session ::list-changes (notify/definition-watcher {:sessions {"client" session}}))
    (add-watch session ::observe (fn [_ _ _ new] (reset! observed (:handlers new))))
    (let [updated (swap! session assoc :handlers handlers)]
      (is (= {:updated handlers :observed handlers
              :attempted ["notifications/tools/list_changed"
                          "notifications/prompts/list_changed"
                          "notifications/resources/list_changed"]}
             {:updated (:handlers updated) :observed @observed :attempted @attempted})))))

(deftest change-watcher-respects-resources-supports-list-changed-test
  (are [supports? expected]
       (let [sent (atom [])
             res (when (some? supports?)
                   (reify
                     resources/Resources
                     (read-resource [_ _ _] nil)
                     resources/ResourceListing
                     (list-resources [_ _ _] {:resources []})
                     (supports-list-changed? [_] supports?)))
             session (atom {::mcp/initialized? true
                            :auto-notify-list-changes? true
                            :serde serde
                            :handlers (cond-> {} res (assoc :resources-provider res))
                            ::mcp/send-to-client (fn [msg]
                                                   (swap! sent conj (:method (ser/deserialize serde msg))))})]
         (add-watch session ::list-changes (notify/definition-watcher {:sessions {"client" session}}))
         (swap! session assoc-in [:handlers :resource-templates] {"t" {:name "t" :uriTemplate "file:///{x}"}})
         (= expected @sent))
    false []
    true ["notifications/resources/list_changed"]
    nil ["notifications/resources/list_changed"]))

(deftest elicitation-capability-test
  (testing "form elicitation needs a form capability, or a bare elicitation object for backward compatibility"
    (are [capabilities expected] (= expected
                                    (let [exchange (legacy/create-req-session (request/create (atom {::mcp/client-capabilities capabilities})) nil)]
                                      (with-redefs [l.rpc/send-request (fn [_ _ _ params _ _]
                                                                         (if (= "url" (:mode params)) :url-sent :form-sent))]
                                        [(legacy/elicitation exchange "msg" {})
                                         (legacy/elicitation-url exchange "msg" "https://example.com" "id")])))
      {:elicitation {}} [:form-sent nil]
      {"elicitation" {}} [:form-sent nil]
      {"elicitation" {"form" {} :url {}}} [:form-sent :url-sent]
      {:elicitation {"form" false "url" {}}} [nil :url-sent]
      {:elicitation {:form {}}} [:form-sent nil]
      {:elicitation {:url {}}} [nil :url-sent]
      {} [nil nil])))

(deftest roots-callback-registration-test
  (let [srv (test-in/test-server)
        callback #(get-in @srv [:handlers :roots-changed-callback])]
    (doseq [unset [false nil]]
      (legacy/set-roots-changed-callback srv identity)
      (is (thrown? clojure.lang.ExceptionInfo (legacy/set-roots-changed-callback srv 42)))
      (is (identical? identity (callback)))
      (legacy/set-roots-changed-callback srv unset)
      (is (nil? (callback))))))

(deftest roots-cache-cleared-before-callback-test
  (let [seen (atom nil)
        session (atom {::mcp/initialized? true
                       ::mcp/roots (atom [])
                       :handlers {:roots-changed-callback
                                  (fn [exchange]
                                    (reset! seen (contains? @(c/server exchange) ::mcp/roots)))}})]
    (legacy/handle-changed-root (request/create session) nil)
    (is (false? @seen))))

(deftest legacy-request-protocol-test
  (testing "malformed metadata is not exposed as a request map"
    (are [v] (nil? (c/request-meta (legacy/create-req-session (request/create (atom {})) {:_meta v})))
      false "bad" []))
  (testing "legacy exchange implements unified core/Request protocol"
    (let [sent (atom [])
          session (atom {:serde serde
                         ::mcp/client-info {:name "old-client" :version "1.0"}
                         ::mcp/client-capabilities {:roots {}}
                         ::mcp/protocol-version "2025-11-25"
                         ::mcp/send-to-client identity})
          exchange (legacy/create-req-session (assoc (request/create session {:id 7} {:ring :req}) ::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %)))
                                              {:_meta {"com.example/trace" "abc" :progressToken "p1"}
                                               :inputResponses {:k {:action "accept"}}
                                               :requestState "ignored"})
          sender (c/notification-sender exchange)
          progress-sent? (c/report-progress exchange {:progress 1 :total 2})
          custom-sent? (sender "notifications/custom" {:x 1})]
      (is (= {:request? true
              :legacy? true
              :same-server? true
              :transport-meta {:ring :req ::mcp/request-id 7}
              :request-meta {"com.example/trace" "abc" "progressToken" "p1"}
              :client-spec {:clientInfo {:name "old-client" :version "1.0"}
                            :capabilities {:roots {}}
                            :protocolVersion "2025-11-25"}
              :protocol-version "2025-11-25"
              :input-responses nil
              :request-state nil
              :has-sender? true
              :progress-sent? true
              :custom-sent? true
              :sent [{:jsonrpc "2.0" :method "notifications/progress" :params {:progress 1 :total 2 :progressToken "p1"}}
                     {:jsonrpc "2.0" :method "notifications/custom" :params {:x 1}}]}
             {:request? (satisfies? c/Request exchange)
              :legacy? (legacy/legacy-exchange? exchange)
              :same-server? (identical? session (c/server exchange))
              :transport-meta (c/transport-meta exchange)
              :request-meta (c/request-meta exchange)
              :client-spec (c/client-spec exchange)
              :protocol-version (c/protocol-version exchange)
              :input-responses (c/input-responses exchange)
              :request-state (c/request-state exchange)
              :has-sender? (fn? sender)
              :progress-sent? progress-sent?
              :custom-sent? custom-sent?
              :sent @sent})))))

(deftest legacy-notification-disconnect-test
  (let [sent (atom [])
        send! (fn [msg] (swap! sent conj msg) nil)
        session (atom {:serde serde ::mcp/send-to-client send!})
        exchange (legacy/create-req-session (assoc (request/create session) ::mcp/send-to-client send!)
                                            {:_meta {:progressToken "p"}})
        sender (c/notification-sender exchange)
        send-notification rpc/send-notification
        ;; Disconnect after progress reporting starts, just as it hands off to JSON-RPC.
        progress? (with-redefs [rpc/send-notification (fn [& args]
                                                        (runtime/disconnect! session)
                                                        (apply send-notification args))]
                    (c/report-progress exchange {:progress 1}))]
    (is (= {:progress? false :saved-sender nil :fresh-sender nil :sent []}
           {:progress? progress?
            :saved-sender (sender "notifications/custom" {})
            :fresh-sender (c/notification-sender exchange)
            :sent @sent}))))

(deftest cancelled-future-fallback-and-capture-test
  (testing "untracked exchange returns nil when cancellation is unavailable"
    (let [exchange (legacy/create-req-session (request/create (atom {})) {})]
      (is (nil? (c/cancelled-future exchange)))))

  (testing "exchange retains its copy and reason after cancellation completes the future"
    (let [cancellation (cancel/lifecycle)
          cancelled (cancel/cancelled-future cancellation)
          session (atom {})
          exchange (legacy/create-req-session (request/with-lifecycle (request/create session {:id 42} {}) cancellation) {})
          copy (c/cancelled-future exchange)]
      (common/handle-request-cancelled {::mcp/cancel-request (fn [id reason]
                                                               (when (= 42 id)
                                                                 (cancel/cancel! cancellation reason)))}
                                       {:requestId 42 :reason "user aborted"})
      (let [fut (c/cancelled-future exchange)]
        (is (= {:transport-meta {::mcp/request-id 42}
                :same-copy? true :original? false :reason "user aborted"}
               {:transport-meta (c/transport-meta exchange)
                :same-copy? (identical? copy fut)
                :original? (identical? cancelled fut)
                :reason (.getNow fut ::missing)}))))))

(deftest sampling-requires-object-capability-test
  (are [cap] (let [session (atom {::mcp/client-capabilities {:sampling cap}})
                   exchange (legacy/create-req-session (request/create session) nil)]
               (nil? (legacy/sampling exchange {:messages []})))
    nil false true "yes" []))

(deftest sampling-negotiated-features-test
  (let [basic (legacy/sampling-request "Hello" nil nil 10)
        multi (legacy/sampling-request (legacy/sampling-message :user ["Hello" "again"]) nil nil 10)
        tools (assoc basic :tools [])
        choice (assoc basic :toolChoice {:mode "auto"})
        sample (fn [version capability params]
                 (let [sent (atom [])
                       session (atom {:serde serde
                                      ::mcp/protocol-version version
                                      ::mcp/client-capabilities {:sampling capability}
                                      ::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))})
                       exchange (legacy/create-req-session (request/create session) nil)]
                   (try
                     (let [fut (legacy/sampling exchange params {:timeout nil})]
                       [(some? fut) (mapv :params @sent)])
                     (finally (l.rpc/fail-session-requests! session)))))]
    (are [version cap params] (= [false []] (sample version cap params))
      "2025-06-18" {:tools {}} multi
      "2025-06-18" {:tools {}} tools
      "2025-06-18" {:tools {}} choice
      "2025-11-25" {} tools
      "2025-11-25" {:tools true} choice)
    (testing "a standalone extension block owns its content field"
      (let [card {:type "vendor/card" :content ["a" "b"]}
            wrapped (legacy/sampling-request (c/message :user card) nil nil 10)]
        (are [params] (= [true [wrapped]] (sample "2025-06-18" {} params))
          (legacy/sampling-request card nil nil 10)
          wrapped)))
    (let [normalized (assoc basic :messages [(c/message :user "Hello")])]
      (are [version cap params expected] (= [true [expected]] (sample version cap params))
        "2025-06-18" {} basic normalized
        "2025-11-25" (java.util.HashMap.) basic normalized
        "2025-11-25" (sorted-map :context {}) basic normalized
        "2025-11-25" {} (into (sorted-map) basic) normalized
        "2025-11-25" {} (legacy/sampling-request (sorted-map :role "user" :content "Hello") nil nil 10) normalized
        "2025-11-25" {} multi multi
        "2025-11-25" {:tools {}} tools (assoc normalized :tools [])
        "2025-11-25" {"tools" {}} choice (assoc normalized :toolChoice {:mode "auto"})))))

(deftest sampling-lazy-stream-order-test
  (doseq [[version cap] [["2025-06-18" {}] ["2025-11-25" {}] ["2025-11-25" {:tools {}}]]]
    (let [events (atom [])
          session (atom {:serde serde
                         ::mcp/protocol-version version
                         ::mcp/client-capabilities {:sampling cap}
                         ::mcp/send-to-client (fn [_] (swap! events conj :sent))})
          exchange (legacy/create-req-session (request/create session) nil)
          image (fn [i]
                  (swap! events conj [:open i])
                  (c/image-content (proxy [ByteArrayInputStream] [(byte-array 1)]
                                     (close [] (swap! events conj [:close i (.available this)])))
                                   "image/png"))
          sample #(legacy/sampling exchange {:messages % :maxTokens 10} {:timeout nil})]
      (try
        ;; A list keeps map unchunked, so acquiring the next stream is observable.
        (sample (map image '(1 2)))
        (is (= [[:open 1] [:close 1 0] [:open 2] [:close 2 0] :sent] @events))
        (when (empty? cap)
          (let [unsupported #(if (= "2025-06-18" version)
                               {:role :user :content [(image 2)]}
                               {:role :user :content {:type "tool_result" :toolUseId "x" :content [(image 2)]}})]
            (testing "a later unsupported message stops a lazy history without forcing the tail"
              (reset! events [])
              (is (= [nil [[:open 1] [:close 1 0] [:open 2] [:close 2 1]]]
                     [(sample (map #(if (= 2 %) (unsupported) (image %)) '(1 2 3))) @events])))
            (testing "eager histories can be rejected without reading even the first stream"
              (reset! events [])
              (is (= [nil [[:open 1] [:open 2] [:close 1 1] [:close 2 1]]]
                     [(sample [(image 1) (unsupported)]) @events])))))
        (finally (l.rpc/fail-session-requests! session))))))

(deftest sampling-tool-result-streams-test
  (let [srv (test-in/test-server {:serde serde :max-content-stream-bytes 2})
        sent (atom [])
        session (runtime/new-session srv {::mcp/client-capabilities {:sampling {}}
                                          ::mcp/protocol-version "2025-11-25"
                                          ::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))})
        exchange (legacy/create-req-session (request/create session) nil)
        closed (atom [])
        sample (fn [size]
                 (let [in (proxy [ByteArrayInputStream] [(byte-array size)]
                            (close [] (swap! closed conj (.available this))))
                       call {:type "tool_use" :id "id" :name "lookup" :input {}}
                       result {:type "tool_result" :toolUseId "id" :content (object-array [(c/image-content in "image/png")])}
                       messages [(legacy/sampling-message :assistant call)
                                 (sorted-map "role" :user "content" (java.util.ArrayList. [result]))]]
                   (legacy/sampling exchange (legacy/sampling-request messages nil nil 10) {:timeout nil})))]
    (testing "unsupported tool history closes streams without reading or sending"
      (is (= [nil [3] []] [(sample 3) @closed @sent])))
    (swap! session assoc-in [::mcp/client-capabilities :sampling :tools] {})
    (testing "nested binary content uses the configured limit"
      (is (thrown? clojure.lang.ExceptionInfo (sample 3)))
      (is (empty? @sent))
      (try
        (sample 2)
        (is (= "AAA=" (get-in @sent [0 :params :messages 1 :content 0 :content 0 :data])))
        (finally (l.rpc/fail-session-requests! session))))))

(deftest legacy-client-request-options-test
  (let [session (atom {:serde serde
                       ::mcp/client-capabilities {:roots {} :sampling {} :elicitation {:form {} :url {}}}
                       ::mcp/send-to-client identity})
        exchange (legacy/create-req-session (request/create session) nil)
        sample {:messages ["question"] :maxTokens 10}
        timeouts (atom [])]
    (with-redefs [l.rpc/schedule-timeout! (fn [_ _ timeout _] (swap! timeouts conj timeout))]
      (try
        (legacy/list-roots exchange)
        (legacy/sampling exchange sample)
        (legacy/elicitation exchange "Name?" {})
        (legacy/elicitation-url exchange "Connect" "https://example.com" "id")
        (legacy/list-roots exchange {:timeout nil})
        (legacy/sampling exchange sample {:timeout 7})
        (legacy/elicitation exchange "Name?" {} {:timeout 10})
        (legacy/elicitation-url exchange "Connect" "https://example.com" "id" {:timeout 12})
        (is (= [30 300 900 300 nil 7 10 12] @timeouts))
        (finally (l.rpc/fail-session-requests! session))))
    (are [opts] (thrown? clojure.lang.ExceptionInfo (legacy/list-roots exchange opts))
      {:timeout 0} {:timeout -1} {:timeout 0.5} {:timeout "10"} {:timeout false}
      {:timeout-ms 10} {:progress-callback 1} identity)
    (is (not (l.rpc/has-pending-requests? session)))))

(deftest unsupported-client-request-options-test
  (let [exchange (legacy/create-req-session (request/create (atom {})) nil)]
    (are [call] (thrown? clojure.lang.ExceptionInfo call)
      (legacy/sampling exchange {:messages []} {:timeout 0})
      (legacy/elicitation exchange "Name?" {} {:progress-callback 1})
      (legacy/elicitation-url exchange "Connect" "https://example.com" "id" {:timeout-ms 10}))))

(deftest sampling-content-stream-limit-test
  (let [srv (test-in/test-server {:serde serde})
        sent (atom [])
        session (runtime/new-session srv {::mcp/client-capabilities {:sampling {}}
                                          ::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))})
        exchange (legacy/create-req-session (request/create session) nil)
        sample #(legacy/sampling exchange (legacy/sampling-request % nil nil 1) {:timeout nil})]
    (testing "the default is unlimited and the configured limit applies per stream"
      (let [image #(c/image-content (ByteArrayInputStream. (byte-array %)) "image/png")]
        (.cancel (sample (image 4)) false)
        (server/configure! srv {:max-content-stream-bytes 3})
        (.cancel (sample [(image 3) (image 3)]) false)
        (is (= [["AAAAAA=="] ["AAAA" "AAAA"]]
               (mapv #(mapv (comp :data :content) (get-in % [:params :messages])) @sent)))))
    (testing "overflow closes later streams without reading them or sending an RPC"
      (reset! sent [])
      (let [closed (atom #{})
            stream (fn [tag size]
                     (proxy [ByteArrayInputStream] [(byte-array size)]
                       (close [] (swap! closed conj tag))))
            first-in (stream :first 8)
            later (stream :later 2)
            error (try (sample [(c/image-content first-in "image/png")
                                (c/message :user (c/audio-content later "audio/mpeg"))])
                       (catch clojure.lang.ExceptionInfo e (ex-data e)))]
        (is (= {:error {::bounded/limit-exceeded :max-content-stream-bytes :limit 3}
                :closed #{:first :later} :remaining [4 2] :sent [] :pending? false}
               {:error error :closed @closed :remaining [(.available first-in) (.available later)]
                :sent @sent :pending? (l.rpc/has-pending-requests? session)}))))))

(deftest unsent-sampling-closes-streams-without-reading-test
  (are [caps opts expected]
       (let [events (atom [])
             in (proxy [InputStream] []
                  (read [] (swap! events conj :read) -1)
                  (close [] (swap! events conj :close)))
             exchange (legacy/create-req-session (request/create (atom {::mcp/client-capabilities caps})) nil)
             req (legacy/sampling-request (c/image-content in "image/png") nil nil 1)
             result (try (legacy/sampling exchange req opts)
                         (catch clojure.lang.ExceptionInfo e (:timeout (ex-data e))))]
         (= [expected [:close]] [result @events]))
    {} nil nil
    {} {:timeout -1} -1
    {:sampling {}} {:timeout -1} -1))

(deftest client-request-expires-on-timer-thread-test
  (let [timer (atom nil)
        events (atom [])
        caller (Thread/currentThread)
        scheduler (reify ScheduledExecutorService
                    (^ScheduledFuture schedule [_ ^Runnable task ^long delay ^TimeUnit unit]
                      (reset! timer [task (.toSeconds unit delay)])
                      nil))
        srv (test-in/test-server {:scheduled-executor scheduler :serde serde})
        session (runtime/new-session srv {::mcp/send-to-client #(swap! events conj (:method (ser/deserialize serde %)))})
        fut (l.rpc/send-request session "roots/list" nil 42)
        [tick seconds] @timer]
    (.whenComplete ^CompletableFuture fut
                   (fn [_ err] (swap! events conj [(class err) (identical? caller (Thread/currentThread))
                                                   (l.rpc/has-pending-requests? session)])))
    (.run ^Runnable tick)
    (is (= [42 ["roots/list" "notifications/cancelled" [TimeoutException true false]]]
           [seconds @events]))))

(deftest client-request-deadline-rejection-test
  (let [scheduler (reify ScheduledExecutorService
                    (^ScheduledFuture schedule [_ ^Runnable _ ^long _ ^TimeUnit _]
                      (throw (RejectedExecutionException.))))
        sent (atom [])
        srv (test-in/test-server {:scheduled-executor scheduler})
        session (runtime/new-session srv {::mcp/send-to-client #(swap! sent conj %)})]
    (is (thrown? RejectedExecutionException (l.rpc/send-request session "roots/list" nil 30)))
    (is (= [[] false] [@sent (l.rpc/has-pending-requests? session)]))))

(deftest client-request-timeout-test
  (let [sent (atom [])
        session (atom {:serde serde ::mcp/client-capabilities {:elicitation {}}
                       ::mcp/send-to-client #(swap! sent conj [(ser/deserialize serde %) test-in/*request-tag*])})
        exchange (legacy/create-req-session (request/create session) nil)
        expire (atom nil)
        fut (with-redefs [l.rpc/schedule-timeout! (fn [_ _ _ expire!] (reset! expire expire!))]
              (binding [test-in/*request-tag* :original]
                (legacy/elicitation exchange "Name?" {} {:timeout 1 :progress-callback identity})))
        id (:id (ffirst @sent))
        error (TimeoutException.)]
    (@expire error)
    (l.rpc/handle-client-response (request/create session) {:id id :result {:action "accept"}})
    (is (= {:cause error :pending? false :progress {} :cancelled? false
            :notifications [[{:jsonrpc "2.0" :method "notifications/cancelled" :params {:requestId id}} :original]]}
           {:cause (try (deref fut 1000 ::pending) (catch ExecutionException e (ex-cause e)))
            :pending? (l.rpc/has-pending-requests? session)
            :progress (::mcp/client-progress @session)
            :cancelled? (.cancel fut true)
            :notifications (rest @sent)}))))

(deftest send-request-progress-and-cancel-propagation-test
  (testing "progress and cancellation callbacks retain application bindings"
    (let [seen (atom [])
          session (atom {::mcp/initialized? true :serde serde
                         ::mcp/client-capabilities {:sampling {}}
                         ::mcp/send-to-client (fn [msg]
                                                (swap! seen conj [(:method (ser/deserialize serde msg)) test-in/*request-tag*]))})
          fut (binding [test-in/*request-tag* :original]
                (client/do-sampling session nil {:messages []}
                                    {:progress-callback (fn [_] (swap! seen conj [:progress test-in/*request-tag*]))}))
          token (first (keys (::mcp/client-progress @session)))]
      (binding [test-in/*request-tag* :other]
        (client/handle-progress (request/create session) {:progressToken token :progress 1})
        (.cancel fut true))
      (is (= [["sampling/createMessage" :original] [:progress :original] ["notifications/cancelled" :original]]
             @seen))))

  (testing "cancelling send-request with a progress callback sends notifications/cancelled once and cleans up progress"
    (let [sent (atom [])
          session (atom {::mcp/initialized? true
                         :serde serde
                         ::mcp/client-capabilities {:sampling {}}
                         ::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))})
          progress-events (atom [])
          fut (client/do-sampling session nil {:messages []} {:progress-callback #(swap! progress-events conj %)})
          req (first @sent)
          token (get-in req [:params :_meta :progressToken])]
      (client/handle-progress (request/create session) {:progressToken token :progress 1})
      (let [c1 (.cancel fut true)
            c2 (.cancel fut true)]
        (is (= {:c1 true :c2 false :progress [{:progressToken token :progress 1}]
                :progress-map {} :cancel-notifs [{:jsonrpc "2.0" :method "notifications/cancelled"
                                                  :params {:requestId (:id req)}}]}
               {:c1 c1 :c2 c2
                :progress @progress-events
                :progress-map (::mcp/client-progress @session)
                :cancel-notifs (vec (rest @sent))})))))

  (testing "send failure cleans up progress token"
    (let [session (atom {:serde serde
                         ::mcp/client-capabilities {:sampling {}}
                         ::mcp/send-to-client (fn [_] (throw (ex-info "transport down" {})))})]
      (is (thrown? clojure.lang.ExceptionInfo
                   (client/do-sampling session nil {:messages []} {:progress-callback identity})))
      (is (= {} (::mcp/client-progress @session)))))

  (testing "progress callbacks are isolated per session"
    (let [seen (atom [])
          session-a (atom {::mcp/initialized? true :serde serde ::mcp/send-to-client (fn [_])
                           ::mcp/client-capabilities {:sampling {}}})
          session-b (atom {::mcp/initialized? true :serde serde ::mcp/send-to-client (fn [_])})
          fut (client/do-sampling session-a nil {:messages []} {:progress-callback #(swap! seen conj %)})
          token (first (keys (::mcp/client-progress @session-a)))]
      (try
        (client/handle-progress (request/create session-b) {:progressToken token :progress 50})
        (is (= [] @seen))
        (finally (.cancel fut false))))))

(deftest list-roots-retries-after-failure-test
  (testing "malformed results, client errors, disconnects and send failures are not cached"
    (doseq [mode [:malformed :error :disconnect :throw]]
      (let [attempt (atom 0)
            session (atom {::mcp/initialized? true
                           :serde serde
                           ::mcp/client-capabilities {:roots {:listChanged true}}})
            ex (legacy/create-req-session (request/create session) nil)]
        (swap! session assoc ::mcp/send-to-client
               (fn [msg]
                 (let [parsed (ser/deserialize serde msg)]
                   (when (= "roots/list" (:method parsed))
                     (let [n (swap! attempt inc)]
                       (cond
                         (and (= 1 n) (= :throw mode))
                         (throw (ex-info "send failed" {}))

                         (and (= 1 n) (= :malformed mode))
                         (l.rpc/handle-client-response (request/create session) {:id (:id parsed) :result {:roots "abc"}})

                         (and (= 1 n) (= :error mode))
                         (l.rpc/handle-client-response
                          (request/create session) {:id (:id parsed)
                                                    :error {:code -32603 :message "boom"}})

                         (= 2 n)
                         (l.rpc/handle-client-response
                          (request/create session) {:id (:id parsed)
                                                    :result {:roots [{:uri "file:///ok" :name "ok"}]}})))))))
        (case mode
          :throw (is (thrown? clojure.lang.ExceptionInfo (legacy/list-roots ex)))
          (:error :malformed) (let [f1 (legacy/list-roots ex)]
                                (is (thrown? ExecutionException (.get ^CompletableFuture f1 1 TimeUnit/SECONDS))))
          :disconnect (let [f1 (legacy/list-roots ex)]
                        (l.rpc/fail-session-requests! session)
                        (is (thrown? ExecutionException (.get ^CompletableFuture f1 1 TimeUnit/SECONDS)))))
        (let [f2 (legacy/list-roots ex)]
          (is (= [2 [{:uri "file:///ok" :name "ok"}]]
                 [@attempt (.get ^CompletableFuture f2 1 TimeUnit/SECONDS)])))))))

(defn- roots-client [roots-capability]
  (let [sent (atom [])
        session (atom {:serde serde ::mcp/initialized? true
                       ::mcp/client-capabilities {:roots roots-capability}
                       ::mcp/send-to-client #(swap! sent conj (ser/deserialize serde %))})]
    {:sent sent :session session :ex (legacy/create-req-session (request/create session) nil)}))

(deftest list-roots-single-object-test
  (let [{:keys [session sent ex]} (roots-client {})
        root {:uri "file:///repo"}
        result (legacy/list-roots ex)]
    (l.rpc/handle-client-response (request/create session) {:id (:id (first @sent)) :result {:roots root}})
    (is (= [root] (.get ^CompletableFuture result 1 TimeUnit/SECONDS)))))

(deftest roots-change-invalidates-cache-when-scheduler-full-test
  (let [{:keys [session sent ex]} (roots-client {:listChanged true})
        hold (CompletableFuture.)
        dispatch (server/assoc-method (server/make-dispatch) "hold" (constantly hold) :legacy)
        srv (test-in/test-server {:dispatch dispatch :serde serde :executor (ForkJoinPool/commonPool)
                                  :scheduling {:max-in-flight 1 :queue-capacity 0}})
        _ (swap! session assoc ::mcp/server srv)
        handle #(test-in/dispatch session (:legacy dispatch) %)
        read-roots (fn [uri]
                     (let [^CompletableFuture result (legacy/list-roots ex)]
                       (when-not (.isDone result)
                         (l.rpc/handle-client-response (request/create session) {:id (:id (peek @sent))
                                                                                 :result {:roots [{:uri uri}]}}))
                       (.get result 2 TimeUnit/SECONDS)))]
    (try
      (let [before (read-roots "file:///old")
            pending (handle (parse/->request "hold" 1))]
        ;; No queue space and no JSON-RPC response to tell the client to retry.
        (when-let [^CompletableFuture notification (handle (parse/->notification "notifications/roots/list_changed"))]
          (.get notification 2 TimeUnit/SECONDS))
        (.complete hold {})
        (.get ^CompletableFuture pending 2 TimeUnit/SECONDS)
        (is (= [[{:uri "file:///old"}] [{:uri "file:///new"}] ["roots/list" "roots/list"]]
               [before (read-roots "file:///new") (mapv :method @sent)])))
      (finally
        (.complete hold {})
        (l.rpc/fail-session-requests! session)))))

(deftest queued-progress-survives-inline-client-reply-test
  (doseq [cached? [false true]]
    (testing (str "cached roots: " cached?)
      (let [{:keys [session sent ex]} (roots-client {:listChanged cached?})
            queue (atom [])
            executor (reify Executor (execute [_ task] (swap! queue conj task)))
            srv (test-in/test-server {:serde serde :executor executor})
            _ (swap! session assoc ::mcp/server srv)
            handle #(test-in/dispatch session (:legacy (:dispatch @srv)) %)
            seen (atom [])
            result (legacy/list-roots ex {:progress-callback #(swap! seen conj (:progress %))})
            {:keys [id params]} (first @sent)
            token (get-in params [:_meta :progressToken])]
        (try
          (let [progress (handle (parse/->notification "notifications/progress" {:progressToken token :progress 42}))
                reply (handle (parse/->notification :client-resp {:id id :result {:roots []}}))
                before [@seen (count @queue) reply (.getNow ^CompletableFuture result :pending)]]
            (run! #(.run ^Runnable %) @queue)
            (is (= [[[] 1 nil []] nil [42]]
                   [before (.get ^CompletableFuture progress 2 TimeUnit/SECONDS) @seen])))
          (finally (l.rpc/fail-session-requests! session)))))))

(deftest list-roots-cache-requires-change-notifications-test
  (are [cap expected]
       (let [{:keys [session sent ex]} (roots-client cap)
             read! (fn [roots]
                     (let [f (legacy/list-roots ex)]
                       (when-not (.isDone f)
                         (l.rpc/handle-client-response (request/create session) {:id (:id (peek @sent)) :result {:roots roots}}))
                       (.getNow f ::pending)))]
         (= expected [(read! []) (read! [{:uri "file:///new"}]) (count @sent)]))
    {} [[] [{:uri "file:///new"}] 2]
    {:listChanged false} [[] [{:uri "file:///new"}] 2]
    {:listChanged true} [[] [] 1]))

(deftest list-roots-caches-first-success-since-invalidation-test
  (let [{:keys [session sent ex]} (roots-client {:listChanged true})
        old (legacy/list-roots ex)
        reply! (fn [n roots]
                 (l.rpc/handle-client-response (request/create session) {:id (:id (nth @sent n)) :result {:roots roots}}))]
    (legacy/handle-changed-root (request/create session) nil)
    (let [a (legacy/list-roots ex)
          b (legacy/list-roots ex)
          cached [{:uri "file:///b"}]]
      ;; An invalidated reply still belongs to its caller. The two current
      ;; requests may complete in either order and each gets its own result.
      (reply! 0 [{:uri "file:///old"}])
      (reply! 2 cached)
      (reply! 1 [{:uri "file:///a"}])
      (is (= [[{:uri "file:///old"}] [{:uri "file:///a"}] cached cached
              ["roots/list" "roots/list" "roots/list"]]
             [(.getNow old ::pending) (.getNow a ::pending) (.getNow b ::pending)
              (.getNow (legacy/list-roots ex) ::pending) (mapv :method @sent)]))
      (runtime/disconnect! session)
      (is (thrown? ExecutionException (.get (legacy/list-roots ex) 1 TimeUnit/SECONDS))))))

(deftest list-roots-independent-requests-test
  (doseq [mode [:cancel :timeout]]
    (testing (name mode)
      (let [{:keys [session sent ex]} (roots-client {:listChanged true})
            progress (atom [])
            expire (atom nil)
            a (with-redefs [l.rpc/schedule-timeout! (fn [_ _ _ expire!] (reset! expire expire!))]
                (legacy/list-roots ex {:timeout 1 :progress-callback #(swap! progress conj [:a (:progress %)])}))
            b (legacy/list-roots ex {:progress-callback #(swap! progress conj [:b (:progress %)])})
            [req-a req-b] @sent
            report! #(client/handle-progress (request/create session) {:progressToken (get-in %1 [:params :_meta :progressToken])
                                                                       :progress %2})]
        (report! req-b 1)
        (case mode
          :cancel (.cancel a true)
          :timeout (@expire (TimeoutException.)))
        (report! req-a 2)
        (report! req-b 3)
        (l.rpc/handle-client-response (request/create session) {:id (:id req-b) :result {:roots []}})
        (is (= {:cancelled (:id req-a) :progress [[:b 1] [:b 3]] :results [true [] []]
                :methods ["roots/list" "roots/list" "notifications/cancelled"]}
               {:cancelled (get-in (peek @sent) [:params :requestId]) :progress @progress
                :results [(.isCompletedExceptionally a) (.getNow b ::pending) (.getNow (legacy/list-roots ex) ::pending)]
                :methods (mapv :method @sent)}))))))

(deftest list-roots-invalid-capabilities-test
  (are [caps] (let [sent (atom [])
                    session (atom {:serde serde
                                   ::mcp/client-capabilities caps
                                   ::mcp/send-to-client #(swap! sent conj %)})]
                (= [[] []] [(.get ^CompletableFuture (legacy/list-roots (legacy/create-req-session (request/create session) nil))
                                  1 TimeUnit/SECONDS) @sent]))
    nil
    "invalid"
    ["roots"]
    {:roots true}
    {:roots []}))

(deftest list-roots-completion-ordering-and-cleanup-test
  (doseq [cached? [false true]
          mode [:cancel-true :cancel-false :timeout]]
    (testing (str {:cached? cached? :mode mode})
      (let [events (atom [])
            expire-fn (atom nil)
            session (atom {:serde serde ::mcp/initialized? true
                           ::mcp/client-capabilities {:roots {:listChanged cached?}}
                           ::mcp/send-to-client #(swap! events conj [:wire (:method (ser/deserialize serde %))])})
            ex (legacy/create-req-session (request/create session) nil)
            ^CompletableFuture fut
            (with-redefs [l.rpc/schedule-timeout! (fn [_ _ timeout expire!]
                                                    (when timeout (reset! expire-fn expire!)))]
              (legacy/list-roots ex {:timeout (when (= mode :timeout) 30) :progress-callback identity}))
            cb-snapshot (promise)]
        (.whenComplete fut
                       (fn [val err]
                         (swap! events conj [:callback (some? err)])
                         (deliver cb-snapshot {:val val :err-class (some-> err class)
                                               :pending? (l.rpc/has-pending-requests? session)
                                               :progress (count (::mcp/client-progress @session))
                                               :roots-cache (some-> (::mcp/roots @session) deref)})))
        (case mode
          :cancel-true (.cancel fut true)
          :cancel-false (.cancel fut false)
          :timeout (@expire-fn (TimeoutException. "expired")))
        (let [snap (deref cb-snapshot 2000 ::timeout)]
          (is (= {:events (if (#{:cancel-true :timeout} mode)
                            [[:wire "roots/list"] [:wire "notifications/cancelled"] [:callback true]]
                            [[:wire "roots/list"] [:callback true]])
                  :val nil
                  :err-class (if (= mode :timeout) TimeoutException CancellationException)
                  :pending? false
                  :progress 0
                  :roots-cache nil}
                 (assoc snap :events @events))))))))

(deftest concurrent-cancellation-ordering-test
  (testing "concurrent cancel cannot finish caller before notifications/cancelled"
    (doseq [variant [:elicitation :roots-uncached :roots-cached]
            trigger [:cancel :timeout]]
      (testing (str {:variant variant :trigger trigger})
        (let [events (atom [])
              cancel-entered (CountDownLatch. 1)
              release-cancel (CountDownLatch. 1)
              expire-fn (atom nil)
              caps (case variant
                     :elicitation {:elicitation {:form {}}}
                     :roots-uncached {:roots {:listChanged false}}
                     :roots-cached {:roots {:listChanged true}})
              session (atom {:serde serde ::mcp/initialized? true
                             ::mcp/client-capabilities caps
                             ::mcp/send-to-client
                             (fn [msg]
                               (let [method (:method (ser/deserialize serde msg))]
                                 (when (= "notifications/cancelled" method)
                                   (.countDown cancel-entered)
                                   (.await release-cancel 5 TimeUnit/SECONDS))
                                 (swap! events conj [:wire method])))})
              ex (legacy/create-req-session (request/create session) nil)
              opts {:timeout (when (= trigger :timeout) 30) :progress-callback identity}
              ^CompletableFuture fut
              (with-redefs [l.rpc/schedule-timeout! (fn [_ _ timeout expire!]
                                                      (when timeout (reset! expire-fn expire!)))]
                (case variant
                  :elicitation (legacy/elicitation ex "q" {:type "object"} opts)
                  (:roots-uncached :roots-cached) (legacy/list-roots ex opts)))
              done-cb (promise)]
          (.whenComplete fut (fn [_ err]
                               (swap! events conj [:callback (some? err)])
                               (deliver done-cb (some-> err class))))
          (try
            (let [first-op (future
                             (if (= trigger :cancel)
                               (.cancel fut true)
                               (@expire-fn (TimeoutException. "expired"))))
                  entered? (.await cancel-entered 2 TimeUnit/SECONDS)
                  rivals [(.cancel fut true)
                          (.cancel fut false)]
                  done-mid-send? (.isDone fut)
                  cb-mid-send? (realized? done-cb)]
              (.countDown release-cancel)
              (let [first-res (deref first-op 2000 ::timeout)
                    err-class (deref done-cb 2000 ::timeout)
                    req-method (if (= variant :elicitation) "elicitation/create" "roots/list")]
                (is (= {:entered? true
                        :rivals [false false]
                        :done-mid-send? false
                        :cb-mid-send? false
                        :first-res true
                        :err-class (if (= trigger :cancel) CancellationException TimeoutException)
                        :events [[:wire req-method] [:wire "notifications/cancelled"] [:callback true]]
                        :pending? false
                        :progress 0
                        :roots-cache nil}
                       {:entered? entered?
                        :rivals rivals
                        :done-mid-send? done-mid-send?
                        :cb-mid-send? cb-mid-send?
                        :first-res first-res
                        :err-class err-class
                        :events @events
                        :pending? (l.rpc/has-pending-requests? session)
                        :progress (count (::mcp/client-progress @session))
                        :roots-cache (some-> (::mcp/roots @session) deref)}))))
            (finally (.countDown release-cancel))))))))
