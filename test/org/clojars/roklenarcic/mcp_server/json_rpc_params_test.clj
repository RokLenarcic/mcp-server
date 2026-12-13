(ns org.clojars.roklenarcic.mcp-server.json-rpc-params-test
  (:require [clojure.test :refer [are deftest is testing]]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.server :as server]))

(def ^:private serde (cheshire/serde {}))

(defn- call
  "Handles a JSON-RPC message against an initialized legacy session."
  ([message] (call (server/make-dispatch) message))
  ([dispatch message]
   (let [session (server/create-server {:server-info (server/server-info "t" "1")
                                        :serde serde
                                        :dispatch dispatch})]
     (swap! session assoc ::mcp/initialized? true)
     (rpc/handle-parsed (rpc/parse-string (ser/serialize serde message) serde)
                        (rpc/dispatch-for (:dispatch @session) false)
                        session
                        {}))))

(deftest array-params-rejected-test
  (testing "a request with array params gets invalid params, before the handler runs"
    (is (= {:jsonrpc "2.0"
            :id 1
            :error {:code -32602 :message "Invalid Params" :data "Params must be an object"}}
           (call {:jsonrpc "2.0" :id 1 :method "ping" :params []})))
    (is (= {:jsonrpc "2.0"
            :id 1
            :error {:code -32602 :message "Invalid Params" :data "Params must be an object"}}
           (call {:jsonrpc "2.0" :id 1 :method "ping" :params [1]})))))

(deftest ping-params-test
  (testing "ping without params or with an object is unaffected"
    (is (= {:jsonrpc "2.0" :id 1 :result {}}
           (call {:jsonrpc "2.0" :id 1 :method "ping"})))
    (is (= {:jsonrpc "2.0" :id 1 :result {}}
           (call {:jsonrpc "2.0" :id 1 :method "ping" :params {}})))))

(deftest notification-array-params-test
  (testing "a notification with array params gets no reply"
    (is (nil? (call {:jsonrpc "2.0" :method "notifications/progress" :params [1]})))))

(deftest unknown-method-array-params-test
  (testing "an unknown method is still method not found, whatever its params"
    (is (= -32601 (get-in (call {:jsonrpc "2.0" :id 1 :method "nope/nope" :params [1]})
                          [:error :code])))))

(deftest custom-method-params-test
  (testing "custom methods added with assoc-method get the same check"
    (let [dispatch (server/assoc-method (server/make-dispatch) "custom/op" (fn [_ _ params] {:got params}) :legacy)]
      (is (= -32602 (get-in (call dispatch {:jsonrpc "2.0" :id 1 :method "custom/op" :params [1]})
                            [:error :code])))
      (is (= {:jsonrpc "2.0" :id 1 :result {:got {:k 1}}}
             (call dispatch {:jsonrpc "2.0" :id 1 :method "custom/op" :params {:k 1}}))))))

(deftest request-notification-form-enforcement-test
  (testing "built-in legacy notifications rejected with -32600 when sent with an id"
    (are [method params] (= -32600 (get-in (call {:jsonrpc "2.0" :id 1 :method method :params params})
                                           [:error :code]))
      "notifications/initialized" {}
      "notifications/cancelled" {:requestId 99}
      "notifications/progress" {:progressToken "t" :progress 1}
      "notifications/roots/list_changed" {}))

  (testing "built-in legacy request methods ignored when sent as notifications"
    (let [invoked (atom false)
          dispatch (server/assoc-method (server/make-dispatch) "custom/op" (fn [_ _ _] (reset! invoked true) {}) :legacy)]
      (is (= {:results [nil nil nil] :invoked? false}
             {:results [(call dispatch {:jsonrpc "2.0" :method "ping"})
                        (call dispatch {:jsonrpc "2.0" :method "custom/op" :params {}})
                        (call dispatch {:jsonrpc "2.0" :method "logging/setLevel" :params {:level "debug"}})]
              :invoked? @invoked})))))
