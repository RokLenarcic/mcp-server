(ns org.clojars.roklenarcic.mcp-server.mrtr.analysis
  "Runtime for compiled MRTR functions. Keeps the namespace used by existing
   compiled code and continuation IDs. The compiler is loaded separately."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.request-state :as state])
  (:import (java.util Iterator)
           (java.util.concurrent CompletableFuture)
           (java.util.function Function)
           (org.clojars.roklenarcic.mcp_server.core InputRequest)))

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

(defn- wire-key [k]
  (if (keyword? k) (subs (str k) 1) k))

(defn- invalid-input! [msg]
  (throw (ex-info msg {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-input})))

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

(def ^:private portable-number-classes
  #{Byte Short Integer Long Float Double java.math.BigInteger
    java.math.BigDecimal clojure.lang.BigInt clojure.lang.Ratio})

(def ^:private portable-seq-classes
  #{clojure.lang.Cons
    clojure.lang.ArraySeq
    clojure.lang.PersistentVector$ChunkedSeq})

(declare portable-value?)

(defn- portable-kv? [_ k v]
  (if (and (portable-value? k) (portable-value? v))
    true
    (reduced false)))

(defn- portable-elem? [_ v]
  (if (portable-value? v)
    true
    (reduced false)))

(defn- portable-iterable? [^Iterable coll]
  (let [^Iterator it (.iterator coll)]
    (loop []
      (if (.hasNext it)
        (if (portable-value? (.next it))
          (recur)
          false)
        true))))

(defn- portable-value? [value]
  (cond
    (or (nil? value)
        (string? value)
        (keyword? value)
        (boolean? value)
        (instance? Long value)
        (instance? Double value)
        (char? value)
        (symbol? value)
        (contains? portable-number-classes (class value)))
    true

    (record? value)
    false

    (map? value)
    (reduce-kv portable-kv? true value)

    (vector? value)
    (let [n (count value)]
      (loop [i 0]
        (if (< i n)
          (if (portable-value? (nth value i))
            (recur (unchecked-inc i))
            false)
          true)))

    (set? value)
    (if (instance? Iterable value)
      (portable-iterable? value)
      (every? portable-value? value))

    (or (and (list? value) (seq? value))
        (contains? portable-seq-classes (class value)))
    (reduce portable-elem? true value)

    :else false))

(defn- portable-value! [capture path value]
  (let [visit #(portable-value! capture %1 %2)]
    (cond
      (or (nil? value) (boolean? value) (string? value) (char? value)
          (keyword? value) (symbol? value)
          (contains? portable-number-classes (class value))) nil
      (record? value) (throw (ex-info "Records are not portable MRTR captures"
                                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                                       :capture capture :path path :class (class value)}))
      (map? value) (run! (fn [[k v]]
                           (visit (conj path [:key k]) k)
                           (visit (conj path k) v))
                         value)
      ;; PersistentQueue implements IPersistentList (list? is true) but not ISeq
      ;; and does not round-trip as EDN. Allow finite realized seqs produced by
      ;; variadic args (ArraySeq), (seq vec) (ChunkedSeq), and cons (Cons),
      ;; while still rejecting LazySeq and potentially infinite seqs.
      (or (vector? value)
          (set? value)
          (and (list? value) (seq? value))
          (contains? portable-seq-classes (class value)))
      (run! (fn [[i v]] (visit (conj path i) v)) (map-indexed vector value))
      :else (throw (ex-info (str "Non-portable MRTR capture " capture " at " (pr-str path)
                                 "; construct it after suspension, use process-local storage, or set :check-portable? false")
                            {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                             :capture capture :path path :class (class value)})))))

(defn- check-portable-captures! [id captures]
  (let [n (count captures)]
    (loop [i 0]
      (when (< i n)
        (let [v (nth captures i)]
          (when-not (portable-value? v)
            (let [names (get-in @registry [:captures id])
                  capture (if (and names (< i (count names)))
                            (nth names i)
                            (symbol (str "capture-" i)))]
              (portable-value! capture [] v))))
        (recur (unchecked-inc i))))))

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

(def ^:dynamic *current-request*
  "Dynamic var bound to the active round's core/Request during an MRTR
   handler invocation. Prefer `mrtr/current-request` and `mrtr/with-request`."
  nil)

(defn current-request
  "Returns the active round's core/Request inside an MRTR handler invocation.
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
  [request provider state-binding check-portable? result]
  (let [result (run-steps result)]
    (cond
      (instance? CompletableFuture result)
      (.thenCompose ^CompletableFuture result
                    (reify Function
                      (apply [_ value]
                        (binding [*current-request* request]
                          (let [r (finish request provider state-binding check-portable? value)]
                            (if (instance? CompletableFuture r) r (CompletableFuture/completedFuture r)))))))

      (and (c/input-required? result) (instance? Continuation (:request-state result)))
      (let [{:keys [id captures input-keys]} (:request-state result)]
        (when check-portable?
          (check-portable-captures! id captures))
        (assoc result :request-state
               (state/emit-state provider state-binding {:continuation id :captures captures :input-keys input-keys})))

      :else result)))

(defn- require-operation! [request]
  (let [operation (mcp/operation (c/transport-meta request))]
    (when-not (and (map? operation) (string? (:method operation)))
      (throw (ex-info "MRTR handler requires ::mcp/operation metadata with :method on the request"
                      {:type :org.clojars.roklenarcic.mcp-server.mrtr/missing-operation
                       :operation operation})))
    operation))

(defn- invalid-continuation! []
  (throw (ex-info "Malformed MRTR continuation"
                  {:type :org.clojars.roklenarcic.mcp-server.mrtr/invalid-continuation})))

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

(defn- resume-continuation [provider state-binding token responses]
  (let [descriptor (state/recall-state provider state-binding token)
        [id captures input-keys] (extract-continuation! descriptor)]
    (invoke-entry id captures (decode-answers responses input-keys))))

(defn- run-mrtr-1 [f provider additional-binding check-portable? request arg responses]
  (let [operation (require-operation! request)
        token (c/request-state request)]
    (binding [*current-request* request]
      (let [state-binding {:operation operation
                           :additional (when additional-binding (additional-binding request arg))}
            result (if (nil? token)
                     (f arg)
                     (resume-continuation provider state-binding token responses))]
        (finish request provider state-binding check-portable? result)))))

(defn- run-mrtr-n [f provider additional-binding check-portable? request args responses]
  (let [operation (require-operation! request)
        token (c/request-state request)]
    (binding [*current-request* request]
      (let [state-binding {:operation operation
                           :additional (when additional-binding (apply additional-binding request args))}
            result (if (nil? token)
                     (apply f args)
                     (resume-continuation provider state-binding token responses))]
        (finish request provider state-binding check-portable? result)))))

(defn make-handler [f provider additional-binding check-portable?]
  (fn
    ([request]
     (let [responses (c/input-responses request)]
       (if (or (nil? responses) (map? responses))
         (run-mrtr-n f provider additional-binding check-portable? request nil responses)
         (c/invalid-params "inputResponses must be an object or null"))))
    ([request arg]
     (let [responses (c/input-responses request)]
       (if (or (nil? responses) (map? responses))
         (run-mrtr-1 f provider additional-binding check-portable? request arg responses)
         (c/invalid-params "inputResponses must be an object or null"))))
    ([request arg1 arg2 & more]
     (let [responses (c/input-responses request)]
       (if (or (nil? responses) (map? responses))
         (run-mrtr-n f provider additional-binding check-portable? request (list* arg1 arg2 more) responses)
         (c/invalid-params "inputResponses must be an object or null"))))))
