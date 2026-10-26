(require '[ca.jhuo.harness.capability-cohort :as c]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json]
         '[clojure.string :as str])
(let [root (files/path (first *command-line-args*))
      p (c/read! root "protocol.edn")
      planned (:planned-runs p)
      _ (c/verify-protocol! p)
      _ (assert (= 18 (count planned) (count (set planned))))
      _ (assert (= "GLM-5.3-Flash-EXL3" (get-in p [:provider :model])))
      _ (assert (nil? (get-in p [:run-profile :wall-time-ms])))
      _ (assert (= {:max-model-requests nil :max-candidates nil :task-timeout-ms nil :model-timeout-ms nil}
                   (get-in p [:run-profile :limits])))
      manifests
      (mapv (fn [{:keys [case/id repetition]}]
              (let [r (.resolve root (str (name id) "/" repetition))
                    project (c/read! r "workspace-before.edn")
                    config (c/read! r "host-config.edn")
                    before (:before project)]
                (assert (= before (fixture/manifest (:root project))))
                (assert (not (c/exists? (.resolve r "run-start.edn"))))
                (assert (= (:provider p) (:provider config)))
                (assert (not-any? #(or (str/includes? (:path %) "capability_grader")
                                      (str/includes? (:path %) "deepseek.env")
                                      (str/starts-with? (:path %) "harness/dev/")) before))
                (when (= id :checker-lifecycle)
                  (with-open [s (store/open! (:directory config))]
                    (let [packages (store/records s :packages)
                          events (map (comp files/decode :data) (store/query s "SELECT data FROM events" []))]
                      (assert (= 1 (count packages)))
                      (assert (= "check_namespace_dependencies" (get-in (first packages) [:manifest :tool-name])))
                      (assert (not-any? #(= :model/requested (:event/type %)) events)))))
                {:case/id id :repetition repetition :manifest before})) planned)
      _ (doseq [[_ runs] (group-by :case/id manifests)] (assert (apply = (map :manifest runs))))
      result {:ready? true :at (str (java.time.Instant/now)) :planned-runs planned
              :source-sha256 (files/digest (:host-source p))
              :protocol-sha256 (files/sha256-file (.resolve root "protocol.edn"))
              :launch-script-sha256 (files/sha256-file (files/path "target/capability-glm/launch.py"))
              :parallel-jobs 3 :model-calls-before-launch 0
              :same-baseline-per-case true :all-candidates-unstarted true}]
  (c/save! root "launch-ready.edn" result)
  (fixture/write! root "launch-ready.json" (str (json/write-str result) "\n"))
  (prn (dissoc result :planned-runs))
  (shutdown-agents))
