(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.capability-runner :as pilot]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.store :as store]
         '[clojure.data.json :as json])

(defn compact-phase [phase]
  (update phase :result #(select-keys % [:status :reason :reply :turns :activation :exception])))

(defn compact-summary [summary]
  (cond-> summary (:phases summary) (update :phases #(mapv compact-phase %))))

(defn execution-root [root supplement case-id repetition]
  (.resolve (if (and supplement (= case-id :checker-lifecycle)) supplement root)
            (str (name case-id) "/" repetition)))

(let [[directory export-directory control-directory] *command-line-args*
      lifecycle-directory nil
      root (files/path directory) archive (files/path export-directory)
      supplement (when lifecycle-directory (files/path lifecycle-directory))
      protocol (cohort/read! root "protocol.edn")
      ready (cohort/read! root "launch-ready.edn")
      control (files/path control-directory)
      launch-environment (json/read-str (slurp (str (.resolve control "launch-environment.json"))) :key-fn keyword)
      final-environment (json/read-str (slurp (str (.resolve control "environment-final.json"))) :key-fn keyword)
      _ (cohort/ensure! (and (:matches_initial final-environment)
                             (= (:fingerprint launch-environment) (:fingerprint final-environment)))
                        :audit/launch-environment)
      _ (doseq [entry (get-in launch-environment [:fingerprint :tools])]
          (cohort/ensure! (= (:sha256 entry) (files/sha256-file (files/path (:resolved_path entry))))
                           :audit/launcher-executable))
      _ (cohort/verify-protocol! protocol)
      _ (when supplement
          (cohort/ensure! (= protocol (cohort/read! supplement "protocol.edn")) :audit/supplement-protocol)
          (doseq [repetition [1 2 3]
                  :let [old-root (execution-root root nil :checker-lifecycle repetition)
                        old (cohort/read! old-root "summary.edn")]]
            (cohort/ensure! (and (= :harness-error (:outcome old)) (= 0 (get-in old [:usage :requests]))
                                 (empty? (cohort/read! old-root "events.edn"))) :audit/supplement-replaces-only-pre-model-errors)
            (with-open [s (store/open! (.resolve old-root "store"))]
              (cohort/ensure! (and (= [{:integrity_check "ok"}] (store/query s "PRAGMA integrity_check" []))
                                   (empty? (store/events s "task"))
                                   (empty? (store/query s "SELECT id FROM commands WHERE status!='settled'" [])))
                             :audit/original-environment-error-store))))
      planned (:planned-runs protocol)
      observations
      (mapv (fn [{:keys [case/id repetition]}]
              (let [run-root (execution-root root supplement id repetition)
                    summary (cohort/read! run-root "summary.edn")
                    run-config (cohort/read! run-root "host-config.edn")
                    prepared (first (filter #(= [id repetition] [(:case/id %) (:repetition %)]) (:runs ready)))
                    events (cohort/read! run-root "events.edn")
                    audit
                    (with-open [s (store/open! (.resolve run-root "store"))]
                      (let [saved (store/events s "task")
                            pending (store/query s "SELECT id,session_id,status FROM commands WHERE status!='settled'" [])
                            state (agent/replay nil saved)
                            integrity (store/query s "PRAGMA integrity_check" [])
                            sessions (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" [])
                            _ (doseq [{:keys [session_id]} sessions] (agent/replay nil (store/events s session_id)))
                            usage (pilot/usage saved)
                            starts (filter #(= :turn/start (:event/type %)) saved)
                            requested (filter #(= :model/requested (:event/type %)) saved)]
                        {:event-export-equal? (= saved events)
                         :host-config-frozen? (= (:host-config-sha256 prepared)
                                                (files/sha256-file (.resolve run-root "host-config.edn")))
                         :toolchain-pinned? (= (get-in protocol [:toolchain :rg :path])
                                               (get-in run-config [:coding :rg])
                                               (get-in (store/active-installation s) [:config :coding :rg]))
                         :unlimited-budgets-preserved? (and (seq starts)
                                                           (nil? (:deadline-ms (cohort/read! run-root "run-start.edn")))
                                                           (every? #(and (nil? (:deadline-ms %))
                                                                         (= (get-in protocol [:run-profile :limits])
                                                                            (select-keys (:limits %) [:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms]))) starts))
                         :configured-model-used? (and (seq requested)
                                                      (every? #(and (= (get-in protocol [:provider :model])
                                                                       (get-in % [:command :provider/request :body :model]))
                                                                    (= (str (get-in protocol [:provider :base-url]) "/chat/completions")
                                                                       (get-in % [:command :provider/request :url]))) requested))
                         :no-output-token-cap? (every? #(not (contains? (get-in % [:command :provider/request :body]) :max_tokens)) requested)
                         :usage-recomputed-equal? (= usage (:usage summary))
                         :integrity-ok? (= [{:integrity_check "ok"}] integrity)
                         :all-commands-settled? (empty? pending) :pending pending
                         :commands (count (store/query s "SELECT id FROM commands" []))
                         :sessions (count sessions) :event-count (count saved) :state-phase (:phase state)
                         :workspace-frozen? (= (cohort/read! run-root "workspace-after.edn")
                                               (fixture/manifest (.resolve run-root "workspace")))}))
                    identity-ok? (= [id repetition] [(:case/id summary) (:repetition summary)])]
                (cohort/ensure! identity-ok? :audit/run-identity)
                (cohort/ensure! (every? true? (map audit [:host-config-frozen? :toolchain-pinned? :event-export-equal? :usage-recomputed-equal? :integrity-ok?
                                                        :all-commands-settled? :workspace-frozen? :unlimited-budgets-preserved? :configured-model-used? :no-output-token-cap?])) :audit/run-invariant)
                (assoc (compact-summary summary) :audit audit
                       :execution-directory (str run-root)
                       :execution-kind (if (and supplement (= id :checker-lifecycle)) :environment-corrected-supplement :cohort)
                       :raw-summary-sha256 (files/sha256-file (.resolve run-root "summary.edn"))))) planned)
      _ (cohort/ensure! (= 18 (count observations) (count (set (map (juxt :case/id :repetition) observations)))) :audit/coverage)
      by-case (mapv (fn [case-id]
                      (let [runs (filter #(= case-id (:case/id %)) observations)
                            passes (count (filter #(= :passed (:outcome %)) runs))]
                        {:case/id case-id :runs (count runs) :passes passes :outcomes (mapv :outcome runs)
                         :threshold-met? (<= 2 passes)})) cohort/case-ids)
      usage (reduce (fn [totals o] (merge-with (fn [a b] (when (or (some? a) (some? b)) (+ (or a 0) (or b 0)))) totals (select-keys (:usage o)
                                                                    [:requests :responses-with-usage :requests-with-unknown-usage
                                                                     :known-prompt-tokens :known-completion-tokens
                                                                     :known-reasoning-tokens :known-total-tokens :known-cache-hit-tokens])))
                    {} observations)
      primary-outcomes (frequencies (map (fn [{:keys [case/id repetition]}]
                                          (:outcome (cohort/read! (execution-root root nil id repetition) "summary.edn"))) planned))
      external-interruption? (cohort/exists? (.resolve root "interruption-01/interruption.edn"))
      recovered? (boolean (or supplement external-interruption?))
      selected-infra-gaps? (boolean (some #(#{:infra-error :harness-error :not-run} (:outcome %)) observations))
      original-infra-gaps? (boolean (some #(pos? (get primary-outcomes % 0)) [:infra-error :harness-error :not-run]))
      functional-threshold? (every? :threshold-met? by-case)
      result {:formal-cohort true :planned-runs 18 :observed-runs (count observations)
              :result-population (if recovered? :completed-outcomes-with-documented-recovery :original-cohort)
              :uninterrupted-first-attempt-cohort? (not recovered?)
              :result-selection {:primary-directory directory :lifecycle-supplement-directory lifecycle-directory
                                 :primary-outcomes primary-outcomes
                                 :supplement-runs (if supplement 3 0)
                                 :original-pre-model-errors-preserved? (boolean supplement)
                                 :external-interruption-record (when external-interruption? "interruption-01/interruption.edn")}
              :source-unchanged? true :all-persistence-audits-passed? true
              :launch-environment-unchanged? true :toolchain (:toolchain protocol)
              :outcomes (frequencies (map :outcome observations)) :cases by-case
              :usage (assoc usage :requests-with-unknown-token-fields
                            (apply merge-with + (map #(get-in % [:usage :requests-with-unknown-token-fields]) observations)))
              :functional-threshold-met? functional-threshold?
              :selected-results-infra-gaps? selected-infra-gaps?
              :original-cohort-infra-gaps? original-infra-gaps?
              :infra-gaps? (or selected-infra-gaps? original-infra-gaps?)
              :strict-full-acceptance? (and functional-threshold? (not recovered?)
                                            (not selected-infra-gaps?) (not original-infra-gaps?))}]
  (cohort/save! root "observations.edn" observations)
  (cohort/save! root "audit.edn" result)
  (fixture/write! root "audit.json" (str (json/write-str result :escape-slash false) "\n"))
  (cohort/save! archive "protocol.edn" protocol)
  (cohort/save! archive "run-profile.edn" (:run-profile protocol))
  (cohort/save! archive "preflight.edn" (cohort/read! root "preflight.edn"))
  (cohort/save! archive "audit.edn" result)
  (fixture/write! archive "audit.json" (str (json/write-str result :escape-slash false) "\n"))
  (fixture/write! archive "observations.json" (str (json/write-str observations :escape-slash false) "\n"))
  (cohort/save! archive "observations.edn" observations)
  (cohort/save! archive "launch-ready.edn" (cohort/read! root "launch-ready.edn"))
  (fixture/copy-files! (.resolve root "host-source") (.resolve archive "host-source") (:host-source protocol))
  (doseq [case-id cohort/case-ids]
    (let [run-root (execution-root root supplement case-id 1)
          project (cohort/read! run-root "workspace-before.edn")
          destination (.resolve archive (str "baselines/" (name case-id)))]
      (doseq [{:keys [path sha256 executable]} (:before project)]
        (let [content (fixture/git! (:root project) "show" (str "HEAD:" path))]
          (cohort/ensure! (= sha256 (files/sha256 content)) :audit/baseline-git-object)
          (fixture/write! destination path content)
          (.setExecutable (.toFile (.resolve destination path)) (boolean executable) false)))
      (cohort/ensure! (= (:before project) (fixture/manifest destination)) :audit/exported-baseline)))
  (doseq [{:keys [case/id repetition]} planned]
    (let [relative (str (name id) "/" repetition)
          run-root (execution-root root supplement id repetition)
          files (filter #(cohort/exists? (.resolve run-root %))
                        ["changes.patch" "workspace-before.edn" "workspace-after.edn" "run-start.edn"
                         "phase-1-process.edn" "phase-2-process.edn" "launcher-result.json" "runner-error.edn"])]
      (fixture/copy-files! run-root (.resolve archive relative) (mapv #(hash-map :path %) files))
      (cohort/save! (.resolve archive relative) "summary.edn"
                    (assoc (compact-summary (cohort/read! run-root "summary.edn"))
                           :raw-summary-sha256 (files/sha256-file (.resolve run-root "summary.edn"))))
      (doseq [name ["phase-1-acceptance.edn" "phase-2-acceptance.edn"]
              :when (cohort/exists? (.resolve run-root name))]
        (cohort/save! (.resolve archive relative) name
                      (assoc (compact-phase (cohort/read! run-root name))
                             :raw-acceptance-sha256 (files/sha256-file (.resolve run-root name)))))))
  (doseq [filename ["capability_cohort.clj" "capability_fixtures.clj" "capability_grader.clj"
                    "capability_lifecycle.clj" "capability_query.clj" "capability_runner.clj"]]
    (fixture/write! archive (str "runner/" filename)
                    (slurp (str (.resolve root (str "host-source/harness/dev/ca/jhuo/harness/" filename))))))
  (fixture/write! archive "runner/controller.py" (slurp (str (.resolve control "controller.py"))))
  (fixture/write! archive "runner/audit.clj" (slurp (str (.resolve control "audit.clj"))))
  (fixture/write! archive "runner/launch_ready.clj" (slurp (str (.resolve control "launch_ready.clj"))))
  (let [preflight (.resolve (files/path (:preflight-directory protocol)) "preflight.edn")]
    (cohort/ensure! (= (cohort/read! root "preflight.edn") (files/decode (slurp (str preflight)))) :audit/preflight-changed))
  (cohort/save! archive "artifacts.edn" {:format 1 :files (fixture/manifest archive)})
  (prn result)
  (shutdown-agents))
