(ns ca.jhuo.harness.identity-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import [java.nio.file Files FileVisitOption LinkOption]))

(defn- fingerprint-in-new-jvm [extra-classpath]
  (let [r (process/run!
           {:argv [(str (System/getProperty "java.home") "/bin/java")
                   "-cp" (str extra-classpath java.io.File/pathSeparator (System/getProperty "java.class.path"))
                   "clojure.main" "-e"
                   "(require '[ca.jhuo.harness.app :as app]) (prn (app/host-build-id \"identity-test\"))"]
            :timeout-ms 30000 :output-bytes 65536})]
    (is (= [:exited 0] ((juxt :status :exit) r)) (:stderr r))
    (files/decode (:stdout r))))

(deftest identity-ignores-extra-resource-directories-but-pins-production-code
  (let [extra (temp-dir)
        package-dir (files/mkdirs! (.resolve extra "ca/jhuo/harness"))
        original (app/host-build-id "identity-test")]
    (files/write-new! (.resolve package-dir "unrelated-demo.clj") "; only an extra dev resource\n")
    (is (= original (fingerprint-in-new-jvm extra)))
    ;; A real production source change must alter identity, without mutating
    ;; the repository while other tests are using it.
    (let [copy (temp-dir)
          root (.getParent (files/path (.toURI (io/resource "ca/jhuo/harness/app.clj"))))
          target (files/mkdirs! (.resolve copy "ca/jhuo/harness"))]
      (with-open [paths (Files/walk root (make-array FileVisitOption 0))]
        (doseq [p (.toList paths)
                :when (and (Files/isRegularFile p (make-array LinkOption 0)) (str/ends-with? (str p) ".clj"))]
          (let [destination (.resolve target (.relativize root p))]
            (files/mkdirs! (.getParent destination))
            (files/write-new! destination
                              (str (Files/readString p)
                                   (when (= "agent.clj" (str (.getFileName p))) "\n; changed production artifact\n"))))))
      (is (not= original (fingerprint-in-new-jvm copy))))))
