(ns ca.jhuo.cordure.fresh-jvm-workspace-crash
  "Child process used by the v0.3 Outbox crash matrix. It halts at one named
   durability boundary selected by argv."
  (:require [ca.jhuo.cordure.adapter.database-file :as database-file]
            [ca.jhuo.cordure.adapter.process :as process]
            [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.root :as root]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:value :resource}
                  :compiler/version "crash-v1"
                  :adapter-contracts
                  {[:process :process/start :release]
                   {:adapter-contract/version 1 :adapter :process
                    :operation :process/start :recovery/type :release
                    :handler :process/terminate :handler/version 1}}
                  :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:workspace-owner {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(defn -main [directory crash-point-name & [adapter-name]]
  (let [normalized (program/normalize-program catalog program-form)
        ir (program/validate-ir catalog normalized)
        build (program/build-artifact catalog ir :jvm)
        runtime (coordinator/trusted-coordinator
                 (journal/file-journal (str (io/file directory "journal.edn")))
                 [catalog] "cordure-test-bootstrap-authority-2026-08-17")
        adapter-kind (keyword (or adapter-name "workspace"))
        boundary (case adapter-kind
                   :workspace
                   (workspace/workspace-adapter
                    (root/file-root-store (str (io/file directory "roots")))
                    (root/file-blob-store (str (io/file directory "blobs")))
                    (str (io/file directory "workspace-heads")))
                   :database-file
                   (database-file/file-database-adapter
                    (str (io/file directory "database.edn")))
                   :process
                   (process/process-adapter
                    (str (io/file directory "process-markers")))
                   :managed-process
                   (process/process-adapter
                    (str (io/file directory "process-markers"))))
        crash-point (keyword crash-point-name)
        adapter-key (if (= :managed-process adapter-kind) :process adapter-kind)
        operation (case adapter-kind
                    :workspace :workspace/write
                    :database-file :database/write
                    (:process :managed-process) :process/start)
        payload (case adapter-kind
                  :workspace {:workspace :production
                              :path ["after"] :value true}
                  :database-file {:key :after :value true}
                  (:process :managed-process)
                  {:command ["sh" "-c" "exec sleep 30"]})]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register :program normalized}
                                 "fresh-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "fresh-build")
    (when (= :workspace adapter-kind)
      (workspace/initialize-workspace! boundary :production {:before true}))
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :fresh-generation
                           :build/id (:build/id build)
                           :activation-ids #{:fresh-activation} :lease-ids #{}}
              :activations [{:activation/id :fresh-activation
                             :generation/id :fresh-generation}]}
     "fresh-stage")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :fresh-generation}
                                 "fresh-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :fresh-generation}
                                 "fresh-activate")
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin :run/id :fresh-run}
                                 "fresh-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :fresh-generation :fence])
          grant {:grant/id :fresh-grant :generation/id :fresh-generation
                 :activation/id :fresh-activation :domain :production
                 :operations #{operation} :fence fence}
          intent {:intent/id :fresh-intent :operation/id :fresh-operation
                  :generation/id :fresh-generation
                  :activation/id :fresh-activation :grant/id :fresh-grant
                  :domain :production :adapter adapter-key
                  :operation operation :idempotency-key "fresh-write"
                  :payload payload
                  :recovery-policy :required :fence fence}
          item {:outbox/id :fresh-outbox :run/id :fresh-run
                :generation/id :fresh-generation
                :activation/id :fresh-activation :domain :production
                :type operation :payload (:payload intent)
                :idempotency-key "fresh-write"
                :commit-policy :after-state-commit}
          intent-dispatcher
          (dispatcher/dispatcher
           runtime {adapter-key boundary}
           {[adapter-key operation] :recoverable}
           "cordure-test-bootstrap-authority-2026-08-17")]
      (coordinator/submit-command! runtime {:command/type :grant/register :grant grant}
                                   "fresh-grant")
      (when-not (= :managed-process adapter-kind)
        (outbox/stage! runtime item "fresh-outbox-stage"))
      (binding [checkpoint/*checkpoint-hook*
                (fn [point context]
                  (when (= point crash-point)
                    (when-let [pid (:pid context)]
                      (spit (io/file directory "orphan-process.pid") (str pid)))
                    (.halt (Runtime/getRuntime) 73)))]
        (if (= :managed-process adapter-kind)
          (lifecycle/start-process!
           runtime intent-dispatcher
           {:process/id :fresh-managed-process
            :generation/id :fresh-generation
            :activation/id :fresh-activation
            :lease-ids #{} :root-ids #{}}
           intent "fresh-managed-process")
          (outbox/commit! runtime intent-dispatcher :fresh-outbox intent)))
      (.halt (Runtime/getRuntime) 74))))
