(ns ca.jhuo.harness.assessment-test
  (:require [ca.jhuo.harness.assessment :as assessment]
            [clojure.test :refer [deftest is]]))

(deftest optional-empty-errors-do-not-change-the-observed-answer
  (is (assessment/equivalent-output? {:violations []} {:violations [] :errors []}))
  (is (not (assessment/equivalent-output? {:violations []}
                                          {:violations [] :errors [{:file "a.clj" :code "missing-namespace"}]}))))

(deftest oracle-selects-shortest-then-lexicographic-paths-through-cycles
  (let [graph {"demo.domain.a" ["z" "b" "a"]
               "a" ["cycle"] "cycle" ["a" "demo.infra.db"]
               "b" ["demo.infra.db"] "z" ["demo.infra.db"]}
        result (assessment/graph-output graph {"demo.domain.a" "a.clj"} "transitive")]
    (is (= ["demo.domain.a" "b" "demo.infra.db"] (get-in result [:violations 0 :via])))))
