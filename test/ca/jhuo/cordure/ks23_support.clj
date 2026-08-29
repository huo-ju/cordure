(ns ca.jhuo.cordure.ks23-support
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.modules.ks23 :as modules]
            [ca.jhuo.cordure.program :as program]))

(def bootstrap-secret "ks23-module-experiment-authority-2026")
(def generation-id :ks23-generation)
(def activation-id :ks23-activation)
(def grant-id :ks23-grant)

(defn module-catalog
  ([] (module-catalog modules/specs))
  ([specs]
   (let [semantic {:compiler/version 1 :symbols {} :candidate-policies {}
                   :adapter-contracts {} :recovery-handlers {}
                   :module-specs specs}]
     (assoc semantic :catalog/id
            (canonical/content-id :catalog semantic)))))

(defn runtime-context
  ([] (modules/runtime-context))
  ([host specs]
   (checkpoint-schema/runtime-context
    host specs #{:kernel/intent-request :kernel/borrower-request})))

(defn open-runtime
  ([journal]
   (open-runtime journal (module-catalog) (runtime-context)))
  ([journal catalog context]
   (coordinator/trusted-coordinator-with-context
    journal [catalog] bootstrap-secret context)))

(defn provision! [runtime catalog]
  (let [normalized (program/normalize-program
                    catalog {:definitions {} :wiring {} :resources {}
                             :policies {}})
        build (program/build-artifact
               catalog (program/validate-ir catalog normalized) :sci)]
    (coordinator/submit-command!
     runtime {:command/type :program/register :program normalized}
     "ks23:program")
    (coordinator/submit-command!
     runtime {:command/type :build/register :build build}
     "ks23:build")
    (coordinator/submit-command!
     runtime
     {:command/type :generation/stage
      :generation {:generation/id generation-id :build/id (:build/id build)
                   :activation-ids #{activation-id} :lease-ids #{}}
      :activations [{:activation/id activation-id
                     :generation/id generation-id}]}
     "ks23:stage")
    (coordinator/submit-command!
     runtime {:command/type :generation/ready :generation/id generation-id}
     "ks23:ready")
    (coordinator/submit-command!
     runtime {:command/type :generation/activate :generation/id generation-id}
     "ks23:activate")
    (let [fence (get-in (coordinator/read-kernel-state runtime)
                        [:generations generation-id :fence])]
      (coordinator/submit-command!
       runtime
       {:command/type :grant/register
        :grant {:grant/id grant-id :generation/id generation-id
                :activation/id activation-id :domain :production
                :fence fence :operations #{:timer/register}}}
       "ks23:grant"))
    build))

(defn environment
  ([journal]
   (environment journal (module-catalog) (runtime-context)))
  ([journal catalog context]
   (let [runtime (open-runtime journal catalog context)
         build (provision! runtime catalog)]
     {:journal journal :runtime runtime :catalog catalog :context context
      :build build})))

(defn install!
  [{:keys [runtime catalog build]} spec instance-key request-key]
  (let [fence (get-in (coordinator/read-kernel-state runtime)
                      [:generations generation-id :fence])]
    (:module/instance-id
     (coordinator/submit-command!
      runtime
      {:command/type :module/install
       :module/ref (select-keys spec module-runtime/module-ref-keys)
       :module/instance-key instance-key
       :catalog/id (:catalog/id catalog)
       :catalog-runtime/id
       (get-in build [:catalog-runtime :catalog-runtime/id])
       :generation/id generation-id :activation/id activation-id
       :grant/id grant-id :fence fence}
      request-key))))

(defn module-command!
  [runtime instance-id operation payload request-key]
  (coordinator/submit-command!
   runtime {:command/type :module/command
            :module/instance-id instance-id
            :module/command {:module/command-type operation
                             :module/payload payload}}
   request-key))

(defn instance-record [runtime instance-id]
  (get-in (coordinator/read-kernel-state runtime)
          [:kernel/modules :records instance-id]))

(defn signal-subject [runtime instance-id]
  (select-keys (instance-record runtime instance-id)
               [:generation/id :activation/id :fence]))

(defn child-intents [runtime instance-id]
  (->> (:intents (coordinator/read-kernel-state runtime))
       vals
       (filter #(= instance-id
                   (get-in % [:module/correlation :module/instance-id])))
       (sort-by (comp pr-str :intent/id)) vec))
