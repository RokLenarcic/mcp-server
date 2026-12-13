(ns build
  (:refer-clojure :exclude [test])
  (:require [clojure.tools.build.api :as b]
            [clojure.tools.deps :as t]
            [deps-deploy.deps-deploy :as deps-deploy]))

(def lib 'org.clojars.roklenarcic/mcp-server)
(def apps-lib 'org.clojars.roklenarcic/mcp-apps)
(def version (format "1.0.%s" (b/git-count-revs nil)))

(defn- artifact-opts [cli-opts basis artifact classes src-dirs src-pom]
  (let [target (:target cli-opts "target")
        release (:version cli-opts version)]
    (merge {:basis basis
            :lib artifact :version release :class-dir (str target "/" classes) :target target
            :src-dirs src-dirs :src-pom src-pom :scm {:tag (:tag cli-opts (str "v" release))}
            :jar-file (format "%s/%s-%s.jar" target (name artifact) release)}
           cli-opts)))

(defn create-opts [cli-opts aliases]
  (artifact-opts cli-opts (b/create-basis {:aliases aliases}) lib "classes"
                 ["src/main" "src/shared"] "build/pom-template.xml"))

(defn- apps-opts [cli-opts]
  ;; Only the server artifact should bring in the root project's JVM deps.
  (artifact-opts cli-opts (b/create-basis {:root nil :user nil :project nil}) apps-lib "apps-classes"
                 ["src/apps" "src/shared"] "build/pom-apps-template.xml"))

(defn clean [opts] (b/delete {:path "target"}) opts)

(defn- run-tests [opts]
  (let [cmd (b/java-command (assoc opts
                                   :jvm-opts (:jvm-opts (t/combine-aliases (:basis opts) [:test]))
                                   :main 'clojure.main
                                   :main-args ["-m" "cognitect.test-runner"]))
        {:keys [exit]} (b/process cmd)]
    (when-not (zero? exit)
      (throw (ex-info "Tests failed" {}))))
  opts)

(defn test "Run the tests." [opts]
  (run-tests (create-opts opts [:test])))

(defn- copy-sources [opts]
  (b/copy-dir {:src-dirs (into (:src-dirs opts) (:resource-dirs opts))
               :target-dir (:class-dir opts)}))

(defn- build-jar [{:keys [class-dir] :as opts}]
  (b/delete {:path class-dir})
  (b/write-pom opts)
  (copy-sources opts)
  (b/jar opts))

(defn jar "Build the server JAR without running tests." [opts]
  (build-jar (create-opts opts [])))

(defn apps-jar "Build the ClojureScript Apps source JAR." [opts]
  (build-jar (apps-opts opts)))

(defn ci "Run the JVM and Apps tests and build both JARs. Run npm ci first." [opts]
  (test opts)
  (let [{:keys [exit]} (b/process {:command-args ["npm" "run" "test:apps"]})]
    (when-not (zero? exit)
      (throw (ex-info "Apps tests failed" {:exit exit}))))
  (jar opts)
  (apps-jar (select-keys opts [:target :version :tag])))

(defn install "Install the JAR locally." [opts]
  (b/install (create-opts opts [])))

(defn apps-install "Install the Apps JAR locally." [opts]
  (b/install (apps-opts opts)))

(defn- deploy-jar [{:keys [jar-file] :as opts}]
  (deps-deploy/deploy {:installer :remote
                       :sign-releases? true
                       :pom-file (b/pom-path opts)
                       :artifact jar-file}))

(defn deploy "Deploy the server JAR to Clojars." [opts]
  (deploy-jar (create-opts opts [])))

(defn apps-deploy "Deploy the Apps JAR to Clojars." [opts]
  (deploy-jar (apps-opts opts)))
