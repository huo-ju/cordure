(ns ca.jhuo.cordure.kernel.generation
  "Generation authority termination and lifecycle propagation."
  (:require [ca.jhuo.cordure.kernel.shared :as shared]))

(defn terminalize-authority [state generation-id]
  (let [state (reduce-kv
               (fn [result grant-id grant]
                 (if (and (= generation-id (:generation/id grant)) (= :active (:status grant)))
                   (assoc-in result [:grants grant-id :status] :revoked) result))
               state (:grants state))]
    (reduce-kv
     (fn [result intent-id intent]
       (if (and (= generation-id (:generation/id intent))
                (contains? #{:pending :dispatched} (:status intent)))
         (let [dispatched? (= :dispatched (:status intent))
               result (assoc-in result [:intents intent-id :status]
                                (if dispatched? :manual-reconciliation :cancelled))
               bid (shared/borrower-id :intent intent-id)]
           (if (and (not dispatched?) (get-in result [:borrowers bid]))
             (assoc-in result [:borrowers bid :status] :released) result))
         result))
     state (:intents state))))

(defn set-lifecycle
  ([state generation-id status] (set-lifecycle state generation-id status status))
  ([state generation-id generation-status activation-status]
   (reduce #(assoc-in %1 [:activations %2 :status] activation-status)
           (assoc-in state [:generations generation-id :generation/status] generation-status)
           (get-in state [:generations generation-id :activation-ids]))))

(defn root-ids [generation]
  (set (remove nil? (concat (map generation [:entrypoint-root :fact-root :workspace-root
                                              :policy-root :binding-root])
                            (vals (:state-roots generation))))))

(def special-intent-kinds
  #{:lease/release :outbox/commit :outbox/compensation :entity/inspect :recovery})

(defn ordinary-intent? [intent]
  (not (contains? special-intent-kinds (:intent/kind intent))))

(defn domain-admitted?
  "Generation × domain admission matrix. A durable production Intent may
   finish while draining, but no new ordinary business Intent may start there."
  [generation activation intent phase]
  (let [generation-status (:generation/status generation)
        activation-status (:status activation)
        domain (:domain intent)
        inspection? (= :entity/inspect (:intent/kind intent))]
    (and generation activation
         (= (:generation/id generation) (:generation/id activation))
         (case domain
           :candidate
           (and (contains? (if inspection?
                             #{:candidate :ready :failed}
                             #{:candidate :ready})
                           generation-status)
                (contains? (if inspection?
                             #{:candidate :ready :failed}
                             #{:candidate :ready})
                           activation-status))
           :production
           (if (and (= phase :create) (ordinary-intent? intent))
             (and (= :active generation-status) (= :active activation-status))
             (and (contains? #{:active :draining :retained :release-planned}
                             generation-status)
                  (contains? #{:active :draining :retained :release-planned}
                             activation-status)))
           false))))
