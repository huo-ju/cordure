(ns ca.jhuo.cordure.supervisor
  "Coordinator bootstrap reconciliation across durable boundary workflows."
  (:require [ca.jhuo.cordure.application :as application]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.evidence :as evidence]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.recovery :as recovery]
            [ca.jhuo.cordure.telemetry :as telemetry]))

(def ^:private release-generation-continuation!
  (ns-resolve 'ca.jhuo.cordure.lifecycle
              'release-generation-continuation!))
(def ^:private resume-candidate-abort!
  (ns-resolve 'ca.jhuo.cordure.lifecycle 'resume-candidate-abort!))
(def ^:private submit-recovery-admission!
  (ns-resolve 'ca.jhuo.cordure.dispatcher 'submit-recovery-admission!))

(def terminal-transition-statuses
  #{:committed :aborted :manual-reconciliation})

(declare error-data)

(defrecord LogicalTimeDriver [thread stop? errors])

(defn drive-logical-time-once!
  "Submits every obligation due at `now` through the Coordinator. Request keys
   are derived from the obligation identity/deadline, so restart or repeated
   polls cannot append a duplicate timeout."
  [runtime now]
  (let [state (coordinator/read-kernel-state runtime)
        commands (progress/timeout-commands state now)]
    (doseq [{:keys [kind id] :as command} commands]
      (let [deadline (get-in (some #(when (and (= kind (:kind %))
                                               (= id (:id %))) %)
                                   (progress/pending-obligations state))
                             [:record :deadline])]
        (coordinator/submit-command!
         runtime command
         (str "logical-timeout:" kind ":" id ":" deadline))))
    (count commands)))

(defn start-logical-time-driver!
  "Starts the deployment scheduler for explicit logical time. `logical-clock`
   is a trusted zero-argument function; the Kernel itself never reads wall
   time. The daemon can be stopped with `stop-logical-time-driver!`."
  [runtime logical-clock {:keys [poll-ms on-error]
                          :or {poll-ms 25 on-error (fn [_] nil)}}]
  (when-not (ifn? logical-clock)
    (throw (ex-info "Logical time driver requires a trusted clock"
                    {:error/type :progress/logical-clock-required})))
  (when-not (pos-int? poll-ms)
    (throw (ex-info "Logical time poll interval must be positive"
                    {:error/type :progress/logical-time-poll})))
  (let [stop? (atom false)
        errors (atom [])
        runner (fn []
                 (while (not @stop?)
                   (try
                     (drive-logical-time-once! runtime (logical-clock))
                     (catch InterruptedException _)
                     (catch Exception error
                       (swap! errors conj (error-data error))
                       (on-error error)))
                   (when-not @stop?
                     (try (Thread/sleep (long poll-ms))
                          (catch InterruptedException _)))))
        thread (doto (Thread. ^Runnable runner "cordure-logical-time-driver")
                 (.setDaemon true)
                 (.start))]
    (->LogicalTimeDriver thread stop? errors)))

(defn stop-logical-time-driver! [driver]
  (when driver
    (reset! (:stop? driver) true)
    (.interrupt ^Thread (:thread driver))
    (.join ^Thread (:thread driver) 2000))
  {:status :stopped :errors (vec (or (some-> driver :errors deref) []))})

(defn- error-data [_error]
  (evidence/exception-evidence :supervisor/host-boundary))

(defn- resume-transition-to-fixed-point!
  [runtime transition-id handlers request-prefix]
  (loop [steps 0 last-result nil]
    (when (>= steps 16)
      (throw (ex-info "Transition recovery exceeded its finite state bound"
                      {:error/type :transition/recovery-bound
                       :transition/id transition-id :steps steps})))
    (let [before (get-in (coordinator/read-kernel-state runtime)
                         [:transitions transition-id :status])]
      (if (contains? terminal-transition-statuses before)
        (or last-result {:transition/id transition-id :status before
                         :action :terminal})
        (let [result (lifecycle/resume-transition!
                      runtime transition-id handlers
                      (str request-prefix ":" steps))
              after (get-in (coordinator/read-kernel-state runtime)
                            [:transitions transition-id :status])]
          (if (or (= before after)
                  (contains? #{:resume-required :manual-reconciliation}
                             (:action result)))
            result
            (recur (inc steps) result)))))))

(defn recovery-plan
  "Pure snapshot of work that remains after Journal replay and index rebuild."
  [state]
  {:active-generation (:active-generation state)
   :pending-intents (->> (:intents state) vals
                         (filter #(and (contains? #{:pending :dispatched}
                                                  (:status %))
                                       (nil? (:generation-release/id %))))
                         (map :intent/id) (sort-by pr-str) vec)
   :commands (->> (:commands state) vals
                  (filter #(contains? #{:pending :dispatched} (:status %)))
                  (map :command/id) (sort-by pr-str) vec)
   :late-cleanups
   (->> (:commands state)
        vals
        (keep
         (fn [command]
           (let [receipt
                 (some (fn [receipt-id]
                         (let [candidate (get-in state [:receipts receipt-id])]
                           (when (and (= (:intent/id command)
                                         (:intent/id candidate))
                                      (:recovery-token candidate))
                             candidate)))
                       (:trusted-receipt-ids state))]
             (when (and (kernel/late-command-result? state command)
                        receipt
                        (nil? (:late-recovery/id command)))
               {:run/id (:run/id command)
                :command/id (:command/id command)}))))
        (sort-by (juxt (comp pr-str :run/id)
                       (comp pr-str :command/id)))
        vec)
   :transitions (->> (:transitions state) vals
                     (remove #(contains? terminal-transition-statuses (:status %)))
                     (map :transition/id) (sort-by pr-str) vec)
   :recoveries (->> (:recoveries state) vals
                    (remove #(contains? #{:completed :manual-reconciliation}
                                        (:status %)))
                    (map :recovery/id) (sort-by pr-str) vec)
   :leases (->> (:leases state)
                (keep (fn [[id lease]]
                        (when (and (:external-ref lease)
                                   (not (contains? #{:released :revoked} (:state lease))))
                          id)))
                (sort-by pr-str) vec)
   :releases (->> (:leases state)
                  (keep (fn [[id lease]]
                          (when (contains? #{:releasing :release-failed}
                                           (:state lease)) id)))
                  (sort-by pr-str) vec)
   :generation-releases
   (->> (:generation-releases state)
        (keep (fn [[id workflow]]
                (when (= :in-progress (:status workflow)) id)))
        (sort-by pr-str) vec)
   :processes (->> (:processes state)
                   (keep (fn [[id process]]
                           (when (or (contains? #{:planned :starting}
                                                (:status process))
                                     (and (:external-ref process)
                                          (not (contains? #{:stopped :orphaned
                                                           :manual-reconciliation}
                                                          (:status process)))))
                             id)))
                   (sort-by pr-str) vec)
   :draining-generations
   (->> (:generations state)
        (keep (fn [[id generation]]
                (when (= :draining (:generation/status generation)) id)))
        (sort-by pr-str) vec)
   :outbox (->> (:outbox state)
                (keep (fn [[id item]]
                        (when (contains? #{:committing :manual-reconciliation}
                                         (:status item)) id)))
                (sort-by pr-str) vec)
   :compensations (->> (:outbox state)
                       (keep (fn [[id item]]
                               (when (= :compensating (:status item)) id)))
                       (sort-by pr-str) vec)})

(defn- recover-runtime* 
  "Runs the architecture's Coordinator restart sequence after replay.

   All choices that are application policy remain explicit in opts. The return
   value records each completed action and each item requiring manual handling;
   one failed item never prevents independent reconciliation work.

   Required opts: :runtime, :adapters, :policies.
   Optional: :transition-handlers, :recovery-tokens, :recovery-registry,
   :drained-action (:retain, :release, or :manual), :release-tokens,
   :require-progress-contract? (hard finite-exit admission gate)."
  [{:keys [runtime adapters policies bootstrap-secret transition-handlers command-handlers
           recovery-tokens recovery-registry drained-action release-tokens
           require-progress-contract?]
    :or {policies {} transition-handlers {} recovery-tokens {}
         command-handlers {} drained-action :retain release-tokens {}}}]
  (when require-progress-contract?
    (progress/assert-finite-exits! (coordinator/read-kernel-state runtime)))
  (let [intent-dispatcher (dispatcher/dispatcher runtime adapters policies
                                                 bootstrap-secret)
        initial (recovery-plan (coordinator/read-kernel-state runtime))
        report (atom {:plan initial :completed [] :manual [] :errors []})
        attempt! (fn [kind id f]
                   (try
                     (let [result (f)]
                       (swap! report update :completed conj
                              {:kind kind :id id :result result})
                       result)
                     (catch Exception error
                       (swap! report update :errors conj
                              {:kind kind :id id :error (error-data error)})
                       nil)))]
    (try
    ;; Durable pending means safe to execute; dispatched means reconcile/query.
    (doseq [intent-id (:pending-intents initial)]
      (let [result (attempt! :intent intent-id
                             #(dispatcher/dispatch-intent! intent-dispatcher
                                                          intent-id))]
        (when (and (nil? result)
                   (contains? #{:pending :dispatched}
                              (get-in (coordinator/read-kernel-state runtime)
                                      [:intents intent-id :status])))
          (attempt! :intent-manual intent-id
                    #(coordinator/submit-command!
                      runtime {:command/type :intent/manual :intent/id intent-id
                               :reason :startup-external-outcome-unknown
                               :evidence {:source :supervisor}
                               :allowed-actions #{:query :confirm-applied
                                                  :confirm-not-executed}}
                      (str "startup-intent-manual:" intent-id)))
          (swap! report update :manual conj
                 {:kind :intent :id intent-id
                  :reason :external-outcome-unknown}))))

    (doseq [command-id (:commands initial)]
      (let [record (get-in (coordinator/read-kernel-state runtime)
                           [:commands command-id])]
        (if-let [resume! (get command-handlers (:command/type record))]
          (attempt! :command command-id #(resume! runtime record))
          (do
            (attempt! :command command-id
                      #(coordinator/submit-command!
                        runtime {:command/type :command/manual
                                 :command/id command-id
                                 :reason :recovery-handler-unavailable
                                 :evidence {:status (:status record)
                                            :command/type (:command/type record)}
                                 :allowed-actions #{:retry-with-handler :cancel}}
                        (str "startup-command-manual:" command-id)))
            (swap! report update :manual conj
                   {:kind :command :id command-id
                    :reason :recovery-handler-unavailable})))))

    (doseq [item (:late-cleanups initial)
            :let [run-id (:run/id item)
                  command-id (:command/id item)]]
      (let [result
            (attempt! :late-command-cleanup command-id
                      #(application/ensure-late-command-cleanup!
                        runtime intent-dispatcher run-id command-id))]
        (when (nil? result)
          (swap! report update :manual conj
                 {:kind :late-command-cleanup :id command-id
                  :run/id run-id :reason :cleanup-unavailable}))))

    (doseq [transition-id (:transitions initial)]
      (let [transition (get-in (coordinator/read-kernel-state runtime)
                               [:transitions transition-id])]
        (when-not (and (contains? #{:aborting :recovery-failed}
                                  (:status transition))
                       (:candidate-generation transition))
          (let [result (attempt! :transition transition-id
                                 #(resume-transition-to-fixed-point!
                                   runtime transition-id transition-handlers
                                   (str "startup-transition:" transition-id)))]
            (when (contains? #{:resume-required :manual-reconciliation}
                             (:action result))
              (swap! report update :manual conj
                     {:kind :transition :id transition-id :result result}))))))

    (doseq [recovery-id (:recoveries initial)]
      (let [record (get-in (coordinator/read-kernel-state runtime)
                           [:recoveries recovery-id])
            tokens (merge (:recovery-tokens
                           (coordinator/read-kernel-state runtime))
                          recovery-tokens)]
        (when (and (= :transition (get-in record [:parent :parent/type]))
                   (= :recovery-failed
                      (get-in (coordinator/read-kernel-state runtime)
                              [:transitions (get-in record [:parent :parent/id])
                               :status])))
          (let [transition-id (get-in record [:parent :parent/id])
                transition (get-in (coordinator/read-kernel-state runtime)
                                   [:transitions transition-id])]
            (attempt! :transition-abort-reenter transition-id
                      #(submit-recovery-admission!
                        intent-dispatcher
                        {:command/type :transition/change-status
                         :transition/id transition-id :status :aborting
                         :candidate-generation (:candidate-generation transition)
                         :recovery record :failure (:failure transition)}
                        (str "startup-abort-reenter:" transition-id)))))
        (attempt! :recovery recovery-id
                  #(recovery/execute-recovery! runtime intent-dispatcher record tokens
                                               recovery-registry))
        (let [current (get-in (coordinator/read-kernel-state runtime)
                              [:recoveries recovery-id])]
          (when (and (= :completed (:status current))
                     (= :process (get-in current [:parent :parent/type]))
                     (= :stopping
                        (get-in (coordinator/read-kernel-state runtime)
                                [:processes (get-in current [:parent :parent/id])
                                 :status])))
            (let [process-id (get-in current [:parent :parent/id])]
              (attempt! :process-recovery-complete process-id
                        #(coordinator/submit-command!
                          runtime {:command/type :process/change-status
                                   :process/id process-id :status :stopped}
                          (str "startup-process-recovery-complete:" process-id))))))))

    ;; An aborting Transition is itself the durable parent of fail/release.
    ;; New admissions atomically include the full Recovery preimage. Legacy or
    ;; corrupt referenced-but-missing states fail closed to durable Manual;
    ;; they are never silently skipped.
    (doseq [transition-id (:transitions initial)
            :let [state (coordinator/read-kernel-state runtime)
                  transition (get-in state [:transitions transition-id])]
            :when (contains? #{:aborting :recovery-failed}
                             (:status transition))]
      (let [recovery-id (:recovery/id transition)
            recovery-record (get-in (coordinator/read-kernel-state runtime)
                                    [:recoveries recovery-id])
            recovery-error
            (some #(when (and (= :recovery (:kind %))
                              (= recovery-id (:id %))) %)
                  (:errors @report))]
        (if (and recovery-record
                 (= :completed (:status recovery-record)))
          (do
            (when (= :recovery-failed (:status transition))
              (attempt! :transition-abort-reenter transition-id
                        #(submit-recovery-admission!
                          intent-dispatcher
                          {:command/type :transition/change-status
                           :transition/id transition-id :status :aborting
                           :candidate-generation
                           (:candidate-generation transition)
                           :recovery recovery-record
                           :failure (:failure transition)}
                          (str "startup-abort-reenter:" transition-id))))
            (attempt! :transition-abort transition-id
                      #(resume-candidate-abort!
                        runtime intent-dispatcher transition-id
                        (str "startup-abort:" transition-id))))
          (do
            (attempt! :transition-abort-manual transition-id
                      #(coordinator/submit-command!
                        runtime {:command/type :transition/change-status
                                 :transition/id transition-id
                                 :status :manual-reconciliation
                                 :failure
                                 {:reason (if recovery-record
                                            :recovery-did-not-complete
                                            :referenced-recovery-missing)
                                  :recovery/id recovery-id
                                  :recovery/error recovery-error}}
                        (str "startup-abort-manual:" transition-id)))
            (swap! report update :manual conj
                   {:kind :transition-abort :id transition-id
                    :reason (if recovery-record
                              :recovery-did-not-complete
                              :referenced-recovery-missing)
                    :recovery/id recovery-id})))))

    ;; Generation release owns its physical release Intents and their DAG order;
    ;; they are intentionally excluded from generic pending Intent iteration.
    (doseq [generation-id (:generation-releases initial)]
      (let [result (attempt! :generation-release generation-id
                             #(lifecycle/resume-generation-release!
                               runtime intent-dispatcher generation-id
                               (str "startup-generation-release:" generation-id)))]
        (when (and result (= :waiting (:status result)))
          (swap! report update :manual conj
                 {:kind :generation-release :id generation-id
                  :reason :release-did-not-converge
                  :unfinished (:unfinished result)}))))

    ;; Compensation owns a distinct durable Intent. Generic Intent recovery above
    ;; makes any external Receipt durable; this step closes the Outbox ledger.
    (doseq [outbox-id (:compensations initial)]
      (let [item (get-in (coordinator/read-kernel-state runtime)
                         [:outbox outbox-id])
            intent-id (:compensation-intent/id item)
            intent (get-in (coordinator/read-kernel-state runtime)
                           [:intents intent-id])]
        (if intent
          (let [result (attempt! :outbox-compensation outbox-id
                                 #(outbox/execute-compensation!
                                   runtime intent-dispatcher outbox-id intent))]
            (when-not result
              (swap! report update :manual conj
                     {:kind :outbox-compensation :id outbox-id
                      :intent/id intent-id
                      :reason :compensation-did-not-converge})))
          (do
            (attempt! :outbox-compensation outbox-id
                      #(coordinator/submit-command!
                        runtime {:command/type :outbox/compensation-result
                                 :outbox/id outbox-id
                                 :status :compensation-failed
                                 :error {:error/type
                                         :outbox/missing-compensation-intent
                                         :reason :legacy-non-atomic-plan}}
                        (str "startup-compensation-missing-intent:" outbox-id)))
            (swap! report update :manual conj
                   {:kind :outbox-compensation :id outbox-id
                    :reason :missing-compensation-intent-attribution})))))

    ;; Reconcile outbox after generic Intent reconciliation has made Receipts durable.
    (doseq [outbox-id (:outbox initial)]
      (let [intent-id (get-in (coordinator/read-kernel-state runtime)
                              [:outbox outbox-id :intent/id])]
        (if intent-id
          (attempt! :outbox outbox-id
                    #(outbox/reconcile! runtime intent-dispatcher outbox-id intent-id))
          (swap! report update :manual conj
                 {:kind :outbox :id outbox-id :reason :missing-intent-attribution}))))

    (doseq [lease-id (:releases initial)]
      (let [lease (get-in (coordinator/read-kernel-state runtime) [:leases lease-id])]
        (when (contains? #{:releasing :release-failed} (:state lease))
          (swap! report update :manual conj
                 {:kind :release :id lease-id :state (:state lease)
                  :reason (if (:release-intent/id lease)
                            :release-did-not-converge
                            :release-intent-missing)}))))

    ;; Inspect stable boundary objects only after pending effects were reconciled.
    (doseq [lease-id (:leases initial)]
      (let [lease (get-in (coordinator/read-kernel-state runtime) [:leases lease-id])
            boundary (get adapters (:adapter lease))]
        (when (and (:external-ref lease)
                   (not (contains? #{:released :revoked} (:state lease))))
          (if-not boundary
            (swap! report update :manual conj
                   {:kind :lease :id lease-id :reason :adapter-unavailable})
            (attempt! :lease-inspection lease-id
                      #(let [inspection (dispatcher/inspect-external!
                                         intent-dispatcher :lease lease-id)]
                         (case (:inspection/status inspection)
                           :present {:status :present}
                           :absent
                           (lifecycle/record-lease-health!
                            runtime lease-id :orphaned
                            {:reason :external-object-absent}
                            (str "startup-orphan-lease:" lease-id))
                           (throw (ex-info "Lease inspection is indeterminate"
                                           {:error/type
                                            :inspection/indeterminate
                                            :inspection inspection})))))))))

    (doseq [process-id (:processes initial)]
      (let [process (get-in (coordinator/read-kernel-state runtime)
                            [:processes process-id])
            status (:status process)
            owner-intent
            (some (fn [[_ intent]]
                    (when (= {:owner/type :process :owner/id process-id}
                             (:effect/owner intent))
                      intent))
                  (:intents (coordinator/read-kernel-state runtime)))
            boundary (get adapters (:adapter process))]
        (cond
          (= :planned status)
          (attempt! :process-start-incomplete process-id
                    #(coordinator/submit-command!
                      runtime {:command/type :process/change-status
                               :process/id process-id :status :failed
                               :reason {:error/type :process/start-not-admitted}}
                      (str "startup-process-not-admitted:" process-id)))

          (= :starting status)
          (let [intent-status (:status owner-intent)]
            (if (and owner-intent (= :succeeded intent-status)
                     (:start/provenance process))
              nil
              (do
                (attempt! :process-start-manual process-id
                          #(coordinator/submit-command!
                            runtime {:command/type :process/change-status
                                     :process/id process-id
                                     :status (if (contains? #{:manual-reconciliation
                                                             :dispatched}
                                                           intent-status)
                                               :manual-reconciliation :failed)
                                     :reason {:error/type
                                              (if owner-intent
                                                :process/start-outcome-unknown
                                                :process/start-intent-missing)}}
                            (str "startup-process-start-terminal:" process-id)))
                (when (contains? #{:manual-reconciliation :dispatched}
                                 intent-status)
                  (swap! report update :manual conj
                         {:kind :process-start :id process-id
                          :reason :external-outcome-unknown})))))

          (contains? #{:cleanup-required :failed :revoked :stopping} status)
          (let [linked-recovery (get-in (coordinator/read-kernel-state runtime)
                                        [:recoveries (:recovery/id process)])]
            (cond
              (= :manual-reconciliation (:status linked-recovery))
              (do
                (attempt! :process-cleanup-manual process-id
                          #(coordinator/submit-command!
                            runtime {:command/type :process/change-status
                                     :process/id process-id
                                     :status :manual-reconciliation
                                     :reason {:error/type
                                              :process/cleanup-recovery-manual}}
                            (str "startup-process-cleanup-recovery-manual:"
                                 process-id)))
                (swap! report update :manual conj
                       {:kind :process-cleanup :id process-id
                        :reason :recovery-manual}))

              (not boundary)
              (do
                (attempt! :process-cleanup-manual process-id
                          #(coordinator/submit-command!
                            runtime {:command/type :process/change-status
                                     :process/id process-id
                                     :status :manual-reconciliation
                                     :reason {:error/type
                                              :process/cleanup-adapter-unavailable}}
                            (str "startup-process-cleanup-manual:" process-id)))
                (swap! report update :manual conj
                       {:kind :process-cleanup :id process-id
                        :reason :adapter-unavailable}))

              :else
              (do
                (attempt! :process-cleanup process-id
                          #(lifecycle/stop-process!
                            runtime intent-dispatcher process-id
                            (str "startup-process-cleanup:" process-id)))
                (let [current (get-in (coordinator/read-kernel-state runtime)
                                      [:processes process-id])
                      recovery (get-in (coordinator/read-kernel-state runtime)
                                       [:recoveries (:recovery/id current)])]
                  (when (or (contains? #{:cleanup-required :failed :revoked
                                         :stopping}
                                       (:status current))
                            (= :manual-reconciliation (:status recovery)))
                    (attempt! :process-cleanup-manual process-id
                              #(coordinator/submit-command!
                                runtime {:command/type :process/change-status
                                         :process/id process-id
                                         :status :manual-reconciliation
                                         :reason {:error/type
                                                  :process/cleanup-recovery-manual}}
                                (str "startup-process-cleanup-recovery-manual:"
                                     process-id)))
                    (swap! report update :manual conj
                           {:kind :process-cleanup :id process-id
                            :reason (if (= :manual-reconciliation
                                           (:status recovery))
                                      :recovery-manual :preplan-failure)}))))))

          (not (contains? #{:stopped :orphaned
                            :manual-reconciliation} status))
          (if-not boundary
            (swap! report update :manual conj
                   {:kind :process :id process-id :reason :adapter-unavailable})
            (attempt! :process-inspection process-id
                      #(let [inspection
                             (dispatcher/inspect-external!
                              intent-dispatcher :process process-id)]
                         (case (:inspection/status inspection)
                           :present {:status :present}
                           :absent {:status :orphaned
                                    :inspection/status :absent}
                           (throw (ex-info "Process inspection is indeterminate"
                                           {:error/type
                                            :inspection/indeterminate
                                            :inspection inspection}))))))

          :else nil)))

    (doseq [generation-id (:draining-generations initial)]
      (if (seq (kernel/borrowers-of (coordinator/read-kernel-state runtime)
                                    generation-id))
        (swap! report update :manual conj
               {:kind :drain :id generation-id :reason :borrowers-still-live})
        (case drained-action
          :retain
          (attempt! :drain generation-id
                    #(lifecycle/retain-if-drained!
                      runtime generation-id {:reason :restart-retention}
                      (str "startup-retain:" generation-id)))
          :release
          (attempt! :drain generation-id
                    #(release-generation-continuation!
                      runtime intent-dispatcher generation-id release-tokens
                      (str "startup-release:" generation-id)
                      {:source :generation-drain :generation/id generation-id}))
          (swap! report update :manual conj
                 {:kind :drain :id generation-id :reason :policy-manual}))))

    (let [final-report (assoc @report
                              :final (recovery-plan
                                      (coordinator/read-kernel-state runtime)))]
      (coordinator/submit-command!
       runtime {:command/type :audit/record
                :record {:audit/type :coordinator/recovered
                         :completed (count (:completed final-report))
                         :manual (count (:manual final-report))
                         :errors (count (:errors final-report))}}
       (str "coordinator-recovered:" (:journal/offset
                                      (coordinator/read-kernel-state runtime))))
      final-report)
      (finally
        (dispatcher/close-dispatcher! intent-dispatcher)))))

(defn recover-runtime! [{:keys [runtime] :as opts}]
  (telemetry/measure (:telemetry runtime) :reconcile
                     #(recover-runtime* opts)))

(defn start-runtime!
  "Creates a replayed Coordinator and completes bootstrap reconciliation before
   returning it to serve traffic. This is the production startup entry point;
   `:trusted-catalogs` is a required deployment-authority input."
  [{:keys [journal checkpoint migrations current-event-version logical-clock
           logical-time-poll-ms logical-time-error-handler trusted-catalogs
           bootstrap-secret]
    :as opts}]
  (when-not journal
    (throw (ex-info "Runtime startup requires a Journal"
                    {:error/type :supervisor/journal-required})))
  (when-not bootstrap-secret
    (throw (ex-info "Production startup requires deployment bootstrap authority"
                    {:error/type :bootstrap/authority-required})))
  (let [runtime (-> (cond
                      migrations
                      (coordinator/trusted-coordinator
                       journal checkpoint migrations (or current-event-version 1)
                       trusted-catalogs bootstrap-secret)

                      checkpoint (coordinator/trusted-coordinator
                                  journal checkpoint trusted-catalogs
                                  bootstrap-secret)
                      :else (coordinator/trusted-coordinator
                             journal trusted-catalogs bootstrap-secret))
                    coordinator/require-progress-contract)
        report (recover-runtime! (assoc opts :runtime runtime
                                        :require-progress-contract? true))
        driver (when logical-clock
                 (start-logical-time-driver!
                  runtime logical-clock
                  {:poll-ms (or logical-time-poll-ms 25)
                   :on-error (or logical-time-error-handler (fn [_] nil))}))]
    {:runtime runtime :recovery report :logical-time-driver driver
     :scheduler/status (if driver :running :not-configured)}))
