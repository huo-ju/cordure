(require '[clojure.test :as t])
(let [n (case (first *command-line-args*) "pass" 'sample.pass-test "fail" 'sample.fail-test)] (require n) (let [r (t/run-tests n)] (shutdown-agents) (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1))))
