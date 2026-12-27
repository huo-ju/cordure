(ns ca.jhuo.harness.tasks
  "Resolve host-owned contracts from an immutable composed seed bundle.
  Persistent candidates cannot contribute contracts, handlers or evaluators."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.effect-tool :as effect-tool]
            [ca.jhuo.harness.pure-tool :as pure-tool]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [clojure.set :as set]))

(defn registry [bundle]
  (let [{:keys [root handler-registry]} (runtime/runtime-view bundle)]
    {:contracts (:harness/task-contracts root)
     :handlers handler-registry}))

(defn call [registry descriptor operation & arguments]
  (let [reference (get-in descriptor [:handlers operation])
        handler (get-in registry [:handlers reference])]
    (when-not handler
      (throw (ex-info "Task contract handler is unavailable"
                      {:error/type :task/handler :operation operation})))
    (apply handler arguments)))

(defn resolve!
  "Select a trusted checker contract or a self-describing pure-tool contract."
  [registry manifest]
  (contracts/validate-manifest! manifest)
  (let [m (schema/json-value manifest)
        descriptor (get-in registry [:contracts (get m "tool-name")])
        capabilities (set (get m "capabilities"))]
    (if (#{"pure-tool" "effect-tool"} (get m "kind"))
      (do (when descriptor
            (throw (ex-info "Trusted checker names are reserved" {:error/type :package/reserved-tool})))
          ((if (= "effect-tool" (get m "kind")) effect-tool/contract pure-tool/contract) manifest))
      (do
        (when-not descriptor
          (throw (ex-info "Unknown task contract" {:error/type :task/unknown})))
        (when-not (and (set/subset? capabilities (set (:capabilities descriptor)))
                       (set/subset? (set (:required-capabilities descriptor)) capabilities))
          (throw (ex-info "Capabilities do not satisfy the task contract"
                          {:error/type :package/manifest})))
        (assoc descriptor :kind "pure-checker" :entry "plugin/check"
               :policy-id contracts/policy-id :validation-level "trusted-checker-suite")))))

(defn schemas [registry descriptor capabilities]
  (let [value (if (#{"pure-tool" "effect-tool"} (:kind descriptor))
                (:schemas descriptor)
                (call registry descriptor :schemas capabilities))]
    (doseq [key [:tool-input :worker-input :worker-output]]
      (schema/assert-schema! (get value key)))
    value))

(defn public-contract [registry descriptor]
  (merge (select-keys descriptor [:id :tool-name :capabilities :required-capabilities
                                  :suffixes :authoring :suite-id])
         {:schemas (schemas registry descriptor (:capabilities descriptor))}))
