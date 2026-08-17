(ns ca.jhuo.cordure.lifecycle
  "Coordinator-level Generation, Process, Drain and Lease supervision workflows."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint :as checkpoint]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.provider :as provider]
            [ca.jhuo.cordure.recovery :as recovery]
            [clojure.set :as set]))

(declare cancel-in-flight! stop-process! cutover!)

(defn plan-transition! [runtime transition request-key]
  (let [reply (coordinator/submit-command! runtime
                                            {:command/type :transition/plan
                                             :transition transition} request-key)]
    (checkpoint/reached! :transition/planned
                         {:transition/id (:transition/id transition)})
    reply))

(defn start-transition! [runtime transition-id request-key]
  (let [reply (coordinator/submit-command!
               runtime {:command/type :transition/change-status
                        :transition/id transition-id :status :applying}
               request-key)]
    (checkpoint/reached! :transition/applying {:transition/id transition-id})
    reply))

(defn mark-transition-ready! [runtime transition-id request-key]
  (let [reply (coordinator/submit-command!
               runtime {:command/type :transition/change-status
                        :transition/id transition-id :status :ready}
               request-key)]
    (checkpoint/reached! :transition/ready {:transition/id transition-id})
    reply))

(defn commit-transition!
  [runtime transition-id generation-id request-prefix]
  (coordinator/submit-command! runtime {:command/type :transition/change-status
                                        :transition/id transition-id
                                        :status :committing}
                               (str request-prefix ":committing"))
  (checkpoint/reached! :transition/committing {:transition/id transition-id})
  (cutover! runtime generation-id transition-id (str request-prefix ":cutover"))
  (let [reply (coordinator/submit-command!
               runtime {:command/type :transition/change-status
                        :transition/id transition-id :status :committed}
               (str request-prefix ":committed"))]
    (checkpoint/reached! :transition/committed {:transition/id transition-id})
    reply))

(defn resume-transition!
  "Resumes every deterministic Transition state. Optional handlers own the
   application-specific :applying and :aborting work and are invoked with the
   runtime and durable Transition record."
  ([runtime transition-id request-prefix]
   (resume-transition! runtime transition-id {} request-prefix))
  ([runtime transition-id handlers request-prefix]
   (let [state (coordinator/read-kernel-state runtime)
         transition (get-in state [:transitions transition-id])
         status (:status transition)
         generation-id (:candidate-generation transition)
         generation-status (get-in state [:generations generation-id
                                          :generation/status])]
     (case status
       :planned
       (start-transition! runtime transition-id (str request-prefix ":applying"))

       :applying
       (cond
         (= :ready generation-status)
         (mark-transition-ready! runtime transition-id (str request-prefix ":ready"))

         (:applying handlers)
         ((:applying handlers) runtime transition)

         :else {:transition/id transition-id :status status
                :action :resume-required :reason :candidate-not-ready})

       :ready
       (commit-transition! runtime transition-id generation-id request-prefix)

       :committing
       (cond
         (= generation-id (:active-generation state))
         (coordinator/submit-command! runtime
                                      {:command/type :transition/change-status
                                       :transition/id transition-id :status :committed}
                                      (str request-prefix ":committed"))

         (= :ready generation-status)
         (do (cutover! runtime generation-id transition-id
                       (str request-prefix ":cutover"))
             (coordinator/submit-command!
              runtime {:command/type :transition/change-status
                       :transition/id transition-id :status :committed}
              (str request-prefix ":committed")))

         :else {:transition/id transition-id :status status
                :action :manual-reconciliation
                :reason :candidate-not-activatable})

       :aborting
       (if-let [handler (:aborting handlers)]
         (handler runtime transition)
         {:transition/id transition-id :status status
          :action :resume-required :reason :recovery-handler-required})

       :recovery-failed
       {:transition/id transition-id :status status
        :action :manual-reconciliation :reason :recovery-failed}

       {:transition/id transition-id :status status :action :terminal}))))

(defn create-generation!
  [runtime generation activations request-key]
  (coordinator/submit-command! runtime
                               {:command/type :generation/stage
                                :generation generation :activations activations}
                               request-key))

(defn mark-generation-ready! [runtime generation-id request-key]
  (coordinator/submit-command! runtime
                               {:command/type :generation/ready
                                :generation/id generation-id}
                               request-key))

(defn stage-generation!
  [runtime generation activations request-prefix]
  (create-generation! runtime generation activations (str request-prefix ":stage"))
  (mark-generation-ready! runtime (:generation/id generation)
                          (str request-prefix ":ready")))

(defn cutover! [runtime generation-id transition-id request-key]
  (let [reply (coordinator/submit-command! runtime
                                            {:command/type :generation/activate
                                             :generation/id generation-id
                                             :transition/id transition-id}
                                            request-key)]
    (checkpoint/reached! :generation/published
                         {:generation/id generation-id
                          :transition/id transition-id})
    reply))

(defn drain-generation! [runtime generation-id reason request-key]
  (coordinator/submit-command! runtime
                               {:command/type :generation/drain
                                :generation/id generation-id :reason reason}
                               request-key))

(defn retain-if-drained! [runtime generation-id policy request-key]
  (let [state (coordinator/read-kernel-state runtime)]
    (if (empty? (kernel/borrowers-of state generation-id))
      (coordinator/submit-command! runtime
                                   {:command/type :generation/retain
                                    :generation/id generation-id :policy policy}
                                   request-key)
      {:generation/id generation-id :status :waiting
       :borrowers (kernel/borrowers-of state generation-id)})))

(defn release-intent
  "Pure construction of a durable, idempotent physical Lease Release Intent."
  [lease recovery-token attempt]
  (let [semantic {:lease/id (:lease/id lease)
                  :adapter (:adapter lease)
                  :external-ref (:external-ref lease)
                  :recovery-token recovery-token
                  :attempt attempt}
        operation-id (canonical/content-id :operation semantic)]
    {:intent/id (canonical/content-id :intent semantic)
     :operation/id operation-id
     :idempotency-key (str operation-id ":release")
     :payload {:external-ref (:external-ref lease)
               :recovery-token recovery-token}
     :recovery-policy :retain}))

(defn acquire-lease-from-receipt!
  [runtime lease receipt-id request-key]
  (coordinator/submit-command! runtime
                               {:command/type :lease/acquire-from-receipt
                                :lease lease :receipt/id receipt-id}
                               request-key))

(defn release-lease!
  "Durably plans a release, executes/reconciles the idempotent recovery token,
   then lets the durable Receipt move the Lease to :released or :release-failed."
  ([runtime intent-dispatcher lease-id recovery-token request-prefix]
   (release-lease! runtime intent-dispatcher lease-id recovery-token nil
                   request-prefix))
  ([runtime intent-dispatcher lease-id recovery-token attempted-at request-prefix]
   (let [lease (get-in (coordinator/read-kernel-state runtime) [:leases lease-id])
         attempt (inc (or (:release/attempt lease) 0))
         intent (release-intent lease recovery-token attempt)]
     (coordinator/submit-command! runtime
                                  {:command/type :lease/plan-release
                                   :lease/id lease-id :intent intent
                                   :attempted-at attempted-at}
                                  (str request-prefix ":plan:" attempt))
     (dispatcher/dispatch-intent! intent-dispatcher (:intent/id intent)))))

(defn release-retry-decision
  "Pure explicit-time exponential backoff decision for a failed release."
  [lease now {:keys [base-delay max-delay max-attempts]
              :or {base-delay 1 max-delay 300 max-attempts 5}}]
  (let [attempt (or (:release/attempt lease) 0)
        delay (min max-delay (* base-delay (long (Math/pow 2 (max 0 (dec attempt))))))
        next-at (+ (or (:release/attempted-at lease) 0) delay)]
    (cond
      (>= attempt max-attempts) {:action :manual-reconciliation
                                 :attempts attempt :alert? true}
      (< now next-at) {:action :wait :attempts attempt :next-at next-at}
      :else {:action :retry :attempts attempt :next-at next-at})))

(defn release-generation!
  "Plans every Generation release obligation atomically, executes physical
   releases in dependents-before-dependencies order, then atomically detaches
   owners and finalizes the Generation. Recovery Tokens always come from the
   durable Lease; the compatibility map is accepted only as an equality check."
  ([runtime generation-id request-prefix]
   (release-generation! runtime nil generation-id {} request-prefix))
  ([runtime intent-dispatcher generation-id release-tokens request-prefix]
   (let [state (coordinator/read-kernel-state runtime)
         generation (get-in state [:generations generation-id])
         release-intents
         (into {}
               (keep (fn [lease-id]
                       (let [lease (get-in state [:leases lease-id])]
                         (when (and (:external-ref lease)
                                    (empty? (disj (set (:owner-generations lease))
                                                  generation-id)))
                           [lease-id (release-intent lease
                                                     (:recovery-token lease) 1)]))))
               (:lease-ids generation))
         plan-reply
         (coordinator/submit-command!
          runtime {:command/type :generation/release
                   :generation/id generation-id
                   :release-intents release-intents
                   :release-tokens release-tokens}
          (str request-prefix ":plan"))]
     (checkpoint/reached! :generation/release-planned
                          {:generation/id generation-id})
     (checkpoint/reached! :generation/release-intents-persisted
                          {:generation/id generation-id
                           :intent-count (count release-intents)})
     (if (= :released (:status plan-reply))
       {:released (set (:lease-ids generation))
        :release-failed #{} :release-required #{} :protected #{}}
       (let [workflow (get-in (coordinator/read-kernel-state runtime)
                              [:generation-releases generation-id])]
         (doseq [lease-id (:lease-order workflow)
                 :let [intent-id (get-in workflow
                                         [:obligations lease-id :intent/id])]
                 :when intent-id]
           (when-not intent-dispatcher
             (throw (ex-info "Physical Generation release requires a Dispatcher"
                             {:error/type :generation/release-dispatcher-required
                              :generation/id generation-id :lease/id lease-id})))
           (checkpoint/reached! :generation/release-adapter-pending
                                {:generation/id generation-id :lease/id lease-id
                                 :intent/id intent-id})
           (dispatcher/dispatch-intent! intent-dispatcher intent-id)
           (checkpoint/reached! :generation/release-receipt-durable
                                {:generation/id generation-id :lease/id lease-id
                                 :intent/id intent-id}))
         (let [state (coordinator/read-kernel-state runtime)
               physical-ids (set (for [[lease-id obligation]
                                       (get-in state [:generation-releases generation-id
                                                      :obligations])
                                       :when (= :physical (:mode obligation))]
                                   lease-id))
               failed (set (filter #(not (contains? #{:release-succeeded :released}
                                                     (get-in state [:leases % :state])))
                                   physical-ids))]
           (checkpoint/reached! :generation/release-finalizing
                                {:generation/id generation-id :failed failed})
           (coordinator/submit-command!
            runtime {:command/type :generation/release-finalize
                     :generation/id generation-id
                     :manual? (boolean (seq failed))
                     :reason (when (seq failed) :release-obligation-failed)}
            (str request-prefix ":finalize"))
           (checkpoint/reached! :generation/released
                                {:generation/id generation-id
                                 :manual? (boolean (seq failed))})
           {:released (set/difference (set (:lease-ids generation)) failed)
            :release-failed failed
            :release-required #{}
            :protected #{}}))))))

(defn resume-generation-release!
  "Continues an already durable Generation release after replay. No caller may
   replace its pinned tokens, handlers, order, or Intent identities."
  [runtime intent-dispatcher generation-id request-prefix]
  (let [workflow (get-in (coordinator/read-kernel-state runtime)
                         [:generation-releases generation-id])]
    (when-not (= :in-progress (:status workflow))
      (throw (ex-info "Generation release is not resumable"
                      {:error/type :generation/release-not-resumable
                       :generation/id generation-id
                       :status (:status workflow)})))
    (doseq [lease-id (:lease-order workflow)
            :let [intent-id (get-in workflow [:obligations lease-id :intent/id])]
            :when intent-id]
      (let [intent-status (get-in (coordinator/read-kernel-state runtime)
                                  [:intents intent-id :status])]
        (when (contains? #{:pending :dispatched} intent-status)
          (dispatcher/dispatch-intent! intent-dispatcher intent-id))))
    (let [state (coordinator/read-kernel-state runtime)
          obligations (get-in state [:generation-releases generation-id
                                     :obligations])
          unfinished (set (for [[lease-id obligation] obligations
                                :when (and (= :physical (:mode obligation))
                                           (not (contains?
                                                 #{:release-succeeded :released}
                                                 (get-in state
                                                         [:leases lease-id
                                                          :state]))))]
                            lease-id))]
      (if (seq unfinished)
        {:generation/id generation-id :status :waiting
         :unfinished unfinished}
        (coordinator/submit-command!
         runtime {:command/type :generation/release-finalize
                  :generation/id generation-id}
         (str request-prefix ":finalize"))))))

(defn retry-failed-release!
  "Retries an explicitly eligible failed release. Time/backoff decisions remain
   pure caller policy; max-attempts is enforced before another Intent is made."
  [runtime intent-dispatcher lease-id recovery-token max-attempts request-prefix]
  (let [lease (get-in (coordinator/read-kernel-state runtime) [:leases lease-id])]
    (when-not (= :release-failed (:state lease))
      (throw (ex-info "Lease is not release-failed"
                      {:error/type :lease/not-release-failed :lease/id lease-id})))
    (if (>= (or (:release/attempt lease) 0) max-attempts)
      {:lease/id lease-id :status :manual-reconciliation
       :attempts (:release/attempt lease)}
      (release-lease! runtime intent-dispatcher lease-id recovery-token
                      request-prefix))))

(defn supervise-failed-release!
  [runtime intent-dispatcher lease-id recovery-token now retry-policy request-prefix]
  (let [lease (get-in (coordinator/read-kernel-state runtime) [:leases lease-id])
        decision (release-retry-decision lease now retry-policy)]
    (case (:action decision)
      :retry (release-lease! runtime intent-dispatcher lease-id recovery-token now
                             request-prefix)
      :manual-reconciliation
      (do
        (coordinator/submit-command!
         runtime {:command/type :audit/record
                  :record {:audit/type :lease/release-alert :lease/id lease-id
                           :attempts (:attempts decision)}}
         (str request-prefix ":alert:" (:attempts decision)))
        (assoc decision :lease/id lease-id))
      (assoc decision :lease/id lease-id))))

(defn abort-candidate!
  "Discards Candidate output, executes resumable Recovery Graph cleanup, then
   releases the failed Generation. Active Generation is never modified."
  [runtime adapters transition-id generation-id recovery tokens reason request-prefix]
  (let [transition-status (get-in (coordinator/read-kernel-state runtime)
                                  [:transitions transition-id :status])]
    (when-not (= :aborting transition-status)
      (coordinator/submit-command! runtime
                                   {:command/type :transition/change-status
                                    :transition/id transition-id :status :aborting
                                    :failure reason}
                                   (str request-prefix ":aborting:"
                                        (name transition-status)))))
  (doseq [[outbox-id item] (:outbox (coordinator/read-kernel-state runtime))
          :when (and (= generation-id (:generation/id item))
                     (= :candidate (:domain item))
                     (= :pending (:status item)))]
    (coordinator/submit-command! runtime
                                 {:command/type :outbox/discard
                                  :outbox/id outbox-id :reason reason}
                                 (str request-prefix ":discard:" outbox-id)))
  (try
    (recovery/execute-recovery! runtime adapters recovery tokens)
    ;; Release semantic borrowers only after physical recovery has completed.
    (doseq [[command-id command] (:commands (coordinator/read-kernel-state runtime))
            :when (and (= generation-id (:generation/id command))
                       (contains? #{:pending :dispatched} (:status command)))]
      (coordinator/submit-command! runtime
                                   {:command/type :command/cancel
                                    :command/id command-id :reason reason}
                                   (str request-prefix ":cancel-command:" command-id)))
    (doseq [[stream-id stream] (:streams (coordinator/read-kernel-state runtime))
            :when (and (= generation-id (:generation/id stream))
                       (= :open (:status stream)))]
      (coordinator/submit-command! runtime
                                   {:command/type :stream/close
                                    :stream/id stream-id :reason reason}
                                   (str request-prefix ":close-stream:" stream-id)))
    (doseq [[run-id run] (:runs (coordinator/read-kernel-state runtime))
            :when (and (= generation-id (:generation/id run))
                       (= :running (:status run)))]
      (coordinator/submit-command! runtime
                                   {:command/type :run/cancel
                                    :run/id run-id :reason reason}
                                   (str request-prefix ":cancel-run:" run-id)))
    (doseq [[process-id process] (:processes (coordinator/read-kernel-state runtime))
            :when (and (= generation-id (:generation/id process))
                       (not (contains? #{:stopped} (:status process))))]
      (cancel-in-flight! runtime process-id reason
                         (str request-prefix ":process:" process-id))
      (let [status (get-in (coordinator/read-kernel-state runtime)
                           [:processes process-id :status])]
        (when (contains? #{:planned :starting} status)
          (coordinator/submit-command!
           runtime {:command/type :process/change-status :process/id process-id
                    :status :failed :reason reason}
           (str request-prefix ":process-failed:" process-id)))
        (when (contains? #{:running :draining} status)
          (coordinator/submit-command!
           runtime {:command/type :process/change-status :process/id process-id
                    :status :stopping :reason reason}
           (str request-prefix ":process-stopping:" process-id)))
        (coordinator/submit-command!
         runtime {:command/type :process/change-status :process/id process-id
                  :status :stopped :reason reason}
         (str request-prefix ":process-stopped:" process-id))))
    (coordinator/submit-command! runtime
                                 {:command/type :generation/fail
                                  :generation/id generation-id :reason reason}
                                 (str request-prefix ":failed"))
    (release-generation! runtime generation-id (str request-prefix ":release"))
    (coordinator/submit-command! runtime
                                 {:command/type :transition/change-status
                                  :transition/id transition-id :status :aborted}
                                 (str request-prefix ":aborted"))
    {:transition/id transition-id :status :aborted}
    (catch Exception error
      (coordinator/submit-command! runtime
                                   {:command/type :transition/change-status
                                    :transition/id transition-id
                                    :status :recovery-failed
                                    :failure {:message (.getMessage error)}}
                                   (str request-prefix ":recovery-failed"))
      (throw error))))

(defn start-process!
  [runtime intent-dispatcher process intent request-prefix]
  (coordinator/submit-command! runtime
                               {:command/type :process/register :process process}
                               (str request-prefix ":register"))
  (coordinator/submit-command! runtime
                               {:command/type :process/change-status
                                :process/id (:process/id process) :status :starting}
                               (str request-prefix ":starting"))
  (coordinator/submit-command! runtime
                               {:command/type :intent/create :intent intent}
                               (str request-prefix ":intent"))
  (try
    (let [receipt (dispatcher/dispatch-intent! intent-dispatcher (:intent/id intent))]
      (coordinator/submit-command! runtime
                                   {:command/type :process/change-status
                                    :process/id (:process/id process) :status :running
                                    :external-ref (:external-ref receipt)}
                                   (str request-prefix ":running"))
      receipt)
    (catch Exception error
      (coordinator/submit-command! runtime
                                   {:command/type :process/change-status
                                    :process/id (:process/id process) :status :failed
                                    :reason {:message (.getMessage error)}}
                                   (str request-prefix ":failed"))
      (throw error))))

(defn begin-process-drain! [runtime process-id request-key]
  (coordinator/submit-command! runtime
                               {:command/type :process/change-status
                                :process/id process-id :status :draining}
                               request-key))

(defn drain-decision
  "Pure explicit-time decision; never reads a wall clock."
  [process now deadline timeout-policy]
  (cond
    (empty? (:in-flight process)) :stop
    (< now deadline) :wait
    (= timeout-policy :cancel) :cancel
    (= timeout-policy :revoke) :revoke
    :else :manual))

(defn cancel-in-flight! [runtime process-id reason request-prefix]
  (let [tasks (get-in (coordinator/read-kernel-state runtime)
                      [:processes process-id :in-flight])]
    (doseq [task-id (sort-by pr-str tasks)]
      (coordinator/submit-command! runtime
                                   {:command/type :process/task-cancel
                                    :process/id process-id :task/id task-id
                                    :reason reason}
                                   (str request-prefix ":cancel:" task-id)))
    (count tasks)))

(defn record-lease-health! [runtime lease-id to reason request-key]
  (coordinator/submit-command! runtime
                               {:command/type :lease/health :lease/id lease-id
                                :to to :reason reason}
                               request-key))

(defn affected-generations [state lease-id]
  (set (for [[id generation] (:generations state)
             :when (contains? (:lease-ids generation) lease-id)] id)))

(defn handoff-plan [mode old-process new-process]
  (case mode
    :overlap-safe [[:start new-process] [:drain old-process]]
    :exclusive-fenced [[:advance-fence new-process] [:start new-process]
                       [:drain old-process]]
    :stop-then-start [[:drain old-process] [:stop old-process] [:start new-process]]
    :start-then-drain [[:start new-process] [:health new-process] [:drain old-process]]
    :manual [[:manual {:old old-process :new new-process}]]
    (throw (ex-info "Unknown process handoff mode"
                    {:error/type :process/handoff-mode :mode mode}))))

(defn execute-handoff!
  "Executes the concrete state-machine ordering for a Managed Process handoff.
   Returns the new process Receipt and leaves overlap-safe old processes draining
   until their in-flight tasks reach zero."
  [{:keys [runtime intent-dispatcher adapters mode old-process-id new-process
           start-intent old-recovery-token request-prefix]}]
  (let [old-process (get-in (coordinator/read-kernel-state runtime)
                            [:processes old-process-id])
        start-new #(start-process! runtime intent-dispatcher new-process start-intent
                                   (str request-prefix ":new"))
        drain-old #(begin-process-drain! runtime old-process-id
                                         (str request-prefix ":old-drain"))
        stop-old #(stop-process! runtime adapters old-process-id old-recovery-token
                                 (str request-prefix ":old-stop"))]
    (when-not old-process
      (throw (ex-info "Old process does not exist"
                      {:error/type :process/not-found :process/id old-process-id})))
    (case mode
      :overlap-safe
      (let [receipt (start-new)] (drain-old) {:receipt receipt :old/status :draining})

      :start-then-drain
      (let [receipt (start-new)]
        (when-not (= :succeeded (:status receipt))
          (throw (ex-info "New process did not become healthy"
                          {:error/type :process/handoff-health})))
        (drain-old)
        {:receipt receipt :old/status :draining})

      :exclusive-fenced
      (do
        (when-not (> (:fence new-process) (:fence old-process))
          (throw (ex-info "Exclusive handoff requires a higher Fence"
                          {:error/type :process/handoff-fence
                           :old (:fence old-process) :new (:fence new-process)})))
        (let [receipt (start-new)]
          (drain-old)
          {:receipt receipt :old/status :draining :fence (:fence new-process)}))

      :stop-then-start
      (do (drain-old) (stop-old) {:receipt (start-new) :old/status :stopped})

      :manual {:status :manual :old old-process-id :new (:process/id new-process)}

      (throw (ex-info "Unknown process handoff mode"
                      {:error/type :process/handoff-mode :mode mode})))))

(defn stop-process!
  [runtime adapters process-id recovery-token request-prefix]
  (let [process (get-in (coordinator/read-kernel-state runtime) [:processes process-id])]
    (when (= :running (:status process))
      (begin-process-drain! runtime process-id (str request-prefix ":drain")))
    (when (seq (get-in (coordinator/read-kernel-state runtime)
                       [:processes process-id :in-flight]))
      (throw (ex-info "Process cannot stop with in-flight tasks"
                      {:error/type :process/in-flight :process/id process-id})))
    (when-not (= :stopping (get-in (coordinator/read-kernel-state runtime)
                                   [:processes process-id :status]))
      (coordinator/submit-command! runtime
                                   {:command/type :process/change-status
                                    :process/id process-id :status :stopping}
                                   (str request-prefix ":stopping")))
    (recovery/execute-recovery!
     runtime adapters
     {:recovery/id (keyword (str (name process-id) "-stop"))
      :generation/id (:generation/id process)
      :activation/id (:activation/id process)
      :lease-ids (:lease-ids process)
      :recovery/graph {(:recovery/id recovery-token) #{}}}
     {(:recovery/id recovery-token) recovery-token})
    (when-not (= :stopped (get-in (coordinator/read-kernel-state runtime)
                                  [:processes process-id :status]))
      (coordinator/submit-command! runtime
                                   {:command/type :process/change-status
                                    :process/id process-id :status :stopped}
                                   (str request-prefix ":stopped")))))

(defn supervise-lease-health!
  [runtime lease-id to reason response-policy request-prefix]
  (record-lease-health! runtime lease-id to reason (str request-prefix ":health"))
  (let [state (coordinator/read-kernel-state runtime)
        generations (affected-generations state lease-id)
        policy (if (map? response-policy) response-policy {:action response-policy})
        action (:action policy)]
    (case action
      :pause {:action :paused :generations generations}
      :drain (do
               (doseq [generation-id generations
                       :when (= :active (get-in (coordinator/read-kernel-state runtime)
                                                [:generations generation-id
                                                 :generation/status]))]
                 (drain-generation! runtime generation-id reason
                                    (str request-prefix ":drain:" generation-id)))
               {:action :draining :generations generations})
      :revoke (do
                (doseq [generation-id generations]
                  (coordinator/submit-command! runtime
                                               {:command/type :generation/revoke
                                                :generation/id generation-id
                                                :reason reason}
                                               (str request-prefix ":revoke:"
                                                    generation-id)))
                {:action :revoked :generations generations})
      :rebuild (if-let [rebuild! (:rebuild! policy)]
                 {:action :rebuilt :generations generations
                  :result (rebuild! {:runtime runtime :lease/id lease-id
                                     :generations generations :reason reason})}
                 {:action :rebuild-required :generations generations})
      :broker-switch
      (if-let [broker-id (:broker/id policy)]
        {:action :broker-switched :generations generations
         :route-result
         (provider/apply-durable-route-operation!
          runtime broker-id
          {:operation :switch
           :failed-provider/id (:provider/id policy)
           :replacement-provider/id (:replacement-provider/id policy)
           :replacement-route (:replacement-route policy)}
          (select-keys policy [:generation/id :activation/id])
          (str request-prefix ":route"))}
        {:action :broker-switch-required :generations generations})
      {:action :manual :generations generations})))
