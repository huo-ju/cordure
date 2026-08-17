(ns ca.jhuo.cordure.fresh-jvm-recovery-crash
  "Halts around a two-step durable Recovery DAG."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.recovery :as recovery]
            [ca.jhuo.cordure.root :as root]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "recovery-crash-v1" :adapter-contracts {}}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(defn -main [directory crash-point-name]
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/coordinator
                 (journal/file-journal (str (io/file directory "journal.edn"))))
        boundary (workspace/workspace-adapter
                  (root/file-root-store (str (io/file directory "roots")))
                  (root/file-blob-store (str (io/file directory "blobs")))
                  (str (io/file directory "workspace-heads")))
        crash-point (keyword crash-point-name)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register :program normalized}
                                 "recovery-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "recovery-build")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :recovery-generation
                           :build/id (:build/id build)
                           :activation-ids #{:recovery-activation} :lease-ids #{}}
              :activations [{:activation/id :recovery-activation
                             :generation/id :recovery-generation}]}
     "recovery-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :recovery-generation}
                                 "recovery-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :recovery-generation}
                                 "recovery-activate")
    (doseq [workspace-id [:recovery-a :recovery-b]]
      (workspace/initialize-workspace! boundary workspace-id {:before true}))
    (let [make-intent
          (fn [id workspace-id]
            {:intent/id id :operation/id id :operation :workspace/write
             :adapter :workspace :idempotency-key (str id)
             :catalog/id (:catalog/id catalog) :fence 1
             :payload {:workspace workspace-id :path ["after"] :value true}
             :recovery-policy :required})
          receipt-a (adapter/execute! boundary (make-intent :effect-a :recovery-a))
          receipt-b (adapter/execute! boundary (make-intent :effect-b :recovery-b))
          tokens {:step-a (:recovery-token receipt-a)
                  :step-b (:recovery-token receipt-b)}
          plan {:recovery/id :fresh-recovery
                :generation/id :recovery-generation
                :activation/id :recovery-activation :lease-ids #{}
                :recovery/graph {:step-a #{:step-b} :step-b #{}}
                :deadline 100 :timeout-policy :manual-reconciliation}
          halt-hook (fn [point _]
                      (when (= point crash-point)
                        (.halt (Runtime/getRuntime) 73)))]
      (spit (io/file directory "tokens.edn") (pr-str tokens))
      (binding [checkpoint/*checkpoint-hook* halt-hook]
        (recovery/execute-recovery! runtime {:workspace boundary} plan tokens))
      (.halt (Runtime/getRuntime) 74))))
