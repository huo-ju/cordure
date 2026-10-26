(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [[cohort-archive-directory stage-directory archive-directory] *command-line-args*
      cohort-archive (files/path cohort-archive-directory)
      stage (files/path stage-directory)
      archive (files/path archive-directory)
      archived (:files (cohort/read! cohort-archive "artifacts.edn"))
      observed (filterv #(not= "artifacts.edn" (:path %)) (fixture/manifest cohort-archive))
      _ (assert (= archived observed) "Formal cohort archive changed")
      read-json #(json/read-str (slurp (str (.resolve stage %))))
      validation (read-json "validation.json")
      application (read-json "application-validation.json")
      _ (assert (and (= "applied" (get application "mode"))
                     (true? (get application "main-source-matches?"))
                     (= (get application "followup-source-sha256")
                        (get validation "tested_source_sha256"))))
      _ (assert (= [0 0 0] (mapv #(get-in validation ["harness" %])
                                 ["failures" "errors" "exit_code"])))
      _ (assert (= [0 0 0] (mapv #(get-in validation ["lint" %])
                                 ["errors" "warnings" "exit_code"])))
      tested-source (cohort/source-manifest (.resolve stage "worktree"))
      _ (assert (= (files/digest tested-source) (get validation "tested_source_sha256")))
      _ (assert (= tested-source (cohort/source-manifest "..")))
      paths ["exec-temp-lifetime.patch" "provenance.json" "copy-validation.json"
             "post-regression-validation.json" "application-validation.json"
             "validation.json" "regression-harness.log" "lint.log" "verify_fix.clj"
             "capture_trigger.clj" "trigger-evidence.json" "finalize_followup.clj"]]
  (assert (not (cohort/exists? archive)) "Follow-up archive already exists")
  (fixture/copy-files! stage archive (mapv #(hash-map :path %) paths))
  (fixture/copy-files! (.resolve stage "worktree") (.resolve archive "source")
                       [{:path "harness/src/ca/jhuo/harness/coding.clj"}])
  (cohort/save! archive "artifacts.edn" {:format 1 :files (fixture/manifest archive)})
  (let [expected (:files (cohort/read! archive "artifacts.edn"))
        actual (filterv #(not= "artifacts.edn" (:path %)) (fixture/manifest archive))]
    (assert (= expected actual) "Follow-up archive verification failed")
    (println (json/write-str {:archive (str archive) :verified-files (count actual)
                             :cohort-archive-verified-files (count observed)
                             :source-sha256 (get validation "tested_source_sha256")})))
  (shutdown-agents))
