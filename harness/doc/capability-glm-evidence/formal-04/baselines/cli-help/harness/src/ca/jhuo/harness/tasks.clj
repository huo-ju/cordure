(ns ca.jhuo.harness.tasks
  "Resolve host-owned contracts from an immutable composed seed bundle.
  Persistent candidates cannot contribute contracts, handlers or evaluators."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.schema :as schema]
            [clojure.set :as set]))

(defn registry [bundle]
  {:contracts (get-in bundle [:runtime :root :harness/task-contracts])
   :handlers (get-in bundle [:runtime :handler-registry])})

(defn call [registry descriptor operation & arguments]
  (let [reference (get-in descriptor [:handlers operation])
        handler (get-in registry [:handlers reference])]
    (when-not handler
      (throw (ex-info "Task contract handler is unavailable"
                      {:error/type :task/handler :operation operation})))
    (apply handler arguments)))

(defn resolve!
  "Validate the envelope and the selected trusted task's capability contract."
  [registry manifest]
  (contracts/validate-manifest! manifest)
  (let [m (schema/json-value manifest)
        descriptor (get-in registry [:contracts (get m "tool-name")])
        capabilities (set (get m "capabilities"))]
    (when-not descriptor
      (throw (ex-info "Unknown task contract" {:error/type :task/unknown})))
    (when-not (and (set/subset? capabilities (set (:capabilities descriptor)))
                   (set/subset? (set (:required-capabilities descriptor)) capabilities))
      (throw (ex-info "Capabilities do not satisfy the task contract"
                      {:error/type :package/manifest})))
    descriptor))

(defn schemas [registry descriptor capabilities]
  (let [value (call registry descriptor :schemas capabilities)]
    (doseq [key [:tool-input :worker-input :worker-output]]
      (schema/assert-schema! (get value key)))
    value))

(defn public-contract [registry descriptor]
  (merge (select-keys descriptor [:id :tool-name :capabilities :required-capabilities
                                  :suffixes :authoring :suite-id])
         {:schemas (schemas registry descriptor (:capabilities descriptor))}))
