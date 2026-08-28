(ns ca.jhuo.cordure.modules.scheduler
  "KS23 versioned Scheduler Module. All durable facts stay inside Module local
   state; effects and trusted fired signals use the generic KS22 Host seam."
  (:require [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def terminal-statuses #{:fired :cancelled :manual-reconciliation})

(defn- exact-keys? [value expected]
  (and (map? value) (= expected (set (keys value)))))

(defn- timer-v1? [timer]
  (let [base #{:timer/id :fire-at :deadline :payload :status
               :work/remaining :registration/receipt-id :late-results}
        expected (case (:status timer)
                   :fired (conj base :fired-at)
                   :cancelled (conj base :cancel/reason)
                   :manual-reconciliation (conj base :manual/reason)
                   base)]
  (and (exact-keys? timer expected)
       (some? (:timer/id timer))
       (number? (:fire-at timer))
       (number? (:deadline timer))
       (map? (:payload timer))
       (contains? #{:waiting-registration :scheduled :fired :cancelled
                    :manual-reconciliation}
                  (:status timer))
       (nat-int? (:work/remaining timer))
       (vector? (:late-results timer)))))

(defn- timer-v2? [timer]
  (and (timer-v1? (dissoc timer :priority))
       (contains? #{:low :normal :high} (:priority timer))))

(defn ^{:cordure/schema-id :scheduler.state/v1}
  state-v1? [value]
  (and (exact-keys? value #{:state/version :timers})
       (= 1 (:state/version value))
       (map? (:timers value))
       (every? (fn [[id timer]]
                 (and (= id (:timer/id timer)) (timer-v1? timer)))
               (:timers value))))

(defn ^{:cordure/schema-id :scheduler.state/v2}
  state-v2? [value]
  (and (exact-keys? value #{:state/version :timers})
       (= 2 (:state/version value))
       (map? (:timers value))
       (every? (fn [[id timer]]
                 (and (= id (:timer/id timer)) (timer-v2? timer)))
               (:timers value))))

(defn ^{:cordure/schema-id :scheduler.schedule/v1}
  schedule-v1? [value]
  (and (exact-keys? value #{:timer/id :fire-at :deadline :payload})
       (some? (:timer/id value))
       (number? (:fire-at value))
       (number? (:deadline value))
       (<= (:fire-at value) (:deadline value))
       (map? (:payload value))))

(defn ^{:cordure/schema-id :scheduler.schedule/v2}
  schedule-v2? [value]
  (and (schedule-v1? (dissoc value :priority))
       (exact-keys? value #{:timer/id :fire-at :deadline :payload :priority})
       (contains? #{:low :normal :high} (:priority value))))

(defn ^{:cordure/schema-id :scheduler.cancel/v1}
  cancel? [value]
  (and (exact-keys? value #{:timer/id :reason})
       (some? (:timer/id value)) (keyword? (:reason value))))

(defn ^{:cordure/schema-id :scheduler.schedule-reply/v1}
  schedule-reply? [value]
  (and (exact-keys? value #{:timer/id :status})
       (some? (:timer/id value))
       (= :waiting-registration (:status value))))

(defn ^{:cordure/schema-id :scheduler.terminal-reply/v1}
  terminal-reply? [value]
  (and (exact-keys? value #{:timer/id :status :late?})
       (some? (:timer/id value))
       (keyword? (:status value)) (boolean? (:late? value))))

(defn ^{:cordure/schema-id :scheduler.control-reply/v1}
  control-reply? [value]
  (or (and (exact-keys? value #{:status})
           (= :accepted (:status value)))
      (and (exact-keys? value #{:timer/id :status})
           (some? (:timer/id value)) (keyword? (:status value)))
      (terminal-reply? value)))

(defn ^{:cordure/schema-id :scheduler.event/v1}
  event-v1? [value]
  (and (map? value)
       (case (:event/kind value)
         :scheduled
         (and (exact-keys? value #{:event/kind :timer})
              (schedule-v1? (:timer value)))
         :registration-recorded
         (and (exact-keys? value #{:event/kind :timer/id :receipt/id})
              (some? (:timer/id value)) (some? (:receipt/id value)))
         :fired
         (and (exact-keys?
               value #{:event/kind :timer/id :receipt/id :fired-at})
              (some? (:timer/id value)) (some? (:receipt/id value))
              (number? (:fired-at value)))
         :cancelled
         (and (exact-keys? value #{:event/kind :timer/id :reason})
              (some? (:timer/id value)) (keyword? (:reason value)))
         :late-result
         (and (exact-keys?
               value #{:event/kind :timer/id :result/type :prior-status})
              (some? (:timer/id value))
              (contains? #{:fired :cancel} (:result/type value))
              (keyword? (:prior-status value)))
         :manual
         (and (exact-keys? value #{:event/kind :timer/id :reason})
              (some? (:timer/id value)) (keyword? (:reason value)))
         false)))

(defn ^{:cordure/schema-id :scheduler.event/v2}
  event-v2? [value]
  (if (= :scheduled (:event/kind value))
    (and (exact-keys? value #{:event/kind :timer})
         (schedule-v2? (:timer value)))
    (event-v1? value)))

(defn ^{:cordure/schema-id :scheduler.signal/v1}
  signal? [value]
  (and (exact-keys?
        value #{:signal/type :signal/subject :signal/payload})
       (= :scheduler/fired (:signal/type value))
       (exact-keys? (:signal/subject value)
                    #{:generation/id :activation/id :fence})
       (exact-keys? (:signal/payload value)
                    #{:timer/id :receipt/id :fired-at})
       (number? (get-in value [:signal/payload :fired-at]))))

(defn ^{:cordure/schema-id :scheduler.lifecycle/v1}
  lifecycle? [value]
  (and (exact-keys? value #{:event/type :subject/id :subject/fence})
       (contains? #{:generation/draining :generation/revoked}
                  (:event/type value))
       (some? (:subject/id value))
       (nat-int? (:subject/fence value))))

(defn ^{:cordure/schema-id :scheduler.receipt/v1}
  receipt? [value]
  (and (exact-keys?
        value #{:receipt/id :intent/id :operation/id :status
                :correlation/key})
       (some? (:receipt/id value))
       (contains? #{:succeeded :failed} (:status value))))

(defn ^{:cordure/schema-id :scheduler.obligation-timeout/v1}
  obligation-timeout? [value]
  (and (exact-keys?
        value #{:obligation/id :now :deadline :timeout-policy :reason})
       (some? (:obligation/id value))
       (number? (:now value)) (number? (:deadline value))
       (= :manual-reconciliation (:timeout-policy value))
       (keyword? (:reason value))))

(defn- failure [message data]
  (throw (ex-info message data)))

(defn- timer! [state id]
  (or (get-in state [:timers id])
      (failure "Scheduler timer is missing"
               {:error/type :scheduler/timer-missing :timer/id id})))

(defn- schedule-decision [local-state payload]
  (let [id (:timer/id payload)]
    (when (contains? (:timers local-state) id)
      (failure "Scheduler timer already exists"
               {:error/type :scheduler/duplicate :timer/id id}))
    {:module/events
     [{:module/event-type :scheduler/scheduled
       :module/payload {:event/kind :scheduled :timer payload}}]
     :kernel/requests
     [{:request/type :kernel/intent-request
       :correlation/key id
       :payload {:adapter :timer :operation :timer/register
                 :payload {:timer/id id :fire-at (:fire-at payload)}
                 :recovery-policy :retain}}]
     :reply {:timer/id id :status :waiting-registration}}))

(defn- schedule-decision-v3 [local-state payload]
  (update-in (schedule-decision local-state payload)
             [:kernel/requests 0 :payload]
             assoc :idempotency-policy :derived-intent-id))

(defn- cancel-decision [local-state payload]
  (let [id (:timer/id payload)
        timer (timer! local-state id)
        status (:status timer)
        late? (contains? terminal-statuses status)]
    {:module/events
     [(if late?
        {:module/event-type :scheduler/late-result
         :module/payload {:event/kind :late-result :timer/id id
                          :result/type :cancel :prior-status status}}
        {:module/event-type :scheduler/cancelled
         :module/payload {:event/kind :cancelled :timer/id id
                          :reason (:reason payload)}})]
     :kernel/requests []
     :reply {:timer/id id :status (if late? status :cancelled) :late? late?}}))

(defn- receipt-decision [local-state payload]
  (let [id (:correlation/key payload)
        timer (timer! local-state id)
        waiting? (= :waiting-registration (:status timer))
        succeeded? (= :succeeded (:status payload))]
    {:module/events
     (cond
       (not waiting?) []
       succeeded?
       [{:module/event-type :scheduler/registration-recorded
         :module/payload {:event/kind :registration-recorded
                          :timer/id id :receipt/id (:receipt/id payload)}}]
       :else
       [{:module/event-type :scheduler/manual
         :module/payload {:event/kind :manual :timer/id id
                          :reason :registration-failed}}])
     :kernel/requests []
     :reply {:timer/id id
             :status (cond (not waiting?) (:status timer)
                           succeeded? :scheduled
                           :else :manual-reconciliation)}}))

(defn- fired-decision [local-state payload]
  (let [signal (:signal/payload payload)
        timer-id (:timer/id signal)
        receipt-id (:receipt/id signal)
        fired-at (:fired-at signal)
        timer (timer! local-state timer-id)
        status (:status timer)]
    (when-not (= receipt-id (:registration/receipt-id timer))
      (failure "Scheduler fired signal is not registration-bound"
               {:error/type :scheduler/signal-attribution
                :timer/id timer-id}))
    (let [late? (contains? terminal-statuses status)]
      {:module/events
       [(if late?
          {:module/event-type :scheduler/late-result
           :module/payload {:event/kind :late-result :timer/id timer-id
                            :result/type :fired :prior-status status}}
          {:module/event-type :scheduler/fired
           :module/payload {:event/kind :fired :timer/id timer-id
                            :receipt/id receipt-id :fired-at fired-at}})]
       :kernel/requests []
       :reply {:timer/id timer-id :status (if late? status :fired)
               :late? late?}})))

(defn- lifecycle-decision [local-state payload]
  (let [reason (case (:event/type payload)
                 :generation/draining :owner-draining
                 :generation/revoked :owner-revoked)]
    {:module/events
     (->> (:timers local-state)
          (keep (fn [[id timer]]
                  (when-not (contains? terminal-statuses (:status timer))
                    {:module/event-type :scheduler/manual
                     :module/payload {:event/kind :manual :timer/id id
                                      :reason reason}})))
          (sort-by (comp pr-str #(get-in % [:module/payload :timer/id])))
          vec)
     :kernel/requests [] :reply {:status :accepted}}))

(defn- timeout-decision [local-state payload]
  (let [id (:obligation/id payload)
        timer (timer! local-state id)]
    (when-not (and (not (contains? terminal-statuses (:status timer)))
                   (= (:deadline timer) (:deadline payload))
                   (<= (:deadline timer) (:now payload)))
      (failure "Scheduler timeout is not bound to a due Timer"
               {:error/type :scheduler/timeout-attribution :timer/id id}))
    {:module/events
     [{:module/event-type :scheduler/manual
       :module/payload {:event/kind :manual :timer/id id
                        :reason (:reason payload)}}]
     :kernel/requests [] :reply {:status :accepted}}))

(defn- decide* [local-state _authority-view command]
  (case (:module/command-type command)
    :scheduler/schedule (schedule-decision-v3 local-state
                                               (:module/payload command))
    :scheduler/cancel (cancel-decision local-state (:module/payload command))
    :module/receipt-delivery
    (receipt-decision local-state (:module/payload command))
    :module/trusted-signal
    (fired-decision local-state (:module/payload command))
    :module/lifecycle-notification
    (lifecycle-decision local-state (:module/payload command))
    :module/obligation-timeout
    (timeout-decision local-state (:module/payload command))
    (failure "Unknown Scheduler operation"
             {:error/type :scheduler/command-unknown
              :module/command-type (:module/command-type command)})))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/decide-v1
        :cordure/registry-version 1}
  decide-v1 [local-state authority-view command]
  (decide* local-state authority-view command))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/decide-v2
        :cordure/registry-version 2}
  decide-v2 [local-state authority-view command]
  (decide* local-state authority-view command))

(defn- add-scheduled [state timer]
  (let [id (:timer/id timer)
        record (merge timer
                      {:status :waiting-registration :work/remaining 3
                       :registration/receipt-id nil :late-results []})
        record (cond-> record
                 (= 2 (:state/version state))
                 (assoc :priority (:priority timer)))]
    (assoc-in state [:timers id] record)))

(defn- evolve* [state event]
  (let [payload (:module/payload event)
        id (:timer/id payload)]
    (case (:module/event-type event)
      :scheduler/scheduled (add-scheduled state (:timer payload))
      :scheduler/registration-recorded
      (-> state
          (assoc-in [:timers id :status] :scheduled)
          (assoc-in [:timers id :registration/receipt-id]
                    (:receipt/id payload))
          (assoc-in [:timers id :work/remaining] 2))
      :scheduler/fired
      (-> state
          (assoc-in [:timers id :status] :fired)
          (assoc-in [:timers id :fired-at] (:fired-at payload))
          (assoc-in [:timers id :work/remaining] 0))
      :scheduler/cancelled
      (-> state
          (assoc-in [:timers id :status] :cancelled)
          (assoc-in [:timers id :cancel/reason] (:reason payload))
          (assoc-in [:timers id :work/remaining] 0))
      :scheduler/late-result
      (update-in state [:timers id :late-results] conj
                 (select-keys payload [:result/type :prior-status]))
      :scheduler/manual
      (-> state
          (assoc-in [:timers id :status] :manual-reconciliation)
          (assoc-in [:timers id :manual/reason] (:reason payload))
          (assoc-in [:timers id :work/remaining] 0)))))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/evolve-v1
        :cordure/registry-version 1}
  evolve-v1 [state event]
  (evolve* state event))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/evolve-v2
        :cordure/registry-version 2}
  evolve-v2 [state event]
  (evolve* state event))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/invariants
        :cordure/registry-version 1}
  invariants [state _authority-view]
  (vec
   (mapcat
    (fn [[id timer]]
      (concat
       (when-not (= id (:timer/id timer))
         [{:invariant :scheduler/table-key-closure :timer/id id}])
       (when (and (not (contains? terminal-statuses (:status timer)))
                  (or (not (number? (:deadline timer)))
                      (not (nat-int? (:work/remaining timer)))
                      (> (:work/remaining timer) 3)))
         [{:invariant :scheduler/finite-progress :timer/id id}])
       (when (and (= :scheduled (:status timer))
                  (nil? (:registration/receipt-id timer)))
         [{:invariant :scheduler/registration-closure :timer/id id}])))
    (:timers state))))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/obligations
        :cordure/registry-version 1}
  obligations [state _authority-view]
  (->> (:timers state)
       (keep (fn [[id timer]]
               (when-not (contains? terminal-statuses (:status timer))
                 {:obligation/id id :status :pending
                  :work/remaining (:work/remaining timer)
                  :deadline (:deadline timer)
                  :timeout-policy :manual-reconciliation})))
       (sort-by (comp pr-str :obligation/id)) vec))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/observable
        :cordure/registry-version 1}
  observable [state _authority-view]
  (:timers state))

(defn ^{:cordure/registry-key 'ca.jhuo.cordure.modules.scheduler/migrate-v1-v2
        :cordure/registry-version 1}
  migrate-v1-v2 [state]
  {:state/version 2
   :timers (into {} (map (fn [[id timer]]
                           [id (assoc timer :priority :normal)]))
                 (:timers state))})

(defn- descriptor [key version]
  {:registry/key key :registry/version version})

(def spec-v1
  (module-runtime/with-module-spec-id
   {:module-spec/schema 3 :module/id :scheduler :module/version 1
    :state-schema :scheduler.state/v1
    :initial-state {:state/version 1 :timers {}}
    :command-schemas {:scheduler/schedule :scheduler.schedule/v1
                      :scheduler/cancel :scheduler.cancel/v1}
    :reply-schemas {:scheduler/schedule :scheduler.schedule-reply/v1
                    :scheduler/cancel :scheduler.terminal-reply/v1}
    :control-schemas
    {:module/trusted-signal :scheduler.signal/v1
     :module/lifecycle-notification :scheduler.lifecycle/v1
     :module/receipt-delivery :scheduler.receipt/v1
     :module/obligation-timeout :scheduler.obligation-timeout/v1}
    :control-reply-schemas
    {:module/trusted-signal :scheduler.terminal-reply/v1
     :module/lifecycle-notification :scheduler.control-reply/v1
     :module/receipt-delivery :scheduler.control-reply/v1
     :module/obligation-timeout :scheduler.control-reply/v1}
    :event-schemas
    {:scheduler/scheduled :scheduler.event/v1
     :scheduler/registration-recorded :scheduler.event/v1
     :scheduler/fired :scheduler.event/v1
     :scheduler/cancelled :scheduler.event/v1
     :scheduler/late-result :scheduler.event/v1
     :scheduler/manual :scheduler.event/v1}
    :subscriptions #{:generation/draining :generation/revoked}
    :capabilities #{:kernel/intent-request}
    :handlers
    {:decide (descriptor 'ca.jhuo.cordure.modules.scheduler/decide-v1 1)
     :evolve (descriptor 'ca.jhuo.cordure.modules.scheduler/evolve-v1 1)
     :invariants
     (descriptor 'ca.jhuo.cordure.modules.scheduler/invariants 1)
     :obligations
     (descriptor 'ca.jhuo.cordure.modules.scheduler/obligations 1)
     :observable
     (descriptor 'ca.jhuo.cordure.modules.scheduler/observable 1)}
    :migrations {}}))

(def spec-v2
  (module-runtime/with-module-spec-id
   {:module-spec/schema 3 :module/id :scheduler :module/version 2
    :state-schema :scheduler.state/v2
    :initial-state {:state/version 2 :timers {}}
    :command-schemas {:scheduler/schedule :scheduler.schedule/v2
                      :scheduler/cancel :scheduler.cancel/v1}
    :reply-schemas {:scheduler/schedule :scheduler.schedule-reply/v1
                    :scheduler/cancel :scheduler.terminal-reply/v1}
    :control-schemas
    {:module/trusted-signal :scheduler.signal/v1
     :module/lifecycle-notification :scheduler.lifecycle/v1
     :module/receipt-delivery :scheduler.receipt/v1
     :module/obligation-timeout :scheduler.obligation-timeout/v1}
    :control-reply-schemas
    {:module/trusted-signal :scheduler.terminal-reply/v1
     :module/lifecycle-notification :scheduler.control-reply/v1
     :module/receipt-delivery :scheduler.control-reply/v1
     :module/obligation-timeout :scheduler.control-reply/v1}
    :event-schemas
    {:scheduler/scheduled :scheduler.event/v2
     :scheduler/registration-recorded :scheduler.event/v1
     :scheduler/fired :scheduler.event/v1
     :scheduler/cancelled :scheduler.event/v1
     :scheduler/late-result :scheduler.event/v1
     :scheduler/manual :scheduler.event/v1}
    :subscriptions #{:generation/draining :generation/revoked}
    :capabilities #{:kernel/intent-request}
    :handlers
    {:decide (descriptor 'ca.jhuo.cordure.modules.scheduler/decide-v2 2)
     :evolve (descriptor 'ca.jhuo.cordure.modules.scheduler/evolve-v2 2)
     :invariants
     (descriptor 'ca.jhuo.cordure.modules.scheduler/invariants 1)
     :obligations
     (descriptor 'ca.jhuo.cordure.modules.scheduler/obligations 1)
     :observable
     (descriptor 'ca.jhuo.cordure.modules.scheduler/observable 1)}
    :migrations
    {[1 2]
     (descriptor 'ca.jhuo.cordure.modules.scheduler/migrate-v1-v2 1)}}))

(def handler-vars
  [#'decide-v1 #'decide-v2 #'evolve-v1 #'evolve-v2 #'invariants
   #'obligations #'observable #'migrate-v1-v2])

(def schema-vars
  {:scheduler.state/v1 #'state-v1?
   :scheduler.state/v2 #'state-v2?
   :scheduler.schedule/v1 #'schedule-v1?
   :scheduler.schedule/v2 #'schedule-v2?
   :scheduler.cancel/v1 #'cancel?
   :scheduler.schedule-reply/v1 #'schedule-reply?
   :scheduler.terminal-reply/v1 #'terminal-reply?
   :scheduler.control-reply/v1 #'control-reply?
   :scheduler.event/v1 #'event-v1?
   :scheduler.event/v2 #'event-v2?
   :scheduler.signal/v1 #'signal?
   :scheduler.lifecycle/v1 #'lifecycle?
   :scheduler.receipt/v1 #'receipt?
   :scheduler.obligation-timeout/v1 #'obligation-timeout?})
