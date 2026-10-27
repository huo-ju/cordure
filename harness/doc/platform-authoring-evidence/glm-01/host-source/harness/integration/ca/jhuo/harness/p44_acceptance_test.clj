(ns ca.jhuo.harness.p44-acceptance-test
  (:require [ca.jhuo.harness.p44-live :as live]
            [clojure.test :refer [deftest is]]))

(deftest acceptance-requires-invocation-with-the-observed-command-data
  (let [input {:stdout "actual test stdout" :stderr "actual stderr" :exit_code 1 :complete true}
        output {:status "failed" :tests 1 :assertions 1 :failures 1 :errors 0 :summary_seen true}
        events [{:event/type :tool/requested :command {:command/id "exec" :tool "exec"
                                                     :arguments {:argv ["./bin/clj" "verify.clj" "fail"]}}}
                {:event/type :tool/result :command/id "exec"
                 :result {:status "exited" :exit_code 1 :output_complete true
                          :stdout {:text "actual test stdout" :truncated false}
                          :stderr {:text "actual stderr" :truncated false}}}
                {:event/type :tool/requested :command {:command/id "summary" :tool live/tool-name :arguments input}}
                {:event/type :tool/result :command/id "summary" :result output}]]
    (is (true? (:passed? (first (live/exact-use events)))))
    (is (false? (:passed? (first (live/exact-use (assoc-in events [2 :command :arguments :stdout] "invented"))))))
    (is (false? (:passed? (first (live/exact-use (assoc-in events [3 :result :status] "passed"))))))
    (is (false? (:passed? (first (live/exact-use (subvec events 0 2))))))
    (is (empty? (live/exact-use (assoc-in events [1 :result :output_complete] false))))
    (is (empty? (live/exact-use (assoc-in events [1 :result :stdout :truncated] true))))
    (is (empty? (live/exact-use (assoc-in events [1 :result :status] "timeout"))))))
