(ns build
  (:refer-clojure :exclude [test])
  (:require [build.native-test :as native]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [clojure.tools.deps :as t]
            [clojure.tools.deps.edn :as deps-edn]
            [deps-deploy.deps-deploy :as deps-deploy])
  (:import (java.io File IOException)
           (java.nio.file Files)
           (java.util Arrays)
           (java.util.jar JarFile)
           (org.codehaus.plexus.util.xml.pull XmlPullParserException)))

(def lib 'org.clojars.roklenarcic/mcp-server)
(def apps-lib 'org.clojars.roklenarcic/mcp-apps)
(def version
  (if-let [revs (when (.exists (b/resolve-path ".git"))
                  (try (b/git-count-revs nil) (catch IOException _ nil)))]
    (str "1.0." revs "-beta1")
    "1.0.0-SNAPSHOT"))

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

(defn clean [opts] (b/delete {:path (:target opts "target")}) opts)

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

(defn native-test
  "Build the weather example with GraalVM and exercise modern and legacy stdio."
  [{:keys [target] :or {target "target"} :as opts}]
  (let [home (or (System/getenv "GRAALVM_HOME") (System/getProperty "java.home"))
        native-image (io/file home "bin" "native-image")
        classes (str (io/file target "graal" "classes"))
        binary (str (io/file target "graal" "weather"))]
    (when-not (.canExecute native-image)
      (throw (ex-info "Set GRAALVM_HOME to a GraalVM JDK with native-image." {:path (str native-image)})))
    (let [basis (b/create-basis {:aliases [:native-example]})
          cp (t/join-classpath (cons classes (:classpath-roots basis)))]
      (b/delete {:path classes})
      (b/compile-clj {:basis basis :class-dir classes
                      :java-cmd (str (io/file home "bin" "java"))
                      :ns-compile '[example.weather]
                      :compile-opts {:direct-linking true}})
      (let [{:keys [exit]} (b/process {:command-args [(str native-image) "-cp" cp
                                                      "--initialize-at-build-time" "--no-fallback"
                                                      "-o" binary "example.weather"]})]
        (when-not (zero? exit)
          (throw (ex-info "GraalVM native-image failed" {:exit exit})))))
    (native/check-weather! binary)
    (println "Native stdio tests passed:" binary))
  opts)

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

(defn check-examples
  "Build Melody and exercise the AOT-compiled JVM examples without tools.analyzer.jvm.
   Install Melody's npm dependencies first."
  [{:keys [target] :or {target "target"} :as opts}]
  (let [classes (str (io/file target "example-classes"))
        env {"MELODY_OUTPUT_DIR" (.getAbsolutePath (io/file (b/resolve-path target) "apps-example"))}
        ;; Resolve the runtime separately so analyzer-only dependencies and
        ;; example sources cannot mask missing AOT classes.
        runtime (-> (deps-edn/read-deps (b/resolve-path "deps.edn"))
                    (update :deps dissoc 'org.clojure/tools.analyzer.jvm)
                    (update-in [:aliases :examples] dissoc :extra-paths))
        jvm-command (b/java-command
                     {:basis (b/create-basis {:project runtime :aliases [:examples]})
                      :cp [classes]
                      :main 'clojure.main
                      :main-args ["build/check_examples.clj"]})
        melody-command {:command-args ["npm" "--prefix" "examples/apps/melody" "run" "build"]}]
    (b/delete {:path classes})
    (b/compile-clj {:basis (b/create-basis {:aliases [:examples]})
                    :class-dir classes
                    :ns-compile '[example.apps example.modern example.mrtr
                                  example.rainfall example.runner example.weather]})
    (doseq [[message command] [["Melody example build failed" melody-command]
                               ["JVM example check failed" jvm-command]]]
      (let [{:keys [exit]} (b/process (assoc command :env env))]
        (when-not (zero? exit)
          (throw (ex-info message {:exit exit}))))))
  opts)

(defn ci
  "Run the JVM and Apps tests, check the examples, and build both JARs. Install both npm projects first."
  [opts]
  (test opts)
  (let [{:keys [exit]} (b/process {:command-args ["npm" "run" "test:apps"]})]
    (when-not (zero? exit)
      (throw (ex-info "Apps tests failed" {:exit exit}))))
  (check-examples opts)
  (jar opts)
  (apps-jar (select-keys opts [:target :version :tag])))

(defn- validate-artifact! [{:keys [lib version jar-file] :as opts} build-task]
  (let [jar (b/resolve-path jar-file)
        pom (io/file (b/pom-path opts))
        pom-entry (str/replace (b/pom-path {:lib lib}) File/separator "/")
        fail! (fn [problem & [cause]]
                (throw (ex-info (str problem ". Run `clojure -T:build " build-task
                                     "` with the same build options before installing or deploying.")
                                {:lib lib :version version :jar-file (str jar) :pom-file (str pom)}
                                cause)))]
    (when-not (.isFile jar)
      (fail! (str "Missing JAR: " jar)))
    (when-not (.isFile pom)
      (fail! (str "Missing POM: " pom)))
    (try
      (with-open [archive (JarFile. jar)]
        (if-let [entry (.getJarEntry archive pom-entry)]
          (with-open [embedded (.getInputStream archive entry)]
            (when-not (Arrays/equals (Files/readAllBytes (.toPath pom)) (.readAllBytes embedded))
              (fail! (str "POM does not match the POM embedded in " jar))))
          (fail! (str "JAR does not contain " pom-entry ": " jar))))
      (let [actual (deps-deploy/mvn-coordinates (deps-deploy/coordinates-from-pom pom))]
        (when-not (= [lib version] actual)
          (fail! (format "Expected POM coordinates %s:%s, found %s:%s"
                         lib version (first actual) (second actual)))))
      (catch IOException e
        (fail! (str "Could not read the JAR or POM: " (.getMessage e)) e))
      (catch XmlPullParserException e
        (fail! (str "Could not parse POM: " pom) e)))
    opts))

(defn install "Install the previously built server JAR locally." [opts]
  (b/install (validate-artifact! (create-opts opts []) "jar")))

(defn apps-install "Install the previously built Apps JAR locally." [opts]
  (b/install (validate-artifact! (apps-opts opts) "apps-jar")))

(defn- deploy-jar [{:keys [jar-file] :as opts}]
  (deps-deploy/deploy {:installer :remote
                       :sign-releases? true
                       :pom-file (b/pom-path opts)
                       :artifact jar-file}))

(defn deploy "Deploy the previously built server JAR to Clojars." [opts]
  (deploy-jar (validate-artifact! (create-opts opts []) "jar")))

(defn apps-deploy "Deploy the previously built Apps JAR to Clojars." [opts]
  (deploy-jar (validate-artifact! (apps-opts opts) "apps-jar")))
