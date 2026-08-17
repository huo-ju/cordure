(ns ca.jhuo.cordure.supervisor
  "Coordinator bootstrap reconciliation across durable boundary workflows."
  (:require [ca.jhuo.cordure.adapter :as adapter]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.dispatcher :as dispatcher]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.outbox :as outbox]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.recovery :as recovery]
            [ca.jhuo.cordure.telemetry :as telemetry]))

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

(defn- error-data [error]
  {:message (.getMessage error)
   :error/type (or (:error/type (ex-data error)) :supervisor/error)})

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
   :transitions (->> (:transitions state) vals
                     (remove #(contains? terminal-transition-statuses (:status %)))
                     (map :transition/id) (sort-by pr-str) vec)
   :recoveries (->> (:recoveries state) vals
                    (remove #(= :completed (:status %)))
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
                           (when (and (:external-ref process)
                                      (not (contains? #{:stopped :orphaned}
                                                      (:status process))))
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
  [{:keys [runtime adapters policies transition-handlers command-handlers
           recovery-tokens recovery-registry drained-action release-tokens
           require-progress-contract?]
    :or {policies {} transition-handlers {} recovery-tokens {}
         command-handlers {} drained-action :retain release-tokens {}}}]
  (when require-progress-contract?
    (progress/assert-finite-exits! (coordinator/read-kernel-state runtime)))
  (let [intent-dispatcher (dispatcher/dispatcher runtime adapters policies)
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

    (doseq [transition-id (:transitions initial)]
      (let [result (attempt! :transition transition-id
                             #(resume-transition-to-fixed-point!
                               runtime transition-id transition-handlers
                               (str "startup-transition:" transition-id)))]
        (when (contains? #{:resume-required :manual-reconciliation}
                         (:action result))
          (swap! report update :manual conj
                 {:kind :transition :id transition-id :result result}))))

    (doseq [recovery-id (:recoveries initial)]
      (let [record (get-in (coordinator/read-kernel-state runtime)
                           [:recoveries recovery-id])
            tokens (merge (:recovery-tokens
                           (coordinator/read-kernel-state runtime))
                          recovery-tokens)]
        (attempt! :recovery recovery-id
                  #(recovery/execute-recovery! runtime adapters record tokens
                                               recovery-registry))))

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
                      #(if (adapter/inspect! boundary (:external-ref lease))
                         {:status :present}
                         (lifecycle/record-lease-health!
                          runtime lease-id :orphaned {:reason :external-object-absent}
                          (str "startup-orphan-lease:" lease-id))))))))

    (doseq [process-id (:processes initial)]
      (let [process (get-in (coordinator/read-kernel-state runtime)
                            [:processes process-id])
            boundary (get adapters (:adapter process))]
        (if-not boundary
          (swap! report update :manual conj
                 {:kind :process :id process-id :reason :adapter-unavailable})
          (attempt! :process-inspection process-id
                    #(let [observation (adapter/inspect! boundary
                                                         (:external-ref process))]
                       (if (and observation (not= false (:alive? observation)))
                         {:status :present}
                         (coordinator/submit-command!
                          runtime {:command/type :process/change-status
                                   :process/id process-id :status :orphaned
                                   :reason {:reason :external-process-absent}}
                          (str "startup-orphan-process:" process-id))))))))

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
                    #(lifecycle/release-generation!
                      runtime intent-dispatcher generation-id release-tokens
                      (str "startup-release:" generation-id)))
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
      final-report)))

(defn recover-runtime! [{:keys [runtime] :as opts}]
  (telemetry/measure (:telemetry runtime) :reconcile
                     #(recover-runtime* opts)))

(defn start-runtime!
  "Creates a replayed Coordinator and completes bootstrap reconciliation before
   returning it to serve traffic. This is the production startup entry point."
  [{:keys [journal checkpoint migrations current-event-version logical-clock
           logical-time-poll-ms logical-time-error-handler]
    :as opts}]
  (when-not journal
    (throw (ex-info "Runtime startup requires a Journal"
                    {:error/type :supervisor/journal-required})))
  (let [runtime (-> (cond
                      migrations
                      (coordinator/coordinator journal checkpoint migrations
                                               (or current-event-version 1))

                      checkpoint (coordinator/coordinator journal checkpoint)
                      :else (coordinator/coordinator journal))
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
