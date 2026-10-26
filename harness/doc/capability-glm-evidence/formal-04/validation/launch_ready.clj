(require '[ca.jhuo.harness.app :as app]
         '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json]
         '[clojure.string :as str])

(let [[directory control] *command-line-args*
      root (files/path directory)
      protocol (cohort/read! root "protocol.edn")
      planned (:planned-runs protocol)
      _ (cohort/verify-protocol! protocol)
      _ (assert (= 18 (count planned) (count (set planned))))
      _ (assert (= "GLM-5.3-Flash-EXL3" (get-in protocol [:provider :model])))
      _ (assert (= "http://200.110.0.21:8888/v1" (get-in protocol [:provider :base-url])))
      _ (assert (nil? (get-in protocol [:run-profile :wall-time-ms])))
      _ (assert (= {:max-model-requests nil :max-candidates nil :task-timeout-ms nil :model-timeout-ms nil}
                   (get-in protocol [:run-profile :limits])))
      snapshots
      (mapv
       (fn [{:keys [case/id repetition]}]
         (let [run-root (.resolve root (str (name id) "/" repetition))
               project (cohort/read! run-root "workspace-before.edn")
               config (cohort/read! run-root "host-config.edn")
               before (:before project)
               _ (assert (= before (fixture/manifest (:root project))))
               _ (assert (not (cohort/exists? (.resolve run-root "run-start.edn"))))
               _ (assert (= (:provider protocol) (:provider config)))
               _ (assert (= (get-in protocol [:toolchain :rg :path]) (get-in config [:coding :rg])))
               _ (assert (not-any? #(or (str/includes? (:path %) "capability_grader")
                                        (str/includes? (:path %) "deepseek.env")
                                        (str/starts-with? (:path %) "harness/dev/")) before))
               host (app/open! config)]
           (try
             (let [s (:store host)
                   packages (store/records s :packages)
                   events (map (comp files/decode :data) (store/query s "SELECT data FROM events" []))]
               (assert (not-any? #(= :model/requested (:event/type %)) events))
               (assert (= (get-in config [:coding :rg]) (get-in host [:config :coding :rg])))
               (assert (= (if (= id :checker-lifecycle) 1 0) (count packages)))
               (when (= id :checker-lifecycle)
                 (assert (= "check_namespace_dependencies" (get-in (first packages) [:manifest :tool-name]))))
               {:case/id id :repetition repetition :manifest before
                :host-config-sha256 (files/sha256-file (.resolve run-root "host-config.edn"))
                :resolved-rg (get-in host [:config :coding :rg])
                :installation-revision (:revision (store/active-installation s))})
             (finally (app/close! host))))) planned)
      _ (doseq [[_ runs] (group-by :case/id snapshots)] (assert (apply = (map :manifest runs))))
      _ (cohort/verify-protocol! protocol)
      result {:ready? true :at (str (java.time.Instant/now)) :planned-runs planned
              :source-files (count (:host-source protocol))
              :source-sha256 (files/digest (:host-source protocol))
              :protocol-sha256 (files/sha256-file (.resolve root "protocol.edn"))
              :launch-script-sha256 (files/sha256-file (.resolve (files/path control) "controller.py"))
              :toolchain (:toolchain protocol) :parallel-jobs 3 :model-calls-before-launch 0
              :same-baseline-per-case true :all-candidates-unstarted true
              :all-stores-opened-in-launch-environment true
              :runs (mapv #(dissoc % :manifest) snapshots)}]
  (cohort/save! root "launch-ready.edn" result)
  (fixture/write! root "launch-ready.json" (str (json/write-str result :escape-slash false) "\n"))
  (println (json/write-str (dissoc result :planned-runs :runs) :escape-slash false)))
(shutdown-agents)
