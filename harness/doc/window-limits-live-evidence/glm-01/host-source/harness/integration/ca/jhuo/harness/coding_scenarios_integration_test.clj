(ns ca.jhuo.harness.coding-scenarios-integration-test
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.support :refer [temp-dir]]
            [clojure.test :refer [deftest is testing]]))

(defn scripted [respond]
  {:plugin/id :test/scenarios :program seed/empty-program :handlers {}
   :contributions {:model {:target :harness/models :value {:key :scripted :value {:adapter :test/scenarios}}}}
   :adapters {:test/scenarios (fn [{:keys [command]}] (respond command))}})

(defn call [step tool arguments]
  {:type :tool-call :tool tool :call/id (str "step-" step) :arguments arguments})

(deftest stale-file-and-changed-instructions-are-repaired-from-actual-feedback
  (doseq [scenario [:stale :instructions]]
    (testing (name scenario)
      (let [root (temp-dir) directory (temp-dir) calls (atom 0) changed (atom false)
            _ (files/write-new! (.resolve root "code.clj") "old\n")
            _ (files/write-new! (.resolve root "AGENTS.md") "Rule version one.\n")
            host (app/open!
                  {:directory (str directory) :workspace (str root) :coding {}
                   :model-build-id "coding-scenarios-v1"
                   :model-plugin
                   (scripted
                    (fn [command]
                      (let [step (swap! calls inc) result (:content (last (:messages command)))]
                        (case step
                          1 (call step "read" {:path "code.clj"})
                          2 (call step "edit" {:path "code.clj" :expected_version (:version result)
                                               :edits [{:old_text "old" :new_text "fixed"}]})
                          3 (do
                              (is (= (if (= scenario :stale) :workspace/stale :workspace/instructions-changed)
                                     (get-in result [:error :code])))
                              (call step "read" {:path "code.clj"}))
                          4 (do
                              (is (= (files/sha256 (if (= scenario :stale) "external\n" "old\n")) (:version result)))
                              (when (= scenario :instructions)
                                (is (= "Rule version two.\n" (get-in result [:instructions 0 :content]))))
                              (call step "edit" {:path "code.clj" :expected_version (:version result)
                                                 :edits [{:old_text (if (= scenario :stale) "external" "old") :new_text "fixed"}]}))
                          5 (do (is (= "applied" (:status result))) {:type :final :content "fixed"})
                          (throw (ex-info "Script exhausted" {:step step}))))))})]
        (try
          (let [result (app/run-task!
                        host "repair" "Repair the file and use observed errors to recover."
                        {:after-execute (fn [command _]
                                          (when (and (= scenario :stale) (= "read" (:tool command))
                                                     (compare-and-set! changed false true))
                                            (spit (str (.resolve root "code.clj")) "external\n")))
                         :before-execute (fn [command]
                                           (when (and (= scenario :instructions) (= "edit" (:tool command))
                                                      (compare-and-set! changed false true))
                                             (spit (str (.resolve root "AGENTS.md")) "Rule version two.\n")))})]
            (is (= :completed (:status result)))
            (is (= 5 @calls))
            (is (= "fixed\n" (slurp (str (.resolve root "code.clj")))))
            (is (empty? (store/query (:store host) "SELECT id FROM commands WHERE status!='settled'" []))))
          (finally (app/close! host)))))))

(deftest cancellation-settles-recorded-tools-and-skips-the-rest-of-a-batch
  (doseq [boundary [:before-first :after-first]]
    (let [root (temp-dir) cancelled (atom false) calls (atom 0)
          host (app/open!
                {:directory (str (temp-dir)) :workspace (str root) :coding {}
                 :model-build-id "coding-batch-v1"
                 :model-plugin (scripted
                                (fn [_]
                                  (when-not (= 1 (swap! calls inc)) (throw (ex-info "Unexpected model request" {})))
                                  {:type :tool-calls
                                   :calls (mapv (fn [n] {:tool "write" :call/id (str n)
                                                         :arguments {:path (str n ".txt") :expected_version "absent" :content (str n)}})
                                                [1 2 3])}))})]
      (try
        (let [cancel (fn [command] (when (= "write" (:tool command)) (reset! cancelled true)))
              result (app/run-task! host "batch" "Write three files."
                                    (cond-> {:cancelled? #(deref cancelled)}
                                      (= boundary :before-first) (assoc :before-execute cancel)
                                      (= boundary :after-first) (assoc :after-execute (fn [command _] (cancel command)))))
              events (store/events (:store host) "batch")
              requests (filter #(= :tool/requested (:event/type %)) events)
              settlements (filter #(#{:tool/result :tool/failed} (:event/type %)) events)
              skips (filter #(= :tool/skipped (:event/type %)) events)]
          (is (= :incomplete (:status result)))
          (is (= :cancelled (:reason result)))
          (is (= 1 @calls (count requests) (count settlements)))
          (is (= 2 (count skips)))
          (is (= (= boundary :after-first) (.exists (.toFile (.resolve root "1.txt")))))
          (is (not (.exists (.toFile (.resolve root "2.txt")))))
          (is (not (.exists (.toFile (.resolve root "3.txt")))))
          (is (empty? (store/query (:store host) "SELECT id FROM commands WHERE status!='settled'" []))))
        (finally (app/close! host))))))
