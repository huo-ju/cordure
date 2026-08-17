(ns ca.jhuo.cordure.equivalent-effects-test
  (:require [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.refinement :as refinement]
            [ca.jhuo.cordure.root :as root]
            [clojure.test :refer [deftest is testing]]
            [cordure.equivalent-effects-model :as model])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def database-v1
  {:component/id :database-v1 :requires #{}
   :provides {:database {:interface/id :database :interface/version 1}}})

(def database-v2
  {:component/id :database-v2 :requires #{}
   :provides {:database {:interface/id :database :interface/version 2}}})

(def api
  {:component/id :api :requires #{:database}
   :provides {:api {:interface/id :api :interface/version 1}}})

(def cache-v1
  {:component/id :cache-v1 :requires #{}
   :provides {:cache {:interface/id :cache :interface/version 1}}})

(def cache-v2
  {:component/id :cache-v2 :requires #{}
   :provides {:cache {:interface/id :cache :interface/version 2}}})

(def multi-api
  {:component/id :multi-api :requires #{:database :cache}
   :provides {:api {:interface/id :api :interface/version 1}}})

(deftest common-model-provider-replacement-is-quiescently-equivalent
  (let [trace [{:op :component/add :component database-v1}
               {:op :component/add :component api}
               {:op :run/begin :run/id :old-run}
               {:op :provider/replace :component/id :database-v1
                :replacement database-v2}
               {:op :crash}
               {:op :restart}
               {:op :run/complete :run/id :old-run}]
        result (model/compare-trace trace)]
    (is (= :equivalent (:status result)))
    (is (= :database-v2 (get-in result [:observable :bindings :database])))
    (is (= #{:api :database-v2} (:components (:observable result))))))

(deftest cordure-run-keeps-old-generation-snapshot
  (let [before (-> (model/cordure-state)
                   (model/cordure-step {:op :component/add :component database-v1})
                   (model/cordure-step {:op :component/add :component api})
                   (model/cordure-step {:op :run/begin :run/id :old-run}))
        after (model/cordure-step
               before {:op :provider/replace :component/id :database-v1
                       :replacement database-v2})]
    (is (= :database-v1
           (get-in after [:runs :old-run :binding-snapshot
                          [:api :database] :provider])))
    (is (= :database-v2
           (get-in (model/common-observable after) [:bindings :database])))
    (is (= :draining
           (get-in after [:generations
                          (get-in after [:runs :old-run :generation/id])
                          :generation/status])))
    (let [completed (model/cordure-step
                     after {:op :run/complete :run/id :old-run})]
      (is (= :retained
             (get-in completed [:generations
                                (get-in completed [:runs :old-run :generation/id])
                                :generation/status]))))))

(deftest bounded-exploration-classifies-shared-traces
  (let [alphabet [{:op :component/add :component database-v1}
                  {:op :load/fail :component database-v2}
                  {:op :crash}
                  {:op :restart}]
        result (model/explore alphabet 3)]
    (testing "valid shared traces have no unclassified semantic differences"
      (is (empty? (:differences result))))
    (is (pos? (get-in result [:counts :equivalent] 0)))
    (is (pos? (get-in result [:counts :invalid] 0)))))

(deftest provider-add-fail-remove-and-identity-change-share-a-quiescent-form
  (doseq [trace [[{:op :provider/add :component database-v1}
                  {:op :component/add :component api}
                  {:op :provider/fail :component/id :database-v1}]
                 [{:op :provider/add :component database-v1}
                  {:op :component/add :component api}
                  {:op :provider/change :component/id :database-v1
                   :replacement database-v2}]
                 [{:op :provider/add :component database-v1}
                  {:op :component/add :component api}
                  {:op :run/begin :run/id :pinned}
                  {:op :provider/remove :component/id :database-v1}
                  {:op :provider/add :component database-v2}
                  {:op :run/complete :run/id :pinned}]]]
    (let [result (model/compare-trace trace)]
      (is (= :equivalent (:status result)) (pr-str result))))
  (let [alphabet [{:op :provider/add :component database-v1}
                  {:op :provider/fail :component/id :database-v1}
                  {:op :provider/change :component/id :database-v1
                   :replacement database-v2}
                  {:op :crash}
                  {:op :restart}]
        result (model/explore alphabet 4)]
    (is (empty? (:differences result)))
    (is (pos? (get-in result [:counts :equivalent] 0)))))

(deftest multi-provider-consumer-failure-and-late-run-have-a-forward-witness
  (let [trace [{:op :provider/add :component database-v1}
               {:op :provider/add :component cache-v1}
               {:op :component/add :component multi-api}
               {:op :run/begin :run/id :old-multi-run}
               {:op :provider/change :component/id :database-v1
                :replacement database-v2}
               {:op :crash}
               {:op :restart}
               {:op :provider/fail :component/id :cache-v1}
               {:op :provider/add :component cache-v2}
               {:op :run/complete :run/id :old-multi-run}]
        witness (model/forward-simulation-witness trace)
        result (model/compare-trace trace)]
    (is (= :simulated (:status witness)) (pr-str witness))
    (is (= (count trace) (count (:steps witness))))
    (is (every? #(= :match (:relation %)) (:steps witness)))
    (is (some :paper/stutter? (:steps witness)))
    (is (some :cordure/stutter? (:steps witness)))
    (is (= :equivalent (:status result)) (pr-str result))))

(deftest production-refinement-replays-a-new-file-journal-and-meets-canonical-build
  (let [path (.toString (Files/createTempFile
                         "cordure-refinement" ".edn"
                         (make-array FileAttribute 0)))
        _ (Files/deleteIfExists (.toPath (java.io.File. path)))
        factory #(journal/file-journal path)
        first-journal (factory)
        harness (refinement/production-harness
                 {:journal first-journal :journal-factory factory})
        trace [{:op :provider/add :component database-v1}
               {:op :component/add :component api}
               {:op :run/begin :run/id :old-run}
               {:op :provider/change :component/id :database-v1
                :replacement database-v2}
               {:op :crash}
               {:op :restart}
               {:op :run/complete :run/id :old-run}]]
    (refinement/run-shared-trace! harness trace)
    (let [state (refinement/kernel-state harness)
          active (get-in state [:generations (:active-generation state)])
          final-program (get-in state [:programs (:program/id active)])
          canonical (equivalence/canonical-build
                     final-program {} (:catalog/id final-program))]
      (is (= #{:api :database-v2}
             (:components (refinement/common-observable harness))))
      (is (= :database-v1
             (get-in state [:runs :old-run :binding-snapshot
                            [:api :database] :provider])))
      (is (equivalence/p-equivalent? state canonical))
      (is (pos? (journal/last-offset (factory))))
      (is (= (:kernel/root state)
             (:kernel/root
              (coordinator/read-kernel-state
               (coordinator/coordinator (factory)))))))))

(deftest p-equivalence-rejects-fabricated-observable-evidence
  (is (= :equivalence/kernel-state-required
         (:error/type
          (ex-data
           (try
             (equivalence/p-equivalent?
              {:components #{:same}}
              {:contract/id :cordure/equivalence-v0.3
               :components #{:same}})
             (catch clojure.lang.ExceptionInfo e e)))))))

(deftest fresh-jvm-refinement-reconciles-effect-and-matches-canonical-build
  (let [directory (.toFile (Files/createTempDirectory
                            "cordure-refinement-fresh-jvm"
                            (make-array FileAttribute 0)))
        child (.start
               (ProcessBuilder.
                ^java.util.List
                ["java" "-cp" (System/getProperty "java.class.path")
                 "clojure.main" "-m"
                 "ca.jhuo.cordure.fresh-jvm-refinement-crash"
                 (.getAbsolutePath directory)]))]
    (is (.waitFor child 30 java.util.concurrent.TimeUnit/SECONDS))
    (is (= 73 (.exitValue child)))
    (let [journal-path (str (java.io.File. directory "journal.edn"))
          factory #(journal/file-journal journal-path)
          runtime-journal (factory)
          harness (refinement/production-harness
                   {:journal runtime-journal :journal-factory factory})
          runtime @(:runtime harness)
          boundary (workspace/workspace-adapter
                    (root/file-root-store
                     (str (java.io.File. directory "roots")))
                    (root/file-blob-store
                     (str (java.io.File. directory "blobs")))
                    (str (java.io.File. directory "workspace-heads")))
          intent-dispatcher (dispatcher/dispatcher
                             runtime {:workspace boundary}
                             {[:workspace :workspace/write] :recoverable})]
      (is (= :succeeded
             (:status (dispatcher/reconcile-intent!
                       intent-dispatcher :refinement-effect))))
      (refinement/apply-shared-event!
       harness {:op :run/complete :run/id :old-run})
      (let [state (refinement/kernel-state harness)
            active (get-in state [:generations (:active-generation state)])
            final-program (get-in state [:programs (:program/id active)])
            canonical (equivalence/canonical-build
                       final-program {} (:catalog/id final-program))
            workspace-root (root/get-root
                            (:store boundary)
                            (workspace/workspace-root boundary :refinement))]
        (is (= true (get-in workspace-root
                            [:root/content "after-crash"])))
        (is (= 1 (count (filter #(= :refinement-effect (:intent/id %))
                                (vals (:receipts state))))))
        (is (equivalence/p-equivalent? state canonical))))))
