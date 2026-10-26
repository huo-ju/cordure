(require '[ca.jhuo.harness.files :as files]
         '[clojure.data.json :as json])

(let [directory (files/path "target/capability-glm/formal-04/cli-help/3")
      read-file #(files/decode (slurp (str (.resolve directory %))))
      acceptance (read-file "phase-1-acceptance.edn")
      summary (read-file "summary.edn")
      failures (filterv #(false? (:passed? %)) (:checks acceptance))
      failed (first failures)
      observation (:observation failed)
      output (str (:stdout observation) (:stderr observation))
      suite (files/decode (slurp "doc/coding-capability-suite-v1.edn"))
      original-pattern #"(?i)usage|missing|required|unknown|用法|缺少|未知"
      reviewed-pattern #"(?i)usage|missing|requires?|required|unknown|用法|缺少|未知"
      target (files/path "target/capability-glm/formal-04-control/cli-diagnostic-review.json")]
  (assert (= :task-failed (:outcome summary)))
  (assert (= :completed (get-in acceptance [:result :status])))
  (assert (= 1 (count failures)))
  (assert (= [:invalid-arguments ["run" "/tmp/absent.edn"]] (:check failed)))
  (assert (= :exited (:status observation)))
  (assert (= 1 (:exit observation)))
  (assert (nil? (re-find original-pattern output)))
  (assert (some? (re-find reviewed-pattern output)))
  (assert (not (.exists (.toFile target))))
  (let [review {:review-type :grading-false-negative
                :case/id :cli-help :repetition 3
                :reviewed-at (str (java.time.Instant/now))
                :raw-outcome (:outcome summary)
                :contract-review-outcome :passed
                :contract-prompt (get-in (first (:cases suite)) [:phases 0 :prompt])
                :failed-check failed
                :other-checks-passed? (every? :passed? (remove #{failed} (:checks acceptance)))
                :reason "The prompt requires a readable diagnostic and exit 1. The saved subprocess observation satisfies both. The lexical matcher accepts required but omits requires, so it rejects this valid diagnostic."
                :original-pattern (str original-pattern)
                :reviewed-pattern (str reviewed-pattern)
                :source-unchanged true :candidate-unchanged true :original-results-unchanged true
                :model-rerun false :grader-rerun false
                :evidence (mapv (fn [relative]
                                  {:path (str (.resolve directory relative))
                                   :sha256 (files/sha256-file (.resolve directory relative))})
                                ["summary.edn" "phase-1-acceptance.edn" "workspace-after.edn"
                                 "workspace/harness/src/ca/jhuo/harness/cli.clj"])}]
    (spit (str target) (str (json/write-str review :escape-slash false) "\n"))
    (prn (select-keys review [:raw-outcome :contract-review-outcome :other-checks-passed?
                            :source-unchanged :candidate-unchanged :original-results-unchanged
                            :model-rerun :grader-rerun]))))

(shutdown-agents)
