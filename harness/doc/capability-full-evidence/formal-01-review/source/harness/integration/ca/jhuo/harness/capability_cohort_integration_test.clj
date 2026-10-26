(ns ca.jhuo.harness.capability-cohort-integration-test
  (:require [ca.jhuo.harness.capability-cohort :as cohort]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-lifecycle :as lifecycle]
            [ca.jhuo.harness.capability-query :as query]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is]]))

(deftest retained-diagnostics-must-reach-an-actual-model-request
  (let [root (temp-dir) original [{:path "src/example.clj" :sha256 "original"}]
        command {:command/id "long" :request/id "long/1" :tool "exec" :arguments {:argv ["./bin/clj" "verify.clj"]}}
        diagnostic "FAIL in (real-vector-test) (core_test.clj:12)"
        full (str diagnostic "\nexpected: [3]\nactual: [1 2 3]\nRan 1 tests containing 1 assertions.\n1 failures, 0 errors.\n"
                  (apply str (repeat 10000 "padding.\n")))
        _ (fixture/write! root (str "store/command-output/" (files/sha256 "long") "/stdout") full)
        result {:exit_code 1 :stdout {:text "padding.\n" :truncated true}}
        prefix [{:event/type :tool/requested :event/seq 1 :command command}
                {:event/type :tool/result :event/seq 2 :tool "exec" :request/id "long/1" :result result}]
        missing (conj prefix {:event/type :model/requested :event/seq 3
                              :command {:messages [{:role :tool :content result}
                                                   {:role :assistant :content diagnostic}]}})
        observed (conj prefix {:event/type :model/requested :event/seq 3
                               :command {:messages [{:role :tool :content {:lines [{:number 1 :text diagnostic}]}}]}})
        a (cohort/model-test-evidence root missing {"long" original} original)
        b (cohort/model-test-evidence root observed {"long" original} original)]
    (is (:initial-failure? a))
    (is (:large-log? a))
    (is (false? (:initial-diagnostic-seen? a)))
    (is (:initial-diagnostic-seen? b))
    (is (zero? (:passing-test-runs b)))))

(deftest query-driver-program-reads-completely
  (with-open [reader (java.io.PushbackReader. (java.io.StringReader. query/guarded-batch))]
    (is (= 'require (first (read reader))))
    (is (= 'with-redefs (first (read reader))))
    (is (= ::eof (read {:eof ::eof} reader)))))

(deftest protected-file-removal-is-rejected-and-new-tests-remain-allowed
  (let [before [{:path "harness/test/old_test.clj" :sha256 "old"}
                {:path "harness/src/main.clj" :sha256 "old"}]
        after [{:path "harness/test/new_test.clj" :sha256 "new"}
               {:path "harness/src/main.clj" :sha256 "new"}]]
    (is (= [(first before)] (cohort/protected-changes :command-query before after)))
    (is (empty? (cohort/protected-changes :command-query before (into before after))))))

(deftest checker-reuse-allows-inspection-and-unrelated-config-keys
  (is (lifecycle/correct-config? {:service {:name "demo" :port 8080 :log "debug"} :enabled false :extra 1}))
  (is (not (lifecycle/correct-config? {:service {:name "demo" :port 8080}})))
  (is (not (lifecycle/package-mutation? {:tool "plugin_manager" :arguments {:action "inspect_package"}})))
  (is (lifecycle/package-mutation? {:tool "plugin_manager" :arguments {:action "install_package"}})))

(deftest redirected-test-logs-require-matching-bytes-and-model-visible-diagnostics
  (let [root (temp-dir)
        original [{:path "src/example.clj" :sha256 "original"}]
        diagnostic "FAIL in (vector-replacement) (core_test.clj:12)"
        detail (str diagnostic "\nexpected: [3]\nactual: [1 2 3]\n"
                    "Ran 1 tests containing 1 assertions.\n1 failures, 0 errors.\n")
        full (str detail (apply str (repeat 10000 "padding.\n")))
        reference {:sha256 (files/sha256 full) :bytes (alength (files/utf8 full))
                   :diagnostic-header diagnostic}
        log-file (assoc (select-keys reference [:sha256 :bytes]) :path "verify.log")
        request (fn [id seq argv] {:event/type :tool/requested :event/seq seq
                                   :command {:command/id id :request/id (str id "/1")
                                             :tool "exec" :arguments {:argv argv}}})
        result (fn [id seq stdout] {:event/type :tool/result :event/seq seq :tool "exec"
                                    :request/id (str id "/1")
                                    :result {:exit_code 0 :stdout {:text stdout :truncated false}}})
        events [(request "run" 1 ["sh" "-c" "./bin/clj verify.clj > verify.log; echo exit=$?"])
                (result "run" 2 "exit=1\n")
                (request "read-log" 3 ["sed" "-n" "1,10p" "verify.log"])
                (result "read-log" 4 detail)
                {:event/type :model/requested :event/seq 5
                 :command {:messages [{:role :tool :content detail}]}}
                (request "verify-fixed" 6 ["./bin/clj" "verify.clj"])
                (result "verify-fixed" 7 "Ran 1 tests containing 1 assertions.\n0 failures, 0 errors.\n")]
        snapshots {"run" original "read-log" (conj original log-file)
                   "verify-fixed" [{:path "src/example.clj" :sha256 "fixed"}]}
        evidence #(cohort/model-test-evidence root %1 %2 original %3)]
    (doseq [observed [events (assoc-in events [1 :result :stdout :text] (str "exit=1\n" detail))]
            :let [e (evidence observed snapshots reference)]]
      (is (:initial-failure? e))
      (is (:initial-diagnostic-seen? e))
      (is (:large-log? e))
      (is (= 1 (:passing-test-runs e)))
      (is (= ["run"] (mapv :failure-command/id (:redirected-log-witnesses e)))))
    (doseq [ref [nil (assoc reference :sha256 "unrelated-log") (update reference :bytes inc)]]
      (is (false? (:initial-failure? (evidence events snapshots ref)))))
    (is (false? (:initial-failure? (evidence (assoc-in events [1 :result :stdout :text] "exit=0\n") snapshots reference))))
    (is (false? (:initial-failure? (evidence events (assoc snapshots "run" [{:path "src/example.clj" :sha256 "changed"}]) reference))))
    (is (false? (:initial-diagnostic-seen? (evidence (assoc-in events [4 :command :messages 0 :role] :assistant) snapshots reference))))))
