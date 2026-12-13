(ns org.clojars.roklenarcic.mcp-server.test-inputs
  (:require #_[org.clojars.roklenarcic.mcp-server.json.charred :as charred]
   [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.test :refer :all]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as-alias mcp]
            [org.clojars.roklenarcic.mcp-server.json.charred :as charred]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams])
  (:import (clojure.lang IFn)
           (java.io BufferedReader InputStream PipedInputStream PipedOutputStream)
           (java.util.concurrent LinkedBlockingQueue TimeUnit)
           (org.eclipse.jetty.server Server ServerConnector)))

(defn local-port [^Server server]
  (.getLocalPort ^ServerConnector (first (.getConnectors server))))

(defn read-bytes [q arr off len]
  (if @q
    (loop [i 0]
      (if-let [q (and (not= i len) @q)]
        (if-let [c (.poll q 50 TimeUnit/MILLISECONDS)]
          (do (aset arr (+ off i) c)
              (recur (inc i)))
          (if (zero? i) (recur i) i))
        i))
    -1))

(defn input-seq []
  (let [q (atom (LinkedBlockingQueue.))]
    (proxy [InputStream IFn] []
      (read
        ([] (if-let [q @q] (.take q) -1))
        ([^bytes bytes]
         (read-bytes q bytes 0 (alength bytes)))
        ([^bytes bytes off len] (read-bytes q bytes off len)))
      (close [] (reset! q nil))
      (invoke [x] (when-let [q @q] (run! #(.put q %) (.getBytes x)))))))

(defonce ids (atom 0))

(defn print-notif [w method params]
  (doto w
    (.write (json/write-json-str {:jsonrpc "2.0" :method method :params params}))
    (.write "\n")
    (.flush)))

(defn print-req
  ([w method params]
   (print-req w method params (swap! ids inc)))
  ([w method params id]
   (doto w
     (.write (json/write-json-str {:jsonrpc "2.0" :method method :params params :id id}))
     (.write "\n")
     (.flush))))

(defn create-server
  []
  (let [is (PipedInputStream.)
        os (PipedOutputStream. is)

        os2 (PipedOutputStream.)
        out (PipedInputStream. os2)
        session (server/create-server
                 {:server-info (server/server-info "Test MCP Server" "1.0.0"
                                                   :instructions "Instructions on how to use this server"
                                                   :logging :debug)
                  :serde (cheshire/serde {})})
        stdin (io/writer os)
        ^BufferedReader stdout (io/reader out)]
    (future (try (streams/run session is os2 {})
                 (catch Exception e
                   (log/error e))
                 (finally (.close os2))))
    {:server session
     :stdin stdin
     :stdout stdout}))

(defn initialize
  ([s] (initialize s {:roots {} :sampling {} :elicitation {}}))
  ([{:keys [server stdin stdout]} capabilities]
   (print-req stdin "initialize"
              {:protocolVersion init/server-protocol-version
               :capabilities capabilities
               :clientInfo {:name "Test Client" :version "1.0.0"}})
   (.readLine stdout)
   (let [initialized (promise)
         watch-key (Object.)]
     (add-watch server watch-key (fn [_ _ _ state]
                                   (when (::mcp/initialized? state)
                                     (deliver initialized true))))
     (try
       (print-notif stdin "notifications/initialized" nil)
       (when-not (deref initialized 5000 false)
         (throw (ex-info "Test server did not finish initialization" {})))
       (finally (remove-watch server watch-key))))))

(defn get-req-and-resp
  "Gets a request from the server and responds, with supplied result, returns request."
  [{:keys [stdin stdout]} result]
  (let [r (json/read-json (.readLine stdout))]
    (doto stdin
      (.write (json/write-json-str {:jsonrpc "2.0" :result result :id (get r "id")}))
      (.write "\n")
      (.flush))
    r))
