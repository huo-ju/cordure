(ns ca.jhuo.harness.session-effects-acceptance-test
  (:require [ca.jhuo.harness.effect-tool-test :as effect]
            [ca.jhuo.harness.p2-audit :as audit]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.pure-tool-test :as pure]
            [ca.jhuo.harness.session-effects-live :as live]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir error-data]]
            [clojure.test :refer [deftest is testing]]))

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

(deftest provenance-normalizes-json-keys-without-accepting-changed-source-or-manifest-values
  (doseq [[kind manifest source] [["pure" pure/tool-manifest pure/tool-source]
                                 ["effect" effect/append-manifest effect/append-source]]
          variant [:exact :changed-source :changed-manifest]]
    (testing (str kind " " variant)
      (let [directory (temp-dir) destination (.resolve directory "audit.edn")
            arguments (cond-> {:action "save_package" :manifest manifest :source source}
                        (= variant :changed-source) (update :source str "\n")
                        (= variant :changed-manifest) (assoc-in [:manifest :input-schema :description] "changed"))
            call {:tool "plugin_manager" :call/id "call-1" :arguments arguments}
            command-id "save-command"]
        (with-open [s (store/open! directory)]
          (store/append-event! s "author"
                               {:event/id "requested" :event/type :model/requested
                                :command {:command/id "model" :request/id "model/1"}})
          (store/append-event! s "author"
                               {:event/id "response" :event/type :model/result :request/id "model/1"
                                :response {:type :tool-calls :calls [call]
                                           :provider/metadata {:model "fixture" :usage {:prompt_tokens 1 :completion_tokens 1 :total_tokens 2}}}})
          (store/append-event! s "author"
                               {:event/id "save" :event/type :tool/requested
                                :command (assoc call :command/id command-id)})
          (packages/save! s "fixture-worker" command-id manifest source))
        (if (= variant :exact)
          (let [report (binding [*out* (java.io.StringWriter.)] (audit/audit! directory destination))]
            (is (true? (:all-sources-match-model? report)))
            (is (= 1 (count (:packages report))))
            (is (true? (get-in report [:packages 0 :exact-model-submission?]))))
          (is (= :acceptance/provenance
                 (:error/type (error-data #(audit/audit! directory destination))))))))))
