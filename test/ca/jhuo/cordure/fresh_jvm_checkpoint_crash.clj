(ns ca.jhuo.cordure.fresh-jvm-checkpoint-crash
  "Halts around atomic checkpoint publication or Journal compaction."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.program :as program]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "checkpoint-crash-v1"
                  :adapter-contracts {}}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(defn -main [directory mode-name crash-point-name]
  (let [journal-path (str (io/file directory "journal.edn"))
        checkpoint-path (str (io/file directory "checkpoint.edn"))
        journal-store (journal/file-journal journal-path)
        runtime (coordinator/trusted-coordinator
                 journal-store [catalog]
                 "cordure-test-bootstrap-authority-2026-08-17")
        normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        mode (keyword mode-name)
        crash-point (keyword crash-point-name)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register :program normalized}
                                 "checkpoint-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "checkpoint-build")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :checkpoint-generation
                           :build/id (:build/id build)
                           :activation-ids #{:checkpoint-activation}
                           :lease-ids #{}}
              :activations [{:activation/id :checkpoint-activation
                             :generation/id :checkpoint-generation}]}
     "checkpoint-stage")
    (let [snapshot (coordinator/create-checkpoint!
                    runtime :fresh-checkpoint 1 kernel/checkpoint-schema-version)
          halt-hook (fn [point _]
                      (when (= point crash-point)
                        (.halt (Runtime/getRuntime) 73)))]
      (case mode
        :checkpoint
        (binding [checkpoint/*checkpoint-hook* halt-hook]
          (journal/write-checkpoint! checkpoint-path snapshot))

        :compaction
        (do
          (journal/write-checkpoint! checkpoint-path snapshot)
          (binding [checkpoint/*checkpoint-hook* halt-hook]
            (journal/compact-file-journal! journal-store
                                           (:journal/offset (:state snapshot))
                                           (constantly false)))))
      (.halt (Runtime/getRuntime) 74))))
