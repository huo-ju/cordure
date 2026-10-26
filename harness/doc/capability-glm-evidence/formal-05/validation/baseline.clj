(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])
(let [[mode control repository] *command-line-args*
      now {:repository (str (.toRealPath (files/path repository) (make-array java.nio.file.LinkOption 0)))
           :source (cohort/source-manifest repository) :toolchain (cohort/toolchain)}]
  (case mode
    "freeze" (cohort/save! control "baseline.edn" now)
    "verify" (assert (= now (cohort/read! control "baseline.edn"))))
  (println (json/write-str {:mode mode :source-files (count (:source now))
                           :source-sha256 (files/digest (:source now)) :toolchain (:toolchain now)})))
(shutdown-agents)
