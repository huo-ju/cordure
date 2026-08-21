(ns ca.jhuo.cordure.inspector
  "Derived read-only operational views; host Handle caches are intentionally absent."
  (:require [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.telemetry :as telemetry]))

(defn view [runtime]
  (let [state (coordinator/read-kernel-state runtime)]
    {:kernel/root (:kernel/root state)
     :journal/offset (:journal/offset state)
     :active-generation (:active-generation state)
     :generations (into {} (map (fn [[id generation]]
                                  [id (select-keys generation
                                                   [:generation/status :fence
                                                    :activation-ids :lease-ids])]))
                        (:generations state))
     :activations (into {} (map (fn [[id activation]]
                                  [id (select-keys activation
                                                   [:generation/id :status :kind])]))
                        (:activations state))
     :leases (into {} (map (fn [[id lease]]
                             [id (select-keys lease
                                              [:lease/type :state :owner-generations
                                               :fence :error])]))
                   (:leases state))
     :borrow-graph (kernel/borrow-graph state)
     :root-reachability (kernel/root-pin-counts state)
     :pending-intents (->> (:intents state) vals
                           (filter #(contains? #{:pending :dispatched} (:status %)))
                           (mapv #(select-keys % [:intent/id :operation/id :transition/id
                                                 :generation/id :adapter :operation :status])))
     :recoveries (:recoveries state)
     :processes (into {} (map (fn [[id process]]
                                [id (dissoc process :handle)])) (:processes state))
     :candidate-grants (into {}
                             (filter (fn [[_ grant]]
                                       (= :candidate (:domain grant))))
                             (:grants state))
     :outbox (into {} (map (fn [[id item]]
                             [id (select-keys item [:type :status :generation/id
                                                    :receipt/id])])) (:outbox state))
     :audit-tail (vec (take-last 100 (:audit state)))}))

(defn metrics [runtime]
  (let [state (coordinator/read-kernel-state runtime)]
    {:journal/offset (:journal/offset state)
     :generation/count (count (:generations state))
     :generation/retained (count (filter #(= :retained (:generation/status %))
                                         (vals (:generations state))))
     :borrower/live (count (filter #(= :live (:status %))
                                   (vals (:borrowers state))))
     :lease/reused (count (filter #(> (count (:owner-generations %)) 1)
                                  (vals (:leases state))))
     :lease/degraded (count (filter #(contains? #{:degraded :failed :release-failed}
                                                (:state %))
                                    (vals (:leases state))))
     :intent/pending (count (kernel/pending-intent-ids state))
     :recovery/incomplete (count (filter #(not= :completed (:status %))
                                         (vals (:recoveries state))))
     :outbox/backlog (count (filter #(contains? #{:pending :committing
                                                  :manual-reconciliation}
                                                (:status %))
                                    (vals (:outbox state))))
     :telemetry (telemetry/snapshot (:telemetry runtime))}))
