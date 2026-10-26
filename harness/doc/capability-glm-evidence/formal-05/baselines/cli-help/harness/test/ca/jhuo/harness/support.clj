(ns ca.jhuo.harness.support
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn temp-dir [] (Files/createTempDirectory "cordure-p2-test-" (make-array FileAttribute 0)))

(def manifest
  {:format 1 :plugin-id "checker/dependencies" :kind "pure-checker"
   :tool-name "check_namespace_dependencies" :description "Check namespace dependency rules."
   :entry "plugin/check" :capabilities ["direct"]})

(defn error-data [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))
