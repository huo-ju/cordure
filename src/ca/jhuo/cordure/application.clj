(ns ca.jhuo.cordure.application
  "Reducer output orchestration through Kernel Commands, Intents and Outbox."
  (:require [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.reducer :as reducer]
            [ca.jhuo.cordure.recovery :as recovery]))

(def ^:private submit-late-recovery-admission!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'submit-late-recovery-admission!))

(def ^:private manualize-late-command!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'manualize-late-command!))

(def ^:private issue-application-capability!
  (ns-resolve 'ca.jhuo.cordure.coordinator 'issue-application-capability!))

(def ^:private revoke-application-capability!
  (ns-resolve 'ca.jhuo.cordure.coordinator 'revoke-application-capability!))

(def ^:private submit-application-delivery-command!
  (ns-resolve 'ca.jhuo.cordure.coordinator
              'submit-application-delivery-command!))

(defn- late-recovery-plan [run command command-result token]
  (let [token-id (:recovery/id token)
        parent {:parent/type :late-command
                :parent/id (:command/id command-result)
                :run/id (:run/id run)}
        semantic {:parent parent
                  :generation/id (:generation/id run)
                  :activation/id (:activation/id run)
                  :intent/id (:intent/id command)
                  :receipt/id (get-in command-result [:receipt :receipt/id])
                  :lease-ids (set (:lease-ids command))
                  :recovery/graph {token-id #{}}
                  :recovery/tokens {token-id token}}
        recovery-id (canonical/content-id :late-command-recovery semantic)]
    (assoc semantic
           :recovery/identity-preimage semantic
           :recovery/id recovery-id)))

(defn- same-late-recovery? [existing requested]
  (= (select-keys existing [:recovery/id :recovery/identity-preimage])
     (select-keys requested [:recovery/id :recovery/identity-preimage])))

(defn authoritative-command-receipt
  [state command command-result]
  (let [matches
        (vec
         (for [receipt-id (:trusted-receipt-ids state)
               :let [receipt (get-in state [:receipts receipt-id])]
               :when (= (:intent/id command) (:intent/id receipt))]
           receipt))
        receipt (first matches)
        supplied (:receipt command-result)]
    (when-not (= 1 (count matches))
      (throw (ex-info "Command has no unique authoritative terminal Receipt"
                      {:error/type :command/receipt-provenance
                       :command/id (:command/id command)
                       :matches (count matches)})))
    (when (and (contains? command-result :receipt)
               (not= supplied receipt))
      (throw (ex-info "Supplied command Receipt differs from Kernel authority"
                      {:error/type :command/receipt-mismatch
                       :command/id (:command/id command)
                       :expected (:receipt/id receipt)
                       :actual (:receipt/id supplied)})))
    receipt))

(defn- result-target
  [reducer-runtime run-id command domain writer-schema writer-fence]
  (let [authority (reducer/delivery-authority reducer-runtime domain)
        preimage (merge {:run/id run-id :command/id (:command/id command)
                         :domain domain :writer/schema writer-schema
                         :writer/fence writer-fence
                         :intent/id (get-in command [:intent :intent/id])}
                        authority)]
    (assoc (merge {:domain domain :writer/schema writer-schema
                   :writer/fence writer-fence
                   :intent/id (get-in command [:intent :intent/id])}
                  authority)
           :delivery/id
           (canonical/content-id :command-result-delivery preimage))))

(defn- durably-manualize-result!
  [kernel reducer-runtime command-id reason evidence]
  (let [authority-id (reducer/application-authority-id reducer-runtime)
        capability (issue-application-capability! kernel authority-id)]
    (try
      (submit-application-delivery-command!
       kernel capability authority-id
       {:command/type :command/result-manual :command/id command-id
        :reason reason :evidence evidence}
       (str "command-result-manual:" command-id))
      (finally
        (revoke-application-capability! kernel capability)))))

(defn execute-command!
  [kernel intent-dispatcher run-id command request-prefix]
  (let [command-id (:command/id command)
        command-record (-> command
                           (dissoc :intent)
                           (assoc :intent/id (get-in command [:intent :intent/id]))
                           (assoc :status :pending))
        intent (:intent command)]
    (coordinator/submit-command! kernel
                                 {:command/type :command/issue :run/id run-id
                                  :command command-record}
                                 (str request-prefix ":issue:" command-id))
    (coordinator/submit-command! kernel
                                 {:command/type :intent/create :intent intent}
                                 (str request-prefix ":intent:" command-id))
    (let [receipt (dispatcher/dispatch-intent! intent-dispatcher (:intent/id intent))]
      (coordinator/submit-command! kernel
                                   {:command/type :command/complete
                                    :command/id command-id :result (:result receipt)}
                                   (str request-prefix ":complete:" command-id))
      {:command/id command-id :receipt receipt})))

(defn execute-reducer-output!
  [kernel reducer-runtime intent-dispatcher domain run-id coeffects event
   writer-schema writer-fence request-prefix]
  (let [result (reducer/dispatch-event! reducer-runtime domain coeffects event
                                        writer-schema writer-fence request-prefix)
        command-results (mapv #(execute-command!
                                kernel intent-dispatcher run-id
                                (assoc % :result/target
                                       (result-target reducer-runtime run-id %
                                                      domain writer-schema
                                                      writer-fence))
                                request-prefix)
                              (:commands result))
        outbox-results (mapv #(outbox/stage! kernel
                                             (assoc % :run/id run-id)
                                             (str request-prefix ":outbox:"
                                                  (:outbox/id %)))
                             (:outbox result))]
    (assoc result :command-results command-results :outbox-results outbox-results)))

(defn ensure-late-command-cleanup!
  "Creates/resumes the unique durable cleanup for a closed Run Command. This is
   also used by Supervisor so an unobserved late Receipt remains discoverable."
  [kernel intent-dispatcher run-id command-id]
  (let [state (coordinator/read-kernel-state kernel)
        run (get-in state [:runs run-id])
        command (get-in state [:commands command-id])]
    (when-not (and run command (= run-id (:run/id command)))
      (throw (ex-info "Late Command does not belong to the requested Run"
                      {:error/type :command/result-provenance
                       :run/id run-id :command/id command-id})))
    (let [receipt (authoritative-command-receipt
                   state command {:command/id command-id})
          token (:recovery-token receipt)]
      (when token
        (when-not intent-dispatcher
          (throw (ex-info "Late cleanup requires trusted Dispatcher authority"
                          {:error/type :command/result-dispatcher-required
                           :run/id run-id :command/id command-id})))
        (let [command-result {:command/id command-id :receipt receipt}
              plan (late-recovery-plan run command command-result token)
              tokens {(:recovery/id token) token}]
          (try
            (if-let [existing
                     (get-in (coordinator/read-kernel-state kernel)
                             [:recoveries (:recovery/id plan)])]
              (when-not (same-late-recovery? existing plan)
                (throw (ex-info "Late Recovery identity is owned by another subject"
                                {:error/type :recovery/late-identity-conflict
                                 :recovery/id (:recovery/id plan)})))
              (submit-late-recovery-admission!
               intent-dispatcher (assoc plan :recovery/tokens tokens)
               (str "late-recovery-plan:" (:recovery/id plan))))
            (recovery/execute-recovery! kernel intent-dispatcher plan tokens)
            (let [final (coordinator/read-kernel-state kernel)]
              {:recovery/id (:recovery/id plan)
               :cleaned? (and (= :completed
                                 (get-in final
                                         [:recoveries (:recovery/id plan) :status]))
                              (= (:recovery/id plan)
                                 (get-in final
                                         [:commands command-id
                                          :late-recovery/id])))})
            (catch Exception error
              (manualize-late-command!
               intent-dispatcher command-id :late-cleanup-failed
               {:error/type (or (:error/type (ex-data error))
                                :late-cleanup/error)
                :recovery/id (:recovery/id plan)}
               (str "late-command-manual:" command-id))
              {:recovery/id (:recovery/id plan)
               :cleaned? false :manual? true})))))))

(defn deliver-command-result!
  "Delivers an async result only while its pinned Run is live. Late/revoked
   results become audit records and never enter another Run's Reducer state."
  ([kernel reducer-runtime domain run-id command-result coeffects
    writer-schema writer-fence]
   (deliver-command-result! kernel reducer-runtime domain run-id command-result
                            coeffects writer-schema writer-fence nil))
  ([kernel reducer-runtime domain run-id command-result coeffects
    writer-schema writer-fence intent-dispatcher]
   (canonical/assert-strict-edn! command-result :command-result)
   (when-not (and (map? command-result)
                  (contains? command-result :command/id)
                  (some? (:command/id command-result))
                  (contains? #{#{:command/id} #{:command/id :receipt}}
                             (set (keys command-result))))
     (throw (ex-info "Command result transport envelope is not exact"
                     {:error/type :command/result-envelope})))
   (let [state (coordinator/read-kernel-state kernel)
         run (get-in state [:runs run-id])
         command (get-in state [:commands (:command/id command-result)])
         _ (when-not (and run command (= run-id (:run/id command)))
             (throw (ex-info "Command result does not belong to the requested Run"
                             {:error/type :command/result-provenance
                              :run/id run-id
                              :command/id (:command/id command-result)})))
         receipt (authoritative-command-receipt state command command-result)
         token (:recovery-token receipt)]
     (if (not (kernel/late-command-result? state command))
       (let [target (:result/target command)
             authority (reducer/delivery-authority reducer-runtime domain)]
         (when-not (and target
                        (= domain (:domain target))
                        (= writer-schema (:writer/schema target))
                        (= writer-fence (:writer/fence target))
                        (= authority
                           (select-keys target
                                        [:application/authority-id
                                         :application-log/id
                                         :domain/registration-id])))
           (throw (ex-info "Command result target differs from Kernel authority"
                           {:error/type :command/result-target-mismatch
                            :command/id (:command/id command-result)
                            :expected target
                            :actual {:domain domain
                                     :writer/schema writer-schema
                                     :writer/fence writer-fence}})))
         (let [delivery-id (:delivery/id target)
               application-authority-id
               (:application/authority-id target)
               capability (issue-application-capability!
                           kernel application-authority-id)]
           (try
             (let [reservation
                   (submit-application-delivery-command!
                    kernel capability application-authority-id
                    {:command/type :command/result-delivery-reserve
                     :command/id (:command/id command-result)
                     :delivery/id delivery-id
                     :receipt/id (:receipt/id receipt)
                     :application/authority-id application-authority-id}
                    (str "command-result-reserve:" delivery-id))]
               (if (contains? #{:delivered :manual-reconciliation}
                              (:status reservation))
                 {:duplicate? true :delivery reservation}
                 (let [delivered
                       (reducer/dispatch-event!
                        reducer-runtime domain coeffects
                        {:event/type :command/result
                         :run/id run-id
                         :command/id (:command/id command-result)
                         :result (:result receipt)}
                        writer-schema writer-fence delivery-id)
                       effect-receipt
                       (reducer/delivery-receipt
                        reducer-runtime domain delivery-id writer-schema
                        writer-fence)
                       _ (checkpoint/reached!
                          :application/result-effect-recorded
                          {:command/id (:command/id command-result)
                           :delivery/id delivery-id
                           :application-effect-receipt/id
                           (:application-effect-receipt/id effect-receipt)})
                       terminal
                       (submit-application-delivery-command!
                        kernel capability application-authority-id
                        {:command/type :command/result-delivered
                         :command/id (:command/id command-result)
                         :receipt/id (:receipt/id receipt)
                         :application/effect-receipt effect-receipt}
                        (str "command-result-terminal:" delivery-id))]
                   (assoc delivered :delivery terminal))))
             (finally
               (revoke-application-capability! kernel capability)))))
       (let [cleanup
             (when token
               (ensure-late-command-cleanup!
                kernel intent-dispatcher run-id (:command/id command-result)))
             cleaned? (:cleaned? cleanup)
             manual?
             (or (:manual? cleanup)
                 (when-not token
                   (durably-manualize-result!
                    kernel reducer-runtime (:command/id command-result)
                    :late-result-without-cleanup-token
                    {:run/id run-id :receipt/id (:receipt/id receipt)})
                   true))]
         (coordinator/submit-command!
          kernel {:command/type :audit/record
                  :record {:audit/type :command/late-result :run/id run-id
                           :command/id (:command/id command-result)
                           :generation/id (:generation/id run)
                           :cleanup-required? (and (boolean token)
                                                   (not cleaned?)
                                                   (not manual?))
                           :cleaned? (boolean cleaned?)
                           :manual? (boolean manual?)}}
          (str "late-result:"
               (canonical/content-id
                :late-result [run-id (:command/id command-result)])))
         {:status :isolated :run/id run-id
          :cleanup-required? (and (boolean token) (not cleaned?)
                                  (not manual?))
          :cleaned? (boolean cleaned?)
          :manual? (boolean manual?)})))))
