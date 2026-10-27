(ns ca.jhuo.harness.capability-runner-integration-test
  (:require [ca.jhuo.harness.capability-runner :as runner]
            [clojure.test :refer [deftest is]]))

(deftest missing-provider-usage-is-not-counted-as-zero
  (let [result (runner/usage [{:event/type :model/requested}
                              {:event/type :model/requested}
                              {:event/type :model/result
                               :response {:provider/metadata {:model "fixed-model"
                                                              :usage {:prompt_tokens 12 :completion_tokens 4
                                                                      :total_tokens 16
                                                                      :completion_tokens_details {:reasoning_tokens 3}}}}}])]
    (is (= 2 (:requests result)))
    (is (= 1 (:requests-with-unknown-usage result)))
    (is (= 16 (:known-total-tokens result)))
    (is (= 3 (:known-reasoning-tokens result)))
    (is (nil? (:known-cache-hit-tokens result)))
    (is (= 2 (get-in result [:requests-with-unknown-token-fields :known-cache-hit-tokens])))))

(deftest optional-token-fields-stay-unknown-when-the-provider-omits-them
  (let [result (runner/usage [{:event/type :model/requested}
                              {:event/type :model/result
                               :response {:provider/metadata {:usage {:prompt_tokens 12 :completion_tokens 4 :total_tokens 16}}}}])]
    (is (= 16 (:known-total-tokens result)))
    (is (nil? (:known-reasoning-tokens result)))
    (is (nil? (:known-cache-hit-tokens result)))
    (is (= 1 (get-in result [:requests-with-unknown-token-fields :known-reasoning-tokens])))
    (is (zero? (get-in result [:requests-with-unknown-token-fields :known-total-tokens])))))

(deftest a-final-claim-does-not-substitute-for-tests
  (let [evidence (runner/event-checks :config-overlay
                                       [{:event/type :model/result
                                         :response {:type :final :content "All tests pass."}}] {} [])]
    (is (false? (:passed? (first (:checks evidence)))))
    (is (false? (:preexisting-defect-reproduced? evidence)))
    (is (zero? (:test-runs evidence)))))

(deftest initial-failure-requires-original-files-and-actual-model-feedback
  (let [original [{:path "src/example.clj" :sha256 "original"}]
        command {:command/id "command-1" :request/id "request-1" :tool "exec"
                 :arguments {:argv ["./bin/clj" "verify.clj"]}}
        result {:exit_code 1 :stdout {:text "Ran 2 tests containing 7 assertions.\n3 failures, 0 errors."}}
        events [{:event/type :tool/requested :event/seq 1 :command command}
                {:event/type :tool/result :event/seq 2 :tool "exec" :request/id "request-1" :result result}
                {:event/type :model/requested :event/seq 3
                 :command {:messages [{:role :tool :content result}]}}]
        evidence (runner/event-checks :config-overlay events {"command-1" original} original)
        changed (runner/event-checks :config-overlay events {"command-1" []} original)
        missing (runner/event-checks :config-overlay (pop events) {"command-1" original} original)]
    (is (:preexisting-defect-reproduced? evidence))
    (is (:passed? (last (:checks evidence))))
    (is (false? (:preexisting-defect-reproduced? changed)))
    (is (false? (:passed? (last (:checks missing)))))
    (is (false? (:passed? (first (:checks evidence)))))))
