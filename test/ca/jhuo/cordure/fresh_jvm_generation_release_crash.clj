(ns ca.jhuo.cordure.fresh-jvm-generation-release-crash
  "Halts at durable Generation-release prefixes containing a physical Lease."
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
                  :compiler/version "generation-release-crash-v1"
                  :adapter-contracts {} :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(def ^:private release-generation-continuation!
  (do
    (require 'ca.jhuo.cordure.lifecycle)
    (ns-resolve 'ca.jhuo.cordure.lifecycle
                'release-generation-continuation!)))

(defn -main [directory crash-point-name]
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog
                                      (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/trusted-coordinator
                 (journal/file-journal (str (io/file directory "journal.edn")))
                 [catalog] "cordure-test-bootstrap-authority-2026-08-17")
        boundary (workspace/workspace-adapter
                  (root/file-root-store (str (io/file directory "roots")))
                  (root/file-blob-store (str (io/file directory "blobs")))
                  (str (io/file directory "workspace-heads")))
        crash-point (keyword crash-point-name)
        halt-hook (fn [point _]
                    (when (= point crash-point)
                      (.halt (Runtime/getRuntime) 73)))]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 "generation-release-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "generation-release-build")
    (workspace/initialize-workspace! boundary :generation-release
                                     {:before true})
    ;; A bootstrap Generation obtains a real physical Workspace Lease.
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :bootstrap-generation
                           :build/id (:build/id build)
                           :activation-ids #{:bootstrap-activation}
                           :lease-ids #{}}
              :activations [{:activation/id :bootstrap-activation
                             :generation/id :bootstrap-generation}]}
     "bootstrap-stage")
    (coordinator/submit-command! runtime {:command/type :generation/ready
                                          :generation/id :bootstrap-generation}
                                 "bootstrap-ready")
    (coordinator/submit-command! runtime {:command/type :generation/activate
                                          :generation/id :bootstrap-generation}
                                 "bootstrap-active")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :bootstrap-generation :fence])
          grant {:grant/id :bootstrap-grant
                 :generation/id :bootstrap-generation
                 :activation/id :bootstrap-activation :domain :production
                 :operations #{:workspace/write} :fence fence}
          intent {:intent/id :bootstrap-intent
                  :operation/id :bootstrap-operation
                  :generation/id :bootstrap-generation
                  :activation/id :bootstrap-activation
                  :grant/id :bootstrap-grant :domain :production
                  :adapter :workspace :operation :workspace/write
                  :idempotency-key "generation-release-acquire"
                  :payload {:workspace :generation-release
                            :path ["created"] :value true}
                  :recovery-policy :required :fence fence}
          intent-dispatcher (dispatcher/dispatcher
                             runtime {:workspace boundary}
                             {[:workspace :workspace/write] :recoverable}
                             "cordure-test-bootstrap-authority-2026-08-17")]
      (coordinator/submit-command! runtime {:command/type :grant/register
                                            :grant grant}
                                   "bootstrap-grant")
      (coordinator/submit-command! runtime {:command/type :intent/create
                                            :intent intent}
                                   "bootstrap-intent")
      (let [receipt (dispatcher/dispatch-intent! intent-dispatcher
                                                 :bootstrap-intent)]
        (coordinator/submit-command!
         runtime {:command/type :lease/acquire-from-receipt
                  :receipt/id (:receipt/id receipt)
                  :lease {:lease/id :generation-workspace-lease
                          :lease/type :workspace :owner-generations #{}
                          :fence fence}}
         "generation-workspace-lease"))
      (coordinator/submit-command!
       runtime {:command/type :generation/stage
                :generation {:generation/id :release-generation
                             :build/id (:build/id build)
                             :activation-ids #{:release-activation}
                             :lease-ids #{:generation-workspace-lease}}
                :activations [{:activation/id :release-activation
                               :generation/id :release-generation}]}
       "release-stage")
      (coordinator/submit-command! runtime {:command/type :generation/ready
                                            :generation/id :release-generation}
                                   "release-ready")
      (coordinator/submit-command! runtime {:command/type :generation/activate
                                            :generation/id :release-generation}
                                   "release-active")
      (coordinator/submit-command! runtime {:command/type :generation/drain
                                            :generation/id :release-generation}
                                   "release-drain")
      (binding [checkpoint/*checkpoint-hook* halt-hook]
        (checkpoint/reached! :generation/release-before-plan
                             {:generation/id :release-generation})
        (release-generation-continuation!
         runtime intent-dispatcher :release-generation
         "generation-release"
         {:source :generation-drain :generation/id :release-generation}))
      (.halt (Runtime/getRuntime) 74))))
