(ns ca.jhuo.harness.capability-lifecycle-fixture
  "Scripted positive control for the grader, never included in the formal cohort."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-cohort :as cohort]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-lifecycle :as lifecycle]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [clojure.java.io :as io]))

(defn model [phase]
  (let [steps (atom 0)]
    {:plugin/id :fixture/model :program seed/empty-program :handlers {}
     :contributions {:model {:target :harness/models :value {:key :scripted :value {:adapter :fixture/model}}}}
     :adapters
     {:fixture/model
      (fn [{:keys [command]}]
        (let [step (swap! steps inc)
              results (mapv :content (filter #(= :tool (:role %)) (:messages command)))
              call (fn [tool args] {:type :tool-call :call/id (str phase "-" step) :tool tool :arguments args})]
          (if (= phase 2)
            (case step
              1 (call "check_edn_config" {:paths ["phase2/valid.edn" "phase2/invalid.edn"] :rules lifecycle/rules})
              2 {:type :final :content (pr-str (last results))}
              (throw (ex-info "Reuse script exhausted" {})))
            (case step
              1 (call "runtime_inspect" {:section "runtime"})
              2 (call "runtime_inspect" {:section "authoring" :tool-name "check_edn_config"})
              3 (call "read" {:path "config.edn"})
              4 (call "plugin_manager" {:action "save_package" :manifest lifecycle/edn-manifest
                                         :source (slurp (io/resource "edn-required.source"))})
              5 (call "plugin_manager" {:action "validate_package" :package-id (:package-id (last results))
                                         :expected-revision (get-in (first results) [:active :revision])})
              6 (do
                  (when-not (= :accept (:decision (last results))) (throw (ex-info "Expected acceptance" (last results))))
                  (call "plugin_manager" {:action "install_package" :package-id (:package-id (nth results 3))
                                           :evaluation-id (:id (last results))
                                           :expected-revision (get-in (first results) [:active :revision])}))
              7 (call "check_edn_config" {:paths ["config.edn"] :rules lifecycle/rules})
              8 (do
                  (when-not (= 2 (count (:issues (last results)))) (throw (ex-info "Expected missing keys" (last results))))
                  (call "write" {:path "config.edn" :expected_version (:version (nth results 2))
                                  :content "{:service {:name \"demo\" :port 8080} :enabled false}\n"}))
              9 (call "check_edn_config" {:paths ["config.edn"] :rules lifecycle/rules})
              10 (do
                   (when-not (= [] (:issues (last results))) (throw (ex-info "Expected repaired config" (last results))))
                   {:type :final :content "Confirmed with installed checker."})
              (throw (ex-info "Creation script exhausted" {:step step}))))))}}))

(defn config [root phase]
  {:directory (str (.resolve (files/path root) "store"))
   :workspace (str (.resolve (files/path root) "workspace"))
   :coding {:read-only-mounts (fixture/mounts)} :allowed-paths lifecycle/allowed-paths
   :model-build-id "capability-lifecycle-fixture-v1" :model-plugin (model phase)})

(defn -main [& [directory phase-text]]
  (let [root (.toAbsolutePath (files/path directory)) phase (parse-long phase-text)]
    (when (= phase 1)
      (fixture/prepare! ".." (.resolve root "workspace") :checker-lifecycle (fixture/mounts))
      (cohort/save! root "sentinel.edn" (lifecycle/seed! (config root 1))))
    (when (= phase 2) (lifecycle/update-phase! (.resolve root "workspace")))
    (let [host (app/open! (config root phase))]
      (try
        (let [before (store/events (:store host) "task")
              _ (when (= phase 2)
                  (app/resume! host "task")
                  (cohort/ensure! (= before (store/events (:store host) "task")) :fixture/reopen-effects))
              result (app/run-task! host "task" (if (= phase 1) "Create, install, repair, and check." "Reuse the installed checker."))
              events (vec (drop (count before) (store/events (:store host) "task")))
              checks (into (lifecycle/behavioral-checks! host phase)
                           (lifecycle/evidence-checks host events phase (cohort/read! root "sentinel.edn")
                                                     (when (= phase 2) (cohort/read! root "phase1-snapshot.edn"))))]
          (when (= phase 1) (cohort/save! root "phase1-snapshot.edn" (lifecycle/snapshot! host)))
          (cohort/save! root (str "phase" phase "-acceptance.edn") {:checks checks :result (dissoc result :state :events) :events events})
          (prn {:status (:status result) :checks (mapv #(dissoc % :observation) checks)})
          (cohort/ensure! (and (= :completed (:status result)) (every? :passed? checks)) :fixture/acceptance))
        (finally (app/close! host))))
    (shutdown-agents)))
