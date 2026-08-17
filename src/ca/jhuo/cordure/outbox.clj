(ns ca.jhuo.cordure.outbox
  "Candidate sink and durable production Outbox commit orchestration."
  (:require [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]))

(defn stage! [runtime item request-key]
  (let [reply (coordinator/submit-command! runtime
                                            {:command/type :outbox/stage :outbox item}
                                            request-key)]
    (checkpoint/reached! :outbox/staged {:outbox/id (:outbox/id item)})
    reply))

(defn commit-policy-satisfied? [item context]
  (case (:commit-policy item :after-state-commit)
    :immediate true
    :after-state-commit (true? (:state-committed? context))
    :after-run-complete (true? (:run-completed? context))
    :manual (true? (:approved? context))
    false))

(defn commit!
  ([runtime intent-dispatcher outbox-id intent]
   (commit! runtime intent-dispatcher outbox-id intent {:state-committed? true}))
  ([runtime intent-dispatcher outbox-id intent policy-context]
  (let [item (get-in (coordinator/read-kernel-state runtime) [:outbox outbox-id])]
    (if (= :candidate (:domain item))
      {:outbox/id outbox-id :status :simulated :payload (:payload item)}
      (do
        (when-not (commit-policy-satisfied? item policy-context)
          (throw (ex-info "Outbox commit policy is not satisfied"
                          {:error/type :outbox/policy-unsatisfied
                           :outbox/id outbox-id})))
        (when (= :pending (:status item))
          (coordinator/submit-command! runtime
                                       {:command/type :outbox/begin-commit
                                        :outbox/id outbox-id
                                        :intent intent}
                                       (str "outbox-begin:" outbox-id)))
        (checkpoint/reached! :outbox/commit-begun {:outbox/id outbox-id
                                                   :intent/id (:intent/id intent)})
        (when-not (contains? #{:pending :committing} (:status item))
          (throw (ex-info "Outbox item cannot be committed"
                          {:error/type :outbox/not-committable
                           :outbox/id outbox-id :status (:status item)})))
        (try
          (let [receipt (dispatcher/dispatch-intent! intent-dispatcher (:intent/id intent))]
            (coordinator/submit-command! runtime
                                         {:command/type :outbox/record-result
                                          :outbox/id outbox-id :status :committed
                                          :receipt/id (:receipt/id receipt)}
                                         (str "outbox-result:" outbox-id))
            (checkpoint/reached! :outbox/result-recorded
                                 {:outbox/id outbox-id
                                  :receipt/id (:receipt/id receipt)})
            receipt)
          (catch Exception error
            (when (and (= :dispatcher/manual-reconciliation
                          (:error/type (ex-data error)))
                       (contains? #{:pending :dispatched}
                                  (get-in (coordinator/read-kernel-state runtime)
                                          [:intents (:intent/id intent) :status])))
              (coordinator/submit-command!
               runtime {:command/type :intent/manual
                        :intent/id (:intent/id intent)
                        :reason :external-outcome-unknown
                        :evidence (select-keys (ex-data error)
                                              [:reconciliation/status :evidence])
                        :allowed-actions #{:query :confirm-applied
                                           :confirm-not-executed}}
               (str "intent-manual:" (:intent/id intent))))
            (coordinator/submit-command! runtime
                                         {:command/type :outbox/record-result
                                          :outbox/id outbox-id
                                          :status :manual-reconciliation
                                          :error {:message (.getMessage error)}}
                                         (str "outbox-manual:" outbox-id))
            (throw error))))))))

(defn compensate!
  "Durably plans compensation. The five-argument form atomically records the
   authorized compensation Intent and is the production-safe entry point."
  ([runtime outbox-id compensation reason]
   (compensate! runtime outbox-id compensation reason nil))
  ([runtime outbox-id compensation reason intent]
   (let [attempt (inc (get-in (coordinator/read-kernel-state runtime)
                              [:outbox outbox-id :compensation-attempt] 0))
         reply (coordinator/submit-command!
                runtime
                (cond-> {:command/type :outbox/compensate
                         :outbox/id outbox-id :attempt attempt
                         :compensation compensation :reason reason}
                  intent (assoc :intent intent))
                (str "outbox-compensate:" outbox-id ":" attempt))]
     (checkpoint/reached! :outbox/compensation-planned
                          {:outbox/id outbox-id :attempt attempt})
     (when intent
       (checkpoint/reached! :outbox/compensation-intent-created
                            {:outbox/id outbox-id
                             :intent/id (:intent/id intent)}))
     reply)))

(defn reconcile! [runtime intent-dispatcher outbox-id intent-id]
  (let [item (get-in (coordinator/read-kernel-state runtime) [:outbox outbox-id])]
    (when-not (contains? #{:committing :manual-reconciliation} (:status item))
      (throw (ex-info "Outbox item does not require reconciliation"
                      {:error/type :outbox/not-reconcilable})))
    (if-let [receipt (dispatcher/reconcile-intent! intent-dispatcher intent-id)]
      (if-not (:receipt/id receipt)
        (do
          (when (contains? #{:pending :dispatched}
                           (get-in (coordinator/read-kernel-state runtime)
                                   [:intents intent-id :status]))
            (coordinator/submit-command!
             runtime {:command/type :intent/manual :intent/id intent-id
                      :reason :external-outcome-unknown
                      :evidence {:reconciliation/status (:status receipt)
                                 :detail (:evidence receipt)}
                      :allowed-actions #{:query :confirm-applied
                                         :confirm-not-executed}}
             (str "intent-reconcile-manual:" intent-id)))
          (when (= :committing (:status item))
            (coordinator/submit-command! runtime
                                         {:command/type :outbox/record-result
                                          :outbox/id outbox-id
                                          :status :manual-reconciliation
                                          :error {:reason :external-outcome-unknown
                                                  :reconciliation/status
                                                  (:status receipt)
                                                  :evidence (:evidence receipt)}}
                                         (str "outbox-unknown:" outbox-id)))
          {:status :manual-reconciliation :outbox/id outbox-id})
        (do
          (coordinator/submit-command! runtime
                                       {:command/type :outbox/record-result
                                        :outbox/id outbox-id :status :committed
                                        :receipt/id (:receipt/id receipt)}
                                       (str "outbox-reconcile:" outbox-id))
          receipt))
      {:status :manual-reconciliation :outbox/id outbox-id})))

(defn execute-compensation! [runtime intent-dispatcher outbox-id intent]
  (let [existing-id (get-in (coordinator/read-kernel-state runtime)
                            [:outbox outbox-id :compensation-intent/id])]
    (when (and existing-id (not= existing-id (:intent/id intent)))
      (throw (ex-info "Compensation Intent differs from the durable plan"
                      {:error/type :outbox/compensation-intent-mismatch
                       :outbox/id outbox-id :expected existing-id
                       :actual (:intent/id intent)})))
    (when-not existing-id
      (coordinator/submit-command!
       runtime {:command/type :outbox/begin-compensation
                :outbox/id outbox-id :intent intent}
       (str "compensation-intent:" (:intent/id intent)))
      (checkpoint/reached! :outbox/compensation-intent-created
                           {:outbox/id outbox-id
                            :intent/id (:intent/id intent)})))
  (try
    (let [receipt (dispatcher/dispatch-intent! intent-dispatcher (:intent/id intent))]
      (coordinator/submit-command! runtime
                                   {:command/type :outbox/compensation-result
                                    :outbox/id outbox-id :status :compensated
                                   :receipt/id (:receipt/id receipt)}
                                   (str "compensation-result:" outbox-id))
      (checkpoint/reached! :outbox/compensation-recorded
                           {:outbox/id outbox-id
                            :receipt/id (:receipt/id receipt)})
      receipt)
    (catch Exception error
      (when (= :compensating
               (get-in (coordinator/read-kernel-state runtime)
                       [:outbox outbox-id :status]))
        (coordinator/submit-command! runtime
                                     {:command/type :outbox/compensation-result
                                      :outbox/id outbox-id
                                      :status :compensation-failed
                                      :error {:message (.getMessage error)
                                              :error/type
                                              (:error/type (ex-data error))}}
                                     (str "compensation-failed:" outbox-id)))
      (throw error))))
