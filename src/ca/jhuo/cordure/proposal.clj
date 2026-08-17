(ns ca.jhuo.cordure.proposal
  "Agent-authored immutable Proposals with protected-path enforcement."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.sandbox :as sandbox]))

(def protected-prefixes
  #{[:reader] [:canonicalizer] [:journal] [:kernel] [:decide] [:evolve]
    [:active-generation] [:capability-mediator] [:sandbox]
    [:recovery-handlers] [:sealed-evaluator] [:outbox-committer]})

(defn protected-path? [path]
  (some #(= % (vec (take (count %) path))) protected-prefixes))

(defn validate-patch! [patch]
  (when (protected-path? (:path patch))
    (throw (ex-info "Proposal attempts to modify a protected object"
                    {:error/type :proposal/protected-path :path (:path patch)})))
  (program/assert-safe-form! (:value patch))
  patch)

(defn apply-proposal [catalog base-program proposal]
  (when-not (= (:base-program proposal) (:program/id base-program))
    (throw (ex-info "Proposal base Program is stale"
                    {:error/type :proposal/stale-base})))
  (let [patched (reduce (fn [program patch]
                          (program/apply-patch program (validate-patch! patch)))
                        base-program (:patch proposal))
        candidate (program/normalize-program catalog patched)]
    {:proposal (assoc proposal :decision :validated)
     :candidate candidate
     :impact (program/impact-analysis base-program candidate)
     :candidate/hash (canonical/sha256 candidate)}))

(defn sealed-evaluate
  "Removed compatibility entry point. It never executed the Candidate artifact
   and therefore cannot produce admissible evidence. Use sealed-evaluate-worker."
  [& _]
  (throw (ex-info "Legacy sealed evaluator is disabled"
                  {:error/type :evaluation/legacy-evaluator-disabled
                   :replacement 'sealed-evaluate-worker})))

(defn sealed-evaluate-worker
  "Loads the Candidate Build's content-verified entrypoints and runs trusted
   tests in an isolated Worker. Test forms are never substituted for Candidate
   behavior; the receipt records artifact, Catalog, policy, inputs and outputs."
  [worker candidate-build attribution sealed-tests]
  (canonical/assert-content-id! :build :build/id candidate-build)
  (catalog-runtime/assert-build-runtime! candidate-build)
  (when-not (= (:catalog-runtime candidate-build) (:catalog-runtime worker))
    (throw (ex-info "Candidate Worker is not pinned to the Build Catalog Runtime"
                    {:error/type :evaluation/catalog-runtime-mismatch
                     :build/runtime-id (get-in candidate-build
                                               [:catalog-runtime
                                                :catalog-runtime/id])
                     :worker/runtime-id (get-in worker
                                                [:catalog-runtime
                                                 :catalog-runtime/id])})))
  (let [results
        (mapv
         (fn [{:keys [args expected timeout-ms] :as sealed-test}]
           (let [component-id (:component/id sealed-test)
                 test-id (:id sealed-test)
                 {:keys [artifact/hash entrypoint] :as artifact}
                 (get-in candidate-build [:function-artifacts component-id])]
             (when-not artifact
               (throw (ex-info "Sealed test references no Candidate artifact"
                               {:error/type :evaluation/artifact-missing
                                :component/id component-id :test/id test-id})))
             (when-not (= hash (canonical/content-id :function entrypoint))
               (throw (ex-info "Candidate function artifact hash mismatch"
                               {:error/type :build/function-hash-mismatch
                                :component/id component-id})))
             (let [response (sandbox/eval-worker!
                             worker
                             (merge attribution
                                    {:form `(~entrypoint ~@args)
                                     :bindings {}
                                     :timeout-ms (or timeout-ms 1000)}))
                   result (if (= :ok (:status response))
                            {:test/id test-id :component/id component-id
                             :artifact/hash hash :input args
                             :expected expected
                             :passed? (= expected (:result response))
                             :actual (:result response)}
                            {:test/id test-id :component/id component-id
                             :artifact/hash hash :input args
                             :expected expected :passed? false
                             :error (:error response)})]
               (canonical/assert-edn! (dissoc sealed-test :form)
                                      :sealed-test-input)
               result)))
         sealed-tests)
        semantic {:candidate/hash (canonical/sha256 candidate-build)
                  :build/id (:build/id candidate-build)
                  :catalog/id (:catalog/id candidate-build)
                  :policy (:policy attribution)
                  :attribution (select-keys attribution
                                            [:generation/id :run/id :grant/id])
                  :passed? (every? :passed? results)
                  :results results
                  :execution :isolated-worker}]
    (canonical/with-content-id :evaluation :evaluation/id semantic)))

(defn feedback-view [catalog program proposal-result evaluation]
  {:program/id (:program/id program)
   :catalog/id (:catalog/id catalog)
   :allowed-symbols (set (keys (:symbols catalog)))
   :component-kinds (:node-types catalog)
   :schemas (keys (:schemas catalog))
   :fold-targets (keys (:folds catalog))
   :adapter-operations (keys (:adapters catalog))
   :proposal/id (get-in proposal-result [:proposal :proposal/id])
   :proposal/decision (get-in proposal-result [:proposal :decision])
   :candidate/hash (:candidate/hash proposal-result)
   :evaluation evaluation})
