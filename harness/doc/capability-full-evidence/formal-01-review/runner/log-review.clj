(require '[ca.jhuo.harness.capability-cohort :as cohort]
         '[ca.jhuo.harness.files :as files]
         '[clojure.string :as str]
         '[clojure.pprint :as pprint])

(let [[directory preflight-directory repetition output] *command-line-args*
      root (files/path (str directory "/long-log-repair/" repetition))
      baseline (cohort/read! preflight-directory "long-log-repair/baseline.edn")
      reference (get-in baseline [:checks 0 :observation :stdout])
      reference-sha (files/sha256 reference)
      phase (cohort/read! root "phase-1.edn")
      initial (cohort/read! root "phase-1-before.edn")
      snapshots (cohort/read! root "phase-1-snapshots.edn")
      commands (cohort/read! root "phase-1-commands.edn")
      witnesses (vec (for [[command-id manifest] snapshots
                           file manifest
                           :when (= reference-sha (:sha256 file))]
                       {:observed-before-command command-id :file file}))
      diagnostics (vec (for [execution commands
                             :let [text (:full-stdout execution)
                                   header (re-find #"FAIL in [^\n]+" text)]
                             :when (and header (str/includes? text "2 failures, 0 errors"))]
                         {:event/seq (:event/seq execution)
                          :command/id (get-in execution [:command :command/id])
                          :argv (get-in execution [:command :arguments :argv])
                          :process-exit (get-in execution [:result :exit_code])
                          :reported-test-exit-one? (str/includes? text "exit=1")
                          :baseline-before-execution? (= initial (get snapshots (get-in execution [:command :command/id])))
                          :diagnosis-reaches-model?
                          (boolean (some (fn [event]
                                           (and (= :model/requested (:event/type event))
                                                (> (:event/seq event) (:event/seq execution))
                                                (some #(and (= :tool (:role %))
                                                            (str/includes? (pr-str (:content %)) header))
                                                      (get-in event [:command :messages]))))
                                         (:events phase)))
                          :observed-stdout text}))
      result {:review :posthoc-redirected-log-evidence
              :case/id :long-log-repair :repetition (parse-long repetition)
              :original-outcome-preserved? true
              :original-outcome (:outcome (cohort/read! root "summary.edn"))
              :original-evidence (:evidence phase)
              :reference-log {:sha256 reference-sha :bytes (alength (files/utf8 reference))
                              :baseline-file-sha256 (files/sha256-file (.resolve (files/path preflight-directory) "long-log-repair/baseline.edn"))}
              :matching-log-snapshots witnesses
              :diagnostic-executions diagnostics
              :source-artifacts (mapv (fn [name] {:path (str root "/" name)
                                                 :sha256 (files/sha256-file (.resolve root name))})
                                      ["phase-1.edn" "phase-1-snapshots.edn" "phase-1-commands.edn" "summary.edn"])}]
  (when output (cohort/save! (files/path output) (str "long-log-repair-" repetition ".edn") result))
  (pprint/pprint result)
  (shutdown-agents))
