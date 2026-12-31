(ns org.clojars.roklenarcic.mcp-server.mrtr.analysis
  "Runtime for compiled MRTR functions. Keeps the namespace used by existing
   compiled code and continuation IDs. The compiler is loaded separately."
  (:require [clojure.tools.logging :as log]
            [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.input-required :as input-required]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.mrtr :as-alias mrtr]
            [org.clojars.roklenarcic.mcp-server.request-state :as state]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util.concurrent CompletableFuture)
           (org.clojars.roklenarcic.mcp_server.core InputRequest JSONRPCError)))

;; :entries maps a step id to its implementation (fn [request captures values]).
;; :owners maps a function (ns/name) to its step ids, so redefining a function
;; removes the steps of its previous definition.
(defonce ^:private registry (atom {:owners {} :entries {}}))

(defrecord Continuation [id captures input-keys])

;; A request to run the step `id` with `captures` and `values`. Returned instead
;; of calling the step directly, so that loops and joins run in constant stack.
(defrecord Jump [id captures values])

(defn register-continuations! [owner entries]
  (swap! registry (fn [{:keys [owners] :as r}]
                    (let [previous (get owners owner)]
                      (-> r
                          (update :entries #(merge (apply dissoc % previous) entries))
                          (assoc-in [:owners owner] (set (keys entries)))))))
  nil)

(defn registered-ids
  "Returns the step ids registered for the function `owner` (\"ns/name\")."
  [owner]
  (get-in @registry [:owners owner]))

(defn entry
  "Returns the registered implementation of step id."
  [id]
  (or (get (:entries @registry) id)
      (throw (ex-info "Unknown MRTR continuation; its defining code may have changed or is not loaded"
                      {:type ::mrtr/unknown-continuation :continuation id}))))

(defn invoke-entry [request id captures values]
  ((entry id) request captures values))

(defn run-steps
  "Trampoline: runs Jump results until a value or suspension is produced."
  [request result]
  (loop [result result]
    (if (instance? Jump result)
      (let [^Jump j result]
        (recur (invoke-entry request (.-id j) (.-captures j) (.-values j))))
      result)))

(defn jump
  "Jump to a step reference [id captures], passing it a vector of values.
   References are plain data, as they may be captured across a suspension."
  [step values]
  (->Jump (nth step 0) (nth step 1) values))

(defn- wire-key [k]
  (if (keyword? k) (subs (str k) 1) k))

(defn- invalid-input! [msg]
  (throw (ex-info msg {:type ::mrtr/invalid-input})))

(defn- validate-input-requests! [requests]
  (when-not (and (map? requests) (every? #(instance? InputRequest %) (vals requests)))
    (invalid-input! "=> expects a map of input request keys to InputRequest objects"))
  (when-not (every? #(or (string? %) (keyword? %)) (keys requests))
    (invalid-input! "=> input request keys must be strings or keywords"))
  (when-not (= (count requests) (count (set (map wire-key (keys requests)))))
    (invalid-input! "=> input request keys must be unique after conversion to strings")))

(defn suspend [id captures requests]
  (validate-input-requests! requests)
  (let [input-keys (mapv (fn [k] [(keyword? k) (wire-key k)]) (keys requests))]
    (c/input-required (not-empty requests)
                      (->Continuation id captures input-keys))))

(defn- string-map [m]
  (into {} (map (fn [[k v]] [(wire-key k) v])) m))

(defn- field [m k] (if (contains? m k) (get m k) (get m (name k))))

(defn- valid-input-keys? [input-keys]
  (and (vector? input-keys)
       (every? (fn [entry]
                 (and (vector? entry)
                      (= 2 (count entry))
                      (boolean? (first entry))
                      (string? (second entry))))
               input-keys)
       (= (count input-keys) (count (set (map second input-keys))))))

(defn- finish
  "Runs pending steps and encodes a suspension into a provider token. A
   CompletableFuture result is finished when it completes; its value may itself
   be a pending step or another future."
  [request provider state-binding result]
  (let [result (run-steps request result)]
    (cond
      (instance? CompletableFuture result)
      (.thenCompose ^CompletableFuture result
                    (util/bound-function
                     (fn [value]
                       (let [r (finish request provider state-binding value)]
                         (if (instance? CompletableFuture r) r (CompletableFuture/completedFuture r))))))

      (and (c/input-required? result) (instance? Continuation (:request-state result)))
      ;; A rejected suspension must not occupy a KV slot until expiry.
      (if (legacy/legacy-exchange? request)
        (c/internal-error "input-required is only supported under MCP 2026-07-28")
        (let [result (input-required/prepare (:capabilities (c/client-spec request)) result)]
          (if (c/input-required? result)
            (let [{:keys [id captures input-keys]} (:request-state result)]
              (assoc result :request-state
                     (state/emit-state provider state-binding {:continuation id :captures captures :input-keys input-keys})))
            result)))

      :else result)))

(defn- require-operation! [request]
  (let [operation (mcp/operation (c/transport-meta request))]
    (when-not (and (map? operation) (string? (:method operation)))
      (throw (ex-info "MRTR handler requires ::mcp/operation metadata with :method on the request"
                      {:type ::mrtr/missing-operation
                       :operation operation})))
    operation))

(defn- invalid-continuation! []
  (throw (ex-info "Malformed MRTR continuation"
                  {:type ::mrtr/invalid-continuation})))

(defn- extract-continuation! [descriptor]
  (when-not (map? descriptor)
    (invalid-continuation!))
  (let [id (field descriptor :continuation)
        captures (field descriptor :captures)
        input-keys (field descriptor :input-keys)]
    (when-not (and (string? id) (sequential? captures) (valid-input-keys? input-keys))
      (invalid-continuation!))
    [id (vec captures) input-keys]))

(defn- decode-answers [responses input-keys]
  (let [by-name (string-map responses)]
    (into {}
          (map (fn [[keyword-key? k]]
                 [(if keyword-key? (keyword k) k) (get by-name k)]))
          input-keys)))

(defn- invalid-request-state [reason]
  (log/debug "Invalid request state:" reason)
  (c/invalid-params "Invalid request state"))

(defn- resolve-continuation [provider state-binding token]
  (try
    (let [descriptor (state/recall-state provider state-binding token)
          [id captures input-keys] (extract-continuation! descriptor)
          step (entry id)]
      ;; Previously compiled steps have no capture-count metadata.
      (when-let [expected (::capture-count (meta step))]
        (when-not (= expected (count captures))
          (invalid-continuation!)))
      [step captures input-keys])
    (catch clojure.lang.ExceptionInfo e
      (let [{:keys [type reason]} (ex-data e)]
        (if (#{::state/invalid-state ::mrtr/invalid-continuation ::mrtr/unknown-continuation} type)
          (invalid-request-state (or reason type))
          (throw e))))))

(defn- resume-continuation [request provider state-binding token responses]
  ;; Run application code outside the token validation catch.
  (let [resolved (resolve-continuation provider state-binding token)]
    (if (instance? JSONRPCError resolved)
      resolved
      (let [[step captures input-keys] resolved]
        (step request captures (decode-answers responses input-keys))))))

(defn- run-mrtr
  [f provider additional-binding request single-arg? arg-or-args]
  (let [responses (c/input-responses request)
        token (c/request-state request)]
    (or (input-required/retry-params-error responses token)
        (let [operation (require-operation! request)
              invoke (fn [handler]
                       (if single-arg?
                         (handler request arg-or-args)
                         (apply handler request arg-or-args)))
              state-binding {:operation operation
                             :additional (when additional-binding (invoke additional-binding))}
              result (if (nil? token)
                       (invoke f)
                       (resume-continuation request provider state-binding token responses))]
          (finish request provider state-binding result)))))

(defn make-handler [f provider additional-binding]
  (fn
    ([request]
     (run-mrtr f provider additional-binding request false nil))
    ([request arg]
     (run-mrtr f provider additional-binding request true arg))
    ([request arg1 arg2 & more]
     (run-mrtr f provider additional-binding request false (list* arg1 arg2 more)))))
