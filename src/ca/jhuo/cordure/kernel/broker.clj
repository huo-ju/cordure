(ns ca.jhuo.cordure.kernel.broker
  "Broker route authority, revision history, request custody, and invariants."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [borrower-id event fail require-entity result]]
            [clojure.set :as set]))
(defn- route-root-id [routes]
  (canonical/content-id :root {:root/type :broker/routes
                               :root/schema :broker/v1
                               :root/content (canonical/canonical-value routes)}))
(defn- publish-revision-preimage [broker-id route previous-revision-id]
  (merge {:revision/type :publish :broker/id broker-id
          :previous-revision/id previous-revision-id}
         (select-keys route [:root/id :generation/id :activation/id
                             :catalog/id :fence])))
(defn- route-revision-id [broker-id route previous-revision-id]
  (canonical/content-id :broker-route-revision
                        (publish-revision-preimage broker-id route
                                                   previous-revision-id)))
(defn- route-tombstone [broker-id route previous-revision-id reason next-fence]
  (canonical/with-content-id
   :broker-route-revision :revision/id
   (merge {:revision/type :delete :broker/id broker-id
           :previous-revision/id previous-revision-id
           :previous-root/id (:root/id route)
           :next-fence next-fence :reason reason}
          (select-keys route [:generation/id :activation/id :catalog/id :fence]))))
(defn- apply-tombstone [state broker-id tombstone]
  (-> state
      (update :broker-routes dissoc broker-id)
      (assoc-in [:broker-revision-heads broker-id] (:revision/id tombstone))
      (assoc-in [:broker-revision-history (:revision/id tombstone)] tombstone)
      (assoc-in [:borrowers (borrower-id :broker-route broker-id) :status]
                :released)))
(defn- publish-revision-record [broker-id route]
  (assoc (publish-revision-preimage broker-id route
                                    (:previous-revision/id route))
         :revision/id (:route/revision-id route)))
(defn- route-lease-ids [routes]
  (set (map (fn [[provider-id route]]
              (or (:lease/id route) provider-id))
            routes)))
(def ^:private derived-route-fields
  [:root/type :root/schema :root/content :root/id :routes :lease-ids
   :generation/id :activation/id :fence :catalog/id
   :previous-revision/id :route/revision-id])
(def ^:private borrower-authority-fields
  [:status :generation/id :activation/id :fence :route/revision-id
   :root-ids :lease-ids])
(defn- route-borrower-record [broker-id route]
  (let [bid (borrower-id :broker-route broker-id)]
    (merge {:borrower/id bid :borrower/type :broker-route :broker/id broker-id
            :lease-ids (set (:lease-ids route))
            :root-ids #{(:root/id route)} :status :live}
           (select-keys route [:generation/id :activation/id :fence :catalog/id
                               :route/revision-id]))))
(defn- route-authority [state broker-id route]
  (let [generation (get-in state [:generations (:generation/id route)])
        activation (get-in state [:activations (:activation/id route)])
        routes (canonical/canonical-value (:routes route))
        lease-ids (route-lease-ids routes)
        previous-revision-id (:previous-revision/id route)
        canonical-route
        (merge route
               {:root/type :broker/routes :root/schema :broker/v1
                :root/content routes :root/id (route-root-id routes)
                :routes routes :lease-ids lease-ids
                :generation/id (:generation/id generation)
                :activation/id (:activation/id activation)
                :fence (:fence generation) :catalog/id (:catalog/id generation)
                :previous-revision/id previous-revision-id})
        canonical-route
        (assoc canonical-route :route/revision-id
               (route-revision-id broker-id canonical-route
                                  previous-revision-id))]
    {:route canonical-route :generation generation :activation activation
     :expected-borrower (route-borrower-record broker-id canonical-route)
     :borrower (get-in state [:borrowers (borrower-id :broker-route broker-id)])
     :current-revision/id (get-in state [:broker-revision-heads broker-id])}))
(defn- assert-current-revision!
  [command broker-id current-revision required-message]
  (when-not (contains? command :expected-revision/id)
    (fail required-message
          {:error/type :broker/revision-required :broker/id broker-id}))
  (when-not (= (:expected-revision/id command) current-revision)
    (fail "Broker Route authority revision changed"
          {:error/type :broker/revision-conflict
           :expected (:expected-revision/id command)
           :actual current-revision})))
(defn decide [state command]
  (case (:command/type command)
    :broker/publish-route
    (let [broker-id (:broker/id command)
          requested (:route command)
          generation (require-entity state :generations (:generation/id requested))
          activation (require-entity state :activations (:activation/id requested))
          current (get-in state [:broker-routes broker-id])
          previous-revision-id (get-in state [:broker-revision-heads broker-id])
          authority (route-authority
                     state broker-id
                     (assoc requested :previous-revision/id previous-revision-id))
          route (:route authority)
          lease-ids (:lease-ids route)]
      (canonical/assert-edn! requested :broker-route)
      (doseq [field [:root/id :root/type :root/schema :root/content :lease-ids
                     :fence :catalog/id :previous-revision/id :route/revision-id]
              :let [expected (get route field)]
              :when (and (contains? requested field)
                         (not= expected (get requested field)))]
        (fail "Broker Route declaration does not match derived authority/content"
              {:error/type (if (= field :root/id)
                             :broker/root-mismatch
                             :broker/route-attribution-mismatch)
               :field field :expected expected :actual (get requested field)}))
      (assert-current-revision! command broker-id previous-revision-id
                                "Broker Route CAS requires an authority revision")
      (when-not (contains? #{:active :ready} (:generation/status generation))
        (fail "Broker route Generation is not publishable"
              {:error/type :broker/generation-inactive}))
      (when-not (and (= (:generation/id generation) (:generation/id activation))
                     (contains? #{:active :ready} (:status activation)))
        (fail "Broker route Activation is not publishable"
              {:error/type :broker/activation-inactive
               :activation/id (:activation/id activation)}))
      (when-not (set/subset? lease-ids (set (:lease-ids generation)))
        (fail "Broker route references Leases outside its Generation"
              {:error/type :broker/lease-manifest}))
      (doseq [lease-id lease-ids]
        (when-not (= :ready (get-in state [:leases lease-id :state]))
          (fail "Broker provider Lease is not ready"
                {:error/type :broker/provider-not-ready :lease/id lease-id}))
        (when (and (= :provider (get-in state [:leases lease-id :lease/type]))
                   (nil? (get-in state [:leases lease-id :readiness/receipt])))
          (fail "Broker provider Lease lacks readiness evidence"
                {:error/type :broker/provider-readiness-missing
                 :lease/id lease-id})))
      (result [(event :broker/route-published
                      {:broker/id broker-id :route route
                       :previous-root/id (:root/id current)
                       :previous-revision/id previous-revision-id})]
              {:broker/id broker-id :root/id (:root/id route)
               :route/revision-id (:route/revision-id route)}))
    :broker/delete-route
    (let [broker-id (:broker/id command)
          current (require-entity state :broker-routes broker-id)
          authority (route-authority state broker-id current)
          current-revision (:current-revision/id authority)
          tombstone (route-tombstone
                     broker-id current current-revision
                     (or (:reason command) :explicit-delete)
                     (:fence state))]
      (assert-current-revision! command broker-id current-revision
                                "Broker Route delete requires an authority revision")
      (result [(event :broker/route-deleted
                      {:broker/id broker-id :tombstone tombstone})]
              {:broker/id broker-id :status :deleted
               :route/revision-id (:revision/id tombstone)}))
    :broker/request-begin
    (let [broker-id (:broker/id command)
          route (require-entity state :broker-routes broker-id)
          request-id (:request/id command)
          lease-id (:lease/id command)
          generation (require-entity state :generations (:generation/id route))
          activation (require-entity state :activations (:activation/id route))
          lease (require-entity state :leases lease-id)
          authority (route-authority state broker-id route)
          route-borrower (:borrower authority)]
      (when-not (contains? (set (:lease-ids route)) lease-id)
        (fail "Broker request selected an unbound provider Lease"
              {:error/type :broker/provider-unbound :lease/id lease-id}))
      (when-not (and (contains? #{:active :ready}
                                (:generation/status generation))
                     (contains? #{:active :ready} (:status activation))
                     (= (:fence route) (:fence generation)))
        (fail "Broker route Generation is not accepting requests"
              {:error/type :broker/generation-inactive
               :generation/id (:generation/id route)
               :route/fence (:fence route)
               :generation/fence (:fence generation)}))
      (when-not (= :ready (:state lease))
        (fail "Broker provider Lease is not ready"
              {:error/type :broker/provider-not-ready :lease/id lease-id}))
      (when (and (= :provider (:lease/type lease))
                 (nil? (:readiness/receipt lease)))
        (fail "Broker provider Lease lacks readiness evidence"
              {:error/type :broker/provider-readiness-missing :lease/id lease-id}))
      (when-not (and (= :live (:status route-borrower))
                     (= (:generation/id route) (:generation/id route-borrower))
                     (= (:route/revision-id route)
                        (:route/revision-id route-borrower))
                     (contains? (:lease-ids route-borrower) lease-id))
        (fail "Broker route has no live durable borrower"
              {:error/type :broker/route-unprotected :broker/id broker-id}))
      (when (get-in state [:borrowers (borrower-id :broker-request request-id)])
        (fail "Broker request id already exists"
              {:error/type :broker/request-duplicate :request/id request-id}))
      (result [(event :broker/request-begun
                      (merge
                       (select-keys route [:generation/id :activation/id :fence
                                           :catalog/id :root/id :route/revision-id])
                       {:broker/id broker-id :request/id request-id
                        :lease/id lease-id :deadline (:deadline command)
                        :timeout-policy (:timeout-policy command)
                        :on-unknown (:on-unknown command)}))]
              {:request/id request-id :root/id (:root/id route)
               :route/revision-id (:route/revision-id route)}))
    :broker/request-complete
    (let [request-id (:request/id command)
          borrower (require-entity state :borrowers
                                   (borrower-id :broker-request request-id))]
      (when-not (= :live (:status borrower))
        (fail "Broker request is not in flight"
              {:error/type :broker/request-not-live}))
      (result [(event :broker/request-completed
                      {:request/id request-id :result (:result command)})]
              {:request/id request-id :status :completed}))))
(defn evolve [state event]
  (case (:event/type event)
    :broker/route-published
    (let [broker-id (:broker/id event)
          route (:route event)
          bid (borrower-id :broker-route broker-id)]
      (-> state
          (assoc-in [:broker-routes broker-id] route)
          (assoc-in [:broker-revision-heads broker-id]
                    (:route/revision-id route))
          (assoc-in [:broker-revision-history (:route/revision-id route)]
                    (publish-revision-record broker-id route))
          (assoc-in [:borrowers bid] (route-borrower-record broker-id route))))
    :broker/route-deleted
    (let [broker-id (:broker/id event)
          tombstone (:tombstone event)]
      (apply-tombstone state broker-id tombstone))
    :broker/request-begun
    (let [request-id (:request/id event)
          bid (borrower-id :broker-request request-id)]
      (assoc-in state [:borrowers bid]
                (merge {:borrower/id bid :borrower/type :broker-request
                        :lease-ids #{(:lease/id event)}
                        :root-ids #{(:root/id event)} :status :live}
                       (select-keys event [:broker/id :generation/id :activation/id
                                           :fence :catalog/id :route/revision-id
                                           :deadline :timeout-policy :on-unknown]))))
    :broker/request-completed
    (assoc-in state
              [:borrowers (borrower-id :broker-request (:request/id event))
               :status]
              :released)))
(defn retire-routes-for-generation [state generation-id next-fence]
  (reduce-kv
   (fn [result broker-id route]
     (if (= generation-id (:generation/id route))
       (let [tombstone (route-tombstone
                        broker-id route (:route/revision-id route)
                        :generation-activation next-fence)]
         (apply-tombstone result broker-id tombstone))
       result))
   state (:broker-routes state)))
(defn evolve-request-timeout [state event]
  (let [id (:id event)
        policy (:timeout-policy event)]
    (-> state
        (assoc-in [:borrowers (borrower-id :broker-request id)
                   :manual-reconciliation?] true)
        (assoc-in [:borrowers (borrower-id :broker-request id) :timeout]
                  (shared/timeout-evidence event))
        (update :audit conj
                {:audit/type :broker/request-timeout
                 :request/id id :timeout-policy policy
                 :now (:now event) :deadline (:deadline event)}))))
(defn- route-authority-errors [state broker-id route]
  (let [authority (route-authority state broker-id route)
        {:keys [generation activation borrower expected-borrower]} authority
        expected (:route authority)
        actual-borrower (-> (select-keys borrower borrower-authority-fields)
                            (update :root-ids set)
                            (update :lease-ids set))
        expected-borrower (select-keys expected-borrower
                                       borrower-authority-fields)]
    (vec (keep identity
               [(when (not= (select-keys route derived-route-fields)
                            (select-keys expected derived-route-fields)) :derived-route)
                (when (not= (:route/revision-id route)
                            (:current-revision/id authority)) :revision-head)
                (when (or (nil? generation) (nil? activation)
                          (not= (:generation/id route) (:generation/id activation))
                          (not= (:catalog/id generation) (:catalog/id route))
                          (not= (:fence generation) (:fence route))) :generation-authority)
                (when (not= actual-borrower expected-borrower) :borrower)]))))
(defn- canonical-revision? [revision-id record]
  (= revision-id (:revision/id record)
     (canonical/content-id :broker-route-revision
                           (dissoc record :revision/id))))
(defn invariant-errors [state]
  (vec
   (concat
    (for [[broker-id route] (:broker-routes state)
          :when (seq (route-authority-errors state broker-id route))]
      {:invariant :broker/route-content-authority :broker/id broker-id})
    (for [[broker-id revision-id] (:broker-revision-heads state)
          :let [record (get-in state [:broker-revision-history revision-id])
                route (get-in state [:broker-routes broker-id])]
          :when (or (nil? record)
                    (not= broker-id (:broker/id record))
                    (not (canonical-revision? revision-id record))
                    (and route
                         (or (not= :publish (:revision/type record))
                             (not= revision-id (:route/revision-id route))))
                    (and (nil? route)
                         (not= :delete (:revision/type record))))]
      {:invariant :broker/revision-head-closure
       :broker/id broker-id :revision/id revision-id})
    (for [[revision-id record] (:broker-revision-history state)
          :let [previous (:previous-revision/id record)]
          :when (or (not (canonical-revision? revision-id record))
                    (and previous
                         (nil? (get-in state
                                      [:broker-revision-history previous]))))]
      {:invariant :broker/revision-history-closure
       :revision/id revision-id :previous-revision/id previous}))))
