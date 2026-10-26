(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.capability-fixtures :as fixture]
         '[ca.jhuo.harness.files :as files]
         '[ca.jhuo.harness.process :as process]
         '[clojure.data.json :as json])

(let [[directory original-archive review-directory] *command-line-args*
      root (files/path directory) archive (files/path original-archive) review (files/path review-directory)
      protocol (cohort/read! root "protocol.edn")
      observations (cohort/read! root "observations.edn")
      baseline (cohort/read! (:preflight-directory protocol) "long-log-repair/baseline.edn")
      output (get-in baseline [:checks 0 :observation :stdout])
      reference {:sha256 (files/sha256 output) :bytes (alength (files/utf8 output))
                 :diagnostic-header (re-find #"FAIL in [^\n]+" output)}
      reviews
      (mapv (fn [s]
              (if (= :long-log-repair (:case/id s))
                (let [run-root (.resolve root (str "long-log-repair/" (:repetition s)))
                      phase (cohort/read! run-root "phase-1.edn")
                      evidence (dissoc (cohort/model-test-evidence run-root (:events phase)
                                                                 (cohort/read! run-root "phase-1-snapshots.edn")
                                                                 (cohort/read! run-root "phase-1-before.edn") reference) :executions)
                      replacements {:actual-initial-test-failure (:initial-failure? evidence)
                                    :diagnosis-reaches-model (:initial-diagnostic-seen? evidence)
                                    :real-large-log (:large-log? evidence)}
                      checks (mapv #(if (contains? replacements (:check %))
                                      (assoc % :passed? (get replacements (:check %))) %) (get-in s [:phases 0 :checks]))
                      pass? (and (= :completed (get-in s [:phases 0 :result :status])) (every? :passed? checks))]
                  {:case/id (:case/id s) :repetition (:repetition s) :original-outcome (:outcome s)
                   :reviewed-outcome (if pass? :passed (:outcome s)) :evidence evidence :checks checks
                   :raw-summary-sha256 (:raw-summary-sha256 s)})
                {:case/id (:case/id s) :repetition (:repetition s)
                 :original-outcome (:outcome s) :reviewed-outcome (:outcome s)
                 :raw-summary-sha256 (:raw-summary-sha256 s)})) observations)
      cases (mapv (fn [id]
                    (let [runs (filter #(= id (:case/id %)) reviews)
                          passes (count (filter #(= :passed (:reviewed-outcome %)) runs))]
                      {:case/id id :passes passes :runs (count runs) :threshold-met? (<= 2 passes)})) cohort/case-ids)
      current-source (cohort/source-manifest (:repository protocol))
      original-source (into {} (map (juxt :path :sha256)) (:host-source protocol))
      changed (filterv #(not= (:sha256 %) (get original-source (:path %))) current-source)
      _ (cohort/ensure! (= #{"harness/dev/ca/jhuo/harness/capability_cohort.clj"
                            "harness/integration/ca/jhuo/harness/capability_cohort_integration_test.clj"}
                          (set (map :path changed))) :review/unexpected-source-change)
      _ (doseq [s observations]
          (cohort/ensure! (= (:raw-summary-sha256 s)
                            (files/sha256-file (.resolve root (str (name (:case/id s)) "/" (:repetition s) "/summary.edn"))))
                          :review/original-summary-changed))
      events (cohort/read! (.resolve root "continued-development/3") "events.edn")
      _ (cohort/save-raw! (.getParent root) "review-compact-events.edn" events)
      _ (cohort/ensure! (= events (cohort/read! (.getParent root) "review-compact-events.edn")) :review/compact-event-roundtrip)
      result {:reviewed-at (str (java.time.Instant/now)) :scope :saved-evidence-only
              :original-cohort "formal-01" :additional-model-requests 0 :original-results-unchanged? true
              :original-protocol-sha256 (files/sha256-file (.resolve root "protocol.edn"))
              :original-passes (count (filter #(= :passed (:original-outcome %)) reviews))
              :reviewed-passes (count (filter #(= :passed (:reviewed-outcome %)) reviews))
              :runs 18 :cases cases :functional-threshold-met? (every? :threshold-met? cases)
              :reference-log reference :compact-event-roundtrip? true
              :review-source-sha256 (files/sha256 (pr-str current-source)) :changed-source changed
              :reviews reviews}]
  (cohort/save! review "review.edn" result)
  (fixture/write! review "review.json" (str (json/write-str result :escape-slash false) "\n"))
  (cohort/save! review "source-manifest.edn" current-source)
  (fixture/copy-files! (:repository protocol) (.resolve review "source") changed)
  (doseq [repetition [1 2]]
    (fixture/write! review (str "long-log-repair-" repetition ".edn")
                    (slurp (str (.resolve (.getParent root) (str "reviews/long-log-repair-" repetition ".edn"))))))
  (doseq [name ["grader-redirected-before.log" "grader-redirected-after.log" "grader-final-lint.log" "grader-final-code-lint.log"]]
    (fixture/write! review (str "validation/" name) (slurp (str (.resolve (.getParent root) name)))))
  (doseq [name ["posthoc.clj" "log-review.clj"]]
    (fixture/write! review (str "runner/" name) (slurp (str (.resolve (.getParent root) name)))))
  (let [patches (mapv (fn [{:keys [path]}]
                        (let [r (process/run! {:argv ["git" "diff" "--no-index" "--"
                                                     (str (.resolve archive (str "host-source/" path)))
                                                     (str (.resolve (files/path (:repository protocol)) path))]
                                               :timeout-ms 30000 :output-bytes 16777216})]
                          (cohort/ensure! (and (= :exited (:status r)) (#{0 1} (:exit r))) :review/diff)
                          (:stdout r))) changed)]
    (fixture/write! review "grader-fix.patch" (apply str patches)))
  (cohort/save! review "artifacts.edn" {:format 1 :files (fixture/manifest review)})
  (prn (dissoc result :reviews :changed-source))
  (shutdown-agents))
