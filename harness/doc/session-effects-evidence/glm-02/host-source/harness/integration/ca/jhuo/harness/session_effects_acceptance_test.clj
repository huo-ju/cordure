(ns ca.jhuo.harness.session-effects-acceptance-test
  (:require [ca.jhuo.harness.session-effects-live :as live]
            [clojure.test :refer [deftest is]]))

(deftest acceptance-needs-correlated-nested-effects-and-observed-command-counts
  (let [input {:source "input.txt" :target "output.txt"} labels ["a" "b"] text "a\nb\n"
        request (fn [id tool args]
                  {:event/type :effect/requested :parent-command/id "parent"
                   :command {:command/id id :tool tool :arguments args}})
        result (fn [id tool value]
                 {:event/type :effect/result :parent-command/id "parent" :command/id id :tool tool :result value})
        facts [{:event/type :tool/requested :command {:command/id "parent" :tool live/tool-name :arguments input}}
               (request "read-source" "read" {:path "input.txt"})
               (request "read-target" "read" {:path "output.txt"})
               (request "write" "write" {:path "output.txt" :content text :expected_version "absent"})
               (result "write" "write" {:status "applied"})
               (request "verify" "exec" {:argv ["/usr/bin/wc" "-l" "output.txt"]})
               (result "verify" "exec" {:status "exited" :exit_code 0 :output_complete true :stdout {:text "2 output.txt\n"}})
               {:event/type :tool/result :command/id "parent"
                :result {:labels labels :count 2 :target "output.txt" :verified_lines 2}}]]
    (is (true? (:passed? (live/workflow-check facts input labels text))))
    (is (false? (:passed? (live/workflow-check facts input labels "different\n"))))
    (doseq [changed [(assoc-in facts [0 :command :arguments :source] "invented.txt")
                     (assoc-in facts [2 :command :arguments :path] "another-target.txt")
                     (assoc-in facts [3 :parent-command/id] "another-workflow")
                     (assoc-in facts [3 :command :arguments :content] "different")
                     (assoc-in facts [4 :result :status] "unknown")
                     (assoc-in facts [6 :result :stdout :text] "19 output.txt\n")
                     (assoc-in facts [6 :result :exit_code] 1)
                     (assoc-in facts [6 :result :output_complete] false)
                     (assoc-in facts [7 :result :verified_lines] 19)]]
      (is (false? (:passed? (live/workflow-check changed input labels text)))))))
