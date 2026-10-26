(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [[stage-directory archive-directory formal-directory] *command-line-args*
      stage (files/path stage-directory)
      archive (files/path archive-directory)
      formal (files/path formal-directory)
      read-json #(json/read-str (slurp (str (.resolve stage %))))
      validation (read-json "validation.json")
      application (read-json "application-validation.json")
      formal-files (:files (cohort/read! formal "artifacts.edn"))
      observed-formal (filterv #(not= "artifacts.edn" (:path %)) (fixture/manifest formal))
      _ (assert (= formal-files observed-formal) "Formal cohort archive changed")
      _ (assert (= (files/sha256-file (.resolve formal "artifacts.edn"))
                   (get-in application ["formal_archive_verification" "manifest-sha256"])))
      _ (assert (and (true? (get application "applied_to_main"))
                     (true? (get application "source_matches_validated_copy"))
                     (true? (get application "formal_archive_unchanged"))))
      _ (assert (= [0 0 0] (mapv #(get validation %) ["failures" "errors" "exit"])))
      source (cohort/source-manifest (.resolve stage "workspace"))
      _ (assert (= source (cohort/source-manifest "..")))
      _ (assert (= (files/digest source) (get validation "source_sha256")
                   (get application "source_sha256")))
      paths ["grader-diagnostic-fix.patch" "initial-source-identity.json"
             "lint-harness.json" "regression-before-fix.json" "regression-before-fix.log"
             "regression-harness-result.json" "regression-harness.log"
             "saved-observation-recheck.json" "recheck_saved_observations.clj"
             "source-before-validation.json" "source-after-validation.json"
             "source-before-application.json" "source-after-application.json"
             "validation.json" "application-validation.json" "source_identity.clj"
             "validate_copy.py" "apply_validated_fix.py" "finalize_followup.clj"
             "controller.log"]]
  (assert (not (cohort/exists? archive)) "Follow-up archive already exists")
  (fixture/copy-files! stage archive (mapv #(hash-map :path %) paths))
  (fixture/copy-files!
   (.resolve stage "workspace") (.resolve archive "source")
   [{:path "harness/dev/ca/jhuo/harness/capability_grader.clj"}
    {:path "harness/integration/ca/jhuo/harness/capability_grader_integration_test.clj"}])
  (cohort/save! archive "artifacts.edn" {:format 1 :files (fixture/manifest archive)})
  (let [expected (:files (cohort/read! archive "artifacts.edn"))
        actual (filterv #(not= "artifacts.edn" (:path %)) (fixture/manifest archive))]
    (assert (= expected actual) "Follow-up archive verification failed")
    (println (json/write-str {:archive (str archive) :verified-files (count actual)
                             :manifest-sha256 (files/sha256-file (.resolve archive "artifacts.edn"))
                             :formal-archive-verified-files (count observed-formal)
                             :source-sha256 (get application "source_sha256")}))))
(shutdown-agents)
