(ns ca.jhuo.cordure.kernel.process-inspection
  "Process lifecycle and exact Inspection effect-subject policy."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.kernel.generation :as generation]
            [ca.jhuo.cordure.kernel.resource :as resource]
            [ca.jhuo.cordure.kernel.shared :as shared]
            [clojure.set :as set]))
(def process-identity-keys
  #{:pid :start-instant :operation/id :intent/id :effect/owner :subject/id})
(def process-recovery-token-keys
  #{:recovery/id :recovery/type :adapter :handler :handler/version
    :catalog/id :catalog-runtime/id :payload :fence})
(defn start-provenance-value [process receipt intent]
  (canonical/with-content-id
   :process-start :process-start/id
   {:process/id (:process/id process) :intent/id (:intent/id intent)
    :receipt/id (:receipt/id receipt) :operation/id (:operation/id intent)
    :generation/id (:generation/id intent) :activation/id (:activation/id intent)
    :adapter (:adapter intent) :domain (:domain intent) :fence (:fence intent)
    :subject/id (:subject/id receipt) :external-ref (:external-ref receipt)
    :recovery-token (:recovery-token receipt)}))
(defn assert-receipt-subject! [state process receipt intent]
  (let [generation (get-in state [:generations (:generation/id process)])
        artifact (get-in state [:builds (:build/id generation) :catalog-runtime])
        contract (catalog-runtime/adapter-contract
                  artifact (:adapter intent) (:operation intent) :release)
        result (:result receipt)
        identity (:process/identity result)
        token (:recovery-token receipt)
        payload (:payload token)
        subject-fields (select-keys intent
                                    [:intent/id :operation/id :generation/id
                                     :activation/id :domain :fence :catalog/id
                                     :grant/id :adapter :operation :idempotency-key
                                     :effect/owner])
        expected-subject (canonical/content-id :process-subject subject-fields)]
    (when-not (and (map? result) (= #{:pid :process/identity} (set (keys result)))
                   (map? identity) (= process-identity-keys (set (keys identity)))
                   (= (:pid result) (:pid identity))
                   (= (:intent/id intent) (:intent/id identity))
                   (= (:operation/id intent) (:operation/id identity))
                   (= (:effect/owner intent) (:effect/owner identity))
                   (= expected-subject (:subject/id identity))
                   (= (:process/id process) (get-in identity [:effect/owner :owner/id]))
                   (map? token) (= process-recovery-token-keys (set (keys token)))
                   (:recovery/id token) (= :release (:recovery/type token))
                   (= (:adapter intent) (:adapter token))
                   (= (:catalog/id intent) (:catalog/id token))
                   (:catalog-runtime/id token) (= (:fence intent) (:fence token))
                   (= (:catalog-runtime/id artifact) (:catalog-runtime/id token))
                   (= (:handler contract) (:handler token))
                   (= (:handler/version contract) (:handler/version token))
                   (map? payload) (= #{:external-ref :process/identity}
                                     (set (keys payload)))
                   (= (:external-ref receipt) (:external-ref payload))
                   (= identity (:process/identity payload)))
      (shared/fail "Process Receipt and Recovery payload name different subjects"
                   {:error/type :process/receipt-token-subject-mismatch
                    :process/id (:process/id process)
                    :receipt/id (:receipt/id receipt)}))
    true))
(defn start-provenance [state process receipt-id]
  (let [receipt (get-in state [:receipts receipt-id])
        intent (get-in state [:intents (:intent/id receipt)])
        token (:recovery-token receipt)]
    (when-not (and receipt intent (contains? (:trusted-receipt-ids state) receipt-id)
                   (= :succeeded (:status receipt))
                   (= {:owner/type :process :owner/id (:process/id process)}
                      (:effect/owner intent)
                      (get-in state [:effect-receipt-owners receipt-id]))
                   (= (:intent/id intent) (:start/intent-id process))
                   (= (:generation/id process) (:generation/id intent))
                   (= (:activation/id process) (:activation/id intent))
                   (= (:operation/id receipt) (:operation/id intent))
                   (or (nil? (:external-ref receipt)) token)
                   (or (nil? token) (= (:adapter intent) (:adapter token))))
      (shared/fail "Process start Receipt does not define its effect subject"
                   {:error/type :process/start-provenance
                    :process/id (:process/id process) :receipt/id receipt-id}))
    (start-provenance-value process receipt intent)))
(defn token-authorized? [process token]
  (let [provenance (:start/provenance process)
        original (:recovery-token provenance)
        expected-identity (get-in original [:payload :process/identity])]
    (and provenance original
         (= (select-keys token [:receipt/id :intent/id :operation/id :generation/id
                                :activation/id :adapter :domain :fence
                                :resource/external-ref])
            {:receipt/id (:receipt/id provenance) :intent/id (:intent/id provenance)
             :operation/id (:operation/id provenance)
             :generation/id (:generation/id provenance)
             :activation/id (:activation/id provenance) :adapter (:adapter provenance)
             :domain (:domain provenance) :fence (:fence provenance)
             :resource/external-ref (:external-ref provenance)})
         (= (:adapter original) (:adapter token))
         (= (:recovery/id original) (:recovery/id token))
         (= (:recovery/type original) (:recovery/type token))
         (= (:handler original) (:handler token))
         (= (:handler/version original) (:handler/version token))
         (= (:catalog/id original) (:catalog/id token))
         (= (:catalog-runtime/id original) (:catalog-runtime/id token))
         (= (:fence original) (:fence token))
         (= (:external-ref provenance) (get-in token [:payload :external-ref]))
         (= expected-identity (get-in token [:payload :process/identity])))))
(defn completed-cleanup? [process recovery]
  (and (= :completed (:status recovery))
       (some #(token-authorized? process %) (vals (:recovery/tokens recovery)))))
(defn inspection-intent-authority-errors
  "Validates the persisted subject of a Kernel-owned inspection workflow."
  [state intent]
  (let [live? (contains? #{:pending :dispatched} (:status intent))
        {:keys [entity/kind entity/id source/receipt-id external-ref]}
        (:payload intent)
        entity (case kind
                 :lease (get-in state [:leases id])
                 :process (get-in state [:processes id])
                 nil)
        provenance (case kind
                     :lease (:acquisition/provenance entity)
                     :process (:start/provenance entity)
                     nil)
        generation (get-in state [:generations (:generation/id intent)])
        activation (get-in state [:activations (:activation/id intent)])
        terminal? (case kind
                    :lease (or (nil? entity)
                               (not= :physical (:lease/type entity))
                               (contains? #{:released :revoked} (:state entity)))
                    :process (or (nil? entity)
                                 (contains? #{:stopped :revoked :orphaned}
                                            (:status entity)))
                    true)
        receipt (get-in state [:receipts receipt-id])
        source (get-in state [:intents (:intent/id provenance)])
        expected-owner {:owner/type kind :owner/id id}]
    (vec
     (concat
      (when (and live? terminal?) [:entity-terminal-or-missing])
      (when (and live? (not= (:fence intent) (:fence generation)))
        [:current-fence])
      (when (and live?
                 (not (generation/domain-admitted? generation activation
                                                   intent :dispatch)))
        [:generation-domain])
      (when-not provenance [:provenance-missing])
      (when-not receipt [:receipt-missing])
      (when-not source [:source-intent-missing])
      (when-not (= expected-owner
                   (get-in state [:effect-receipt-owners receipt-id]))
        [:receipt-owner])
      (when-not (contains? (:trusted-receipt-ids state) receipt-id)
        [:receipt-untrusted])
      (when-not (= receipt-id (:receipt/id provenance) (:receipt/id receipt))
        [:receipt-attribution])
      (when-not (= (:intent/id provenance) (:intent/id receipt)
                   (:intent/id source))
        [:intent-attribution])
      (when-not (= (:operation/id provenance) (:operation/id receipt)
                   (:operation/id source))
        [:operation-attribution])
      (when-not (= external-ref (:external-ref provenance) (:external-ref receipt))
        [:external-ref])
      (when-not (= :entity/inspect (:operation intent)) [:inspection-operation])
      (when-not (= (:adapter provenance) (:adapter source) (:adapter intent))
        [:adapter])
      (when-not (= (:domain provenance) (:domain source) (:domain intent))
        [:domain])
      (when-not (= (:generation/id provenance) (:generation/id source)
                   (:generation/id intent))
        [:generation])
      (when-not (= (:activation/id provenance) (:activation/id source)
                   (:activation/id intent))
        [:activation])
      (when-not (= (:fence provenance) (:fence source) (:fence intent))
        [:fence])
      (when-not (= (:catalog/id source) (:catalog/id intent)) [:catalog])))))
(def ^:private process-register-public-keys
  "Exact public Process construction grammar. Effect, inspection, Recovery,
   workflow, task and lifecycle fields are Kernel-owned."
  #{:process/id :generation/id :activation/id :process/type :handoff-mode
    :lease-ids :root-ids :adapter :fence :parent :deadline :timeout-policy})
(defn- decide-process-register [state command]
  (let [requested (:process command)
        generation (shared/require-entity state :generations (:generation/id requested))
        authoritative {:fence (:fence generation)
                       :domain (if (contains? #{:candidate :ready :failed}
                                              (:generation/status generation))
                                 :candidate :production)}
        _ (shared/reject-workflow-control! requested :process/register)
        extra-fields (set/difference (set (keys requested))
                                     process-register-public-keys)
        _ (when (seq extra-fields)
            (shared/fail "Process registration contains Kernel-owned fields"
                  {:error/type :process/raw-provenance
                   :process/id (:process/id requested)
                   :fields extra-fields}))
        process (merge requested authoritative
                       (shared/workflow-fields :process)
                       {:status :planned :workflow/type :process :attempt 0
                        :task-ids #{} :in-flight #{}})
        id (:process/id process)]
    (when (get-in state [:processes id])
      (shared/fail "Process id already exists" {:error/type :process/duplicate}))
    (shared/result [(shared/event :process/registered {:process process})]
            {:process/id id :status :planned})))
(defn process-absent-inspection?
  "The sole full-subject/current-authority predicate for Process absence."
  [state process receipt-id]
  (let [receipt (get-in state [:receipts receipt-id])
        intent (get-in state [:intents (:intent/id receipt)])
        provenance (:start/provenance process)]
    (and (some? receipt-id)
         (contains? (:trusted-receipt-ids state) receipt-id)
         (= :succeeded (:status receipt))
         (= :entity/inspect (:intent/kind intent))
         (= :entity/inspect (:operation intent))
         (= :process (get-in intent [:payload :entity/kind]))
         (= (:process/id process) (get-in intent [:payload :entity/id]))
         (= (:receipt/id provenance)
            (get-in intent [:payload :source/receipt-id]))
         (= (:external-ref process) (get-in intent [:payload :external-ref]))
         (= (:intent/id intent) (:intent/id receipt))
         (= (:operation/id intent) (:operation/id receipt))
         (= :absent (get-in receipt [:result :inspection/status]))
         (empty? (inspection-intent-authority-errors state intent)))))
(defn- assert-process-absent-inspection!
  [state process command]
  (let [receipt-id (:inspection/receipt-id command)]
    (when-not (and (true? (:inspection/trusted-boundary? command))
                   (process-absent-inspection? state process receipt-id))
      (shared/fail "Process orphaning lacks current trusted absent inspection"
            {:error/type :process/orphan-inspection-required
             :process/id (:process/id process)
             :receipt/id receipt-id}))
    receipt-id))
(defn- decide-process-change-status [state command recovery-decide]
  (let [id (:process/id command)
        process (shared/require-entity state :processes id)
        from (:status process)
        to (:status command)
        requested-recovery (when-let [requested (:recovery command)]
                             (assoc requested :parent
                                    {:parent/type :process :parent/id id}))
        recovery-id (:recovery/id requested-recovery)
        existing-recovery (get-in state [:recoveries recovery-id])
        completed-parent (when-let [completed-id (:recovery/completed-id command)]
                           (get-in state [:recoveries completed-id]))
        allowed {:planned #{:starting :failed}
                 :starting #{:running :failed :cleanup-required :orphaned
                             :manual-reconciliation}
                 :running #{:draining :stopping :failed :revoked :orphaned}
                 :cleanup-required #{:stopping :orphaned
                                     :manual-reconciliation}
                 :draining #{:stopping :revoked :orphaned}
                 :stopping #{:stopped :orphaned :manual-reconciliation}
                 :failed #{:stopping :stopped :manual-reconciliation}
                 :revoked #{:stopping :stopped :manual-reconciliation}
                 :orphaned #{:stopping :stopped}
                 :manual-reconciliation #{}}
        _ (when (contains? command :external-ref)
            (shared/fail "Process external reference must come from a trusted Receipt"
                  {:error/type :process/raw-external-ref :process/id id}))
        start-provenance
        (when (and (= :running to) (:start/receipt-id command))
          (start-provenance state process (:start/receipt-id command)))
        inspection-receipt-id
        (when (= :orphaned to)
          (assert-process-absent-inspection! state process command))]
    (when-not (contains? (get allowed from #{}) to)
      (shared/fail "Illegal process status change"
            {:error/type :process/illegal-state :from from :to to}))
    (when (and (= :stopping to) (:external-ref process)
               (nil? requested-recovery)
               (not (completed-cleanup? process completed-parent)))
      (shared/fail "Stopping an external Process must atomically bind Recovery"
            {:error/type :process/recovery-preimage-required :process/id id}))
    (when (and (= :stopping to) requested-recovery existing-recovery)
      (shared/fail "Process stop Recovery identity is already owned"
            {:error/type :process/recovery-id-conflict
             :process/id id :recovery/id recovery-id
             :existing-parent (:parent existing-recovery)}))
    (when (and (= to :stopped) (seq (:in-flight process)))
      (shared/fail "Process still has in-flight tasks"
            {:error/type :process/in-flight :tasks (:in-flight process)}))
    (when (and (= to :stopped)
               (seq (resource/borrowers-of state (shared/borrower-id :process id))))
      (shared/fail "Process still has live child borrowers"
            {:error/type :process/borrowed
             :borrowers (resource/borrowers-of state (shared/borrower-id :process id))}))
    (when (and (= to :stopped) (:external-ref process)
               (not (completed-cleanup? process completed-parent))
               (not (process-absent-inspection?
                     state process (:orphan/inspection-receipt-id process))))
      (shared/fail "External Process cannot stop without terminal cleanup evidence"
            {:error/type :process/terminal-evidence-required
             :process/id id}))
    (let [recovery-events
          (when (and (= :stopping to) requested-recovery
                     (nil? existing-recovery))
            (:events (recovery-decide
                      state {:command/type :recovery/plan
                             :recovery requested-recovery
                             :parent/admission {:process/id id}})))
          status-event (shared/event :process/status-changed
                              {:process/id id :from from :to to
                               :start/provenance start-provenance
                               :external-ref (:external-ref start-provenance)
                               :recovery/id
                               (or (when (= :stopping to) recovery-id)
                                   (when (and (contains? #{:stopping :stopped} to)
                                              (completed-cleanup?
                                               process completed-parent))
                                     (:recovery/id completed-parent)))
                               :inspection/receipt-id inspection-receipt-id
                               :reason (:reason command)})]
      (shared/result (conj (vec recovery-events) status-event)
              {:process/id id :status to}))))
(defn- process-task-context [state command]
  (let [task-id (:task/id command)]
    (canonical/assert-strict-edn! task-id :process/task-id)
    (when (nil? task-id)
      (shared/fail "Process task id cannot be nil"
            {:error/type :process/task-id-required}))
    [(:process/id command) task-id
     (shared/require-entity state :processes (:process/id command))]))
(defn- decide-process-task-finish [state command event-type]
  (let [[id task-id process] (process-task-context state command)]
    (when-not (contains? (:in-flight process) task-id)
      (shared/fail "Process task is not in flight" {:error/type :process/task-missing}))
    (let [cancel? (= :process/task-cancelled event-type)]
      (shared/result [(shared/event event-type
                      (cond-> {:process/id id :task/id task-id}
                        cancel? (assoc :reason (:reason command))
                        (not cancel?) (assoc :result (:result command))))]
              (cond-> {:process/id id :task/id task-id}
                cancel? (assoc :status :cancelled))))))
(defn- decide-inspection-plan [state command]
  (let [entity-kind (:entity/kind command)
        entity-id (:entity/id command)
        _ (when-not (true? (:inspection/trusted-boundary? command))
            (shared/fail "Inspection planning requires trusted Dispatcher ingress"
                  {:error/type :inspection/trusted-ingress-required}))
        _ (canonical/assert-strict-edn! entity-kind :inspection/entity-kind)
        _ (canonical/assert-strict-edn! entity-id :inspection/entity-id)
        entity (case entity-kind
                 :lease (get-in state [:leases entity-id])
                 :process (get-in state [:processes entity-id])
                 (shared/fail "Unsupported inspection entity"
                       {:error/type :inspection/entity-kind
                        :entity/kind entity-kind}))
        provenance (case entity-kind
                     :lease (:acquisition/provenance entity)
                     :process (:start/provenance entity))
        source (get-in state [:intents (:intent/id provenance)])
        receipt-id (:receipt/id provenance)
        external-ref (:external-ref provenance)
        operation-id
        (canonical/content-id :inspection-operation
                              {:entity/kind entity-kind :entity/id entity-id
                               :source/receipt-id receipt-id
                               :offset (:journal/offset state)})
        intent-id
        (canonical/content-id :inspection-intent
                              {:operation/id operation-id
                               :source/receipt-id receipt-id})
        intent (-> (select-keys source
                                [:generation/id :activation/id :domain :adapter
                                 :lease-ids :root-ids :catalog/id :fence])
                   (merge (shared/workflow-fields :inspection))
                   (assoc :intent/id intent-id
                          :operation/id operation-id
                          :intent/kind :entity/inspect
                          :workflow/type :inspection
                          :operation :entity/inspect
                          :status :pending
                          :attempt 0
                          :recovery-policy :none
                          :idempotency-key intent-id
                          :payload {:entity/kind entity-kind
                                    :entity/id entity-id
                                    :source/receipt-id receipt-id
                                    :external-ref external-ref}))]
    (canonical/assert-strict-edn! intent :inspection-intent)
    (when-let [errors (seq (inspection-intent-authority-errors state intent))]
      (shared/fail "Inspection subject is not backed by unique effect authority"
            {:error/type :inspection/entity-authority
             :entity/kind entity-kind :entity/id entity-id
             :errors (vec errors)}))
    (when (get-in state [:intents intent-id])
      (shared/fail "Inspection Intent id already exists"
            {:error/type :intent/duplicate :intent/id intent-id}))
    (shared/result [(shared/event :intent/created {:intent intent})]
            {:intent/id intent-id :status :pending})))
(defn decide [state command recovery-decide]
  (case (:command/type command)
    :inspection/plan (decide-inspection-plan state command)
    :process/register (decide-process-register state command)
    :process/change-status
    (decide-process-change-status state command recovery-decide)
    :process/task-begin
    (let [[id task-id process] (process-task-context state command)]
      (when-not (= :running (:status process))
        (shared/fail "Process is not accepting tasks"
                     {:error/type :process/not-running}))
      (when (contains? (:task-ids process #{}) task-id)
        (shared/fail "Process task identity has already been consumed"
                     {:error/type :process/task-duplicate :task/id task-id}))
      (shared/result [(shared/event :process/task-begun
                                   {:process/id id :task/id task-id})]
                     {:process/id id :task/id task-id}))
    :process/task-complete
    (decide-process-task-finish state command :process/task-completed)
    :process/task-cancel
    (decide-process-task-finish state command :process/task-cancelled)))
(defn- evolve-task-finished [state event result-key]
  (-> state
      (update-in [:processes (:process/id event) :in-flight]
                 disj (:task/id event))
      (update :process-task-history conj
              (merge {:event/type (:event/type event)
                      :process/id (:process/id event)
                      :task/id (:task/id event)}
                     (select-keys event [result-key])))))
(defn evolve [state event]
  (case (:event/type event)
    :process/registered
    (let [process (:process event)
          id (:process/id process)
          bid (shared/borrower-id :process id)]
      (-> state
          (assoc-in [:processes id] (assoc process :in-flight #{} :task-ids #{}))
          (assoc-in [:borrowers bid]
                    (shared/live-borrower
                     :process id
                     (-> process (update :lease-ids set) (update :root-ids set))
                     [:generation/id :activation/id :lease-ids :root-ids]
                     {:parent (:parent process)}))))
    :process/start-reserved
    (assoc-in state [:processes (:process/id event) :start/intent-id]
              (:intent/id event))
    :process/status-changed
    (let [id (:process/id event)
          to (:to event)]
      (cond-> (-> state
                  (assoc-in [:processes id :status] to)
                  (assoc-in [:processes id :reason] (:reason event)))
        (:start/provenance event)
        (update-in [:processes id]
                   merge
                   {:start/provenance (:start/provenance event)
                    :external-ref (get-in event [:start/provenance :external-ref])
                    :adapter (get-in event [:start/provenance :adapter])
                    :domain (get-in event [:start/provenance :domain])
                    :fence (get-in event [:start/provenance :fence])})
        (:external-ref event)
        (assoc-in [:processes id :external-ref] (:external-ref event))
        (:recovery/id event)
        (assoc-in [:processes id :recovery/id] (:recovery/id event))
        (:inspection/receipt-id event)
        (assoc-in [:processes id :orphan/inspection-receipt-id]
                  (:inspection/receipt-id event))
        (contains? #{:stopped :orphaned :manual-reconciliation} to)
        (assoc-in [:borrowers (shared/borrower-id :process id) :status] :released)))
    :process/task-begun
    (-> state
        (update-in [:processes (:process/id event) :in-flight]
                   (fnil conj #{}) (:task/id event))
        (update-in [:processes (:process/id event) :task-ids]
                   (fnil conj #{}) (:task/id event)))
    :process/task-completed (evolve-task-finished state event :result)
    :process/task-cancelled (evolve-task-finished state event :reason)))
(defn invariant-errors [state]
  (vec
   (concat
      (for [[intent-id intent] (:intents state)
            :when (and (= :process/start (:operation intent))
                       (nil? (:effect/owner intent)))]
        {:invariant :process/start-owner-required :intent/id intent-id})
      (for [[id process] (:processes state)
            :let [intent-id (:start/intent-id process)
                  intent (get-in state [:intents intent-id])]
            :when (and intent-id
                       (or (nil? intent)
                           (not= :process/start (:operation intent))
                           (not= {:owner/type :process :owner/id id}
                                 (:effect/owner intent))
                           (not= (:generation/id process) (:generation/id intent))
                           (not= (:activation/id process) (:activation/id intent))))]
        {:invariant :process/start-reservation-closure
         :process/id id :intent/id intent-id})
      (for [[intent-id intent] (:intents state)
            :let [owner (:effect/owner intent)
                  process (when (= :process (:owner/type owner))
                            (get-in state [:processes (:owner/id owner)]))]
            :when (and owner
                       (contains? #{:pending :dispatched} (:status intent))
                       (not= intent-id (:start/intent-id process)))]
        {:invariant :process/live-start-owner-closure
         :process/id (:owner/id owner) :intent/id intent-id})
      (for [[id process] (:processes state)
            :let [provenance (:start/provenance process)
                  receipt (get-in state [:receipts (:receipt/id provenance)])
                  intent (get-in state [:intents (:intent/id provenance)])
                  expected-id
                  (when provenance
                    (canonical/content-id :process-start
                                          (dissoc provenance :process-start/id)))]
            :when (or (and (:external-ref process) (nil? provenance))
                      (and provenance
                           (or (not= expected-id (:process-start/id provenance))
                               (not= id (:process/id provenance))
                               (nil? receipt)
                               (nil? intent)
                               (not (contains? (:trusted-receipt-ids state)
                                               (:receipt/id provenance)))
                               (not= (:receipt/id provenance) (:receipt/id receipt))
                               (not= (:intent/id provenance) (:intent/id receipt)
                                     (:intent/id intent))
                               (not= (:operation/id provenance)
                                     (:operation/id receipt)
                                     (:operation/id intent))
                               (not= (:subject/id provenance)
                                     (:subject/id receipt))
                               (not= (:generation/id process)
                                     (:generation/id provenance)
                                     (:generation/id intent))
                               (not= (:activation/id process)
                                     (:activation/id provenance)
                                     (:activation/id intent))
                               (not= (:adapter process) (:adapter provenance)
                                     (:adapter intent))
                               (not= (:domain process) (:domain provenance)
                                     (:domain intent))
                               (not= (:fence process) (:fence provenance)
                                     (:fence intent))
                               (not= (:external-ref process)
                                     (:external-ref provenance)
                                     (:external-ref receipt))
                               (not= (:recovery-token provenance)
                                     (:recovery-token receipt))
                               (not= (:external-ref receipt)
                                     (get-in receipt [:recovery-token :payload
                                                      :external-ref]))
                               (not= (get-in receipt [:result :process/identity])
                                     (get-in receipt [:recovery-token :payload
                                                      :process/identity]))
                               (not= {:owner/type :process :owner/id id}
                                     (:effect/owner intent)
                                     (get-in state
                                             [:effect-receipt-owners
                                              (:receipt/id provenance)])))))]
        {:invariant :process/start-provenance-closure :process/id id})
      (for [[receipt-id receipt] (:receipts state)
            :let [intent (get-in state [:intents (:intent/id receipt)])
                  owner (:effect/owner intent)
                  process (when (= :process (:owner/type owner))
                            (get-in state [:processes (:owner/id owner)]))]
            :when (and (= :succeeded (:status receipt))
                       (= :process/start (:operation intent))
                       (or (nil? process)
                           (not= receipt-id
                                 (get-in process [:start/provenance :receipt/id]))
                           (not= owner
                                 (get-in state
                                         [:effect-receipt-owners receipt-id]))))]
        {:invariant :process/successful-start-owner-closure
         :receipt/id receipt-id :effect/owner owner})
      (for [[receipt-id receipt] (:receipts state)
            :let [intent (get-in state [:intents (:intent/id receipt)])
                  owner (:effect/owner intent)
                  process (when (= :process (:owner/type owner))
                            (get-in state [:processes (:owner/id owner)]))]
            :when (and (= :process/start (:operation intent))
                       (:external-ref receipt)
                       (or (nil? (:recovery-token receipt))
                           (nil? process)
                           (not= (:external-ref receipt)
                                 (:external-ref process))
                           (not= receipt-id
                                 (get-in process
                                         [:start/provenance :receipt/id]))
                           (not= owner
                                 (get-in state
                                         [:effect-receipt-owners receipt-id]))))]
        {:invariant :process/external-receipt-continuation-closure
         :receipt/id receipt-id :effect/owner owner})
      (for [[id process] (:processes state)
            :let [inspection-id (:orphan/inspection-receipt-id process)]
            :when (and (= :orphaned (:status process))
                       (:external-ref process)
                       (not (process-absent-inspection?
                             state process inspection-id)))]
        {:invariant :process/orphan-inspection-closure
         :process/id id :receipt/id inspection-id})
      (for [[id process] (:processes state)
            :let [recovery (get-in state [:recoveries (:recovery/id process)])
                  inspection-id (:orphan/inspection-receipt-id process)]
            :when (and (= :stopped (:status process))
                       (:external-ref process)
                       (not (or (completed-cleanup? process recovery)
                                (process-absent-inspection?
                                 state process inspection-id))))]
        {:invariant :process/terminal-evidence-closure
         :process/id id :recovery/id (:recovery/id process)
         :inspection/receipt-id inspection-id})
      (for [[id recovery] (:recoveries state)
            :when (= :process (get-in recovery [:parent :parent/type]))
            :let [process-id (get-in recovery [:parent :parent/id])
                  process (get-in state [:processes process-id])]
            :when (or (nil? process)
                      (and (= :completed (:status recovery))
                           (not= :stopped (:status process)))
                      (and (= :manual-reconciliation (:status recovery))
                           (not= :manual-reconciliation (:status process))))]
        {:invariant :process/recovery-terminal-closure
         :recovery/id id :process/id process-id
         :recovery/status (:status recovery)
         :process/status (:status process)})
      (for [entry (:process-task-history state)
            :let [process-id (:process/id entry)]
            :when (or (nil? (get-in state [:processes process-id]))
                      (not (contains? #{:process/task-completed
                                        :process/task-cancelled}
                                      (:event/type entry)))
                      (nil? (:task/id entry)))]
        {:invariant :process/task-history-closure :entry entry})
      (for [[id process] (:processes state)
            :let [used (:task-ids process #{})
                  active (:in-flight process #{})
                  terminal-ids
                  (map :task/id
                       (filter #(= id (:process/id %))
                               (:process-task-history state)))]
            :when (or (not (set/subset? active used))
                      (not= (count terminal-ids)
                            (count (set terminal-ids)))
                      (not (set/subset? (set terminal-ids) used)))]
        {:invariant :process/task-identity-consume-once
         :process/id id :task-ids used :in-flight active})
      (for [[external-ref owners]
            (group-by first
                      (for [[id process] (:processes state)
                            :when (and (:external-ref process)
                                       (not (contains? #{:stopped :orphaned}
                                                       (:status process))))]
                        [(:external-ref process) id]))
            :let [process-ids (mapv second owners)]
            :when (> (count process-ids) 1)]
        {:invariant :process/live-external-ref-unique
         :external-ref external-ref :process/ids process-ids})
      (for [[process-id process] (:processes state)
            :let [recovery-id (:recovery/id process)
                  recovery (get-in state [:recoveries recovery-id])]
            :when (and recovery-id
                       (or (nil? recovery)
                           (not (or (= {:parent/type :process
                                       :parent/id process-id}
                                      (:parent recovery))
                                    (completed-cleanup?
                                     process recovery)))))]
        {:invariant :process/stop-recovery-closure
         :process/id process-id :recovery/id recovery-id}))))
