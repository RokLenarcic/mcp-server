(ns org.clojars.roklenarcic.mcp-apps-test
  (:require ["@modelcontextprotocol/ext-apps/app-bridge" :refer [AppBridge]]
            [cljs.test :refer [async deftest is]]
            [org.clojars.roklenarcic.mcp-apps :as apps]
            [promesa.core :as p]))

(defn- transport-pair []
  (let [view #js {}
        host #js {}]
    (run! (fn [[sender receiver]]
            (aset sender "start" #(p/resolved nil))
            (aset sender "send" (fn [message]
                                  (when-let [receive (aget receiver "onmessage")]
                                    (receive message))
                                  (p/resolved nil)))
            (aset sender "close" (fn []
                                   (when-let [close (aget sender "onclose")] (close))
                                   (p/resolved nil))))
          [[view host] [host view]])
    [view host]))

(defn- with-cleanup [promise cleanup!]
  (p/handle promise
            (fn [result error]
              (p/let [_ (cleanup!)]
                (if error (p/rejected error) result)))))

(deftest app-round-trip-test
  (async done
         (let [[view-transport host-transport] (transport-pair)
               ^js host (AppBridge. nil #js {:name "Test Host" :version "1"} #js {:serverTools #js {}})
               sent (volatile! nil)
               events (atom [])]
           (.addEventListener host "initialized"
                              (fn [_]
                                (vreset! sent
                                         (p/do (.sendToolInput host #js {:arguments #js {:id 1}})
                                               (.sendToolResult host #js {:content #js []
                                                                          :structuredContent #js {:id 1}})))))
           (set! (.-oncalltool host)
                 (fn [params]
                   (case (aget params "name")
                     "refresh" #js {:content #js [] :structuredContent (aget params "arguments")}
                     "not-found" #js {:content #js [] :isError true}
                     (throw (js/Error. "Unknown tool")))))
           (-> (p/let [_ (.connect host host-transport)
                       connection (apps/connect! {:name "Score Player" :version "1"}
                                                 {:transport view-transport
                                                  :handlers {:tool-input (fn [input] (swap! events conj input))
                                                             :tool-result (fn [result] (swap! events conj result))}})]
                 (with-cleanup
                   (p/let [_ @sent
                           refreshed (apps/call-server-tool! connection "refresh" {:example.org/id 2})
                           missing (apps/call-server-tool! connection "not-found")
                           error-message (p/handle (apps/call-server-tool! connection "bad-request")
                                                   (fn [_ error] (ex-message error)))]
                     (is (= [{:arguments {:id 1}} {:content [] :structuredContent {:id 1}}] @events))
                     (is (= {:content [] :structuredContent {:example.org/id 2}} refreshed))
                     (is (= {:content [] :isError true} missing))
                     (is (re-find #"Unknown tool" (or error-message ""))))
                   (fn []
                     (let [closed (apps/disconnect! connection)]
                       (is (identical? closed (apps/disconnect! connection)))
                       closed))))
               (with-cleanup #(.close host))
               (p/catch #(is false (str %)))
               (p/finally (fn [_ _] (done)))))))
