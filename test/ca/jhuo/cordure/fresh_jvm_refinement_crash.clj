(ns ca.jhuo.cordure.fresh-jvm-refinement-crash
  "Creates a production-refinement trace, applies an external Workspace effect
   without recording its Receipt, then halts for fresh-JVM reconciliation."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.adapter.workspace :as workspace]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.refinement :as refinement]
            [ca.jhuo.cordure.root :as root]
            [clojure.java.io :as io]))

(def database-v1
  {:component/id :database-v1 :requires #{}
   :provides {:database {:interface/id :database :interface/version 1}}})
(def database-v2
  {:component/id :database-v2 :requires #{}
   :provides {:database {:interface/id :database :interface/version 2}}})
(def api
  {:component/id :api :requires #{:database}
   :provides {:api {:interface/id :api :interface/version 1}}})

(defn -main [directory]
  (let [journal-path (str (io/file directory "journal.edn"))
        runtime-journal (journal/file-journal journal-path)
        harness (refinement/production-harness
                 {:journal runtime-journal
                  :journal-factory #(journal/file-journal journal-path)})]
    (refinement/run-shared-trace!
     harness [{:op :provider/add :component database-v1}
              {:op :component/add :component api}
              {:op :run/begin :run/id :old-run}
              {:op :provider/change :component/id :database-v1
               :replacement database-v2}])
    (let [runtime @(:runtime harness)
          state (refinement/kernel-state harness)
          generation-id (:active-generation state)
          generation (get-in state [:generations generation-id])
          activation-id (first (:activation-ids generation))
          fence (:fence generation)
          grant {:grant/id :refinement-effect-grant
                 :generation/id generation-id :activation/id activation-id
                 :domain :production :operations #{:workspace/write}
                 :fence fence}
          intent {:intent/id :refinement-effect
                  :operation/id :refinement-effect-operation
                  :generation/id generation-id :activation/id activation-id
                  :grant/id :refinement-effect-grant :domain :production
                  :fence fence :adapter :workspace :operation :workspace/write
                  :idempotency-key "refinement-effect"
                  :payload {:workspace :refinement
                            :path ["after-crash"] :value true}
                  :recovery-policy :required}
          boundary (workspace/workspace-adapter
                    (root/file-root-store (str (io/file directory "roots")))
                    (root/file-blob-store (str (io/file directory "blobs")))
                    (str (io/file directory "workspace-heads")))]
      (workspace/initialize-workspace! boundary :refinement {:before true})
      (coordinator/submit-command! runtime
                                   {:command/type :grant/register :grant grant}
                                   "refinement-effect-grant")
      (coordinator/submit-command! runtime
                                   {:command/type :intent/create :intent intent}
                                   "refinement-effect-create")
      (coordinator/submit-command! runtime
                                   {:command/type :intent/dispatch
                                    :intent/id :refinement-effect}
                                   "refinement-effect-dispatch")
      ;; External state is now applied, but no Receipt reaches the Journal.
      (adapter/execute! boundary
                        (get-in (coordinator/read-kernel-state runtime)
                                [:intents :refinement-effect]))
      (.halt (Runtime/getRuntime) 73))))
