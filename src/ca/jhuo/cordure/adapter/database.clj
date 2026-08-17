(ns ca.jhuo.cordure.adapter.database
  "Deterministic mock database branch adapter for candidate isolation tests."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.canonical :as canonical]))

(defrecord DatabaseBranchAdapter [branches receipts]
  adapter/BoundaryAdapter
  (execute! [_ intent]
    (or (get @receipts (:idempotency-key intent))
        (let [branch-id (or (get-in intent [:payload :branch/id])
                            (str "branch:" (:operation/id intent)))
              receipt
              (case (:operation intent)
                :database/branch
                (do (swap! branches assoc branch-id
                           {:base (get-in intent [:payload :base]) :data {}})
                    (canonical/with-content-id
                     :receipt :receipt/id
                     {:intent/id (:intent/id intent) :operation/id (:operation/id intent)
                     :status :succeeded :external-ref branch-id
                     :result {:branch/id branch-id}
                     :recovery-token {:recovery/id (canonical/content-id :recovery intent)
                                      :recovery/type :release :adapter :database
                                      :handler :database/drop-branch
                                      :handler/version 1
                                      :catalog/id (:catalog/id intent)
                                      :payload {:branch/id branch-id}
                                      :fence (:fence intent)}}))
                :database/write
                (do (swap! branches assoc-in [branch-id :data (get-in intent [:payload :key])]
                           (get-in intent [:payload :value]))
                    (canonical/with-content-id
                     :receipt :receipt/id
                     {:intent/id (:intent/id intent) :operation/id (:operation/id intent)
                     :status :succeeded :external-ref branch-id
                     :result {:written true}}))
                :database/read
                (canonical/with-content-id
                 :receipt :receipt/id
                 {:intent/id (:intent/id intent) :operation/id (:operation/id intent)
                 :status :succeeded :external-ref branch-id
                 :result (get-in @branches [branch-id :data (get-in intent [:payload :key])])})
                (throw (ex-info "Unsupported database operation"
                                {:error/type :database/operation})))]
          (swap! receipts assoc (:idempotency-key intent) receipt)
          receipt)))
  (reconcile! [_ intent] (get @receipts (:idempotency-key intent)))
  (recover! [_ token]
    (when-not (and (= :database/drop-branch (:handler token))
                   (= 1 (:handler/version token)))
      (throw (ex-info "Unsupported pinned Database recovery handler"
                      {:error/type :recovery/handler-version
                       :handler (:handler token) :version (:handler/version token)})))
    (let [branch-id (get-in token [:payload :branch/id])]
      (swap! branches dissoc branch-id)
      {:status :recovered :branch/id branch-id}))
  (inspect! [_ external-ref] (get @branches external-ref))
  adapter/ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :database/logical-branch-v1
     :lease-keys [:share-key :contract-hash :logical-database :permissions
                  :transaction-semantics]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (and (adapter/contract-equivalent? lease-a lease-b contract)
         (= (get @branches (:external-ref lease-a))
            (get @branches (:external-ref lease-b))))))

(defn database-branch-adapter []
  (->DatabaseBranchAdapter (atom {}) (atom {})))
