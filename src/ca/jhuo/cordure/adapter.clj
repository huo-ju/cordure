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

(def recovery-statuses
  #{:recovered :already-recovered :failed :conflict :unknown})

(def inspection-statuses
  #{:present :absent :conflict :unknown})

(def adapter-result-version 2)

(def intent-subject-fields
  [:intent/id :operation/id :generation/id :activation/id :domain :fence
   :catalog/id :grant/id :adapter :operation :idempotency-key :effect/owner])

(defn- exact-keys? [value required allowed]
  (and (every? #(contains? value %) required)
       (every? allowed (keys value))))

(defn intent-subject-id [intent]
  (canonical/content-id
   :intent-subject
   (select-keys intent intent-subject-fields)))

(defn recovery-subject-id [token]
  (canonical/content-id :recovery-subject token))

(defn inspection-subject-id [external-ref]
  (canonical/content-id :inspection-subject external-ref))

(defn reconciliation-outcome
  ([intent status]
   (reconciliation-outcome intent status nil))
  ([intent status payload]
   (merge {:result/version adapter-result-version
           :result/type :reconciliation
           :subject/id (intent-subject-id intent)
           :reconciliation/status status}
          (case status
            :applied {:receipt payload}
            :not-executed {:evidence payload}
            :unknown {}
            :conflict {:evidence payload}))))

(defn recovery-outcome
  ([token status] (recovery-outcome token status nil))
  ([token status evidence]
   (cond-> {:result/version adapter-result-version
            :result/type :recovery
            :subject/id (recovery-subject-id token)
            :recovery/status status}
     (contains? #{:failed :conflict :unknown} status)
     (assoc :evidence evidence))))

(defn inspection-outcome
  ([external-ref status] (inspection-outcome external-ref status nil))
  ([external-ref status payload]
   (merge {:result/version adapter-result-version
           :result/type :inspection
           :subject/id (inspection-subject-id external-ref)
           :inspection/status status}
          (case status
            :present {:observation {:external-ref external-ref
                                    :present? true
                                    :value payload}}
            :absent {}
            :conflict {:evidence payload}
            :unknown {:evidence payload}))))

(defn assert-execute-result!
  "Validates the closed Receipt grammar returned by execute!/reconcile!."
  [intent value context]
  (canonical/assert-strict-edn! value context)
  (let [required #{:result/version :result/type :subject/id
                   :intent/id :operation/id
                   :status :receipt/id}
        succeeded-allowed (into required [:external-ref :result :recovery-token])
        failed-required (conj required :error :effect/status)
        not-applied-keys failed-required
        possibly-applied-keys (into failed-required
                                    [:external-ref :result :recovery-token])]
  (when-not (and (map? value)
                 (= adapter-result-version (:result/version value))
                 (= :execute (:result/type value))
                 (= (intent-subject-id intent) (:subject/id value))
                 (= (:intent/id intent) (:intent/id value))
                 (= (:operation/id intent) (:operation/id value))
                 (contains? #{:succeeded :failed} (:status value))
                 (string? (:receipt/id value))
                 (case (:status value)
                   :succeeded (exact-keys? value required succeeded-allowed)
                   :failed
                   (case (:effect/status value)
                     :not-applied (= not-applied-keys (set (keys value)))
                     :possibly-applied
                     (and (= possibly-applied-keys (set (keys value)))
                          (= :process (get-in intent [:effect/owner
                                                      :owner/type]))
                          (some? (:external-ref value))
                          (map? (:recovery-token value)))
                     false)
                   false))
    (throw (ex-info "Adapter result is not an attributed Receipt"
                    {:error/type :adapter/result-grammar
                     :context context :intent/id (:intent/id intent)})))
  (canonical/assert-content-id! :receipt :receipt/id value)
  value))

(defn assert-reconciliation-result!
  "Validates the exact, subject-bound reconciliation result union."
  [intent value]
  (canonical/assert-strict-edn! value :adapter-reconcile-result)
  (let [status (:reconciliation/status value)
        base #{:result/version :result/type :subject/id
               :reconciliation/status}
        expected-keys (case status
                        :applied (conj base :receipt)
                        :not-executed (conj base :evidence)
                        :unknown base
                        :conflict (conj base :evidence)
                        nil)]
    (when-not (and (map? value)
                   (= adapter-result-version (:result/version value))
                   (= :reconciliation (:result/type value))
                   (= (intent-subject-id intent) (:subject/id value))
                   (contains? reconciliation-statuses status)
                   (= expected-keys (set (keys value)))
                   (or (not= :applied status)
                       (map? (:receipt value))))
    (throw (ex-info "Adapter reconciliation result is outside its grammar"
                    {:error/type :adapter/result-grammar
                     :context :adapter-reconcile-result})))
    (when (= :applied status)
      (assert-execute-result! intent (:receipt value)
                              :adapter-reconcile-receipt))
    value))

(defn assert-recovery-result!
  ([_value context]
   (throw (ex-info "Recovery result validation requires its durable subject"
                   {:error/type :adapter/result-grammar :context context})))
  ([token value context]
  (canonical/assert-strict-edn! value context)
  (let [status (:recovery/status value)
        base #{:result/version :result/type :subject/id :recovery/status}
        expected-keys (if (contains? #{:failed :conflict :unknown} status)
                        (conj base :evidence) base)]
  (when-not (and (map? value)
                 (= adapter-result-version (:result/version value))
                 (= :recovery (:result/type value))
                 (= (recovery-subject-id token) (:subject/id value))
                 (contains? recovery-statuses status)
                 (= expected-keys (set (keys value))))
    (throw (ex-info "Adapter recovery result is outside its grammar"
                    {:error/type :adapter/result-grammar :context context})))
  value)))

(defn assert-inspection-result!
  ([_value]
   (throw (ex-info "Inspection result validation requires its durable subject"
                   {:error/type :adapter/result-grammar
                    :context :adapter-inspection-result})))
  ([external-ref value]
  (canonical/assert-strict-edn! value :adapter-inspection-result)
  (let [status (:inspection/status value)
        base #{:result/version :result/type :subject/id :inspection/status}
        expected-keys (case status
                        :present (conj base :observation)
                        :absent base
                        :conflict (conj base :evidence)
                        :unknown (conj base :evidence)
                        nil)]
  (when-not (and (map? value)
                 (= adapter-result-version (:result/version value))
                 (= :inspection (:result/type value))
                 (= (inspection-subject-id external-ref) (:subject/id value))
                 (contains? inspection-statuses status)
                 (= expected-keys (set (keys value)))
                 (or (not= :present status)
                     (let [observation (:observation value)]
                       (and (map? observation)
                            (= #{:external-ref :present? :value}
                               (set (keys observation)))
                            (= external-ref (:external-ref observation))
                            (true? (:present? observation))))))
    (throw (ex-info "Adapter inspection result is outside its grammar"
                    {:error/type :adapter/result-grammar
                     :context :adapter-inspection-result})))
  value)))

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
  (recover! [this token]
    (assert-adapter-domain! this token)
    (recover! delegate token))
  (inspect! [this inspection]
    (assert-adapter-domain! this inspection)
    (inspect! delegate (:external-ref inspection)))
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
          (let [process? (= :process/start (:operation intent))
                external-ref (str "mock:" key)
                identity (when process?
                           {:pid 1 :start-instant (str "mock-start:" key)
                            :operation/id (:operation/id intent)
                            :intent/id (:intent/id intent)
                            :effect/owner (:effect/owner intent)
                            :subject/id
                            (canonical/content-id
                             :process-subject
                             (select-keys intent intent-subject-fields))})
                receipt (canonical/with-content-id
                         :receipt :receipt/id
                         {:result/version adapter-result-version
                          :result/type :execute
                          :subject/id (intent-subject-id intent)
                          :intent/id (:intent/id intent)
                          :operation/id (:operation/id intent)
                          :status :succeeded
                          :external-ref external-ref
                          :result (if process?
                                    {:pid (:pid identity)
                                     :process/identity identity}
                                    (:payload intent))
                          :recovery-token
                          (when (= :required (:recovery-policy intent))
                            {:recovery/id (canonical/content-id :recovery intent)
                             :recovery/type :release
                             :adapter (:adapter intent)
                             :handler :mock/release
                             :handler/version 1
                             :catalog/id (:catalog/id intent)
                             :payload (if process?
                                        {:external-ref external-ref
                                         :process/identity identity}
                                        {:idempotency-key key})
                             :fence (:fence intent)})})]
            (swap! operations assoc key receipt)
            receipt))))
  (reconcile! [_ intent]
    (if-let [receipt (get @operations (:idempotency-key intent))]
      (reconciliation-outcome intent :applied receipt)
      (reconciliation-outcome intent :unknown)))
  (recover! [_ token]
    (let [key (get-in token [:payload :idempotency-key])
          external-ref (get-in token [:payload :external-ref])]
      (swap! operations
             (fn [current]
               (into {}
                     (remove (fn [[entry-key receipt]]
                               (or (= entry-key key)
                                   (= external-ref (:external-ref receipt)))))
                     current))))
    (recovery-outcome token :recovered))
  (inspect! [_ external-ref]
    (if-let [receipt (some (fn [[_ receipt]]
                            (when (= external-ref (:external-ref receipt)) receipt))
                          @operations)]
      (if-let [identity (get-in receipt [:result :process/identity])]
        (inspection-outcome external-ref :present
                            {:external-ref external-ref :pid (:pid identity)
                             :alive? true :process/identity identity})
        (inspection-outcome external-ref :present receipt))
      (inspection-outcome external-ref :absent)))
  ObservationalEquivalence
  (observation-contract [_]
    {:contract/id :mock/logical-resource-v1
     :lease-keys [:share-key :spec-hash :contract-hash]
     :require-healthy? true})
  (equivalent? [_ lease-a lease-b contract]
    (contract-equivalent? lease-a lease-b contract)))

(defn mock-adapter [] (->MockAdapter (atom {})))
