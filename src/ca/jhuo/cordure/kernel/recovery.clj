(ns ca.jhuo.cordure.kernel.recovery
  "Pure Recovery event evolution and State invariants.

   The top-level kernel retains the closed event case and delegates here; this
  namespace deliberately does not depend on the top-level kernel."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.kernel.process-inspection :as process-inspection]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [event fail reject-workflow-control! require-entity result
                     workflow-fields]]
            [clojure.set :as set]))

(defn- acyclic-directed-graph? [graph]
  (let [nodes (set (concat (keys graph) (mapcat seq (vals graph))))]
    (loop [remaining nodes]
      (if (empty? remaining)
        true
        (let [ready (set (filter #(empty? (set/intersection remaining
                                                           (set (get graph % #{}))))
                                 remaining))]
          (if (empty? ready) false (recur (apply disj remaining ready))))))))

(defn pin-token [state token]
  (if (and token (nil? (:catalog-runtime/id token)))
    (let [runtime-ids (set (keep (fn [[_ build]]
                                   (when (= (:catalog/id token) (:catalog/id build))
                                     (get-in build [:catalog-runtime :catalog-runtime/id])))
                                 (:builds state)))]
      (when-not (= 1 (count runtime-ids))
        (fail "Recovery Token cannot be pinned to a unique Runtime Artifact"
              {:error/type :recovery/runtime-artifact-ambiguous
               :catalog/id (:catalog/id token) :catalog-runtime/ids runtime-ids}))
      (assoc token :catalog-runtime/id (first runtime-ids)))
    token))

(defn- recovery-token-provenance
  "Returns the unique durable Receipt/Intent provenance for a supplied token.
   Tokens are values, but only a trusted recorded Receipt makes one executable."
  [state supplied]
  (let [matches
        (vec
         (for [receipt-id (:trusted-receipt-ids state)
               :let [receipt (get-in state [:receipts receipt-id])]
               :when (= supplied (:recovery-token receipt))
               :let [intent (get-in state [:intents (:intent/id receipt)])]
               :when intent]
           {:receipt receipt :intent intent}))]
    (when-not (= 1 (count matches))
      (fail "Recovery token must have unique trusted Receipt/Intent provenance"
            {:error/type :recovery/token-provenance
             :matches (count matches)}))
    (first matches)))

(defn parent-errors
  [state recovery {:keys [phase token/id admission]}]
  (let [generation (get-in state [:generations (:generation/id recovery)])
        parent (:parent recovery)
        parent-type (:parent/type parent)
        parent-id (:parent/id parent)
        token (when id (get-in recovery [:recovery/tokens id]))
        required-fence (or (when (= :late-command parent-type)
                             (get-in state [:commands parent-id :fence]))
                           (:fence generation))
        authorized?
        (case parent-type
          :transition
          (let [transition (get-in state [:transitions parent-id])
                admitted-candidate (get-in state [:generations (:generation/id recovery)])
                current-candidate (get-in state [:generations
                                                 (:candidate-generation transition)])]
            (case phase
              :admission (and (= parent-id (:transition/id admission))
                              (= (:generation/id recovery) (:candidate-generation admission))
                              (contains? #{:candidate :ready :failed}
                                         (:generation/status admitted-candidate))
                              (contains? #{:planned :applying :ready :committing :recovery-failed}
                                         (:status transition)))
              :invariant (and transition (= (:recovery/id recovery) (:recovery/id transition))
                              (= (:generation/id recovery) (:candidate-generation transition)))
              (and (= :aborting (:status transition))
                   (= (:recovery/id recovery) (:recovery/id transition))
                   (= (:generation/id recovery) (:candidate-generation transition))
                   (contains? #{:candidate :ready :failed}
                              (:generation/status current-candidate)))))
          :process
          (let [process (get-in state [:processes parent-id])
                subject? (and process
                              (= (:generation/id recovery) (:generation/id process))
                              (= (:activation/id recovery) (:activation/id process))
                              (= (set (:lease-ids recovery)) (set (:lease-ids process)))
                              (:external-ref process) (:start/provenance process))]
            (case phase
              :admission (and subject? (= parent-id (:process/id admission))
                              (contains? #{:running :cleanup-required :draining :failed
                                           :revoked :orphaned} (:status process))
                              (every? #(process-inspection/token-authorized? process %)
                                      (vals (:recovery/tokens recovery))))
              :invariant (and subject?
                              (every? #(process-inspection/token-authorized? process %)
                                      (vals (:recovery/tokens recovery))))
              (and subject? (= :stopping (:status process))
                   (= (:recovery/id recovery) (:recovery/id process))
                   (or (nil? id) (process-inspection/token-authorized? process token)))))
          :late-command
          (let [command (get-in state [:commands parent-id])
                run (get-in state [:runs (:run/id parent)])
                subject? (and command (= :completed (:status command))
                              (= (:generation/id recovery) (:generation/id command))
                              (= (:activation/id recovery) (:activation/id command)))
                late? (or (not= :running (:status run))
                          (= :revoked (:generation/status generation)))]
            (case phase
              :admission (and subject? late? (= parent-id (:command/id admission))
                              (= (:run/id parent) (:run/id admission) (:run/id command))
                              (nil? (:late-recovery/id command))
                              (every? #(= (:intent/id command) (:intent/id %))
                                      (vals (:recovery/tokens recovery))))
              :invariant (and subject? (= (:recovery/id recovery) (:late-recovery/id command))
                              (= (:run/id parent) (:run/id command))
                              (every? #(= (:intent/id command) (:intent/id %))
                                      (vals (:recovery/tokens recovery))))
              (and subject? late? (= (:recovery/id recovery) (:late-recovery/id command))
                   (= (:run/id parent) (:run/id command))
                   (or (nil? token) (= (:intent/id token) (:intent/id command))))))
          false)
        check-fence? (or (not= :invariant phase)
                         (not (contains? #{:completed :manual-reconciliation}
                                         (:status recovery))))]
    (vec (concat (when-not generation [:generation])
                 (when-not authorized? [:parent])
                 (when (and check-fence? (not= required-fence (:fence recovery)))
                   [:fence])
                 (when (and token (not= required-fence (:fence token)))
                   [:token-fence])))))
(defn assert-recovery-current-authority!
  "Revalidates Recovery parent and current fence at reserve/effect boundaries."
  ([state recovery] (assert-recovery-current-authority! state recovery nil))
  ([state recovery token-id]
   (when (seq (parent-errors state recovery
                                      {:phase :current :token/id token-id}))
     (fail "Recovery lacks a live durable parent or current fence"
           {:error/type :recovery/parent-authority :recovery/id (:recovery/id recovery)
            :parent (:parent recovery) :token/id token-id}))
   true))

(defn- assert-recovery-parent-admission! [state recovery admission]
  (when (seq (parent-errors state recovery
                                     {:phase :admission :admission admission}))
    (fail "Recovery admission lacks its durable parent workflow"
          {:error/type :recovery/parent-authority :recovery/id (:recovery/id recovery)
           :parent (:parent recovery)})))

(defn- decide-recovery-plan [state command]
  (let [requested (:recovery command)
        _ (reject-workflow-control! requested :recovery/plan)
        _ (when (contains? requested :retry/max)
            (fail "Recovery retry fuel is Kernel-owned"
                  {:error/type :progress/retry-control-forbidden
                   :context :recovery/plan}))
        required (set (concat (keys (:recovery/graph requested))
                              (mapcat seq (vals (:recovery/graph requested)))))
        supplied-tokens (or (:recovery/tokens requested) {})
        late-recovery? (= :late-command
                          (get-in requested [:parent :parent/type]))
        identity-preimage (:recovery/identity-preimage requested)
        expected-identity-preimage
        (select-keys requested
                     [:parent :generation/id :activation/id :intent/id
                      :receipt/id :lease-ids :recovery/graph
                      :recovery/tokens])
        _ (when late-recovery?
            (canonical/assert-strict-edn! identity-preimage
                                          :late-recovery-identity-preimage)
            (when-not (and (= expected-identity-preimage identity-preimage)
                           (= (:recovery/id requested)
                              (canonical/content-id
                               :late-command-recovery identity-preimage)))
              (fail "Late Recovery id is not its durable admission preimage"
                    {:error/type :recovery/late-identity-preimage
                     :recovery/id (:recovery/id requested)})))
        generation (require-entity state :generations (:generation/id requested))
        build (require-entity state :builds (:build/id generation))
        runtime-id (get-in build [:catalog-runtime :catalog-runtime/id])
        generation-lease-ids (set (:lease-ids generation))
        requested-lease-ids (set (:lease-ids requested))
        _ (when-not (contains? (set (:activation-ids generation))
                               (:activation/id requested))
            (fail "Recovery Activation does not belong to its Generation"
                  {:error/type :recovery/activation-mismatch
                   :generation/id (:generation/id generation)
                   :activation/id (:activation/id requested)}))
        _ (when-not (set/subset? requested-lease-ids generation-lease-ids)
            (fail "Recovery Leases are outside its Generation manifest"
                  {:error/type :recovery/lease-ownership
                   :generation/id (:generation/id generation)
                   :extra (set/difference requested-lease-ids
                                          generation-lease-ids)}))
        cleanup-fence
        (when late-recovery?
          (get-in state [:commands (get-in requested [:parent :parent/id])
                         :fence]))
        required-fence (or cleanup-fence (:fence generation))
        authoritative {:generation/id (:generation/id requested)
                       :activation/id (:activation/id requested)
                       :lease-ids requested-lease-ids
                       :catalog/id (:catalog/id generation)
                       :catalog-runtime/id runtime-id
                       :fence required-fence}
        _ (when-not (= required (set (keys supplied-tokens)))
            (fail "Recovery graph is not closed over durable token preimages"
                  {:error/type :recovery/token-closure
                   :missing (set/difference required (set (keys supplied-tokens)))
                   :extra (set/difference (set (keys supplied-tokens)) required)}))
        tokens
        (into {}
              (for [[token-id supplied] supplied-tokens]
                (let [_ (canonical/assert-strict-edn! supplied :recovery-token)
                      {:keys [receipt intent]}
                      (recovery-token-provenance state supplied)
                      matching-leases
                      (set (for [[lease-id lease] (:leases state)
                                 :when (= supplied (:recovery-token lease))]
                             lease-id))
                      lease-id (when (= 1 (count matching-leases))
                                 (first matching-leases))
                      _ (when-not (= (:generation/id generation)
                                     (:generation/id intent))
                          (fail "Recovery token Intent belongs to another Generation"
                                {:error/type :recovery/token-generation-mismatch
                                 :token/id token-id
                                 :expected (:generation/id generation)
                                 :actual (:generation/id intent)}))
                      _ (when-not (= (:activation/id requested)
                                     (:activation/id intent))
                          (fail "Recovery token Intent belongs to another Activation"
                                {:error/type :recovery/token-activation-mismatch
                                 :token/id token-id
                                 :expected (:activation/id requested)
                                 :actual (:activation/id intent)}))
                      _ (when-not (= required-fence (:fence intent))
                          (fail "Recovery token Intent has a stale Generation fence"
                                {:error/type :recovery/token-fence-stale
                                 :token/id token-id
                                 :expected required-fence
                                 :actual (:fence intent)}))
                      _ (when (and lease-id
                                   (not (contains? requested-lease-ids lease-id)))
                          (fail "Recovery token Lease is outside the admitted manifest"
                                {:error/type :recovery/token-lease-mismatch
                                 :token/id token-id :lease/id lease-id}))
                      token-authority
                      (cond-> (assoc authoritative
                                     :domain (:domain intent)
                                     :receipt/id (:receipt/id receipt)
                                     :intent/id (:intent/id intent)
                                     :operation/id (:operation/id intent)
                                     :resource/external-ref (:external-ref receipt))
                        lease-id (assoc :lease/id lease-id))
                      _ (when (and (contains? supplied :token/id)
                                   (not= token-id (:token/id supplied)))
                          (fail "Recovery token reference differs from its graph node"
                                {:error/type :recovery/token-id-mismatch
                                 :token/id token-id
                                 :actual (:token/id supplied)}))
                      _ (doseq [[field expected] token-authority
                                :when (and (contains? supplied field)
                                           (not= expected (get supplied field)))]
                          (fail "Recovery token authority differs from its Generation"
                                {:error/type :recovery/token-authority-mismatch
                                 :token/id token-id :field field
                                 :expected expected :actual (get supplied field)}))
                      _ (when-not (and (:adapter supplied) (:handler supplied))
                          (fail "Recovery token lacks Adapter or handler identity"
                                {:error/type :recovery/token-incomplete
                                 :token/id token-id}))
                      token (-> (merge supplied token-authority)
                                (assoc :token/id token-id)
                                (assoc :handler/version
                                       (or (:handler/version supplied) 1))
                                (update :payload
                                        (fn [payload]
                                          (assoc (or payload {})
                                                 :idempotency-key
                                                 (or (:idempotency-key payload)
                                                     (canonical/content-id
                                                      :recovery-dispatch
                                                      {:recovery/id
                                                       (:recovery/id requested)
                                                       :token/id token-id}))))))]
                  [token-id token])))
        step-count (count required)
        recovery (merge requested authoritative
                        (workflow-fields :recovery (inc step-count))
                        {:status :pending
                         :workflow/type :recovery
                         :retry/max 3
                         :attempt 0
                         :recovery/tokens tokens})
        id (:recovery/id recovery)]
    (canonical/assert-edn! recovery :recovery)
    (if-let [admission (:parent/admission command)]
      (assert-recovery-parent-admission! state recovery admission)
      (assert-recovery-current-authority! state recovery))
    (when-not (acyclic-directed-graph? (:recovery/graph recovery))
      (fail "Recovery graph must be finite and acyclic"
            {:error/type :recovery/cycle :recovery/id id}))
    (when (get-in state [:recoveries id])
      (fail "Recovery id already exists" {:error/type :recovery/duplicate}))
    (result [(event :recovery/planned {:recovery recovery})]
            {:recovery/id id :status :pending})))
(defn- decide-recovery-reserve-step [state command]
  (let [id (:recovery/id command)
        recovery (require-entity state :recoveries id)
        token-id (:token/id command)
        required (set (keys (:recovery/tokens recovery)))
        prior-attempt (get-in recovery [:step-attempts token-id] 0)
        active-reservation (get-in recovery [:step-reservations token-id])
        predecessors (set (for [[predecessor successors]
                                (:recovery/graph recovery)
                                :when (contains? (set successors) token-id)]
                            predecessor))
        attempt (or (:attempt active-reservation) (inc prior-attempt))]
    (assert-recovery-current-authority! state recovery token-id)
    (when (= :completed (:status recovery))
      (fail "Recovery is already completed" {:error/type :recovery/already-completed}))
    (when (= :manual-reconciliation (:status recovery))
      (fail "Recovery is under durable Manual reconciliation"
            {:error/type :recovery/manual}))
    (when-not (contains? required token-id)
      (fail "Recovery step is outside the durable token closure"
            {:error/type :recovery/unknown-step :token/id token-id}))
    (when (contains? (:step-results recovery) token-id)
      (fail "Recovery step already succeeded"
            {:error/type :recovery/step-completed :token/id token-id}))
    (when-not (set/subset? predecessors (set (keys (:step-results recovery))))
      (fail "Recovery graph predecessors are incomplete"
            {:error/type :recovery/predecessors-incomplete
             :token/id token-id
             :remaining (set/difference predecessors
                                        (set (keys (:step-results recovery))))}))
    (when (> attempt (:retry/max recovery))
      (fail "Recovery retry budget is exhausted before Adapter dispatch"
            {:error/type :recovery/retry-exhausted
             :retry/max (:retry/max recovery) :attempt attempt}))
    (if active-reservation
      (result [] active-reservation)
      (let [reservation {:recovery/id id :token/id token-id
                         :attempt attempt
                         :dispatch/idempotency-key
                         (get-in recovery [:recovery/tokens token-id
                                           :payload :idempotency-key])
                         :status :reserved}]
        (result [(event :recovery/step-reserved reservation)] reservation)))))
(defn- parent-process [state recovery]
  (let [id (when (= :process (get-in recovery [:parent :parent/type]))
             (get-in recovery [:parent :parent/id]))]
    [id (get-in state [:processes id])]))
(defn- process-manual-event [recovery-id process-id process reason]
  (event :process/status-changed
         {:process/id process-id :from (:status process) :to :manual-reconciliation
          :recovery/id recovery-id :reason reason}))
(defn- decide-recovery-complete [state command]
  (let [id (:recovery/id command)
        recovery (require-entity state :recoveries id)
        required (set (keys (:recovery/tokens recovery)))
        completed (set (keys (:step-results recovery)))
        consumed (set (keys (:step-completions recovery)))]
    (assert-recovery-current-authority! state recovery)
    (when-not (or (= :in-progress (:status recovery))
                  (and (= :pending (:status recovery)) (empty? required)))
      (fail "Recovery is not in a completable state"
            {:error/type :recovery/not-completable
             :status (:status recovery)}))
    (when-not (set/subset? required completed)
      (fail "Recovery graph still has incomplete steps"
            {:error/type :recovery/incomplete
             :remaining (set/difference required completed)}))
    (when-not (= required consumed)
      (fail "Recovery results are not closed over consumed reservations"
            {:error/type :recovery/result-reservation-closure
             :missing (set/difference required consumed)}))
    (let [[parent-process-id parent-process] (parent-process state recovery)]
    (result (cond-> [(event :recovery/completed
                            {:recovery/id id :result (:result command)})]
              (and parent-process-id (= :stopping (:status parent-process)))
              (conj (event :process/status-changed
                           {:process/id parent-process-id
                            :from :stopping :to :stopped
                            :recovery/id id
                            :reason {:status :recovery-completed}})))
            {:recovery/id id :status :completed}))))
(defn- decide-recovery-step-result [state command]
  (let [id (:recovery/id command)
        recovery (require-entity state :recoveries id)
        token-id (:token/id command)
        required (set (keys (:recovery/tokens recovery)))
        reservation (get-in recovery [:step-reservations token-id])
        expected-attempt (:attempt reservation)
        exhausted? (and (= :failed (:status command))
                        (= (:attempt command) (:retry/max recovery)))
        [parent-process-id parent-process] (parent-process state recovery)]
    (assert-recovery-current-authority! state recovery token-id)
    (when (= :completed (:status recovery))
      (fail "Recovery is already completed" {:error/type :recovery/already-completed}))
    (when-not (= :in-progress (:status recovery))
      (fail "Recovery cannot accept a step result in its current state"
            {:error/type :recovery/step-state :status (:status recovery)}))
    (when-not (contains? required token-id)
      (fail "Recovery step is outside the admitted graph"
            {:error/type :recovery/unknown-step :token/id token-id}))
    (when-not (contains? #{:succeeded :failed} (:status command))
      (fail "Unknown Recovery step status"
            {:error/type :recovery/step-status :status (:status command)}))
    (when-not (and reservation
                   (= :reserved (:status reservation))
                   (pos-int? (:attempt command))
                   (= expected-attempt (:attempt command)))
      (fail "Recovery result does not match its durable reservation"
            {:error/type :recovery/attempt
             :expected expected-attempt :actual (:attempt command)}))
    (result (cond-> [(event :recovery/step-recorded
                            {:recovery/id id :token/id token-id
                             :status (:status command) :result (:result command)
                             :error (:error command) :attempt (:attempt command)
                             :retry/exhausted? exhausted?})]
              (and exhausted?
                   parent-process-id
                   (contains? #{:cleanup-required :failed :revoked :stopping}
                              (:status parent-process)))
              (conj (process-manual-event
                     id parent-process-id parent-process
                     {:error/type :process/recovery-manual
                      :recovery/id id :reason :retry-exhausted})))
            {:recovery/id id :token/id token-id :status (:status command)})))
(defn- decide-recovery-manual [state command]
  (let [id (:recovery/id command)
        recovery (require-entity state :recoveries id)
        [parent-process-id parent-process] (parent-process state recovery)]
    (when (= :completed (:status recovery))
      (fail "Completed Recovery cannot enter Manual"
            {:error/type :recovery/already-completed}))
    (result (cond-> [(event :recovery/manual
                            {:recovery/id id :reason (:reason command)
                             :evidence (:evidence command)})]
              (and parent-process-id
                   (contains? #{:cleanup-required :failed :revoked :stopping}
                              (:status parent-process)))
              (conj (process-manual-event
                     id parent-process-id parent-process
                     {:error/type :process/recovery-manual :recovery/id id})))
            {:recovery/id id :status :manual-reconciliation})))
(defn decide [state command]
  (case (:command/type command)
    :recovery/plan (decide-recovery-plan state command)
    :recovery/reserve-step (decide-recovery-reserve-step state command)
    :recovery/complete (decide-recovery-complete state command)
    :recovery/step-result (decide-recovery-step-result state command)
    :recovery/manual (decide-recovery-manual state command)
    (fail "Unknown Recovery command"
          {:error/type :kernel.recovery/unknown-command
           :command/type (:command/type command)})))


(defn evolve
  "Evolve one Recovery event. The caller owns event-type dispatch."
  [state event]
  (case (:event/type event)
    :recovery/planned
    (let [recovery (:recovery event)
          id (:recovery/id recovery)
          bid (shared/borrower-id :recovery id)]
      (cond-> (-> state
                  (assoc-in [:recoveries id] recovery)
                  (assoc-in [:borrowers bid]
                            (shared/live-borrower
                             :recovery id (update recovery :lease-ids set)
                             [:generation/id :activation/id :lease-ids] {})))
        (= :late-command (get-in recovery [:parent :parent/type]))
        (assoc-in [:commands (get-in recovery [:parent :parent/id])
                   :late-recovery/id] id)))
    :recovery/completed
    (let [id (:recovery/id event)
          command-id
          (when (= :late-command
                   (get-in state [:recoveries id :parent :parent/type]))
            (get-in state [:recoveries id :parent :parent/id]))]
      (cond-> (-> state
                  (assoc-in [:recoveries id :status] :completed)
                  (assoc-in [:recoveries id :result] (:result event))
                  (assoc-in [:borrowers (shared/borrower-id :recovery id) :status]
                            :released))
        command-id
        (assoc-in [:borrowers (shared/borrower-id :command command-id) :status]
                  :released)))
    :recovery/step-reserved
    (let [id (:recovery/id event)
          token-id (:token/id event)]
      (-> state
          (assoc-in [:recoveries id :status] :in-progress)
          (assoc-in [:recoveries id :step-attempts token-id] (:attempt event))
          (assoc-in [:recoveries id :step-reservations token-id]
                    (select-keys event [:recovery/id :token/id :attempt
                                        :dispatch/idempotency-key :status]))))
    :recovery/step-recorded
    (let [id (:recovery/id event)
          token-id (:token/id event)]
      (cond-> (-> state
                  (update-in [:recoveries id :step-reservations] dissoc token-id)
                  (assoc-in [:recoveries id :status]
                            (cond
                              (= :succeeded (:status event)) :in-progress
                              (:retry/exhausted? event) :manual-reconciliation
                              :else :failed)))
        (= :succeeded (:status event))
        (assoc-in [:recoveries id :step-results token-id] (:result event))
        (= :succeeded (:status event))
        (assoc-in [:recoveries id :step-completions token-id]
                  {:attempt (:attempt event)
                   :dispatch/idempotency-key
                   (get-in state [:recoveries id :step-reservations token-id
                                  :dispatch/idempotency-key])})
        (= :succeeded (:status event))
        (update-in [:recoveries id :work/remaining]
                   #(max 1 (dec (long (or % 1)))))
        (not= :succeeded (:status event))
        (assoc-in [:recoveries id :step-errors token-id] (:error event))
        (:retry/exhausted? event)
        (assoc-in [:recoveries id :manual]
                  {:reason :retry-exhausted
                   :token/id token-id
                   :attempt (:attempt event)})))
    :recovery/manual
    (let [id (:recovery/id event)
          command-id
          (when (= :late-command
                   (get-in state [:recoveries id :parent :parent/type]))
            (get-in state [:recoveries id :parent :parent/id]))]
      (cond-> (-> state
                  (assoc-in [:recoveries id :status] :manual-reconciliation)
                  (assoc-in [:recoveries id :step-reservations] {})
                  (assoc-in [:recoveries id :manual]
                            {:reason (:reason event) :evidence (:evidence event)}))
        command-id
        (assoc-in [:borrowers (shared/borrower-id :command command-id) :status]
                  :released)))))
(defn invariant-errors
  "Return invariant errors owned wholly by the Recovery State domain."
  [state]
  (concat
   (for [[id recovery] (:recoveries state)
         :let [required (set (concat (keys (:recovery/graph recovery))
                                     (mapcat seq (vals (:recovery/graph recovery)))))
               tokens (:recovery/tokens recovery)]
         :when (not= required (set (keys tokens)))]
     {:invariant :recovery/token-closure :recovery/id id
      :required required :actual (set (keys tokens))})
   (for [[id recovery] (:recoveries state)
         :let [generation (get-in state
                                  [:generations (:generation/id recovery)])]
         :when (or (nil? generation)
                   (not (contains? (set (:activation-ids generation))
                                   (:activation/id recovery)))
                   (not (set/subset? (set (:lease-ids recovery))
                                     (set (:lease-ids generation)))))]
     {:invariant :recovery/generation-manifest-closure :recovery/id id})
   (for [[id recovery] (:recoveries state)
         :let [preimage (:recovery/identity-preimage recovery)]
         :when (and (= :late-command (get-in recovery [:parent :parent/type]))
                    (or (not (map? preimage))
                        (not= id (canonical/content-id
                                  :late-command-recovery preimage))
                        (not= (select-keys recovery
                                           [:parent :generation/id :activation/id
                                            :intent/id :receipt/id :lease-ids
                                            :recovery/graph])
                              (select-keys preimage
                                           [:parent :generation/id :activation/id
                                            :intent/id :receipt/id :lease-ids
                                            :recovery/graph]))))]
     {:invariant :recovery/late-identity-fixed-point
      :recovery/id id :preimage preimage})
   (for [[id recovery] (:recoveries state)
         [token-id token] (:recovery/tokens recovery)
         :let [receipt (get-in state [:receipts (:receipt/id token)])
               intent (get-in state [:intents (:intent/id token)])]
         :when (or (nil? receipt)
                   (nil? intent)
                   (not (contains? (:trusted-receipt-ids state)
                                   (:receipt/id token)))
                   (not= (:intent/id receipt) (:intent/id token))
                   (not= (:operation/id receipt) (:operation/id token))
                   (not= (:recovery/id (:recovery-token receipt))
                         (:recovery/id token))
                   (not= (:adapter (:recovery-token receipt)) (:adapter token))
                   (not= (:generation/id recovery) (:generation/id intent)
                         (:generation/id token))
                   (not= (:activation/id recovery) (:activation/id intent)
                         (:activation/id token))
                   (not= (:domain intent) (:domain token))
                   (not= (:fence intent) (:fence token))
                   (and (:lease/id token)
                        (or (not (contains? (set (:lease-ids recovery))
                                            (:lease/id token)))
                            (not= (:recovery-token
                                   (get-in state [:leases (:lease/id token)]))
                                  (:recovery-token receipt)))))]
     {:invariant :recovery/token-provenance-closure
      :recovery/id id :token/id token-id
      :token/provenance
      (select-keys token [:receipt/id :intent/id :operation/id
                          :generation/id :activation/id :domain :fence
                          :lease/id])
      :receipt/provenance
      (select-keys receipt [:receipt/id :intent/id :operation/id])
      :intent/provenance
      (select-keys intent [:intent/id :operation/id :generation/id
                           :activation/id :domain :fence])})
   (for [[id recovery] (:recoveries state)
         [token-id reservation] (:step-reservations recovery)
         :when (or (not (contains? (:recovery/tokens recovery) token-id))
                   (not= token-id (:token/id reservation))
                   (not= id (:recovery/id reservation))
                   (not= :reserved (:status reservation))
                   (not= :in-progress (:status recovery))
                   (not (pos-int? (:attempt reservation)))
                   (> (:attempt reservation) (:retry/max recovery)))]
     {:invariant :recovery/reservation-closure
      :recovery/id id :token/id token-id :reservation reservation})
   (for [[recovery-id recovery] (:recoveries state)
         :let [parent (:parent recovery)
               process (when (= :process (:parent/type parent))
                         (get-in state [:processes (:parent/id parent)]))]
         :when (and (= :process (:parent/type parent))
                    (or (nil? process)
                        (not= recovery-id (:recovery/id process))))]
     {:invariant :recovery/process-parent-closure
      :recovery/id recovery-id :parent parent})
   (for [[id recovery] (:recoveries state)
         :let [results (set (keys (:step-results recovery)))
               completions (set (keys (:step-completions recovery)))
               required (set (keys (:recovery/tokens recovery)))]
         :when (or (not= results completions)
                   (and (= :manual-reconciliation (:status recovery))
                        (seq (:step-reservations recovery)))
                   (and (= :completed (:status recovery))
                        (or (not= required results)
                            (seq (:step-reservations recovery)))))]
     {:invariant :recovery/result-reservation-parent-closure
      :recovery/id id :required required
      :results results :completions completions})))
