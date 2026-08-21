(ns ca.jhuo.cordure.kernel.outbox
  "Pure Outbox command admission, event evolution and invariant checks."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [borrower-id event fail reject-workflow-control!
                     require-entity require-work-potential! result
                     trusted-workflow-grammar workflow-fields]]))

(defn intent-authority-errors
  [state intent ordinary-authority-errors]
  (let [commit? (= :outbox/commit (:intent/kind intent))
        live? (contains? #{:pending :dispatched} (:status intent))
        outbox-id (:outbox/id intent)
        item (get-in state [:outbox outbox-id])
        parent [(if commit? :outbox-commit :outbox-compensation) outbox-id]
        grant (get-in state [:grants (:grant/id intent)])
        allowed-statuses (if commit?
                           (if live?
                             #{:committing}
                             #{:committing :committed :failed
                               :manual-reconciliation :compensating
                               :compensated :compensation-failed})
                           (if live?
                             #{:compensating}
                             #{:compensating :compensated
                               :compensation-failed :manual-reconciliation}))]
    (vec
     (concat
      (when-not item [:outbox-missing])
      (when-not (contains? allowed-statuses (:status item)) [:outbox-status])
      (when-not (= (:intent/id intent)
                   (get item (if commit? :intent/id :compensation-intent/id)))
        [:intent-id])
      (when-not (= parent (:parent-borrower/id intent)) [:parent])
      (when (and live? (not= :live (get-in state [:borrowers parent :status])))
        [:borrower])
      (when-not grant [:grant-missing])
      (when (and grant
                 (or (not= (select-keys intent
                                        [:generation/id :activation/id :domain
                                         :fence :catalog/id])
                           (select-keys grant
                                        [:generation/id :activation/id :domain
                                         :fence :catalog/id]))
                     (not (contains? (:operations grant) (:operation intent)))))
        [:grant-attribution])
      (when (and live? (seq (ordinary-authority-errors state intent grant)))
        [:grant-authority])))))

(defn- derive-and-validate-intent
  [state item generation requested context intent-kind]
  (reject-workflow-control! requested context)
  (let [commit? (= :outbox/commit intent-kind)
        grant (require-entity state :grants (:grant/id requested))
        authority (merge (select-keys grant
                                      [:generation/id :activation/id :domain :fence])
                         {:catalog/id (:catalog/id generation)})
        intent (merge requested authority
                      (workflow-fields :intent)
                      {:status :pending
                       :intent/kind intent-kind
                       :outbox/id (:outbox/id item)
                       :parent-borrower/id
                       (borrower-id (if commit?
                                      :outbox-commit :outbox-compensation)
                                    (:outbox/id item))
                       :workflow/type :intent
                       :attempt (or (:attempt requested) 0)})]
    (canonical/assert-edn! intent (if commit?
                                    :outbox-commit-intent
                                    :outbox-compensation-intent))
    (when (get-in state [:intents (:intent/id intent)])
      (fail (if commit?
              "Outbox commit Intent already exists"
              "Outbox compensation Intent already exists")
            {:error/type :intent/duplicate :intent/id (:intent/id intent)}))
    (when-not (= (select-keys item [:generation/id :activation/id :domain])
                 (select-keys intent [:generation/id :activation/id :domain]))
      (fail (if commit?
              "Outbox Intent attribution differs from its staged item"
              "Compensation Intent attribution differs from its Outbox item")
            {:error/type (if commit?
                           :outbox/intent-attribution
                           :outbox/compensation-intent-attribution)}))
    (when-not (= (select-keys requested
                              [:generation/id :activation/id :domain :fence])
                 (select-keys authority
                              [:generation/id :activation/id :domain :fence]))
      (fail (if commit?
              "Outbox Intent attribution must come from its Grant"
              "Compensation Intent attribution must come from its Grant")
            {:error/type :intent/grant-mismatch}))
    (when-not (and (= :active (:status grant))
                   (contains? (:operations grant) (:operation intent)))
      (fail (if commit?
              "Outbox Intent is not authorized by an active Grant"
              "Compensation Intent is not authorized by an active Grant")
            {:error/type :intent/not-granted}))
    intent))

(defn decide [state command]
  (case (:command/type command)
    :outbox/stage
    (let [requested (:outbox command)
          run (require-entity state :runs (:run/id requested))
          _ (reject-workflow-control! requested :outbox/stage)
          spawn-cost (inc (get-in trusted-workflow-grammar
                                  [:outbox :work-budget]))
          _ (require-work-potential! run spawn-cost :outbox/stage)
          authority {:generation/id (:generation/id run)
                     :activation/id (:activation/id run)
                     :domain (:domain run)}
          _ (doseq [[field expected] authority
                    :when (and (contains? requested field)
                               (not= expected (get requested field)))]
              (fail "Outbox attribution must be derived from its Run"
                    {:error/type :outbox/attribution-mismatch
                     :field field :expected expected :actual (get requested field)}))
          item (merge requested authority
                      (workflow-fields :outbox)
                      {:status :pending :workflow/type :outbox :attempt 0})]
      (canonical/assert-edn! item :outbox)
      (shared/require-absent! state :outbox (:outbox/id item) "Outbox id already exists"
                              {:error/type :outbox/duplicate})
      (result [(event :outbox/staged
                      {:outbox item :parent/work-consumed spawn-cost})]
              {:outbox/id (:outbox/id item) :status :pending}))

    :outbox/begin-commit
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          generation (require-entity state :generations (:generation/id item))
          intent (derive-and-validate-intent
                  state item generation (:intent command)
                  :outbox/begin-commit :outbox/commit)]
      (when-not (= :pending (:status item))
        (fail "Outbox item is not pending" {:error/type :outbox/not-pending}))
      (when (= :candidate (:domain item))
        (fail "Candidate Outbox cannot enter production commit"
              {:error/type :outbox/candidate-commit}))
      (when-not (contains? #{:active :draining :retained}
                           (:generation/status generation))
        (fail "Outbox generation cannot commit"
              {:error/type :outbox/generation-inactive}))
      (result [(event :outbox/commit-begun {:outbox/id id :intent intent})]
              {:outbox/id id :status :committing}))

    :outbox/discard
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)]
      (when-not (and (= :candidate (:domain item)) (= :pending (:status item)))
        (fail "Only a pending Candidate Outbox item can be discarded"
              {:error/type :outbox/not-discardable}))
      (result [(event :outbox/discarded
                      {:outbox/id id :reason (:reason command)})]
              {:outbox/id id :status :discarded}))

    :outbox/record-result
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          status (:status command)
          receipt-id (:receipt/id command)
          receipt (get-in state [:receipts receipt-id])]
      (when-not (contains? #{:committing :manual-reconciliation} (:status item))
        (fail "Outbox item is not awaiting a result"
              {:error/type :outbox/not-reconciling :status (:status item)}))
      (when (and (= :manual-reconciliation (:status item))
                 (not= :committed status))
        (fail "Manual reconciliation may only confirm a committed result"
              {:error/type :outbox/manual-result :status status}))
      (when-not (contains? #{:committed :failed :manual-reconciliation} status)
        (fail "Invalid Outbox result" {:error/type :outbox/result-status}))
      (when (and (= :committed status)
                 (or (nil? receipt)
                     (not= (:intent/id item) (:intent/id receipt))
                     (not= :succeeded (:status receipt))))
        (fail "Committed Outbox result requires its successful durable Receipt"
              {:error/type :outbox/receipt-mismatch :receipt/id receipt-id}))
      (result [(event :outbox/result-recorded
                      {:outbox/id id :status status :receipt/id receipt-id
                       :error (:error command)})]
              {:outbox/id id :status status}))

    :outbox/compensate
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          requested (:intent command)
          intent (when requested
                   (derive-and-validate-intent
                    state item
                    (require-entity state :generations (:generation/id item))
                    requested :outbox/compensate :outbox/compensation))]
      (when-not (contains? #{:committed :compensation-failed} (:status item))
        (fail "Outbox item cannot enter compensation"
              {:error/type :outbox/not-committed}))
      (result [(event :outbox/compensation-planned
                      {:outbox/id id
                       :compensation (or (:compensation command)
                                         (:compensation item))
                       :reason (:reason command)
                       :attempt (:attempt command)
                       :intent intent})]
              {:outbox/id id :status :compensating}))

    :outbox/begin-compensation
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          intent (derive-and-validate-intent
                  state item
                  (require-entity state :generations (:generation/id item))
                  (:intent command) :outbox/begin-compensation
                  :outbox/compensation)]
      (when-not (= :compensating (:status item))
        (fail "Outbox item is not compensating"
              {:error/type :outbox/not-compensating}))
      (when (:compensation-intent/id item)
        (fail "Outbox item already has a compensation Intent"
              {:error/type :outbox/compensation-intent-exists}))
      (result [(event :outbox/compensation-intent-created
                      {:outbox/id id :intent intent})]
              {:outbox/id id :intent/id (:intent/id intent)
               :status :compensating}))

    :outbox/compensation-result
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          status (:status command)
          receipt-id (:receipt/id command)
          receipt (get-in state [:receipts receipt-id])]
      (when-not (= :compensating (:status item))
        (fail "Outbox item is not compensating"
              {:error/type :outbox/not-compensating}))
      (when-not (contains? #{:compensated :compensation-failed} status)
        (fail "Invalid Outbox compensation result"
              {:error/type :outbox/compensation-result-status :status status}))
      (when (and (= :compensated status)
                 (or (nil? receipt)
                     (not= (:compensation-intent/id item) (:intent/id receipt))))
        (fail "Successful compensation requires its durable Receipt"
              {:error/type :outbox/compensation-receipt-mismatch
               :receipt/id receipt-id}))
      (result [(event :outbox/compensation-recorded
                      {:outbox/id id :status status
                       :receipt/id receipt-id :error (:error command)})]
              {:outbox/id id :status status}))

    (fail "Unknown Outbox command"
          {:error/type :kernel.outbox/unknown-command
           :command/type (:command/type command)})))

(defn evolve [state event]
  (case (:event/type event)
    :outbox/staged
    (let [item (:outbox event)]
      (-> state
          (update-in [:runs (:run/id item) :work/remaining]
                     #(max 0 (- (long (or % 0))
                                (long (or (:parent/work-consumed event) 0)))))
          (assoc-in [:outbox (:outbox/id item)] item)))

    :outbox/commit-begun
    (let [id (:outbox/id event)
          item (get-in state [:outbox id])
          intent (:intent event)
          bid (borrower-id :outbox-commit id)]
      (-> state
          (assoc-in [:outbox id :status] :committing)
          (assoc-in [:outbox id :work/remaining] 1)
          (assoc-in [:outbox id :intent/id] (:intent/id intent))
          (assoc-in [:intents (:intent/id intent)] intent)
          (assoc-in [:borrowers bid]
                    (shared/live-borrower
                     :outbox-commit id (update item :lease-ids set)
                     [:generation/id :activation/id :lease-ids] {}))))

    :outbox/discarded
    (-> state
        (assoc-in [:outbox (:outbox/id event) :status] :discarded)
        (assoc-in [:outbox (:outbox/id event) :discard-reason] (:reason event)))

    :outbox/result-recorded
    (let [id (:outbox/id event)
          status (:status event)
          intent-id (get-in state [:outbox id :intent/id])]
      (cond-> (-> state
                  (assoc-in [:outbox id :status] status)
                  (assoc-in [:outbox id :receipt/id] (:receipt/id event))
                  (assoc-in [:outbox id :error] (:error event)))
        (= :manual-reconciliation status)
        (assoc-in [:intents intent-id :status] :manual-reconciliation)

        (not= :manual-reconciliation status)
        (assoc-in [:borrowers (borrower-id :outbox-commit id) :status]
                  :released)))

    :outbox/compensation-planned
    (let [id (:outbox/id event)
          item (get-in state [:outbox id])
          intent (:intent event)
          bid (borrower-id :outbox-compensation id)]
      (cond-> (-> state
                  (assoc-in [:outbox id :status] :compensating)
                  (assoc-in [:outbox id :work/remaining] 1)
                  (assoc-in [:outbox id :compensation] (:compensation event))
                  (assoc-in [:outbox id :compensation-attempt] (:attempt event))
                  (assoc-in [:borrowers bid]
                            (shared/live-borrower
                             :outbox-compensation id (update item :lease-ids set)
                             [:generation/id :activation/id :lease-ids] {}))
                  (update :audit conj
                          {:audit/type :outbox/compensation
                           :outbox/id id :reason (:reason event)}))
        intent
        (assoc-in [:outbox id :compensation-intent/id] (:intent/id intent))

        intent
        (assoc-in [:intents (:intent/id intent)] intent)))

    :outbox/compensation-intent-created
    (let [id (:outbox/id event)
          intent (:intent event)]
      (-> state
          (assoc-in [:outbox id :compensation-intent/id] (:intent/id intent))
          (assoc-in [:intents (:intent/id intent)] intent)))

    :outbox/compensation-recorded
    (let [id (:outbox/id event)]
      (-> state
          (assoc-in [:outbox id :status] (:status event))
          (assoc-in [:outbox id :compensation-receipt/id] (:receipt/id event))
          (assoc-in [:outbox id :compensation-error] (:error event))
          (assoc-in [:borrowers (borrower-id :outbox-compensation id) :status]
                    :released)))

    (throw (ex-info "Unknown Outbox event"
                    {:error/type :kernel.outbox/unknown-event
                     :event/type (:event/type event)}))))

(defn invariant-errors [state]
  (vec
   (concat
    (for [[id item] (:outbox state)
          :let [borrower (get-in state [:borrowers
                                        (borrower-id :outbox-commit id)])]
          :when (or (and (or (= :committing (:status item))
                             (and (= :manual-reconciliation (:status item))
                                  (:intent/id item)))
                         (not= :live (:status borrower)))
                    (and (contains? #{:committed :failed} (:status item))
                         (= :live (:status borrower))))]
      {:invariant :outbox/commit-borrower :outbox/id id})
    (for [[id item] (:outbox state)
          :let [borrower (get-in state [:borrowers
                                        (borrower-id :outbox-compensation id)])]
          :when (or (and (= :compensating (:status item))
                         (not= :live (:status borrower)))
                    (and (contains? #{:compensated :compensation-failed
                                      :manual-reconciliation}
                                    (:status item))
                         (= :live (:status borrower))))]
      {:invariant :outbox/compensation-borrower :outbox/id id})
    (for [[id item] (:outbox state)
          :let [intent-id (:compensation-intent/id item)
                intent (get-in state [:intents intent-id])]
          :when (and intent-id
                     (or (nil? intent)
                         (not= (select-keys item
                                           [:generation/id :activation/id :domain])
                               (select-keys intent
                                           [:generation/id :activation/id :domain]))))]
      {:invariant :outbox/compensation-intent :outbox/id id
       :intent/id intent-id})
    (for [[id item] (:outbox state)
          :let [receipt-id (:compensation-receipt/id item)
                receipt (get-in state [:receipts receipt-id])]
          :when (and (= :compensated (:status item))
                     (or (nil? receipt)
                         (not= (:compensation-intent/id item)
                               (:intent/id receipt))))]
      {:invariant :outbox/compensation-receipt :outbox/id id
       :receipt/id receipt-id}))))
