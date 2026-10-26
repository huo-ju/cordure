(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(doseq [directory *command-line-args*]
  (let [root (files/path directory)
        expected (:files (cohort/read! root "artifacts.edn"))
        observed (filterv #(not= "artifacts.edn" (:path %)) (fixture/manifest root))]
    (assert (= expected observed) (str "Archive manifest mismatch: " directory))
    (println (json/write-str {:archive directory :verified-files (count observed)
                             :manifest-sha256 (files/sha256-file (.resolve root "artifacts.edn"))}))))
(shutdown-agents)
