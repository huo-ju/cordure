(ns ca.jhuo.cordure.modules.deadline-quota
  "KS23 structurally independent second Module. It exercises private quota
   state and finite deadline obligations without an Adapter or Receipt path."
  (:require [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def terminal-statuses #{:released :expired :manual-reconciliation})

(defn- exact-keys? [value expected]
  (and (map? value) (= expected (set (keys value)))))

(defn- reservation? [value]
  (let [base #{:reservation/id :units :deadline :status :work/remaining}
        expected (case (:status value)
                   :released (conj base :reason)
                   :expired (conj base :expired-at)
                   :manual-reconciliation (conj base :reason)
                   base)]
    (and (exact-keys? value expected)
         (some? (:reservation/id value))
         (pos-int? (:units value))
         (number? (:deadline value))
         (contains? #{:reserved :released :expired :manual-reconciliation}
                    (:status value))
         (nat-int? (:work/remaining value)))))

(defn ^{:cordure/schema-id :deadline-quota.state/v1}
  state? [value]
  (and (exact-keys? value #{:capacity :reservations})
       (pos-int? (:capacity value))
       (map? (:reservations value))
       (every? (fn [[id reservation]]
                 (and (= id (:reservation/id reservation))
                      (reservation? reservation)))
               (:reservations value))))

(defn ^{:cordure/schema-id :deadline-quota.reserve/v1}
  reserve? [value]
  (and (exact-keys? value #{:reservation/id :units :deadline})
       (some? (:reservation/id value))
       (pos-int? (:units value))
       (number? (:deadline value))))

(defn ^{:cordure/schema-id :deadline-quota.release/v1}
  release? [value]
  (and (exact-keys? value #{:reservation/id :reason})
       (some? (:reservation/id value)) (keyword? (:reason value))))

(defn ^{:cordure/schema-id :deadline-quota.expire/v1}
  expire? [value]
  (and (exact-keys? value #{:reservation/id :now})
       (some? (:reservation/id value)) (number? (:now value))))

(defn ^{:cordure/schema-id :deadline-quota.reply/v1}
  reply? [value]
  (and (exact-keys? value #{:reservation/id :status :late?})
       (some? (:reservation/id value))
       (keyword? (:status value)) (boolean? (:late? value))))

(defn ^{:cordure/schema-id :deadline-quota.control-reply/v1}
  control-reply? [value]
  (and (exact-keys? value #{:status}) (= :accepted (:status value))))

(defn ^{:cordure/schema-id :deadline-quota.event/v1}
  event? [value]
  (and (map? value)
       (case (:event/kind value)
         :reserved
         (and (exact-keys?
               value #{:event/kind :reservation/id :units :deadline})
              (some? (:reservation/id value))
              (pos-int? (:units value)) (number? (:deadline value)))
         :released
         (and (exact-keys?
               value #{:event/kind :reservation/id :reason})
              (some? (:reservation/id value)) (keyword? (:reason value)))
         :expired
         (and (exact-keys?
               value #{:event/kind :reservation/id :expired-at})
              (some? (:reservation/id value))
              (number? (:expired-at value)))
         :manual
         (and (exact-keys?
               value #{:event/kind :reservation/id :reason})
              (some? (:reservation/id value)) (keyword? (:reason value)))
         false)))

(defn ^{:cordure/schema-id :deadline-quota.lifecycle/v1}
  lifecycle? [value]
  (and (exact-keys? value #{:event/type :subject/id :subject/fence})
       (contains? #{:generation/draining :generation/revoked}
                  (:event/type value))
       (some? (:subject/id value)) (nat-int? (:subject/fence value))))

(defn ^{:cordure/schema-id :deadline-quota.obligation-timeout/v1}
  obligation-timeout? [value]
  (and (exact-keys?
        value #{:obligation/id :now :deadline :timeout-policy :reason})
       (some? (:obligation/id value))
       (number? (:now value)) (number? (:deadline value))
       (= :manual-reconciliation (:timeout-policy value))
       (keyword? (:reason value))))

(defn- failure [message data]
  (throw (ex-info message data)))

(defn- reservation! [state id]
  (or (get-in state [:reservations id])
      (failure "Quota reservation is missing"
               {:error/type :deadline-quota/reservation-missing
                :reservation/id id})))

(defn- used-units [state]
  (reduce + 0 (for [[_ reservation] (:reservations state)
                    :when (= :reserved (:status reservation))]
                (:units reservation))))

(defn- reserve-decision [state payload]
  (let [id (:reservation/id payload)]
    (when (contains? (:reservations state) id)
      (failure "Quota reservation already exists"
               {:error/type :deadline-quota/duplicate :reservation/id id}))
    (when (> (+ (used-units state) (:units payload)) (:capacity state))
      (failure "Quota capacity would be exceeded"
               {:error/type :deadline-quota/capacity
                :capacity (:capacity state)}))
    {:module/events
     [{:module/event-type :deadline-quota/reserved
       :module/payload (assoc payload :event/kind :reserved)}]
     :kernel/requests []
     :reply {:reservation/id id :status :reserved :late? false}}))

(defn- release-decision [state payload]
  (let [id (:reservation/id payload)
        reservation (reservation! state id)
        late? (contains? terminal-statuses (:status reservation))]
    {:module/events
     (if late?
       []
       [{:module/event-type :deadline-quota/released
         :module/payload (assoc payload :event/kind :released)}])
     :kernel/requests []
     :reply {:reservation/id id
             :status (if late? (:status reservation) :released)
             :late? late?}}))

(defn- expire-decision [state payload]
  (let [id (:reservation/id payload)
        reservation (reservation! state id)
        late? (contains? terminal-statuses (:status reservation))]
    (when (and (not late?) (< (:now payload) (:deadline reservation)))
      (failure "Quota reservation is not due"
               {:error/type :deadline-quota/not-due
                :reservation/id id :deadline (:deadline reservation)}))
    {:module/events
     (if late?
       []
       [{:module/event-type :deadline-quota/expired
         :module/payload {:event/kind :expired :reservation/id id
                          :expired-at (:now payload)}}])
     :kernel/requests []
     :reply {:reservation/id id
             :status (if late? (:status reservation) :expired)
             :late? late?}}))

(defn- lifecycle-decision [state payload]
  (let [reason (case (:event/type payload)
                 :generation/draining :owner-draining
                 :generation/revoked :owner-revoked)]
    {:module/events
     (->> (:reservations state)
          (keep (fn [[id reservation]]
                  (when (= :reserved (:status reservation))
                    {:module/event-type :deadline-quota/manual
                     :module/payload {:event/kind :manual
                                      :reservation/id id :reason reason}})))
          (sort-by (comp pr-str #(get-in % [:module/payload
                                            :reservation/id])))
          vec)
     :kernel/requests [] :reply {:status :accepted}}))

(defn- timeout-decision [state payload]
  (let [id (:obligation/id payload)
        reservation (reservation! state id)]
    (when-not (and (= :reserved (:status reservation))
                   (= (:deadline reservation) (:deadline payload))
                   (<= (:deadline reservation) (:now payload)))
      (failure "Quota timeout is not bound to a due reservation"
               {:error/type :deadline-quota/timeout-attribution
                :reservation/id id}))
    {:module/events
     [{:module/event-type :deadline-quota/manual
       :module/payload {:event/kind :manual :reservation/id id
                        :reason (:reason payload)}}]
     :kernel/requests [] :reply {:status :accepted}}))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.modules.deadline-quota/decide
        :cordure/registry-version 1}
  decide [state _authority-view command]
  (case (:module/command-type command)
    :deadline-quota/reserve
    (reserve-decision state (:module/payload command))
    :deadline-quota/release
    (release-decision state (:module/payload command))
    :deadline-quota/expire
    (expire-decision state (:module/payload command))
    :module/lifecycle-notification
    (lifecycle-decision state (:module/payload command))
    :module/obligation-timeout
    (timeout-decision state (:module/payload command))
    (failure "Unknown DeadlineQuota operation"
             {:error/type :deadline-quota/command-unknown
              :module/command-type (:module/command-type command)})))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.modules.deadline-quota/evolve
        :cordure/registry-version 1}
  evolve [state event]
  (let [payload (:module/payload event)
        id (:reservation/id payload)]
    (case (:module/event-type event)
      :deadline-quota/reserved
      (assoc-in state [:reservations id]
                {:reservation/id id :units (:units payload)
                 :deadline (:deadline payload) :status :reserved
                 :work/remaining 1})
      :deadline-quota/released
      (-> state
          (assoc-in [:reservations id :status] :released)
          (assoc-in [:reservations id :reason] (:reason payload))
          (assoc-in [:reservations id :work/remaining] 0))
      :deadline-quota/expired
      (-> state
          (assoc-in [:reservations id :status] :expired)
          (assoc-in [:reservations id :expired-at] (:expired-at payload))
          (assoc-in [:reservations id :work/remaining] 0))
      :deadline-quota/manual
      (-> state
          (assoc-in [:reservations id :status] :manual-reconciliation)
          (assoc-in [:reservations id :reason] (:reason payload))
          (assoc-in [:reservations id :work/remaining] 0)))))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.modules.deadline-quota/invariants
        :cordure/registry-version 1}
  invariants [state _authority-view]
  (vec
   (concat
    (for [[id reservation] (:reservations state)
          :when (not= id (:reservation/id reservation))]
      {:invariant :deadline-quota/table-key-closure :reservation/id id})
    (when (> (used-units state) (:capacity state))
      [{:invariant :deadline-quota/capacity}])
    (for [[id reservation] (:reservations state)
          :when (and (= :reserved (:status reservation))
                     (not= 1 (:work/remaining reservation)))]
      {:invariant :deadline-quota/finite-progress :reservation/id id}))))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.modules.deadline-quota/obligations
        :cordure/registry-version 1}
  obligations [state _authority-view]
  (->> (:reservations state)
       (keep (fn [[id reservation]]
               (when (= :reserved (:status reservation))
                 {:obligation/id id :status :pending
                  :work/remaining 1 :deadline (:deadline reservation)
                  :timeout-policy :manual-reconciliation})))
       (sort-by (comp pr-str :obligation/id)) vec))

(defn ^{:cordure/registry-key
        'ca.jhuo.cordure.modules.deadline-quota/observable
        :cordure/registry-version 1}
  observable [state _authority-view]
  {:capacity (:capacity state) :reservations (:reservations state)})

(defn- descriptor [key]
  {:registry/key key :registry/version 1})

(def spec-v1
  (module-runtime/with-module-spec-id
   {:module-spec/schema 3 :module/id :deadline-quota :module/version 1
    :state-schema :deadline-quota.state/v1
    :initial-state {:capacity 10 :reservations {}}
    :command-schemas
    {:deadline-quota/reserve :deadline-quota.reserve/v1
     :deadline-quota/release :deadline-quota.release/v1
     :deadline-quota/expire :deadline-quota.expire/v1}
    :reply-schemas
    {:deadline-quota/reserve :deadline-quota.reply/v1
     :deadline-quota/release :deadline-quota.reply/v1
     :deadline-quota/expire :deadline-quota.reply/v1}
    :control-schemas
    {:module/lifecycle-notification :deadline-quota.lifecycle/v1
     :module/obligation-timeout :deadline-quota.obligation-timeout/v1}
    :control-reply-schemas
    {:module/lifecycle-notification :deadline-quota.control-reply/v1
     :module/obligation-timeout :deadline-quota.control-reply/v1}
    :event-schemas
    {:deadline-quota/reserved :deadline-quota.event/v1
     :deadline-quota/released :deadline-quota.event/v1
     :deadline-quota/expired :deadline-quota.event/v1
     :deadline-quota/manual :deadline-quota.event/v1}
    :subscriptions #{:generation/draining :generation/revoked}
    :capabilities #{}
    :handlers
    {:decide (descriptor 'ca.jhuo.cordure.modules.deadline-quota/decide)
     :evolve (descriptor 'ca.jhuo.cordure.modules.deadline-quota/evolve)
     :invariants
     (descriptor 'ca.jhuo.cordure.modules.deadline-quota/invariants)
     :obligations
     (descriptor 'ca.jhuo.cordure.modules.deadline-quota/obligations)
     :observable
     (descriptor 'ca.jhuo.cordure.modules.deadline-quota/observable)}
    :migrations {}}))

(def handler-vars
  [#'decide #'evolve #'invariants #'obligations #'observable])

(def schema-vars
  {:deadline-quota.state/v1 #'state?
   :deadline-quota.reserve/v1 #'reserve?
   :deadline-quota.release/v1 #'release?
   :deadline-quota.expire/v1 #'expire?
   :deadline-quota.reply/v1 #'reply?
   :deadline-quota.control-reply/v1 #'control-reply?
   :deadline-quota.event/v1 #'event?
   :deadline-quota.lifecycle/v1 #'lifecycle?
   :deadline-quota.obligation-timeout/v1 #'obligation-timeout?})
