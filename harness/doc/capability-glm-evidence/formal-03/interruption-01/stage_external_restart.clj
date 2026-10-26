(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.capability-runner :as pilot]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager] '[java.time Instant])

(defn rows [connection sql decode?]
  (with-open [s (.prepareStatement connection sql) r (.executeQuery s)]
    (loop [xs []]
      (if (.next r)
        (recur (conj xs (if decode? (files/decode (.getString r 1)) (.getString r 1))))
        xs))))

(let [[directory export-directory] *command-line-args*
      root (files/path directory) archive (files/path export-directory)
      protocol (cohort/read! root "protocol.edn")
      _ (cohort/verify-protocol! protocol)
      metadata (.resolve root "interruption-01")
      staging (.resolve root "replacement-staging-01")
      _ (cohort/ensure! (and (not (cohort/exists? metadata)) (not (cohort/exists? staging))
                            (not (cohort/exists? archive))) :restart/already-staged)
      completed (vec (for [{:keys [case/id repetition]} (:planned-runs protocol)
                           :let [run (.resolve root (str (name id) "/" repetition))]
                           :when (cohort/exists? (.resolve run "summary.edn"))]
                       {:case/id id :repetition repetition
                        :outcome (:outcome (cohort/read! run "summary.edn"))
                        :summary-sha256 (files/sha256-file (.resolve run "summary.edn"))
                        :events-sha256 (files/sha256-file (.resolve run "events.edn"))
                        :workspace-after-sha256 (files/sha256-file (.resolve run "workspace-after.edn"))}))
      _ (cohort/ensure! (and (= 9 (count completed)) (every? #(= :passed (:outcome %)) completed)) :restart/completed-coverage)
      observations
      (mapv
       (fn [repetition]
         (let [run (.resolve root (str "long-log-repair/" repetition))
               destination (.resolve archive (str "long-log-repair/" repetition))
               replacement (.resolve staging (str "long-log-repair/" repetition))
               before (cohort/read! run "workspace-before.edn")
               _ (cohort/ensure! (and (cohort/exists? (.resolve run "run-start.edn"))
                                     (not (cohort/exists? (.resolve run "summary.edn")))
                                     (not (cohort/exists? (.resolve run "phase-1.edn")))
                                     (not (cohort/exists? (.resolve run "phase-1-snapshots.edn")))) :restart/unexpected-phase)
               audit
               (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:file:" (.resolve run "store/harness.sqlite") "?mode=ro"))]
                 (let [events (rows c "SELECT data FROM events WHERE session_id='task' ORDER BY rowid" true)
                       pending (rows c "SELECT data FROM commands WHERE status!='settled' ORDER BY id" true)
                       integrity (rows c "PRAGMA integrity_check" false)
                       state (agent/replay nil events)
                       starts (filter #(= :turn/start (:event/type %)) events)
                       requested (filter #(= :model/requested (:event/type %)) events)]
                   (cohort/ensure! (and (= ["ok"] integrity) (= 1 (count pending))
                                         (every? #(= :model/request (:command/type %)) pending)
                                         (seq starts)
                                         (nil? (:deadline-ms (cohort/read! run "run-start.edn")))
                                         (every? #(and (nil? (:deadline-ms %))
                                                       (= (get-in protocol [:run-profile :limits])
                                                          (select-keys (:limits %) [:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms]))) starts)
                                         (every? #(and (= (get-in protocol [:provider :model]) (get-in % [:command :provider/request :body :model]))
                                                       (= (str (get-in protocol [:provider :base-url]) "/chat/completions") (get-in % [:command :provider/request :url]))
                                                       (not (contains? (get-in % [:command :provider/request :body]) :max_tokens))) requested)) :restart/invalid-store)
                   {:case/id :long-log-repair :repetition repetition :disposition :external-interruption
                    :integrity-ok? true :replay-ok? true :source-unchanged? true
                    :no-budget-or-token-cap? true :state-phase (:phase state)
                    :events (count events) :events-sha256 (files/digest events)
                    :pending-model-requests (mapv #(select-keys % [:command/id :request/id :attempt]) pending)
                    :usage (pilot/usage events)
                    :phase-snapshots-persisted? false}))
               manifest (fixture/manifest (.resolve run "workspace"))
               project (fixture/prepare! (:repository protocol) (.resolve replacement "workspace")
                                         :long-log-repair (mapv #(select-keys % [:source :target]) (:mounts protocol)))]
           (cohort/ensure! (= (:before before) (:before project)) :restart/baseline-changed)
           (fixture/copy-files! run replacement [{:path "workspace-before.edn"} {:path "host-config.edn"}])
           (fixture/copy-files! run destination [{:path "workspace-before.edn"} {:path "host-config.edn"} {:path "run-start.edn"}])
           (fixture/copy-files! (.resolve run "workspace") (.resolve destination "workspace-snapshot") manifest)
           (cohort/save! destination "workspace-at-interruption.edn" manifest)
           (cohort/save! destination "observation.edn" audit)
           (cohort/save! run "external-interruption-audit.edn" audit)
           (cohort/save! run "workspace-at-interruption.edn" manifest)
           (cohort/emit! {:phase :replacement-staged :case/id :long-log-repair :repetition repetition :baseline-equal? true})
           audit)) [1 2 3])
      result {:at (str (Instant/now)) :reason :execution-environment-interruption
              :evidence "Previous monitoring call was aborted; original launcher and task JVMs are absent. The exact termination cause is not established."
              :decision :restart-three-unfinished-runs-from-identical-baselines
              :reason-for-fresh-runs :phase-validation-snapshots-were-in-memory-and-not-persisted
              :no-model-failure-selection? true :completed-retained completed :interrupted observations
              :unstarted-retained 6 :model-and-source-unchanged? true :limits-unchanged? true}]
  (doseq [destination [metadata archive]]
    (cohort/save! destination "interruption.edn" result)
    (fixture/write! destination "interruption.json" (str (json/write-str result :escape-slash false) "\n")))
  (fixture/write! archive "stage_external_restart.clj" (slurp "target/capability-glm/stage_external_restart.clj"))
  (prn (select-keys result [:at :decision :unstarted-retained :model-and-source-unchanged? :limits-unchanged?]))
  (shutdown-agents))
