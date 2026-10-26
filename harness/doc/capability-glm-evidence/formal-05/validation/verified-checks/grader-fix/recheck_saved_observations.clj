(require '[ca.jhuo.harness.capability-grader :as grader]
         '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [cohort (files/path (first *command-line-args*))
      destination (files/path (second *command-line-args*))
      invocations (atom 0)
      results
      (mapv
       (fn [repetition]
         (let [source (.resolve cohort (str "cli-help/" repetition "/phase-1-acceptance.edn"))
               source-sha256 (files/sha256-file source)
               acceptance (files/decode (slurp (str source)))
               checks (:checks acceptance)
               by-id (into {} (map (juxt :check identity)) checks)
               replay (fn [_ _ argv]
                        (let [id (cond
                                   (= argv ["./bin/clj" "-e" grader/dispatch-probe]) :existing-command-contracts
                                   (= (take 3 argv) ["./bin/clj" "-m" "ca.jhuo.harness.cli"])
                                   (let [args (vec (drop 3 argv))]
                                     (case args ["help"] :help-help ["--help"] :help---help
                                           [:invalid-arguments args]))
                                   :else (throw (ex-info "Unexpected replay invocation" {:argv argv})))
                              observation (:observation (get by-id id))]
                          (assert (map? observation))
                          (swap! invocations inc)
                          observation))
               recomputed (with-redefs [grader/sandbox! replay]
                            (grader/cli-checks! "unused-read-only-replay" []))
               changes (filterv #(not= (:passed? (get by-id (:check %))) (:passed? %)) recomputed)
               by-new-id (into {} (map (juxt :check identity)) recomputed)
               reviewed (mapv #(get by-new-id (:check %) %) checks)]
           (assert (= 11 (count recomputed)))
           (assert (= (if (= 3 repetition) 1 0) (count changes)))
           (when (= 3 repetition)
             (assert (= [:invalid-arguments ["run" "/tmp/absent.edn"]] (:check (first changes)))))
           (assert (every? :passed? reviewed))
           (assert (= source-sha256 (files/sha256-file source)))
           {:case/id :cli-help :repetition repetition
            :source-acceptance (str source) :source-sha256 source-sha256
            :original-passed? (:passed? acceptance) :recomputed-passed? true
            :checks-recomputed (count recomputed)
            :changes (mapv #(select-keys % [:check :passed? :observation]) changes)}))
       [1 2 3])
      result {:method :recompute-from-saved-subprocess-observations
              :observed-invocations-replayed @invocations
              :grader-sha256 (files/sha256-file (files/path "dev/ca/jhuo/harness/capability_grader.clj"))
              :live-model-calls 0 :new-candidate-processes 0
              :original-results-unchanged true :runs results}]
  (assert (= 33 @invocations))
  (assert (not (.exists (.toFile destination))))
  (spit (str destination) (str (json/write-str result :escape-slash false) "\n"))
  (prn (select-keys result [:method :observed-invocations-replayed :live-model-calls
                           :new-candidate-processes :original-results-unchanged])))

(shutdown-agents)
