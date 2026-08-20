(ns ca.jhuo.cordure.fresh-jvm-release-crash
  "Halts around a durable Workspace Lease release and recovery Receipt."
  (:require [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.root :as root]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "release-crash-v1" :adapter-contracts {}}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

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
                                 "release-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "release-build")
    (workspace/initialize-workspace! boundary :release-workspace {:before true})
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :release-generation
                           :build/id (:build/id build)
                           :activation-ids #{:release-activation} :lease-ids #{}}
              :activations [{:activation/id :release-activation
                             :generation/id :release-generation}]}
     "release-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :release-generation}
                                 "release-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :release-generation}
                                 "release-activate")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :release-generation :fence])
          grant {:grant/id :release-grant :generation/id :release-generation
                 :activation/id :release-activation :domain :production
                 :operations #{:workspace/write} :fence fence}
          acquire-intent {:intent/id :acquire-intent :operation/id :acquire-operation
                          :generation/id :release-generation
                          :activation/id :release-activation
                          :grant/id :release-grant :domain :production
                          :adapter :workspace :operation :workspace/write
                          :idempotency-key "release-acquire"
                          :payload {:workspace :release-workspace
                                    :path ["created"] :value true}
                          :recovery-policy :required :fence fence}
          intent-dispatcher (dispatcher/dispatcher
                             runtime {:workspace boundary}
                             {[:workspace :workspace/write] :recoverable}
                             "cordure-test-bootstrap-authority-2026-08-17")]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "release-grant")
      (coordinator/submit-command! runtime
                                   {:command/type :intent/create :intent acquire-intent}
                                   "acquire-intent")
      (let [receipt (dispatcher/dispatch-intent! intent-dispatcher :acquire-intent)
            token (:recovery-token receipt)
            release-intent {:intent/id :release-intent
                            :operation/id :release-operation
                            :generation/id :release-generation
                            :activation/id :release-activation
                            :domain :production :fence fence
                            :idempotency-key "release-effect"
                            :recovery-policy :retain
                            :payload {:recovery-token token}}
            halt-hook (fn [point _]
                        (when (= point crash-point)
                          (.halt (Runtime/getRuntime) 73)))]
        (coordinator/submit-command!
         runtime {:command/type :lease/acquire-from-receipt
                  :receipt/id (:receipt/id receipt)
                  :lease {:lease/id :workspace-lease :lease/type :workspace
                          :owner-generations #{} :fence fence}}
         "workspace-lease")
        (binding [checkpoint/*checkpoint-hook* halt-hook]
          ((ns-resolve 'ca.jhuo.cordure.coordinator
                       'plan-maintenance-lease-release!)
           runtime {:command/type :lease/plan-release
                    :lease/id :workspace-lease :intent release-intent}
           "release-plan")
          (checkpoint/reached! :lease/release-planned
                               {:lease/id :workspace-lease})
          (dispatcher/dispatch-intent! intent-dispatcher :release-intent)))
      (.halt (Runtime/getRuntime) 74))))
