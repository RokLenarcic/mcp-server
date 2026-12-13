(ns org.clojars.roklenarcic.mcp-server.mrtr.analysis
  "Runtime for compiled MRTR functions. Keeps the namespace used by existing
   compiled code and continuation IDs. The compiler is loaded separately."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.modern :as modern]
            [org.clojars.roklenarcic.mcp-server.request-state :as state])
  (:import (java.util.concurrent CompletableFuture)
           (java.util.function Function)
           (org.clojars.roklenarcic.mcp_server.modern InputRequest)))

;; :entries maps a step id to its implementation (fn [captures values]).
;; :captures maps a portable step id to its diagnostic capture names.
;; :owners maps a function (ns/name) to its step ids, so redefining a function
;; removes the steps of its previous definition.
(defonce ^:private registry (atom {:owners {} :entries {} :captures {}}))

(defrecord Continuation [id captures input-keys])

;; A request to run the step `id` with `captures` and `values`. Returned instead
;; of calling the step directly, so that loops and joins run in constant stack.
(defrecord Jump [id captures values])

(defn register-continuations!
  ([owner entries] (register-continuations! owner entries nil))
  ([owner entries capture-names]
   (swap! registry (fn [{:keys [owners] :as r}]
                     (let [previous (get owners owner)]
                       (-> r
                           (update :entries #(merge (apply dissoc % previous) entries))
                           (update :captures #(merge (apply dissoc % previous) capture-names))
                           (assoc-in [:owners owner] (set (keys entries)))))))
   nil))

(defn registered-ids
  "Returns the step ids registered for the function `owner` (\"ns/name\")."
  [owner]
  (get-in @registry [:owners owner]))

(defn entry
  "Returns the registered implementation of step id."
  [id]
  (or (get (:entries @registry) id)
      (throw (ex-info "Unknown MRTR continuation; its defining code may have changed or is not loaded"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/unknown-continuation :continuation id}))))

(defn invoke-entry [id captures values]
  ((entry id) captures values))

(defn run-steps
  "Trampoline: runs Jump results until a value or suspension is produced."
  [result]
  (loop [result result]
    (if (instance? Jump result)
      (let [^Jump j result]
        (recur (invoke-entry (.-id j) (.-captures j) (.-values j))))
      result)))

(defn jump
  "Jump to a step reference [id captures], passing it a vector of values.
   References are plain data, as they may be captured across a suspension."
  [step values]
  (->Jump (nth step 0) (nth step 1) values))

(defn suspend [id captures requests]
  (when-not (and (map? requests) (every? #(instance? InputRequest %) (vals requests)))
    (throw (ex-info "=> expects a map of input request keys to InputRequest objects"
                    {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input})))
  (when-not (every? #(or (string? %) (keyword? %)) (keys requests))
    (throw (ex-info "=> input request keys must be strings or keywords"
                    {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input})))
  (let [wire-keys (map #(if (keyword? %) (subs (str %) 1) %) (keys requests))]
    (when-not (= (count requests) (count (set wire-keys)))
      (throw (ex-info "=> input request keys must be unique after conversion to strings"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input}))))
  (modern/input-required (not-empty requests)
                         (->Continuation id captures
                                         (mapv (fn [key] [(keyword? key) (if (keyword? key) (subs (str key) 1) key)])
                                               (keys requests)))))

(defn- portable-value! [capture path value]
  (let [visit #(portable-value! capture %1 %2)]
    (cond
      (or (nil? value) (boolean? value) (string? value) (char? value)
          (keyword? value) (symbol? value)
          (contains? #{Byte Short Integer Long Float Double java.math.BigInteger
                       java.math.BigDecimal clojure.lang.BigInt clojure.lang.Ratio} (class value))) nil
      (record? value) (throw (ex-info "Records are not portable MRTR captures"
                                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                                       :capture capture :path path :class (class value)}))
      (map? value) (run! (fn [[k v]]
                           (visit (conj path [:key k]) k)
                           (visit (conj path k) v))
                         value)
      ;; PersistentQueue implements IPersistentList (list? is true) but not ISeq
      ;; and does not round-trip as EDN.
      (or (vector? value) (and (list? value) (seq? value)) (set? value))
      (run! (fn [[i v]] (visit (conj path i) v)) (map-indexed vector value))
      :else (throw (ex-info (str "Non-portable MRTR capture " capture " at " (pr-str path)
                                 "; construct it after suspension or use => with process-local storage")
                            {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                             :capture capture :path path :class (class value)})))))

(defn suspend-portable [id captures requests]
  (let [names (or (get-in @registry [:captures id])
                  (map #(symbol (str "capture-" %)) (range (count captures))))]
    (run! (fn [[capture value]] (portable-value! capture [] value))
          (map vector names captures)))
  (suspend id captures requests))

(defn- string-map [m]
  (into {} (map (fn [[k v]] [(if (keyword? k) (subs (str k) 1) k) v])) m))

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

(def ^:dynamic *current-request*
  "Dynamic var bound to the active round's modern/Request during an MRTR
   handler invocation. Prefer `mrtr/current-request` and `mrtr/with-request`."
  nil)

(defn current-request
  "Returns the active round's modern/Request inside an MRTR handler invocation.
   Throws ex-info with :type :org.clojars.roklenarcic.mcp-server.mrtr/no-current-request
   when called outside an active invocation (or on a thread without binding conveyance)."
  []
  (or *current-request*
      (throw (ex-info "mrtr/current-request is only available during an MRTR handler invocation"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/no-current-request}))))

(defn- finish
  "Runs pending steps and encodes a suspension into a provider token. A
   CompletableFuture result is finished when it completes; its value may itself
   be a pending step or another future."
  [request provider state-binding result]
  (let [result (run-steps result)]
    (cond
      (instance? CompletableFuture result)
      (.thenCompose ^CompletableFuture result
                    (reify Function
                      (apply [_ value]
                        (binding [*current-request* request]
                          (let [r (finish request provider state-binding value)]
                            (if (instance? CompletableFuture r) r (CompletableFuture/completedFuture r)))))))

      (and (modern/input-required? result) (instance? Continuation (:request-state result)))
      (let [{:keys [id captures input-keys]} (:request-state result)]
        (assoc result :request-state
               (state/emit-state provider state-binding {:continuation id :captures captures :input-keys input-keys})))

      :else result)))

(defn make-handler [f provider additional-binding]
  (fn [request & args]
    (let [responses (modern/input-responses request)]
      (if-not (or (nil? responses) (map? responses))
        (modern/invalid-params "inputResponses must be an object or null")
        (let [operation (mcp/operation (modern/transport-meta request))
              _ (when-not (and (map? operation) (string? (:method operation)))
                  (throw (ex-info "MRTR handler requires ::mcp/operation metadata with :method on the request"
                                  {:type :org.clojars.roklenarcic.mcp-server.mrtr/missing-operation
                                   :operation operation})))
              token (modern/request-state request)]
          (binding [*current-request* request]
            (let [state-binding {:operation operation
                                 :additional (when additional-binding (apply additional-binding request args))}
                  result (if (nil? token)
                           (apply f args)
                           (let [descriptor (state/recall-state provider state-binding token)
                                 _ (when-not (map? descriptor)
                                     (throw (ex-info "Malformed MRTR continuation"
                                                     {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-continuation})))
                                 id (field descriptor :continuation)
                                 captures (field descriptor :captures)
                                 input-keys (field descriptor :input-keys)]
                             (when-not (and (string? id) (sequential? captures) (valid-input-keys? input-keys))
                               (throw (ex-info "Malformed MRTR continuation"
                                               {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-continuation})))
                             (let [responses (string-map responses)
                                   answers (into {} (map (fn [[keyword-key? key]] [(if keyword-key? (keyword key) key) (get responses key)]))
                                                 input-keys)]
                               (invoke-entry id (vec captures) answers))))]
              (finish request provider state-binding result))))))))
