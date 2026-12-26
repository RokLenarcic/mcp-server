(ns org.clojars.roklenarcic.mcp-server.test-inputs
  (:require [charred.api :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server.era :as era]
            [org.clojars.roklenarcic.mcp-server.json-rpc :as rpc]
            [org.clojars.roklenarcic.mcp-server.json.cheshire :as cheshire]
            [org.clojars.roklenarcic.mcp-server.legacy.handler.init :as init]
            [org.clojars.roklenarcic.mcp-server.server :as server]
            [org.clojars.roklenarcic.mcp-server.server.request :as request]
            [org.clojars.roklenarcic.mcp-server.server.streams :as streams]
            [ring.adapter.jetty :as jetty])
  (:import (java.io BufferedReader IOException OutputStream PipedInputStream PipedOutputStream)
           (java.util.concurrent TimeUnit)
           (org.eclipse.jetty.server Server ServerConnector)))

(def ^:dynamic *request-tag* nil)

(defn dispatch
  "Dispatch a parsed message directly, without starting a transport."
  ([target table parsed] (dispatch target table parsed nil))
  ([target table parsed {:keys [transport-meta lifecycle] :as opts}]
   (let [request (-> (request/create target parsed transport-meta)
                     (request/with-lifecycle lifecycle)
                     (into (dissoc opts :transport-meta :lifecycle)))]
     (rpc/handle-parsed request table (:params parsed)))))

(defn await-waiting?
  "Wait up to two seconds for a thread to park without busy-spinning."
  [^Thread thread]
  (let [start (System/nanoTime)]
    (loop []
      (cond
        (or (nil? thread) (not (.isAlive thread))) false
        (= Thread$State/WAITING (.getState thread)) true
        (>= (unchecked-subtract (System/nanoTime) start) (.toNanos TimeUnit/SECONDS 2)) false
        :else (do (Thread/sleep 1) (recur))))))

(defn await-waiting-writer! [write-fn]
  (let [started (promise)
        writer (future
                 (deliver started (Thread/currentThread))
                 (write-fn))]
    {:future writer
     ;; A completed future's pool thread could already be waiting for another task.
     :waiting? (and (await-waiting? (deref started 2000 nil)) (not (realized? writer)))}))

(defn local-port [^Server server]
  (.getLocalPort ^ServerConnector (first (.getConnectors server))))

(defmacro ^{:clj-kondo/lint-as 'clojure.core/let} with-jetty
  "Starts an ephemeral Jetty server on port 0, binds `binding` to
  {:server :port :base-url}, executes body, and stops the server in finally.
  `spec` is a Ring handler fn or a map of {:handler fn ...jetty-opts}."
  [[binding spec] & body]
  `(let [spec# ~spec
         handler# (if (map? spec#) (:handler spec#) spec#)
         opts# (if (map? spec#) (dissoc spec# :handler) {})
         server# (jetty/run-jetty handler# (merge {:port 0 :join? false} opts#))
         port# (local-port server#)
         ~binding {:server server#
                   :port port#
                   :base-url (str "http://localhost:" port#)}]
     (try
       ~@body
       (finally (.stop server#)))))

(defn modern-meta
  "Builds a 2026-07-28 request _meta map with protocolVersion and clientCapabilities."
  ([] (modern-meta {}))
  ([caps] (modern-meta caps nil))
  ([caps extra]
   (merge {era/meta-protocol-version era/latest-modern-version
           era/meta-client-capabilities caps}
          extra)))

(defn parse-sse-events
  "Parses an SSE response body into a vector of {:event-id :data} maps.
  Pass {:key-fn keyword} to decode JSON keys as keywords."
  ([body] (parse-sse-events body nil))
  ([body {:keys [key-fn]}]
   (if (str/blank? body)
     []
     (->> (str/split body #"\n\n")
          (remove str/blank?)
          (keep (fn [event]
                  (let [lines (str/split-lines event)
                        id-line (some #(when (str/starts-with? % "id: ") %) lines)
                        data-line (some #(when (str/starts-with? % "data: ") %) lines)]
                    (when data-line
                      {:event-id (when id-line (Long/parseLong (subs id-line (count "id: "))))
                       :data (if key-fn
                               (json/read-json (subs data-line (count "data: ")) :key-fn key-fn)
                               (json/read-json (subs data-line (count "data: "))))}))))
          vec))))

(defn parse-sse-body
  "Parses an SSE response body into a vector of JSON-decoded event payloads."
  ([body] (parse-sse-body body nil))
  ([body opts]
   (mapv :data (parse-sse-events body opts))))

(defn read-sse-event
  "Reads the next SSE event with a data: line from a BufferedReader, skipping
  comment/keep-alive frames. Returns {:event-id :data} or nil at EOF."
  ([^BufferedReader reader] (read-sse-event reader nil))
  ([^BufferedReader reader opts]
   (loop [lines []]
     (when-let [line (.readLine reader)]
       (if (str/blank? line)
         (or (first (parse-sse-events (str/join "\n" lines) opts))
             (recur []))
         (recur (conj lines line)))))))

(defn failing-os
  "Returns an OutputStream proxy for failure testing.
  With no args, every write and flush throws IOException(\"broken pipe\").
  Options:
    :write-error - Throwable or 0-arg fn returning Throwable; nil/false disables write failure
    :flush-error - Throwable or 0-arg fn returning Throwable; nil/false disables flush failure
    :fail-after  - number of writes allowed before :write-error triggers (default 0)
    :on-write    - 0-arg side-effect fn invoked before write check
    :on-flush    - 0-arg side-effect fn invoked before flush check
    :on-close    - 0-arg side-effect fn invoked on close"
  ([] (failing-os {}))
  ([opts]
   (let [default-err #(IOException. "broken pipe")
         write-err (if (contains? opts :write-error) (:write-error opts) default-err)
         flush-err (if (contains? opts :flush-error) (:flush-error opts) default-err)
         remaining (atom (or (:fail-after opts) 0))
         {:keys [on-write on-flush on-close]} opts
         throw-err (fn [err] (throw (if (fn? err) (err) err)))
         do-write (fn []
                    (when on-write (on-write))
                    (when write-err
                      (if (pos? @remaining)
                        (do (swap! remaining dec) nil)
                        (throw-err write-err))))]
     (proxy [OutputStream] []
       (write
         ([_] (do-write))
         ([_ _ _] (do-write)))
       (flush []
         (when on-flush (on-flush))
         (when flush-err (throw-err flush-err)))
       (close []
         (when on-close (on-close)))))))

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

(defn test-server
  "An inline server for tests that inspect state immediately after dispatch."
  ([] (test-server {}))
  ([opts]
   (server/create-server
    (merge {:server-info (server/server-info "Test MCP Server" "1.0.0"
                                             :instructions "Instructions on how to use this server"
                                             :logging :debug)
            :serde (cheshire/serde {})
            :executor nil :outbound-executor nil}
           opts))))

(defn create-server
  ([] (create-server (test-server) {}))
  ([server opts]
   (let [is (PipedInputStream.)
         os (PipedOutputStream. is)
         os2 (PipedOutputStream.)
         out (PipedInputStream. os2)
         stdin (io/writer os)
         ^BufferedReader stdout (io/reader out)
         runner (future (try (streams/run server is os2 opts)
                             (catch Exception e
                               (log/error e)
                               (throw e))
                             (finally (.close os2))))]
     {:server server
      :runner runner
      :stdin stdin
      :stdout stdout})))

(defn initialize
  ([s] (initialize s {:roots {} :sampling {} :elicitation {}}))
  ([{:keys [stdin stdout]} capabilities]
   (print-req stdin "initialize"
              {:protocolVersion init/server-protocol-version
               :capabilities capabilities
               :clientInfo {:name "Test Client" :version "1.0.0"}})
   (.readLine stdout)
   (print-notif stdin "notifications/initialized" nil)
   ;; A round trip through the reader is a barrier for the inline notification.
   (print-req stdin "ping" {} "ready")
   (.readLine stdout)))

(defn get-req-and-resp
  "Gets a request from the server and responds, with supplied result, returns request."
  [{:keys [stdin stdout]} result]
  (let [r (json/read-json (.readLine stdout))]
    (doto stdin
      (.write (json/write-json-str {:jsonrpc "2.0" :result result :id (get r "id")}))
      (.write "\n")
      (.flush))
    r))
