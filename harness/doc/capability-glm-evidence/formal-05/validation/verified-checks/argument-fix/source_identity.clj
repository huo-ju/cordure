(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [source (cohort/source-manifest "..")]
  (println (json/write-str {:source-files (count source) :source-sha256 (files/digest source)
                           :files source} :escape-slash false)))
(shutdown-agents)
