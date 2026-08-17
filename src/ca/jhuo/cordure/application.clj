(ns ca.jhuo.cordure.application
  "Reducer output orchestration through Kernel Commands, Intents and Outbox."
  (:require [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.reducer :as reducer]
            [ca.jhuo.cordure.recovery :as recovery]))

(defn execute-command!
  [kernel intent-dispatcher run-id command request-prefix]
  (let [command-id (:command/id command)
        command-record (-> command
                           (dissoc :intent)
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
        command-results (mapv #(execute-command! kernel intent-dispatcher run-id %
                                                 request-prefix)
                              (:commands result))
        outbox-results (mapv #(outbox/stage! kernel
                                             (assoc % :run/id run-id)
                                             (str request-prefix ":outbox:"
                                                  (:outbox/id %)))
                             (:outbox result))]
    (assoc result :command-results command-results :outbox-results outbox-results)))

(defn deliver-command-result!
  "Delivers an async result only while its pinned Run is live. Late/revoked
   results become audit records and never enter another Run's Reducer state."
  ([kernel reducer-runtime domain run-id command-result coeffects
    writer-schema writer-fence]
   (deliver-command-result! kernel reducer-runtime domain run-id command-result
                            coeffects writer-schema writer-fence nil))
  ([kernel reducer-runtime domain run-id command-result coeffects
    writer-schema writer-fence adapters]
   (let [state (coordinator/read-kernel-state kernel)
         run (get-in state [:runs run-id])
         command (get-in state [:commands (:command/id command-result)])
         token (get-in command-result [:receipt :recovery-token])
         generation-status (get-in state [:generations (:generation/id run)
                                          :generation/status])]
     (if (and (= :running (:status run)) (not= :revoked generation-status))
       (reducer/dispatch-event! reducer-runtime domain coeffects
                                {:event/type :command/result
                                 :run/id run-id
                                 :command/id (:command/id command-result)
                                 :result (get-in command-result [:receipt :result])}
                                writer-schema writer-fence)
       (let [cleaned?
             (when (and token adapters)
               (recovery/execute-recovery!
                kernel adapters
                {:recovery/id (keyword (str "late-" (name (:command/id command-result))))
                 :generation/id (:generation/id run)
                 :activation/id (:activation/id run)
                 :lease-ids (:lease-ids command)
                 :recovery/graph {(:recovery/id token) #{}}}
                {(:recovery/id token) token})
               true)]
         (coordinator/submit-command!
          kernel {:command/type :audit/record
                  :record {:audit/type :command/late-result :run/id run-id
                           :command/id (:command/id command-result)
                           :generation/id (:generation/id run)
                           :cleanup-required? (and (boolean token) (not cleaned?))
                           :cleaned? (boolean cleaned?)}}
          (str "late-result:" run-id ":" (:command/id command-result)))
         {:status :isolated :run/id run-id
          :cleanup-required? (and (boolean token) (not cleaned?))
          :cleaned? (boolean cleaned?)})))))
