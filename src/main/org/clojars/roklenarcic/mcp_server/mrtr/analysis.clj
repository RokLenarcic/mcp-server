(ns org.clojars.roklenarcic.mcp-server.mrtr.analysis
  "Runtime for compiled MRTR functions. Keeps the namespace used by existing
   compiled code and continuation IDs. The compiler is loaded separately."
  (:require [org.clojars.roklenarcic.mcp-server :as mcp]
            [org.clojars.roklenarcic.mcp-server.core :as c]
            [org.clojars.roklenarcic.mcp-server.handler.input-required :as input-required]
            [org.clojars.roklenarcic.mcp-server.legacy :as legacy]
            [org.clojars.roklenarcic.mcp-server.request-state :as state]
            [org.clojars.roklenarcic.mcp-server.util :as util])
  (:import (java.util Iterator)
           (java.util.concurrent CompletableFuture)
           (org.clojars.roklenarcic.mcp_server.core InputRequest)))

;; :entries maps a step id to its implementation (fn [request captures values]).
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

(declare find-non-portable)

(defn- find-non-portable-kv [_ k v]
  (if-let [err (find-non-portable k)]
    (reduced (update err :rpath conj [:key k]))
    (when-let [err (find-non-portable v)]
      (reduced (update err :rpath conj k)))))

(defn- find-non-portable-iterable [^Iterable coll]
  (let [^Iterator it (.iterator coll)]
    (loop [i 0]
      (when (.hasNext it)
        (if-let [err (find-non-portable (.next it))]
          (update err :rpath conj i)
          (recur (unchecked-inc i)))))))

(defn- find-non-portable-seq [coll]
  (loop [i 0, s (seq coll)]
    (when s
      (if-let [err (find-non-portable (first s))]
        (update err :rpath conj i)
        (recur (unchecked-inc i) (next s))))))

(defn- find-non-portable [value]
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
    nil

    (record? value)
    {:rpath () :class (class value) :record? true}

    (map? value)
    (reduce-kv find-non-portable-kv nil value)

    (vector? value)
    (let [n (count value)]
      (loop [i 0]
        (when (< i n)
          (if-let [err (find-non-portable (nth value i))]
            (update err :rpath conj i)
            (recur (unchecked-inc i))))))

    (set? value)
    (if (instance? Iterable value)
      (find-non-portable-iterable value)
      (find-non-portable-seq value))

    ;; PersistentQueue implements IPersistentList (list? is true) but not ISeq
    ;; and does not round-trip as EDN. Allow finite realized seqs produced by
    ;; variadic args (ArraySeq), (seq vec) (ChunkedSeq), and cons (Cons),
    ;; while still rejecting LazySeq and potentially infinite seqs.
    (or (and (list? value) (seq? value))
        (contains? portable-seq-classes (class value)))
    (find-non-portable-seq value)

    :else
    {:rpath () :class (class value)}))

(defn- check-portable-captures! [id captures]
  (let [n (count captures)]
    (loop [i 0]
      (when (< i n)
        (when-let [{:keys [rpath record?] cls :class} (find-non-portable (nth captures i))]
          (let [names (get-in @registry [:captures id])
                capture (if (and names (< i (count names)))
                          (nth names i)
                          (symbol (str "capture-" i)))
                path (vec rpath)]
            (throw (ex-info (if record?
                              "Records are not portable MRTR captures"
                              (str "Non-portable MRTR capture " capture " at " (pr-str path)
                                   "; construct it after suspension, use process-local storage, or set :check-portable? false"))
                            {:type :org.clojars.roklenarcic.mcp-server.mrtr/non-portable-capture
                             :capture capture :path path :class cls}))))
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

(defn- finish
  "Runs pending steps and encodes a suspension into a provider token. A
   CompletableFuture result is finished when it completes; its value may itself
   be a pending step or another future."
  [request provider state-binding check-portable? result]
  (let [result (run-steps request result)]
    (cond
      (instance? CompletableFuture result)
      (.thenCompose ^CompletableFuture result
                    (util/bound-function
                     (fn [value]
                       (let [r (finish request provider state-binding check-portable? value)]
                         (if (instance? CompletableFuture r) r (CompletableFuture/completedFuture r))))))

      (and (c/input-required? result) (instance? Continuation (:request-state result)))
      ;; A rejected suspension must not occupy a KV slot until expiry.
      (or (when (legacy/legacy-exchange? request)
            (c/internal-error "input-required is only supported under MCP 2026-07-28"))
          (input-required/validation-error (:capabilities (c/client-spec request)) result)
          (let [{:keys [id captures input-keys]} (:request-state result)]
            (when check-portable?
              (check-portable-captures! id captures))
            (assoc result :request-state
                   (state/emit-state provider state-binding {:continuation id :captures captures :input-keys input-keys}))))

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

(defn- resume-continuation [request provider state-binding token responses]
  (let [descriptor (state/recall-state provider state-binding token)
        [id captures input-keys] (extract-continuation! descriptor)]
    (invoke-entry request id captures (decode-answers responses input-keys))))

(defn- run-mrtr
  [f provider additional-binding check-portable? request single-arg? arg-or-args]
  (let [responses (c/input-responses request)]
    (if-not (or (nil? responses) (map? responses))
      (c/invalid-params "inputResponses must be an object or null")
      (let [operation (require-operation! request)
            token (c/request-state request)
            invoke (fn [handler]
                     (if single-arg?
                       (handler request arg-or-args)
                       (apply handler request arg-or-args)))
            state-binding {:operation operation
                           :additional (when additional-binding (invoke additional-binding))}
            result (if (nil? token)
                     (invoke f)
                     (resume-continuation request provider state-binding token responses))]
        (finish request provider state-binding check-portable? result)))))

(defn make-handler [f provider additional-binding check-portable?]
  (fn
    ([request]
     (run-mrtr f provider additional-binding check-portable? request false nil))
    ([request arg]
     (run-mrtr f provider additional-binding check-portable? request true arg))
    ([request arg1 arg2 & more]
     (run-mrtr f provider additional-binding check-portable? request false (list* arg1 arg2 more)))))
