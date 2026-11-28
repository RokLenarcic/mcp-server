(ns org.clojars.roklenarcic.mcp-server.server.http-sse-test
  (:require [charred.api :as charred]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.charred :as json]
            [org.clojars.roklenarcic.mcp-server.server.http :as http]
            [ring.core.protocols :as ring])
  (:import (java.io ByteArrayOutputStream IOException)
           (java.util.concurrent CompletableFuture ScheduledFuture ExecutionException TimeUnit)))

(deftest sender-failure-and-retry-test
  (let [attempts (atom 0)
        cancellations (atom 0)
        failure (IOException. "Write failed")
        os (proxy [ByteArrayOutputStream] []
             (flush []
               (when (= 1 (swap! attempts inc)) (throw failure))))
        send! (#'http/sse-writer os #(swap! cancellations inc))
        caught (try (send! "first") (catch IOException e e))]
    (is (= {:original-error? true :retry nil :attempts 2 :cancellations 1}
           {:original-error? (identical? failure caught)
            :retry (send! "second") :attempts @attempts :cancellations @cancellations}))))

(deftest streaming-dispatch-on-attachment-test
  (let [calls (atom [])
        os (ByteArrayOutputStream.)
        thread (Thread/currentThread)
        response (#'http/streaming-response
                  (fn [send!]
                    (swap! calls conj (identical? thread (Thread/currentThread)))
                    (send! "{\"notification\":true}")
                    {:jsonrpc "2.0" :id 3 :result {}})
                  (fn [_]) (constantly false) 3 (json/serde {}) true 0)]
    (is (= [] @calls))
    (ring/write-body-to-stream (:body response) nil os)
    (is (= {:calls [true] :events [{:notification true}
                                   {:jsonrpc "2.0" :id 3 :result {}}]}
           {:calls @calls
            :events (mapv #(charred/read-json (subs % 6) :key-fn keyword)
                          (str/split (.toString os "UTF-8") #"\n\n"))}))))

(deftest keep-alive-failure-stops-task-test
  (let [attempts (atom 0)
        cancelled (promise)
        failure (IOException. "Keep-alive write failed")
        task (#'http/start-keep-alive!
              (fn [_] (swap! attempts inc) (throw failure))
              #(deliver cancelled %) 1)]
    (try
      (let [caught (try (.get ^ScheduledFuture task 2 TimeUnit/SECONDS)
                        (catch ExecutionException e (.getCause e)))]
        (is (= {:original-error? true :attempts 1 :reason "SSE keep-alive failed" :done? true}
               {:original-error? (identical? failure caught)
                :attempts @attempts :reason (deref cancelled 1000 ::timeout)
                :done? (.isDone ^ScheduledFuture task)})))
      (finally (.cancel ^ScheduledFuture task false)))))

(deftest error-response-transport-failure-test
  (doseq [cancelled? [false true]]
    (let [writes (atom 0)
          closed (atom false)
          os (proxy [ByteArrayOutputStream] []
               (write [bytes]
                 (swap! writes inc)
                 (throw (IOException. "Write failed")))
               (close [] (reset! closed true)))
          body (#'http/sse-resp-body
                {:dispatch (fn [_] (throw (ex-info "Processing failed" {})))
                 :cancel (fn [_]) :id 9 :cancelled? (constantly cancelled?)
                 :serde (json/serde {}) :sync? false})]
      (ring/write-body-to-stream body nil os)
      (is (= {:writes (if cancelled? 0 1) :closed true}
             {:writes @writes :closed @closed})))))

(deftest final-rpc-conversion-failure-test
  (let [context (atom {})]
    (with-redefs [rpc/obj->jrpc-resp (fn [& _] (throw (ex-info "Conversion failed" {})))]
      (let [result (rpc/handle-parsed
                    {:id 12 :method "test" :item-type :request :params {}}
                    {"test" [(fn [& _] (CompletableFuture/completedFuture {})) :request]}
                    context {})]
        (is (= {:response {:jsonrpc "2.0" :id 12
                           :error {:code -32603 :message "Internal server error"}}
                :inflight {}}
               {:response @result
                :inflight (rpc/inflight-map context)}))))))

(deftest async-ring-error-callback-test
  (doseq [already-failed? [false true]]
    (let [failure (ex-info "Response preparation failed" {})
          result (CompletableFuture.)
          callbacks (atom [])
          handler (http/ring-handler (atom {}) (http/memory-sessions-store) {})]
      (when already-failed? (.completeExceptionally result failure))
      (with-redefs [http/handle-common (fn [& _] result)]
        (handler {} #(swap! callbacks conj [:respond %])
                 #(swap! callbacks conj [:raise %])))
      (when-not already-failed? (.completeExceptionally result failure))
      (is (= [[:raise failure]]
             (mapv (fn [[kind error]] [kind (or (.getCause ^Throwable error) error)])
                   @callbacks))))))

(deftest sse-completion-cleanup-test
  (doseq [sync? [false true]
          outcome [:success :failed-future :throw :serialization :initial-flush]]
    (testing (str {:sync sync? :outcome outcome})
      (let [closed (promise)
            stopped (atom 0)
            dispatched (atom 0)
            cancelled (atom 0)
            result (CompletableFuture.)
            timer (reify ScheduledFuture
                    (cancel [_ _] (swap! stopped inc) true))
            os (proxy [ByteArrayOutputStream] []
                 (flush [] (when (= outcome :initial-flush) (throw (IOException. "Disconnected"))))
                 (close [] (deliver closed true)))
            body (#'http/sse-resp-body
                  {:dispatch (fn [_]
                               (swap! dispatched inc)
                               (if (= outcome :throw) (throw (ex-info "Dispatch failed" {})) result))
                   :id 7
                   :cancel (fn [_] (swap! cancelled inc))
                   :serde (if (= outcome :serialization)
                            (reify rpc/JSONSerialization
                              (json-serialize [_ response]
                                (if (:error response)
                                  (rpc/json-serialize (json/serde {}) response)
                                  (throw (ex-info "Serialization failed" {}))))
                              (json-deserialize [_ _]))
                            (json/serde {}))
                   :sync? sync? :keep-alive-ms 10})
            run (fn [] (ring/write-body-to-stream body nil os) nil)]
        (with-redefs-fn {#'http/start-keep-alive! (fn [_ _ _] timer)}
          (fn []
            (let [writing (future (run))]
              (case outcome
                :success (.complete result {:ok true})
                :failed-future (.completeExceptionally result (ex-info "Async failure" {}))
                :serialization (.complete result {:value (Object.)})
                nil)
              (is (= {:closed true :finished nil
                      :timer-stopped (if (= outcome :initial-flush) 0 1)
                      :dispatched (if (= outcome :initial-flush) 0 1)
                      :cancelled (if (= :initial-flush outcome) 1 0)
                      :error-response (when (#{:throw :failed-future :serialization} outcome)
                                        {:jsonrpc "2.0" :id 7 :error {:code -32603 :message "Internal server error"}})}
                     {:closed (deref closed 2000 ::timeout)
                      :finished (deref writing 2000 ::timeout)
                      :timer-stopped @stopped :dispatched @dispatched :cancelled @cancelled
                      :error-response (when (#{:throw :failed-future :serialization} outcome)
                                        (charred/read-json (subs (.toString os "UTF-8") 6) :key-fn keyword))})))))))))
