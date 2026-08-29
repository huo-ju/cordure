(ns ca.jhuo.cordure.fresh-jvm-transition-crash
  "Halts at every semantic boundary of a deterministic Generation Transition."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.program :as program]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "transition-crash-v1"
                  :adapter-contracts {} :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(defn- stage-ready! [runtime build generation-id activation-id prefix]
  (lifecycle/stage-generation!
   runtime {:generation/id generation-id :build/id (:build/id build)
            :activation-ids #{activation-id} :lease-ids #{}}
   [{:activation/id activation-id :generation/id generation-id}]
   prefix))

(defn -main [directory crash-point-name]
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/trusted-coordinator
                 (journal/file-journal (str (io/file directory "journal.edn")))
                 [catalog] "cordure-test-bootstrap-authority-2026-08-17")
        crash-point (keyword crash-point-name)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 "transition-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "transition-build")
    (stage-ready! runtime build :transition-old :transition-old-activation
                  "transition-old")
    (lifecycle/cutover! runtime :transition-old nil "transition-old-active")
    (stage-ready! runtime build :transition-new :transition-new-activation
                  "transition-new")
    (let [halt-hook (fn [point _]
                      (when (= point crash-point)
                        (.halt (Runtime/getRuntime) 73)))]
      (binding [checkpoint/*checkpoint-hook* halt-hook]
        (lifecycle/plan-transition!
         runtime {:transition/id :fresh-transition
                  :transition/type :generation/build
                  :base-generation :transition-old
                  :candidate-generation :transition-new}
         "fresh-transition-plan")
        (lifecycle/start-transition! runtime :fresh-transition
                                     "fresh-transition-applying")
        (lifecycle/mark-transition-ready! runtime :fresh-transition
                                          "fresh-transition-ready")
        (lifecycle/commit-transition! runtime :fresh-transition :transition-new
                                      "fresh-transition-commit")))
    (.halt (Runtime/getRuntime) 74)))
