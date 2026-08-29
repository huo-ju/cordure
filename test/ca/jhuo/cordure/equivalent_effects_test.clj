(ns ca.jhuo.cordure.equivalent-effects-test
  (:require [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.refinement :as refinement]
            [ca.jhuo.cordure.root :as root]
            [clojure.test :refer [deftest is testing]]
            [cordure.equivalent-effects-model :as model])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def empty-runtime-context (checkpoint-schema/empty-runtime-context))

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

(defn- durable-events [log]
  (vec (mapcat :events (journal/read-batches log 0 nil))))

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
      (is (equivalence/p-equivalent?
           state canonical nil empty-runtime-context))
      (is (pos? (journal/last-offset (factory))))
      (is (= (:kernel/root state)
             (:kernel/root
             (coordinator/read-kernel-state
               (coordinator/coordinator (factory)))))))))

(deftest new-refinement-harness-rebuilds-durable-desired-before-next-change
  (let [path (.toString (Files/createTempFile
                         "cordure-refinement-desired" ".edn"
                         (make-array FileAttribute 0)))
        _ (Files/deleteIfExists (.toPath (java.io.File. path)))
        factory #(journal/file-journal path)
        first-harness (refinement/production-harness
                       {:journal (factory) :journal-factory factory})]
    (refinement/run-shared-trace!
     first-harness
     [{:op :provider/add :component database-v1}
      {:op :component/add :component api}])
    (is (= #{:api :database-v1}
           (:components (refinement/common-observable first-harness))))
    ;; Construct every in-process harness object again from only the Journal.
    (let [fresh-harness (refinement/production-harness
                         {:journal (factory) :journal-factory factory})]
      (refinement/apply-shared-event!
       fresh-harness {:op :provider/change :component/id :database-v1
                      :replacement database-v2})
      (is (= #{:api :database-v2}
             (:components (refinement/common-observable fresh-harness)))))))

(deftest desired-root-aba-survives-fresh-harness-and-next-event
  (let [path (.toString (Files/createTempFile
                         "cordure-refinement-desired-aba" ".edn"
                         (make-array FileAttribute 0)))
        _ (Files/deleteIfExists (.toPath (java.io.File. path)))
        factory #(journal/file-journal path)
        first (refinement/production-harness
               {:journal (factory) :journal-factory factory})]
    (refinement/run-shared-trace!
     first [{:op :provider/add :component database-v1}
            {:op :component/add :component api}
            {:op :provider/change :component/id :database-v1
             :replacement database-v2}
            {:op :provider/change :component/id :database-v2
             :replacement database-v1}])
    ;; Discard the first harness and reconstruct every atom from Journal only.
    (let [fresh (refinement/production-harness
                 {:journal (factory) :journal-factory factory})]
      (refinement/apply-shared-event!
       fresh {:op :provider/add :component cache-v1})
      (is (= #{:api :database-v1 :cache-v1}
             (:components (refinement/common-observable fresh))))
      (is (= 5 (get-in (refinement/kernel-state fresh)
                       [:refinement/desired :desired/sequence])))
      (is (= 5 (count (filter #(= :refinement/desired-state
                                  (:audit/type %))
                             (:audit (refinement/kernel-state fresh)))))))))

(deftest p-equivalence-rejects-fabricated-observable-evidence
  (is (= :equivalence/kernel-state-required
         (:error/type
          (ex-data
           (try
             (equivalence/p-equivalent?
              {:components #{:same}}
              {:contract/id :cordure/equivalence-v0.6
               :components #{:same}}
              nil empty-runtime-context)
             (catch clojure.lang.ExceptionInfo e e)))))))

(deftest canonical-effect-oracle-rejects-kernel-observable-copy
  (let [harness (refinement/production-harness)]
    (refinement/apply-shared-event!
     harness {:op :provider/add :component database-v1})
    (let [state (refinement/kernel-state harness)
          active (get-in state [:generations (:active-generation state)])
          final-program (get-in state [:programs (:program/id active)])]
      (is (= :equivalence/circular-effect-oracle
             (:error/type
              (ex-data
               (try
                 (equivalence/canonical-build
                  final-program
                  {:effect-observable
                   (equivalence/kernel-effect-observable state)}
                  (:catalog/id final-program))
                 (catch clojure.lang.ExceptionInfo e e)))))))))

(deftest p-equivalence-effect-surface-detects-known-mutation-classes
  (let [harness (refinement/production-harness)]
    (refinement/run-shared-trace!
     harness [{:op :provider/add :component database-v1}
              {:op :component/add :component api}])
    (let [state (refinement/kernel-state harness)
          active (get-in state [:generations (:active-generation state)])
          final-program (get-in state [:programs (:program/id active)])
          canonical (equivalence/canonical-build
                     final-program
                     {:effect-events (durable-events (:journal harness))}
                     (:catalog/id final-program))
          mutated-events
          (conj (durable-events (:journal harness))
                {:event/type :lease/acquired
                 :lease {:lease/id [:forged :journal]
                         :lease/type :logical :state :ready
                         :adapter :mock :owner-generations #{}}})
          journal-mutated
          (equivalence/canonical-build
           final-program {:effect-events mutated-events}
           (:catalog/id final-program))
          kernel-mutated
          (let [mutated (assoc-in state [:leases [:forged :kernel]]
                                  {:lease/id [:forged :kernel]
                                   :lease/type :logical :state :ready
                                   :adapter :mock :owner-generations #{}})]
            (assoc mutated :kernel/root (kernel/state-root mutated)))
          mutations
          [(assoc-in canonical [:effect-observable :roots :forged] :root)
           (assoc-in canonical [:effect-observable :intents :forged]
                     {:status :succeeded})
           (assoc-in canonical [:effect-observable :receipts :forged]
                     {:status :succeeded})
           (assoc-in canonical [:effect-observable :leases :forged]
                     {:state :ready})
           (assoc-in canonical [:effect-observable :manual :commands]
                     #{:forged})
           (assoc-in canonical
                     [:effect-observable :boundary-observations :forged]
                     {:status :succeeded :result :different})]]
      (is (equivalence/p-equivalent?
           state canonical nil empty-runtime-context))
      (is (false? (equivalence/p-equivalent?
                   state journal-mutated nil empty-runtime-context)))
      (is (kernel/valid-state? kernel-mutated empty-runtime-context))
      (is (false? (equivalence/p-equivalent?
                   kernel-mutated canonical nil empty-runtime-context)))
      (is (every? false?
                  (map #(equivalence/p-equivalent?
                         state % nil empty-runtime-context)
                       mutations))))))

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
                             {[:workspace :workspace/write] :recoverable}
                             "cordure-refinement-bootstrap-authority-v0.3")]
      (is (= :succeeded
             (:status (dispatcher/reconcile-intent!
                       intent-dispatcher :refinement-effect))))
      (refinement/apply-shared-event!
       harness {:op :run/complete :run/id :old-run})
      (let [state (refinement/kernel-state harness)
            active (get-in state [:generations (:active-generation state)])
            final-program (get-in state [:programs (:program/id active)])
            expected-boundary
            {:workspace/refinement
             {:root/content {:before true "after-crash" true}}}
            canonical (equivalence/canonical-build
                       final-program
                       {:effect-events (durable-events runtime-journal)
                        :boundary-observations expected-boundary}
                       (:catalog/id final-program))
            workspace-root (root/get-root
                            (:store boundary)
                            (workspace/workspace-root boundary :refinement))
            actual-boundary
            {:workspace/refinement
             {:root/content (:root/content workspace-root)}}]
        (is (= true (get-in workspace-root
                            [:root/content "after-crash"])))
        (is (= 1 (count (filter #(= :refinement-effect (:intent/id %))
                                (vals (:receipts state))))))
        (is (equivalence/p-equivalent?
             state canonical actual-boundary empty-runtime-context))
        ;; A real external Head divergence is visible even though Kernel and
        ;; Journal remain unchanged.
        (workspace/initialize-workspace!
         boundary :refinement {"after-crash" false})
        (let [diverged (root/get-root
                        (:store boundary)
                        (workspace/workspace-root boundary :refinement))]
          (is (false?
               (equivalence/p-equivalent?
                state canonical
                {:workspace/refinement
                 {:root/content (:root/content diverged)}}
                empty-runtime-context))))))))
