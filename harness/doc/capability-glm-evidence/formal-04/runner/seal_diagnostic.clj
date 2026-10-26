(require '[ca.jhuo.harness.agent :as agent]
         '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.capability-runner :as pilot]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])
(import '[java.sql DriverManager])

(defn sql-rows [connection sql decode?]
  (with-open [statement (.prepareStatement connection sql)
              result (.executeQuery statement)]
    (loop [rows []]
      (if (.next result)
        (recur (conj rows (if decode? (files/decode (.getString result 1)) (.getString result 1))))
        rows))))

(defn compact-phase [phase]
  (update phase :result #(select-keys % [:status :reason :reply :turns :activation :exception])))

(defn compact-summary [summary]
  (update summary :phases #(mapv compact-phase %)))

(let [[directory export-directory control-directory] *command-line-args*
      root (files/path directory) archive (files/path export-directory)
      protocol (cohort/read! root "protocol.edn")
      ready (cohort/read! root "launch-ready.edn")
      control (files/path control-directory)
      _ (cohort/verify-protocol! protocol)
      observations
      (mapv
       (fn [{:keys [case/id repetition]}]
         (let [relative (str (name id) "/" repetition)
               run-root (.resolve root relative)
               destination (.resolve archive relative)
               started? (cohort/exists? (.resolve run-root "run-start.edn"))
               completed? (cohort/exists? (.resolve run-root "summary.edn"))
               summary (when completed? (cohort/read! run-root "summary.edn"))
               config (cohort/read! run-root "host-config.edn")
               prepared (first (filter #(= [id repetition] [(:case/id %) (:repetition %)]) (:runs ready)))
               _ (assert (= (:host-config-sha256 prepared) (files/sha256-file (.resolve run-root "host-config.edn"))))
               _ (assert (= (get-in protocol [:toolchain :rg :path]) (get-in config [:coding :rg])))
               observation {:case/id id :repetition repetition
                            :disposition (cond completed? :completed started? :operator-interrupted :else :not-started)}]
           (when started?
             (let [names (filter #(cohort/exists? (.resolve run-root %))
                                 ["run-start.edn" "workspace-before.edn" "workspace-after.edn" "changes.patch"
                                  "phase-1-process.edn" "phase-2-process.edn" "launcher-result.json"])]
               (fixture/copy-files! run-root destination (mapv #(hash-map :path %) names))))
           (when completed?
             (cohort/save! destination "summary.edn"
                           (assoc (compact-summary summary)
                                  :raw-summary-sha256 (files/sha256-file (.resolve run-root "summary.edn"))))
             (doseq [name ["phase-1-acceptance.edn" "phase-2-acceptance.edn"]
                     :when (cohort/exists? (.resolve run-root name))]
               (cohort/save! destination name (compact-phase (cohort/read! run-root name)))))
           (if-not started?
             observation
             (with-open [connection (DriverManager/getConnection
                                     (str "jdbc:sqlite:file:" (.resolve run-root "store/harness.sqlite") "?mode=ro"))]
               (let [events (sql-rows connection "SELECT data FROM events WHERE session_id='task' ORDER BY rowid" true)
                     pending (sql-rows connection "SELECT id FROM commands WHERE session_id='task' AND status!='settled' ORDER BY id" false)
                     integrity (sql-rows connection "PRAGMA integrity_check" false)
                     state (agent/replay nil events)
                     usage (pilot/usage events)
                     starts (filter #(= :turn/start (:event/type %)) events)
                     requests (filter #(= :model/requested (:event/type %)) events)
                     errors (frequencies (keep #(when (= :tool/result (:event/type %))
                                                  (get-in % [:result :error :code])) events))
                     audit {:integrity-ok? (= ["ok"] integrity) :replay-ok? true
                            :state-phase (:phase state) :event-count (count events)
                            :event-data-sha256 (files/digest events)
                            :pending pending :all-commands-settled? (empty? pending)
                            :only-model-requests-pending? (every? #(.endsWith ^String % "/request") pending)
                            :unlimited-budgets-preserved?
                            (and (seq starts) (nil? (:deadline-ms (cohort/read! run-root "run-start.edn")))
                                 (every? #(and (nil? (:deadline-ms %))
                                               (= (get-in protocol [:run-profile :limits])
                                                  (select-keys (:limits %) [:max-model-requests :max-candidates :task-timeout-ms :model-timeout-ms]))) starts))
                            :configured-model-used?
                            (and (seq requests)
                                 (every? #(and (= (get-in protocol [:provider :model])
                                                  (get-in % [:command :provider/request :body :model]))
                                               (= (str (get-in protocol [:provider :base-url]) "/chat/completions")
                                                  (get-in % [:command :provider/request :url]))) requests))
                            :no-output-token-cap? (every? #(not (contains? (get-in % [:command :provider/request :body]) :max_tokens)) requests)}]
                 (cohort/ensure! (every? true? (map audit [:integrity-ok? :replay-ok? :only-model-requests-pending?
                                                          :unlimited-budgets-preserved? :configured-model-used? :no-output-token-cap?]))
                                 :diagnostic/invalid-run)
                 (when completed?
                   (cohort/ensure! (and (empty? pending) (= events (cohort/read! run-root "events.edn"))
                                        (= usage (:usage summary))) :diagnostic/completed-run-changed))
                 (when-not completed?
                   (let [workspace (.resolve run-root "workspace") manifest (fixture/manifest workspace)]
                     (cohort/save! destination "diagnostic-workspace.edn" manifest)
                     (fixture/copy-files! workspace (.resolve destination "workspace-snapshot") manifest)
                     (fixture/write! destination "diagnostic-tracked-changes.patch"
                                     (fixture/git! workspace "diff" "--no-ext-diff" "--binary" "HEAD"))))
                 (let [result (cond-> (assoc observation :audit audit :usage usage :tool-errors errors)
                                completed? (assoc :outcome (:outcome summary)))]
                   (cohort/save! destination "diagnostic-observation.edn" result)
                   result)))))) (:planned-runs protocol))
      started (filter :usage observations)
      fields [:requests :responses-with-usage :requests-with-unknown-usage :known-prompt-tokens
              :known-completion-tokens :known-reasoning-tokens :known-total-tokens :known-cache-hit-tokens]
      usage (reduce (fn [a b] (merge-with (fn [x y] (when (or (some? x) (some? y)) (+ (or x 0) (or y 0)))) a b))
                    {} (map #(select-keys (:usage %) fields) started))
      result {:formal-cohort-complete? false :status :operator-interrupted-diagnostic-cohort
              :planned-runs 18 :source-unchanged? true
              :strict-full-acceptance? false
              :reason :launcher-expanded-arguments-before-isolation
              :known-launcher-contract-defect? true
              :host-configs-and-toolchain-pinned? true
              :dispositions (frequencies (map :disposition observations))
              :completed-outcomes (frequencies (keep :outcome observations))
              :usage (assoc usage :requests-with-unknown-token-fields
                            (apply merge-with + (map #(get-in % [:usage :requests-with-unknown-token-fields]) started)))
              :pending-requests-preserved (reduce + (map #(count (get-in % [:audit :pending])) started))
              :next-cohort "formal-05"}]
  (cohort/ensure! (= 18 (count observations) (count (set (map (juxt :case/id :repetition) observations)))) :diagnostic/coverage)
  (doseq [name ["protocol.edn" "preflight.edn" "launch-ready.edn"]]
    (cohort/save! archive name (cohort/read! root name)))
  (cohort/save! archive "run-profile.edn" (:run-profile protocol))
  (fixture/copy-files! root archive [{:path "diagnostic-interruption.json"} {:path "interruption-integrity.json"}])
  (fixture/copy-files! (.resolve root "host-source") (.resolve archive "host-source") (:host-source protocol))
  (doseq [case-id cohort/case-ids]
    (let [project (cohort/read! (.resolve root (str (name case-id) "/1")) "workspace-before.edn")
          destination (.resolve archive (str "baselines/" (name case-id)))]
      (doseq [{:keys [path sha256 executable]} (:before project)]
        (let [content (fixture/git! (:root project) "show" (str "HEAD:" path))]
          (cohort/ensure! (= sha256 (files/sha256 content)) :diagnostic/baseline-changed)
          (fixture/write! destination path content)
          (.setExecutable (.toFile (.resolve destination path)) (boolean executable) false)))
      (cohort/ensure! (= (:before project) (fixture/manifest destination)) :diagnostic/exported-baseline)))
  (doseq [name ["controller.py" "launch_ready.clj" "seal_diagnostic.py" "seal_diagnostic.clj"]]
    (fixture/write! archive (str "runner/" name) (slurp (str (.resolve control name)))))
  (doseq [destination [root archive]]
    (cohort/save! destination "diagnostic-audit.edn" result)
    (cohort/save! destination "diagnostic-observations.edn" observations)
    (fixture/write! destination "diagnostic-audit.json" (str (json/write-str result :escape-slash false) "\n"))
    (fixture/write! destination "diagnostic-observations.json" (str (json/write-str observations :escape-slash false) "\n")))
  (cohort/save! archive "artifacts.edn" {:format 1 :files (fixture/manifest archive)})
  (prn result)
  (shutdown-agents))
