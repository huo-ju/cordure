(ns ca.jhuo.cordure.fresh-jvm-cutover-crash
  "Halts a fresh JVM at a Coordinator durability boundary during cutover."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.program :as program]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "cutover-crash-v1"
                  :adapter-contracts {} :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(defn- stage! [runtime build generation-id activation-id]
  (coordinator/submit-command!
   runtime {:command/type :generation/stage
            :generation {:generation/id generation-id :build/id (:build/id build)
                         :activation-ids #{activation-id} :lease-ids #{}}
            :activations [{:activation/id activation-id
                           :generation/id generation-id}]}
   (str "stage:" generation-id))
  (coordinator/submit-command!
   runtime {:command/type :generation/ready :generation/id generation-id}
   (str "ready:" generation-id)))

(defn -main [directory crash-point-name]
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/trusted-coordinator
                 (journal/file-journal (str (io/file directory "journal.edn")))
                 [catalog] "cordure-test-bootstrap-authority-2026-08-17")
        crash-point (keyword crash-point-name)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register :program normalized}
                                 "program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "build")
    (stage! runtime build :cutover-old :cutover-old-activation)
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :cutover-old}
                                 "activate:old")
    (stage! runtime build :cutover-new :cutover-new-activation)
    (binding [checkpoint/*checkpoint-hook*
              (fn [point _]
                (when (= point crash-point)
                  (.halt (Runtime/getRuntime) 73)))]
      (coordinator/submit-command! runtime
                                   {:command/type :generation/activate
                                    :generation/id :cutover-new}
                                   "activate:new"))
    (.halt (Runtime/getRuntime) 74)))
