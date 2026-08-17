(ns ca.jhuo.cordure.adapter
  "Trusted boundary contract and a deterministic mock implementation."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.capability :as capability]
            [ca.jhuo.cordure.kernel :as kernel]))

(defprotocol BoundaryAdapter
  (execute! [adapter intent])
  (reconcile! [adapter intent])
  (recover! [adapter recovery-token])
  (inspect! [adapter external-ref]))

(defprotocol ObservationalEquivalence
  (observation-contract [adapter])
  (equivalent? [adapter lease-a lease-b contract]))

(defprotocol AdapterDomainContract
  (allowed-domains [adapter]))

(def reconciliation-statuses
  #{:applied :not-executed :unknown :conflict})

(defn reconciliation-result
  "Normalizes the result of BoundaryAdapter/reconcile!.

   Existing adapters may return a Receipt directly. Restartable adapters can
   additionally return an explicit decision map. In particular,
   :not-executed is stronger than nil/:unknown and permits a safe retry."
  [value]
  (cond
    (:receipt/id value) {:reconciliation/status :applied :receipt value}
    (contains? reconciliation-statuses (:reconciliation/status value)) value
    (nil? value) {:reconciliation/status :unknown}
    :else {:reconciliation/status :conflict :evidence value}))

(defn assert-adapter-domain! [adapter intent]
  (when (and (satisfies? AdapterDomainContract adapter)
             (not (contains? (allowed-domains adapter) (:domain intent))))
    (throw (ex-info "Adapter rejects Intent from another capability domain"
                    {:error/type :adapter/domain-rejected
                     :domain (:domain intent)
                     :allowed (allowed-domains adapter)})))
  intent)

(defrecord DomainBoundAdapter [delegate domains]
  BoundaryAdapter
  (execute! [this intent]
    (assert-adapter-domain! this intent)
    (execute! delegate intent))
  (reconcile! [this intent]
    (assert-adapter-domain! this intent)
    (reconcile! delegate intent))
  (recover! [_ token] (recover! delegate token))
  (inspect! [_ external-ref] (inspect! delegate external-ref))
  ObservationalEquivalence
  (observation-contract [_] (observation-contract delegate))
  (equivalent? [_ lease-a lease-b contract]
    (equivalent? delegate lease-a lease-b contract))
  AdapterDomainContract
  (allowed-domains [_] domains))

(defn bind-domains [adapter domains]
  (->DomainBoundAdapter adapter (set domains)))

(defn production-adapter [adapter] (bind-domains adapter #{:production}))
(defn candidate-adapter [adapter] (bind-domains adapter #{:candidate}))

(defn contract-equivalent?
  "Data-driven default for Adapter-specific observational contracts."
  [lease-a lease-b {:keys [lease-keys require-healthy?]
                    :or {lease-keys [:share-key :spec-hash :contract-hash]
                         require-healthy? true}}]
  (and (= (select-keys lease-a lease-keys)
          (select-keys lease-b lease-keys))
       (or (not require-healthy?)
           (every? #(contains? #{:ready :degraded} (:state %))
                   [lease-a lease-b]))))

(def candidate-policies
  #{:pure :read-only :overlay :ephemeral :shadow :recoverable
    :emission :production-only})

(defn authorize-intent!
  "Validates the durable Intent against the trusted Grant and operation policy."
  ([intent _grant _operation-policy _current-fence]
   (throw (ex-info "Effect authorization requires the current Kernel State"
                   {:error/type :adapter/kernel-state-required
                    :intent/id (:intent/id intent)})))
  ([state intent grant operation-policy current-fence]
   (when-not (= :pending (:status intent))
     (throw (ex-info "Adapter only executes pending durable intents"
                     {:error/type :adapter/intent-not-pending})))
   (when-let [errors (seq (kernel/intent-authority-errors state intent grant))]
     (throw (ex-info "Intent authority is no longer valid"
                     {:error/type :adapter/authority-invalid
                      :intent/id (:intent/id intent) :errors (vec errors)})))
   (when-not (= (:fence grant) (:fence intent) current-fence)
     (throw (ex-info "Intent fence is stale" {:error/type :adapter/stale-fence})))
   (when-not (contains? candidate-policies operation-policy)
     (throw (ex-info "Operation has no candidate policy"
                     {:error/type :adapter/missing-policy})))
   (capability/authorize-constraints! intent grant)
   (cond
     (and (= :candidate (:domain intent))
          (= :production-only operation-policy))
     (throw (ex-info "Production-only operation rejected in candidate domain"
                     {:error/type :adapter/candidate-rejected}))

     (and (= :candidate (:domain intent))
          (= :emission operation-policy))
     :candidate-sink

     :else :authorized)))

(defrecord MockAdapter [operations]
  BoundaryAdapter
  (execute! [_ intent]
    (let [key (:idempotency-key intent)]
      (or (get @operations key)
          (let [receipt (canonical/with-content-id
                         :receipt :receipt/id
                         {:intent/id (:intent/id intent)
                          :operation/id (:operation/id intent)
                          :status :succeeded
                          :external-ref (str "mock:" key)
                          :result (:payload intent)
                          :recovery-token
                          (when (= :required (:recovery-policy intent))
                            {:recovery/id (canonical/content-id :recovery intent)
                             :recovery/type :release
                             :adapter (:adapter intent)
                             :handler :mock/release
                             :handler/version 1
                             :catalog/id (:catalog/id intent)
                             :payload {:idempotency-key key}
                             :fence (:fence intent)})})]
            (swap! operations assoc key receipt)
            receipt))))
  (reconcile! [_ intent] (get @operations (:idempotency-key intent)))
  (recover! [_ token]
    (swap! operations dissoc (get-in token [:payload :idempotency-key]))
    {:status :recovered :recovery/id (:recovery/id token)})
  (inspect! [_ external-ref]
    (some (fn [[_ receipt]]
            (when (= external-ref (:external-ref receipt)) receipt))
          @operations))
  ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :mock/logical-resource-v1
     :lease-keys [:share-key :spec-hash :contract-hash]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (contract-equivalent? lease-a lease-b contract)))

(defn mock-adapter [] (->MockAdapter (atom {})))
