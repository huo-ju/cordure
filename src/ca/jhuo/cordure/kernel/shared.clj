(ns ca.jhuo.cordure.kernel.shared
  "Dependency-free Kernel construction, lookup, and workflow grammar helpers."
  (:require [clojure.set :as set]))

(def trusted-workflow-grammar
  "Kernel-owned finite work grammar with strict spawning descent."
  {:run {:work-budget 4096 :handler/key :cordure.workflow/run :handler/version 1}
   :command {:work-budget 8 :handler/key :cordure.workflow/command :handler/version 1}
   :intent {:work-budget 1 :handler/key :cordure.workflow/intent :handler/version 1}
   :outbox {:work-budget 5 :handler/key :cordure.workflow/outbox :handler/version 1}
   :process {:work-budget 2 :handler/key :cordure.workflow/process :handler/version 1}
   :recovery {:handler/key :cordure.workflow/recovery :handler/version 1}
   :generation-release {:handler/key :cordure.workflow/generation-release :handler/version 1}
   :lease-release {:work-budget 1 :handler/key :cordure.workflow/lease-release
                   :handler/version 1}
   :inspection {:work-budget 1 :handler/key :cordure.workflow/inspection
                :handler/version 1}})

(def workflow-control-fields
  #{:work-budget :work/remaining :handler/key :handler/version
    :handler/registry-id})

(defn borrower-id [borrower-type id] [borrower-type id])

(defn live-borrower [borrower-type id authority authority-fields extra]
  (merge {:borrower/id (borrower-id borrower-type id)
          :borrower/type borrower-type}
         (select-keys authority authority-fields) extra {:status :live}))

(defn fail [message data]
  (throw (ex-info message data)))

(defn require-entity [state table id]
  (or (get-in state [table id])
      (fail "Referenced kernel entity does not exist"
            {:error/type :kernel/not-found :table table :id id})))

(defn require-condition! [condition message data]
  (when-not condition (fail message data)))

(defn require-absent! [state table id message data]
  (when (get-in state [table id]) (fail message data)))

(defn timeout-evidence [event]
  (select-keys event [:now :deadline :reason]))

(defn timeout-terminal-status [policy]
  (case policy
    :cancel :cancelled
    :revoke :revoked
    :manual-reconciliation))

(defn record-timeout [state entity-path event]
  (assoc-in state (conj entity-path :timeout) (timeout-evidence event)))

(defn event [event-type data] (assoc data :event/type event-type))

(defn result [events reply] {:events (vec events) :reply reply})

(defn trusted-workflow-handler? [kind record]
  (let [descriptor (get trusted-workflow-grammar kind)]
    (= (select-keys descriptor [:handler/key :handler/version])
       (select-keys record [:handler/key :handler/version]))))

(defn reject-workflow-control! [record context]
  (when-let [fields (seq (set/intersection workflow-control-fields
                                            (set (keys record))))]
    (fail "Workflow budget and handler are Kernel-owned"
          {:error/type :progress/workflow-control-forbidden
           :context context :fields (set fields)})))

(defn workflow-fields
  ([kind]
   (workflow-fields kind nil))
  ([kind work-budget]
   (let [descriptor (get trusted-workflow-grammar kind)
         budget (or work-budget (:work-budget descriptor))]
     (cond-> (select-keys descriptor [:handler/key :handler/version])
       budget (assoc :work-budget budget :work/remaining budget)))))

(defn require-work-potential! [record consumed context]
  (when (< (long (or (:work/remaining record) 0)) consumed)
    (fail "Parent workflow exhausted its finite spawn budget"
          {:error/type :progress/work-budget-exhausted
           :context context :required consumed
           :remaining (:work/remaining record)})))
