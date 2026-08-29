(ns ca.jhuo.cordure.fresh-jvm-recovery-crash
  "Halts around a two-step durable Recovery DAG."
  (:require [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.recovery :as recovery]
            [ca.jhuo.cordure.root :as root]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "recovery-crash-v1" :adapter-contracts {}
                  :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(def ^:private submit-recovery-admission!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'submit-recovery-admission!))

(defn -main [directory crash-point-name]
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/trusted-coordinator
                 (journal/file-journal (str (io/file directory "journal.edn")))
                 [catalog] "cordure-test-bootstrap-authority-2026-08-17")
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
    (doseq [workspace-id [:recovery-a :recovery-b]]
      (workspace/initialize-workspace! boundary workspace-id {:before true}))
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :recovery-generation :fence])
          _ (coordinator/submit-command!
             runtime {:command/type :grant/register
                      :grant {:grant/id :recovery-grant
                              :generation/id :recovery-generation
                              :activation/id :recovery-activation
                              :domain :candidate :fence fence
                              :operations #{:workspace/write}}}
             "recovery-grant")
          intent-dispatcher
          (dispatcher/dispatcher
           runtime {:workspace boundary}
           {[:workspace :workspace/write] :recoverable}
           "cordure-test-bootstrap-authority-2026-08-17")
          make-intent
          (fn [id workspace-id]
            {:intent/id id :operation/id id :operation :workspace/write
             :generation/id :recovery-generation
             :activation/id :recovery-activation
             :grant/id :recovery-grant :domain :candidate
             :adapter :workspace :idempotency-key (str id) :fence fence
             :payload {:workspace workspace-id :path ["after"] :value true}
             :recovery-policy :required})
          intent-a (make-intent :effect-a :recovery-a)
          intent-b (make-intent :effect-b :recovery-b)
          _ (coordinator/submit-command!
             runtime {:command/type :intent/create :intent intent-a}
             "recovery-intent-a")
          _ (coordinator/submit-command!
             runtime {:command/type :intent/create :intent intent-b}
             "recovery-intent-b")
          receipt-a (dispatcher/dispatch-intent! intent-dispatcher :effect-a)
          receipt-b (dispatcher/dispatch-intent! intent-dispatcher :effect-b)
          token-a (:recovery-token receipt-a)
          token-b (:recovery-token receipt-b)
          token-a-id (:recovery/id token-a)
          token-b-id (:recovery/id token-b)
          plan {:recovery/id :fresh-recovery
                :parent {:parent/type :transition
                         :parent/id :fresh-recovery-transition}
                :generation/id :recovery-generation
                :activation/id :recovery-activation :lease-ids #{}
                :recovery/graph {token-a-id #{token-b-id} token-b-id #{}}
                :deadline 100 :timeout-policy :manual-reconciliation}
          _ (coordinator/submit-command!
             runtime {:command/type :transition/plan
                      :transition {:transition/id :fresh-recovery-transition}}
             "fresh-recovery-transition-plan")
          _ (coordinator/submit-command!
             runtime {:command/type :transition/change-status
                      :transition/id :fresh-recovery-transition
                      :status :applying}
             "fresh-recovery-transition-applying")
          _ (submit-recovery-admission!
             intent-dispatcher
             {:command/type :transition/change-status
              :transition/id :fresh-recovery-transition :status :aborting
              :candidate-generation :recovery-generation
              :recovery plan
              :failure :fresh-recovery-test}
             "fresh-recovery-transition-aborting")
          halt-hook (fn [point _]
                      (when (= point crash-point)
                        (.halt (Runtime/getRuntime) 73)))]
      (binding [checkpoint/*checkpoint-hook* halt-hook]
        (checkpoint/reached! :recovery/planned {:recovery/id :fresh-recovery})
        (recovery/execute-recovery! runtime intent-dispatcher plan))
      (.halt (Runtime/getRuntime) 74))))
