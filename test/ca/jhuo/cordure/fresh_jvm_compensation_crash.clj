(ns ca.jhuo.cordure.fresh-jvm-compensation-crash
  "Halts at every durable/effect boundary of an atomic Outbox compensation."
  (:require [ca.jhuo.cordure.adapter.database-file :as database]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.supervisor :as supervisor]
            [clojure.java.io :as io]))

(def catalog
  (let [semantic {:node-types #{:resource}
                  :compiler/version "compensation-crash-v1"
                  :adapter-contracts {} :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def program-form
  {:definitions {:resource {:kind :resource}}
   :wiring {} :resources {} :policies {}})

(defn- effect-intent [id operation-id key value fence]
  {:intent/id id :operation/id operation-id
   :generation/id :compensation-generation
   :activation/id :compensation-activation
   :grant/id :compensation-grant :domain :production
   :adapter :database-file :operation :database/write
   :idempotency-key key :payload {:key :answer :value value}
   :recovery-policy :retain :fence fence})

(defn -main [directory crash-point-name]
  (let [normalized (program/normalize-program catalog program-form)
        build (program/build-artifact catalog (program/validate-ir catalog normalized)
                                      :jvm)
        runtime (coordinator/trusted-coordinator
                 (journal/file-journal (str (io/file directory "journal.edn")))
                 [catalog] "cordure-test-bootstrap-authority-2026-08-17")
        boundary (database/file-database-adapter
                  (str (io/file directory "database.edn")))
        intent-dispatcher (dispatcher/dispatcher
                           runtime {:database-file boundary}
                           {[:database-file :database/write] :recoverable}
                           "cordure-test-bootstrap-authority-2026-08-17")
        crash-point (keyword crash-point-name)]
    (if (get-in (coordinator/read-kernel-state runtime)
                [:outbox :compensated-write])
      (let [halt-hook (fn [point _]
                        (when (= point crash-point)
                          (.halt (Runtime/getRuntime) 73)))]
        (binding [checkpoint/*checkpoint-hook* halt-hook]
          (supervisor/recover-runtime!
           {:runtime runtime :adapters {:database-file boundary}
            :bootstrap-secret "cordure-test-bootstrap-authority-2026-08-17"
            :policies {[:database-file :database/write] :recoverable}}))
        (.halt (Runtime/getRuntime) 74))
      (do
        (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 "compensation-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "compensation-build")
    (coordinator/submit-command!
     runtime {:command/type :generation/stage
              :generation {:generation/id :compensation-generation
                           :build/id (:build/id build)
                           :activation-ids #{:compensation-activation}
                           :lease-ids #{}}
              :activations [{:activation/id :compensation-activation
                             :generation/id :compensation-generation}]}
     "compensation-stage-generation")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/ready
                                  :generation/id :compensation-generation}
                                 "compensation-ready")
    (coordinator/submit-command! runtime
                                 {:command/type :generation/activate
                                  :generation/id :compensation-generation}
                                 "compensation-activate")
    (coordinator/submit-command! runtime
                                 {:command/type :run/begin
                                  :run/id :compensation-run}
                                 "compensation-run")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations :compensation-generation :fence])
          original (effect-intent :original-intent :original-operation
                                  "original-write" 42 fence)
          compensation (effect-intent :compensation-intent
                                      :compensation-operation
                                      "compensation-write" 0 fence)]
      (coordinator/submit-command!
       runtime {:command/type :grant/register
                :grant {:grant/id :compensation-grant
                        :generation/id :compensation-generation
                        :activation/id :compensation-activation
                        :domain :production :operations #{:database/write}
                        :fence fence}}
       "compensation-grant")
      (outbox/stage!
       runtime {:outbox/id :compensated-write :run/id :compensation-run
                :type :database/write :payload {:key :answer :value 42}
                :idempotency-key "original-write"}
       "compensation-stage-outbox")
      (outbox/commit! runtime intent-dispatcher :compensated-write original)
      (let [halt-hook (fn [point _]
                        (when (= point crash-point)
                          (.halt (Runtime/getRuntime) 73)))]
        (binding [checkpoint/*checkpoint-hook* halt-hook]
          (outbox/compensate! runtime :compensated-write
                              {:type :database/write :value 0}
                              :test-correction compensation)
          (outbox/execute-compensation! runtime intent-dispatcher
                                        :compensated-write compensation)))
        (.halt (Runtime/getRuntime) 74))))))
