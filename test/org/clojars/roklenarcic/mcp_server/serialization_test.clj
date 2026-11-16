(ns org.clojars.roklenarcic.mcp-server.serialization-test
  (:require [clojure.test :refer [deftest is are testing]]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.babashka :as babashka]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.json.clj-data :as clj-data]
            [org.clojars.roklenarcic.mcp-server.json.jsonista :as jsonista]
            [org.clojars.roklenarcic.mcp-server.serialization :as ser]
            [org.clojars.roklenarcic.mcp-server.serialization.edn :as edn]
            [org.clojars.roklenarcic.mcp-server.serialization.fast-edn :as fast-edn]
            [org.clojars.roklenarcic.mcp-server.serialization.nippy :as nippy]
            [org.clojars.roklenarcic.mcp-server.server.http-util :as http-util]))

(def value {:a 1 :b "x" :c [1 2 {:d #{:e}}] :f nil :g 1.5 :h 'sym :i false})

(deftest dual-json-protocol-test
  (doseq [serde [(babashka/serde {}) (charred/serde {}) (cheshire/serde {})
                 (clj-data/serde {}) (jsonista/serde {})]]
    (let [v {:text "hello" :items [1 false nil]}
          encoded (rpc/json-serialize serde v)]
      (is (= {:protocols [true true] :same-output? true :decoded [v v] :parse-errors [true true]}
             {:protocols [(satisfies? rpc/JSONSerialization serde) (satisfies? ser/Serialization serde)]
              :same-output? (= encoded (ser/serialize serde v))
              :decoded [(rpc/json-deserialize serde encoded) (ser/deserialize serde encoded)]
              :parse-errors [(instance? Exception (rpc/json-deserialize serde "{\"a\""))
                             (instance? Exception (ser/deserialize serde "{\"a\""))]})))))

(deftest json-only-implementation-test
  (let [delegate (charred/serde {})
        serde (reify rpc/JSONSerialization
                (json-serialize [_ value] (rpc/json-serialize delegate value))
                (json-deserialize [_ text] (rpc/json-deserialize delegate text)))]
    (is (= {:generic? false :method "tools/list" :response {:ok true} :notification {:method "notifications/test"}}
           {:generic? (satisfies? ser/Serialization serde)
            :method (:method (rpc/parse-string "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}" serde))
            :response (rpc/json-deserialize serde (:body (http-util/json-resp 200 {:ok true} serde)))
            :notification (let [sent (atom nil)]
                            (rpc/send-notification (atom {:org.clojars.roklenarcic.mcp-server/serde serde
                                                          :org.clojars.roklenarcic.mcp-server/send-to-client #(reset! sent %)})
                                                   "notifications/test" nil)
                            (select-keys (rpc/json-deserialize serde @sent) [:method]))}))))

(deftest round-trip-test
  (are [serde] (= value (ser/deserialize serde (ser/serialize serde value)))
    (edn/serde)
    (fast-edn/serde)
    (nippy/serde)))

(deftest nippy-base64url-test
  (is (re-matches #"[A-Za-z0-9_-]+" (ser/serialize (nippy/serde) value))))

(deftest edn-printer-bindings-test
  (are [serde] (= value
                  (ser/deserialize serde
                                   (binding [*print-length* 1 *print-level* 1
                                             *print-readably* false *print-dup* true]
                                     (ser/serialize serde value))))
    (edn/serde)
    (fast-edn/serde)))

(deftest edn-metadata-and-namespace-printing-test
  (doseq [serde [(edn/serde) (fast-edn/serde)]]
    (let [value (with-meta {:example/key "text"} {:unreadable (Object.)})
          encoded (binding [*print-meta* true *print-namespace-maps* true
                            *print-length* 1 *print-level* 1
                            *print-readably* false *print-dup* true]
                    (ser/serialize serde value))
          decoded (ser/deserialize serde encoded)]
      (is (= {:encoded "{:example/key \"text\"}" :decoded value :metadata nil}
             {:encoded encoded :decoded decoded :metadata (meta decoded)})))))

(deftest json-is-lossy-test
  (testing "the JSON serializers implement the same protocol, but do not preserve Clojure types"
    (is (= {:a 1 :c [1 2 {:d ["e"]}]}
           (ser/deserialize (charred/serde {}) (ser/serialize (charred/serde {}) {:a 1 :c [1 2 {:d #{:e}}]}))))))

(deftest malformed-input-test
  (are [serde s] (instance? Exception (ser/deserialize serde s))
    (edn/serde) "{:a"
    (fast-edn/serde) "{:a"
    (nippy/serde) "not-nippy"
    (nippy/serde) "!!!"
    (charred/serde {}) "{\"a\""))
