(ns ca.jhuo.harness.capability-grader-integration-test
  (:require [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest readable-argument-diagnostics-keep-the-exit-code-requirement
  (let [root (temp-dir)
        mounts (fixture/mounts)
        project (fixture/prepare! ".." root :cli-help mounts)
        _ (grader/reference! (:root project) :cli-help)
        cli (.resolve root "harness/src/ca/jhuo/harness/cli.clj")
        reference (str/replace (slurp (str cli)) "(defn -main" "(defn reference-main!")
        check-id [:invalid-arguments ["run" "/tmp/absent.edn"]]]
    (doseq [[diagnostic exit expected]
            [["run requires a SESSION id and TEXT." 1 true]
             ["Both SESSION and TEXT are required for run." 1 true]
             ["Arguments for run require a SESSION id and TEXT." 1 true]
             ["" 1 false]
             ["run requires a SESSION id and TEXT." 0 false]]]
      (testing (str (pr-str diagnostic) ", exit " exit)
        (spit (str cli)
              (str reference
                   "\n(defn -main [& args]\n"
                   " (if (= [\"run\" \"/tmp/absent.edn\"] (vec args))\n"
                   "  (do (binding [*out* *err*] (println " (pr-str diagnostic) "))\n"
                   "      (System/exit " exit "))\n"
                   "  (apply reference-main! args)))\n"))
        (let [checks (grader/cli-checks! root mounts)
              target (first (filter #(= check-id (:check %)) checks))]
          (is (= 11 (count checks)))
          (is (= expected (:passed? target)) (pr-str target))
          (is (every? :passed? (remove #(= check-id (:check %)) checks))
              (pr-str (filter #(and (not= check-id (:check %)) (not (:passed? %))) checks))))))))
