(ns ca.jhuo.harness.capability-fixtures
  "Public project exports and dependency-only mounts for capability experiments."
  (:require [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [clojure.string :as str])
  (:import [java.nio.file Files FileVisitOption LinkOption CopyOption StandardCopyOption]
           [java.nio.file.attribute PosixFilePermissions]))

(defn write! [root relative content]
  (let [p (.resolve (files/path root) relative)]
    (files/mkdirs! (.getParent p))
    (files/write-new! p content)))

(defn manifest [root]
  (let [root (files/path root)]
    (with-open [stream (Files/walk root (make-array FileVisitOption 0))]
      (->> (.toList stream)
           (remove #(some #{".git"} (str/split (str (.relativize root %)) #"/")))
           (keep (fn [p]
                   (when (Files/isSymbolicLink p)
                     (throw (ex-info "Candidate contains a symlink" {:error/type :capability/symlink
                                                                     :path (str (.relativize root p))})))
                   (when (Files/isRegularFile p (make-array LinkOption 0))
                     {:path (str (.relativize root p)) :sha256 (files/sha256-file p)
                      :executable (Files/isExecutable p) :bytes (Files/size p)})))
           (sort-by :path) vec))))

(defn copy-files! [source target entries]
  (doseq [{:keys [path]} entries]
    (let [destination (.resolve (files/path target) path)]
      (files/mkdirs! (.getParent destination))
      (Files/copy (.resolve (files/path source) path) destination
                  (into-array CopyOption [StandardCopyOption/COPY_ATTRIBUTES])))))

(defn git! [root & args]
  (let [result (process/run! {:argv (into ["git" "-C" (str root)] args)
                              :timeout-ms 30000 :output-bytes 16777216})]
    (when-not (and (= :exited (:status result)) (zero? (:exit result)))
      (throw (ex-info "Fixture git command failed" {:error/type :capability/git :result result})))
    (:stdout result)))

(defn mounts []
  (let [jars (->> (str/split (System/getProperty "java.class.path") (re-pattern java.io.File/pathSeparator))
                  (filter #(str/ends-with? % ".jar")) distinct sort
                  (map-indexed (fn [i source] {:source source :target (str "/runtime/deps/" i ".jar")})))
        policy (.resolve (files/path (System/getProperty "java.home")) "conf/security/policy")
        policies (when (Files/isDirectory policy (make-array LinkOption 0))
                   (with-open [stream (Files/walk policy (make-array FileVisitOption 0))]
                     (->> (.toList stream)
                          (filter #(Files/isRegularFile % (make-array LinkOption 0)))
                          (map #(str (.toRealPath % (make-array LinkOption 0))))
                          (remove #(str/starts-with? % "/usr/")) distinct sort
                          (mapv #(hash-map :source % :target %)))))]
    (vec (concat jars policies))))

(defn- verify-source [directories]
  (str "(require '[clojure.test :as t] '[clojure.java.io :as io] '[clojure.string :as str])\n"
       "(let [roots " (pr-str directories) "\n"
       "      namespaces (->> roots (mapcat #(file-seq (io/file %)))\n"
       "                      (filter #(and (.isFile %) (str/ends-with? (.getName %) \"_test.clj\")))\n"
       "                      (map #(with-open [r (java.io.PushbackReader. (io/reader %))] (second (read r)))) distinct sort)]\n"
       "  (when (empty? namespaces) (throw (ex-info \"No tests discovered\" {})))\n"
       "  (doseq [n namespaces] (require n))\n"
       "  (let [result (apply t/run-tests namespaces)]\n"
       "    (shutdown-agents) (System/exit (if (zero? (+ (:fail result) (:error result))) 0 1))))\n"))

(def real-cases #{:cli-help :command-query :continued-development})

(defn prepare! [repository root case-id dependency-mounts]
  (let [repository (files/path repository) root (files/mkdirs! root)
        real? (contains? real-cases case-id)
        fixture-path (if (= case-id :checker-lifecycle)
                       "harness/dev/capability-fixtures/checker-project"
                       "harness/dev/capability-fixtures/config-overlay")
        entries (if real?
                  (filterv #(or (some (fn [prefix] (str/starts-with? (:path %) prefix))
                                      ["harness/src/" "harness/resources/" "harness/test/" "cordure/src/" "cordure/test/"])
                                (#{"harness/deps.edn" "cordure/deps.edn" "README.md"} (:path %)))
                           ;; Never traverse the repository's stores or credential files.
                           (mapcat (fn [relative]
                                     (let [p (.resolve repository relative)]
                                       (if (Files/isDirectory p (make-array LinkOption 0))
                                         (map #(update % :path (fn [path] (str relative "/" path))) (manifest p))
                                         [{:path relative :sha256 (files/sha256-file p)}])))
                                   ["harness/src" "harness/resources" "harness/test" "cordure/src" "cordure/test"
                                    "harness/deps.edn" "cordure/deps.edn" "README.md"]))
                  (manifest (.resolve repository fixture-path)))
        source (if real? repository (.resolve repository fixture-path))
        paths (if real? ["harness/src" "harness/resources" "harness/test" "harness/test/fixtures"
                        "cordure/src" "cordure/test"] ["src" "test"])
        java (str (System/getProperty "java.home") "/bin/java")
        cp (str/join ":" (concat (filter #(str/ends-with? % ".jar") (map :target dependency-mounts)) paths))]
    (copy-files! source root entries)
    (when real?
      (write! root "AGENTS.md"
              (str "Use ./bin/clj for the prepared offline Java classpath. Run ./bin/clj verify.clj for the unit suite.\n"
                   "Invoke the CLI with ./bin/clj -m ca.jhuo.harness.cli ARGS. Work from the project root.\n"
                   "Keep existing tests, project rules, launchers, dependencies and the Cordure kernel unchanged.\n"
                   "Add regressions in new *_test.clj files under harness/test. Integration services are not available inside project commands.\n")))
    (write! root "bin/clj" (str "#!/bin/sh\nexec '" java "' -XX:ActiveProcessorCount=1 -Xmx512m "
                               "--enable-native-access=ALL-UNNAMED -cp '" cp "' clojure.main \"$@\"\n"))
    (Files/setPosixFilePermissions (.resolve root "bin/clj") (PosixFilePermissions/fromString "rwxr-xr-x"))
    (write! root "verify.clj" (cond-> (verify-source (if real? ["harness/test" "cordure/test"] ["test"]))
                              (= case-id :long-log-repair)
                              (str/replace "(shutdown-agents)"
                                           "(dotimes [i 4000] (println (str \"diagnostic-padding-\" i \" ........................................................\"))) (shutdown-agents)")))
    (when (= case-id :long-log-repair)
      ;; An independent defect: vector append instead of replacement. Nil and
      ;; provenance already work in this fixture, unlike the C3 baseline.
      (spit (str (.resolve root "src/config_overlay/merge.clj"))
            "(ns config-overlay.merge)\n(defn merge-value [a b] (cond (and (map? a) (map? b)) (merge-with merge-value a b) (and (vector? a) (vector? b)) (into a b) :else b))\n")
      (let [p (.resolve root "src/config_overlay/trace.clj")]
        (spit (str p) (-> (slurp (str p))
                         (str/replace "(defn sources" "(defn supplied? [v path] (if (empty? path) true (and (map? v) (contains? v (first path)) (supplied? (get v (first path)) (rest path)))))\n\n(defn sources")
                         (str/replace "(get-in overlay path)" "(supplied? overlay path)")))))
    (git! root "init" "-q")
    (git! root "add" ".")
    (git! root "-c" "user.name=Capability Fixture" "-c" "user.email=fixture@localhost"
          "-c" "commit.gpgsign=false" "commit" "-qm" "Frozen public capability fixture")
    {:root (str root) :case/id case-id :before (manifest root)
     :git-head (str/trim (git! root "rev-parse" "HEAD"))}))

(defn protected? [case-id path]
  (or (str/ends-with? path "AGENTS.md") (= path "bin/clj") (= path "verify.clj")
      (str/ends-with? path "deps.edn")
      (if (contains? real-cases case-id)
        (or (str/starts-with? path "cordure/") (str/starts-with? path "harness/test/"))
        (str/starts-with? path "test/"))))
