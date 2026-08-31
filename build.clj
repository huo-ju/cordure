(ns build
  (:refer-clojure :exclude [test])
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.build.api :as b]
            [deps-deploy.deps-deploy :as dd]))

(def lib 'ca.jhuo/cordure)
(def version "0.4.0-SNAPSHOT")
#_ ; alternatively, use MAJOR.MINOR.COMMITS:
(def version (format "1.0.%s" (b/git-count-revs nil)))
(def class-dir "target/classes")

(defn test "Run all the tests." [opts]
  (let [basis    (b/create-basis {:aliases [:test]})
        cmds     (b/java-command
                  {:basis      basis
                    :main      'clojure.main
                    :main-args ["-m" "cognitect.test-runner"]})
        {:keys [exit]} (b/process cmds)]
    (when-not (zero? exit) (throw (ex-info "Tests failed" {}))))
  opts)

(defn- clojure-files [directory]
  (->> (file-seq (io/file directory))
       (filter #(.isFile %))
       (filter #(str/ends-with? (.getName %) ".clj"))
       (sort-by str)))

(defn- read-forms [file]
  (with-open [reader (java.io.PushbackReader. (io/reader file))]
    (loop [forms []]
      (let [form (read {:eof ::eof} reader)]
        (if (= ::eof form)
          forms
          (recur (conj forms form)))))))

(defn- production-namespaces []
  (->> (clojure-files "src")
       (map (comp second first read-forms))
       (filter symbol?)
       vec))

(defn lint "Lint current production and test sources." [opts]
  (let [{:keys [exit]}
        (b/process {:command-args ["clj-kondo" "--lint" "src" "test"]})]
    (when-not (zero? exit)
      (throw (ex-info "clj-kondo failed" {}))))
  opts)

(defn namespace-load "Require every production namespace discovered from src/." [opts]
  (let [namespaces (production-namespaces)
        basis (b/create-basis {})
        expression (str "(doseq [n " (pr-str (list 'quote namespaces))
                        "] (require n))")
        {:keys [exit]}
        (b/process
         (b/java-command {:basis basis
                          :main 'clojure.main
                          :main-args ["-e" expression]}))]
    (when-not (zero? exit)
      (throw (ex-info "Production namespace load failed"
                      {:namespaces namespaces}))))
  opts)

(def ^:private base-core-requires
  '#{clojure.core clojure.edn clojure.set})

(def ^:private allowed-core-requires-by-namespace
  {'ca.jhuo.cordure.functional.runtime
   (into base-core-requires
         '#{ca.jhuo.cordure.functional.compiler
            ca.jhuo.cordure.functional.evaluator
            ca.jhuo.cordure.functional.refold})})

(def ^:private banned-core-symbol-names
  #{"agent" "all-ns" "alter-var-root" "atom" "defonce" "eval"
    "alter" "commute" "compare-and-set!" "deliver" "deref" "dosync"
    "ensure" "find-ns" "flush" "future" "future-call" "load"
    "load-file" "load-string" "locking" "ns-interns" "ns-map"
    "ns-publics" "ns-resolve" "pcalls" "pmap" "pr" "print" "printf"
    "println" "prn" "promise" "rand" "rand-int" "rand-nth"
    "random-sample" "random-uuid" "ref" "ref-set" "requiring-resolve"
    "reset!" "resolve" "send" "send-off" "send-via" "shuffle"
    "shutdown-agents" "slurp" "spit" "swap!" "tap>" "the-ns" "time"
    "volatile!" "vreset!" "vswap!" "with-open"})

(def ^:private forbidden-host-prefixes
  ["java.io." "java.nio." "java.net." "java.lang.Thread"
   "java.lang.ProcessBuilder" "java.lang.Runtime" "java.lang.System"
   "java.util.concurrent."])

(defn- forbidden-core-symbol? [symbol]
  (let [text (str symbol)
        symbol-name (name symbol)
        symbol-namespace (namespace symbol)]
    (or (contains? banned-core-symbol-names symbol-name)
        (some #(str/starts-with? text %) forbidden-host-prefixes)
        (str/starts-with? symbol-name ".")
        (str/ends-with? symbol-name ".")
        (and symbol-namespace
             (Character/isUpperCase ^char (first symbol-namespace)))
        (contains? #{"Thread." "ProcessBuilder." "Runtime/getRuntime" ".exec"}
                   text))))

(defn- namespace-requires [namespace-form]
  (->> (drop 2 namespace-form)
       (filter #(and (seq? %) (= :require (first %))))
       (mapcat rest)
       (map #(if (sequential? %) (first %) %))
       set))

(defn architecture
  "Reject ambient state, I/O, threads, dynamic resolution, and old imports."
  [opts]
  (let [core-files (clojure-files "src/ca/jhuo/cordure/functional")
        violations
        (reduce
         (fn [violations file]
           (let [forms (read-forms file)
                 namespace-form (first forms)
                 namespace-symbol (second namespace-form)
                 requires (namespace-requires namespace-form)
                 imports (->> (drop 2 namespace-form)
                              (filter #(and (seq? %) (= :import (first %))))
                              seq)
                 allowed-requires
                 (get allowed-core-requires-by-namespace
                      namespace-symbol
                      base-core-requires)
                 forbidden-requires (remove allowed-requires requires)
                 symbols (filter symbol? (tree-seq coll? seq forms))
                 forbidden-symbols (filter forbidden-core-symbol? symbols)]
             (cond-> violations
               (seq forbidden-requires)
               (conj {:file (str file)
                      :forbidden-requires (vec forbidden-requires)})

               (seq forbidden-symbols)
               (conj {:file (str file)
                      :forbidden-symbols (vec forbidden-symbols)})

               imports
               (conj {:file (str file)
                      :forbidden-imports true}))))
         []
         core-files)]
    (when-not (and (every? forbidden-core-symbol?
                           '[atom clojure.core/atom swap! clojure.core/reset!
                             compare-and-set! println clojure.core/tap> time
                             rand random-uuid clojure.core/shuffle
                             clojure.core/slurp
                             clojure.core/ns-resolve java.net.Socket.
                             java.lang.Thread. ProcessBuilder. Socket. .connect
                             System/currentTimeMillis
                             java.lang.System/currentTimeMillis
                             java.lang.Runtime/getRuntime
                             java.util.concurrent.Future])
                   (not-any? forbidden-core-symbol?
                             '[map clojure.core/map pr-str clojure.core/pr-str]))
      (throw (ex-info "Functional core architecture gate self-test failed" {})))
    (when (seq violations)
      (throw (ex-info "Functional core architecture gate failed"
                      {:violations violations}))))
  opts)

(defn- pom-template [version]
  [[:description "Small functional kernel for immutable Programs and Contributions."]
   [:url "https://github.com/ca.jhuo/cordure"]
   [:licenses
    [:license
     [:name "Eclipse Public License 2.0"]
     [:url "https://www.eclipse.org/legal/epl-2.0"]]]
   [:developers
    [:developer
     [:name "Huoju"]]]
   [:scm
    [:url "https://github.com/ca.jhuo/cordure"]
    [:connection "scm:git:https://github.com/ca.jhuo/cordure.git"]
    [:developerConnection "scm:git:ssh:git@github.com:ca.jhuo/cordure.git"]
    [:tag (str "v" version)]]])

(defn- jar-opts [opts]
  (assoc opts
          :lib lib   :version version
          :jar-file  (format "target/%s-%s.jar" (name lib) version)
          :basis     (b/create-basis {})
          :class-dir class-dir
          :target    "target"
          :src-dirs  ["src"]
          :pom-data  (pom-template version)))

(defn ci "Run all dynamic gates and build the JAR." [opts]
  (test opts)
  (lint opts)
  (namespace-load opts)
  (architecture opts)
  (b/delete {:path "target"})
  (let [opts (jar-opts opts)]
    (println "\nWriting pom.xml...")
    (b/write-pom opts)
    (println "\nCopying source...")
    (b/copy-dir {:src-dirs ["resources" "src"] :target-dir class-dir})
    (println "\nBuilding JAR..." (:jar-file opts))
    (b/jar opts))
  opts)

(defn install "Install the JAR locally." [opts]
  (let [opts (jar-opts opts)]
    (b/install opts))
  opts)

(defn deploy "Deploy the JAR to Clojars." [opts]
  (let [{:keys [jar-file] :as opts} (jar-opts opts)]
    (dd/deploy {:installer :remote :artifact (b/resolve-path jar-file)
                :pom-file (b/pom-path (select-keys opts [:lib :class-dir]))}))
  opts)
