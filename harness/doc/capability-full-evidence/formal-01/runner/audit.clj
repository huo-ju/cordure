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

(let [[directory export-directory] *command-line-args*
      root (files/path directory) archive (files/path export-directory)
      protocol (cohort/read! root "protocol.edn")
      _ (cohort/verify-protocol! protocol)
      planned (:planned-runs protocol)
      observations
      (mapv (fn [{:keys [case/id repetition]}]
              (let [run-root (.resolve root (str (name id) "/" repetition))
                    summary (cohort/read! run-root "summary.edn")
                    events (cohort/read! run-root "events.edn")
                    audit
                    (with-open [s (store/open! (.resolve run-root "store"))]
                      (let [saved (store/events s "task")
                            pending (store/query s "SELECT id,session_id,status FROM commands WHERE status!='settled'" [])
                            state (agent/replay nil saved)
                            integrity (store/query s "PRAGMA integrity_check" [])
                            sessions (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" [])
                            _ (doseq [{:keys [session_id]} sessions] (agent/replay nil (store/events s session_id)))
                            usage (pilot/usage saved)]
                        {:event-export-equal? (= saved events)
                         :usage-recomputed-equal? (= usage (:usage summary))
                         :integrity-ok? (= [{:integrity_check "ok"}] integrity)
                         :all-commands-settled? (empty? pending) :pending pending
                         :commands (count (store/query s "SELECT id FROM commands" []))
                         :sessions (count sessions) :event-count (count saved) :state-phase (:phase state)
                         :workspace-frozen? (= (cohort/read! run-root "workspace-after.edn")
                                               (fixture/manifest (.resolve run-root "workspace")))}))
                    identity-ok? (= [id repetition] [(:case/id summary) (:repetition summary)])]
                (cohort/ensure! identity-ok? :audit/run-identity)
                (cohort/ensure! (every? true? (map audit [:event-export-equal? :usage-recomputed-equal? :integrity-ok?
                                                        :all-commands-settled? :workspace-frozen?])) :audit/run-invariant)
                (assoc (compact-summary summary) :audit audit
                       :raw-summary-sha256 (files/sha256-file (.resolve run-root "summary.edn"))))) planned)
      _ (cohort/ensure! (= 18 (count observations) (count (set (map (juxt :case/id :repetition) observations)))) :audit/coverage)
      by-case (mapv (fn [case-id]
                      (let [runs (filter #(= case-id (:case/id %)) observations)
                            passes (count (filter #(= :passed (:outcome %)) runs))]
                        {:case/id case-id :runs (count runs) :passes passes :outcomes (mapv :outcome runs)
                         :threshold-met? (<= 2 passes)})) cohort/case-ids)
      usage (reduce (fn [totals o] (merge-with + totals (select-keys (:usage o)
                                                                    [:requests :responses-with-usage :requests-with-unknown-usage
                                                                     :known-prompt-tokens :known-completion-tokens
                                                                     :known-reasoning-tokens :known-total-tokens :known-cache-hit-tokens])))
                    {} observations)
      result {:formal-cohort true :planned-runs 18 :observed-runs (count observations)
              :source-unchanged? true :all-persistence-audits-passed? true
              :outcomes (frequencies (map :outcome observations)) :cases by-case :usage usage
              :functional-threshold-met? (every? :threshold-met? by-case)
              :infra-gaps? (boolean (some #(#{:infra-error :harness-error :not-run} (:outcome %)) observations))}]
  (cohort/save! root "observations.edn" observations)
  (cohort/save! root "audit.edn" result)
  (fixture/write! root "audit.json" (str (json/write-str result :escape-slash false) "\n"))
  (cohort/save! archive "protocol.edn" protocol)
  (cohort/save! archive "preflight.edn" (cohort/read! root "preflight.edn"))
  (cohort/save! archive "audit.edn" result)
  (cohort/save! archive "observations.edn" observations)
  (cohort/save! archive "launch-ready.edn" (cohort/read! root "launch-ready.edn"))
  (fixture/copy-files! (.resolve root "host-source") (.resolve archive "host-source") (:host-source protocol))
  (doseq [case-id cohort/case-ids]
    (let [run-root (.resolve root (str (name case-id) "/1"))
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
          run-root (.resolve root relative)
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
  (fixture/write! archive "runner/launch.py" (slurp "target/capability-full/launch.py"))
  (fixture/write! archive "runner/audit.clj" (slurp "target/capability-full/audit.clj"))
  (fixture/write! archive "runner/launch_ready.clj" (slurp "target/capability-full/launch_ready.clj"))
  (let [preflight (.resolve (files/path (:preflight-directory protocol)) "preflight.edn")]
    (cohort/ensure! (= (cohort/read! root "preflight.edn") (files/decode (slurp (str preflight)))) :audit/preflight-changed))
  (cohort/save! archive "artifacts.edn" {:format 1 :files (fixture/manifest archive)})
  (prn result)
  (shutdown-agents))
