(ns ca.jhuo.cordure.kernel.run-command
  "Run, Command, and Stream lifecycle plus result-delivery closure."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.kernel.generation :as generation]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [borrower-id event fail reject-workflow-control!
                     require-entity require-work-potential! result workflow-fields]]
            [ca.jhuo.cordure.progress-spec :as progress-spec]
            [clojure.set :as set]))

(defn result-obligation?
  ([state command]
   (result-obligation? state command (progress-spec/authority-view state)))
  ([state command authority-view]
   (let [recovery (get-in state [:recoveries (:late-recovery/id command)])
         cleanup-receipt?
         (contains? (:command-cleanup-intent-ids authority-view)
                    (:intent/id command))]
     (and (= :completed (:status command))
          (or (:result/target command) cleanup-receipt?)
          (nil? (:result/delivery command))
          (nil? (:result/manual command))
          (not (contains? #{:completed :manual-reconciliation}
                          (:status recovery)))))))

(defn decide [state command]
  (case (:command/type command)
    :run/begin
    (let [parent-run (when-let [parent (:parent command)]
                       (require-entity state :runs parent))
          domain (or (:domain parent-run) (:domain command) :production)
          generation-id (or (:generation/id parent-run)
                            (:generation/id command)
                            (:active-generation state))
          generation (require-entity state :generations generation-id)
          run-id (:run/id command)
          activation-id (or (:activation/id command)
                            (first (sort-by pr-str (:activation-ids generation))))]
      (reject-workflow-control! command :run/begin)
      (when (and parent-run (not= :running (:status parent-run)))
        (fail "Parent run is not running" {:error/type :run/parent-finished}))
      (when-not (if parent-run
                  (contains? #{:active :draining :retained :candidate :ready}
                             (:generation/status generation))
                  (case domain
                    :candidate (contains? #{:candidate :ready}
                                          (:generation/status generation))
                    :production (= :active (:generation/status generation))
                    false))
        (fail "Generation is not accepting new runs"
              {:error/type :run/generation-inactive :generation/id generation-id
               :domain domain}))
      (when (get-in state [:runs run-id])
        (fail "Run id already exists" {:error/type :run/duplicate :run/id run-id}))
      (when-not (contains? (:activation-ids generation) activation-id)
        (fail "Activation does not belong to generation"
              {:error/type :run/activation-mismatch}))
      (let [lease-ids (set (or (:lease-ids command) (:lease-ids generation)))]
        (when-not (set/subset? lease-ids (set (:lease-ids generation)))
          (fail "Run may only borrow Leases declared by its Generation"
                {:error/type :run/lease-manifest-mismatch
                 :requested lease-ids :declared (set (:lease-ids generation))}))
        (doseq [lease-id lease-ids]
          (when-not (= :ready (get-in state [:leases lease-id :state]))
            (fail "Run cannot borrow an unavailable lease"
                  {:error/type :run/lease-unavailable :lease/id lease-id})))
        (when-not (set/subset? (set (:root-ids command))
                               (generation/root-ids generation))
          (fail "Run may only pin Roots declared by its Generation"
                {:error/type :run/root-manifest-mismatch
                 :requested (set (:root-ids command))
                 :declared (generation/root-ids generation)}))
        (result [(event :run/begun
                        (merge
                         (workflow-fields :run)
                         {:run/id run-id
                          :request-key (:request-key command)
                          :entrypoint (:entrypoint command)
                          :metadata (:metadata command)
                          :domain domain
                          :generation/id generation-id
                          :activation/id activation-id
                          :fence (:fence generation)
                          :binding-snapshot (:binding-snapshot generation)
                          :lease-ids lease-ids
                          :root-ids (set (:root-ids command))
                          :parent (:parent command)
                          :deadline (:deadline command)
                          :timeout-policy (:timeout-policy command)
                          :on-unknown (:on-unknown command)
                          :workflow/type :run
                          :attempt 0}))]
                {:run/id run-id :generation/id generation-id
                 :activation/id activation-id :lease-ids lease-ids})))
    :run/complete
    (let [run-id (:run/id command)
          run (require-entity state :runs run-id)]
      (when-not (= :running (:status run))
        (fail "Run is not running" {:error/type :run/not-running}))
      (result [(event :run/completed {:run/id run-id :result (:result command)})]
              {:run/id run-id :status :completed}))
    :run/cancel
    (let [run-id (:run/id command)
          run (require-entity state :runs run-id)]
      (when-not (= :running (:status run))
        (fail "Run is not running" {:error/type :run/not-running}))
      (result [(event :run/cancelled {:run/id run-id :reason (:reason command)})]
              {:run/id run-id :status :cancelled}))
    :command/issue
    (let [run (require-entity state :runs (:run/id command))
          generation (require-entity state :generations (:generation/id run))
          command-record (:command command)
          target (:result/target command-record)
          child-budget (get-in shared/trusted-workflow-grammar [:command :work-budget])
          spawn-cost (inc child-budget)]
      (canonical/assert-edn! command-record :command)
      (reject-workflow-control! command-record :command/issue)
      (require-work-potential! run spawn-cost :command/issue)
      (when-not (= :running (:status run))
        (fail "Cannot issue command for a finished run"
              {:error/type :command/run-finished}))
      (when (= :revoked (:generation/status generation))
        (fail "Revoked generation cannot issue commands"
              {:error/type :command/revoked}))
      (when (get-in state [:commands (:command/id command-record)])
        (fail "Command id already exists" {:error/type :command/duplicate}))
      (when target
        (let [expected-id
              (canonical/content-id
               :command-result-delivery
               {:run/id (:run/id command)
                :command/id (:command/id command-record)
                :domain (:domain target)
                :writer/schema (:writer/schema target)
                :writer/fence (:writer/fence target)
                :intent/id (:intent/id command-record)
                :application/authority-id (:application/authority-id target)
                :application-log/id (:application-log/id target)
                :domain/registration-id (:domain/registration-id target)})]
          (when-not (and (= #{:domain :writer/schema :writer/fence :delivery/id
                              :intent/id :application/authority-id
                              :application-log/id :domain/registration-id}
                            (set (keys target)))
                         (some? (:domain target))
                         (some? (:writer/schema target))
                         (integer? (:writer/fence target))
                         (= (:intent/id command-record) (:intent/id target))
                         (every? some? ((juxt :application/authority-id
                                             :application-log/id
                                             :domain/registration-id) target))
                         (= expected-id (:delivery/id target)))
            (fail "Command result target is not an exact Kernel-owned preimage"
                  {:error/type :command/result-target
                   :command/id (:command/id command-record)}))))
      (when-not (set/subset? (set (:lease-ids command-record))
                             (set (:lease-ids run)))
        (fail "Command may only borrow Leases pinned by its Run"
              {:error/type :command/lease-snapshot-mismatch}))
      (when-not (set/subset? (set (:root-ids command-record))
                             (set (:root-ids run)))
        (fail "Command may only borrow Roots pinned by its Run"
              {:error/type :command/root-snapshot-mismatch}))
      (result [(event :command/issued
                      {:parent/work-consumed spawn-cost
                       :command (merge command-record
                                       (workflow-fields :command)
                                       {:run/id (:run/id command)
                                        :generation/id (:generation/id run)
                                        :activation/id (:activation/id run)
                                        :fence (:fence run)
                                        :binding-snapshot (:binding-snapshot run)
                                        :lease-ids (set (:lease-ids command-record))
                                        :root-ids (set (:root-ids command-record))
                                        :status :pending
                                        :workflow/type :command
                                        :attempt 0})})]
              {:command/id (:command/id command-record) :status :pending}))
    :command/complete
    (let [id (:command/id command)
          command-record (require-entity state :commands id)]
      (when-not (contains? #{:pending :dispatched} (:status command-record))
        (fail "Command is not pending" {:error/type :command/not-pending}))
      (result [(event :command/completed
                      {:command/id id :result (:result command)})]
              {:command/id id :status :completed}))
    :command/cancel
    (let [id (:command/id command)
          command-record (require-entity state :commands id)]
      (when-not (contains? #{:pending :dispatched} (:status command-record))
        (fail "Command is not cancellable" {:error/type :command/not-pending}))
      (result [(event :command/cancelled
                      {:command/id id :reason (:reason command)})]
              {:command/id id :status :cancelled}))
    :command/manual
    (let [id (:command/id command)
          command-record (require-entity state :commands id)]
      (when-not (contains? #{:pending :dispatched} (:status command-record))
        (fail "Command is not awaiting recovery"
              {:error/type :command/not-pending}))
      (result [(event :command/manual
                      {:command/id id :reason (:reason command)
                       :evidence (:evidence command)
                       :allowed-actions (set (:allowed-actions command))})]
              {:command/id id :status :manual-reconciliation}))
    :stream/open
    (let [run (require-entity state :runs (:run/id command))
          stream (:stream command)]
      (when-not (= :running (:status run))
        (fail "Cannot open stream for a finished run"
              {:error/type :stream/run-finished}))
      (when (get-in state [:streams (:stream/id stream)])
        (fail "Stream id already exists" {:error/type :stream/duplicate}))
      (when-not (set/subset? (set (:lease-ids stream)) (set (:lease-ids run)))
        (fail "Stream may only borrow Leases pinned by its Run"
              {:error/type :stream/lease-snapshot-mismatch}))
      (when-not (set/subset? (set (:root-ids stream)) (set (:root-ids run)))
        (fail "Stream may only borrow Roots pinned by its Run"
              {:error/type :stream/root-snapshot-mismatch}))
      (result [(event :stream/opened
                      {:stream (merge stream
                                      {:run/id (:run/id command)
                                       :generation/id (:generation/id run)
                                       :activation/id (:activation/id run)
                                       :fence (:fence run)
                                       :binding-snapshot (:binding-snapshot run)
                                       :lease-ids (set (:lease-ids stream))
                                       :root-ids (set (:root-ids stream))
                                       :status :open})})]
              {:stream/id (:stream/id stream) :status :open}))
    :stream/close
    (let [id (:stream/id command)
          stream (require-entity state :streams id)]
      (when-not (= :open (:status stream))
        (fail "Stream is not open" {:error/type :stream/not-open}))
      (result [(event :stream/closed {:stream/id id :reason (:reason command)})]
              {:stream/id id :status :closed}))
    (fail "Unknown Run/Command/Stream command"
          {:error/type :kernel/unknown-command
           :command/type (:command/type command)})))

(defn- evolve-borrower-terminal
  [state event table id-key borrower-type status detail-key]
  (let [id (get event id-key)]
    (-> state
        (assoc-in [table id :status] status)
        (assoc-in [table id detail-key] (get event detail-key))
        (assoc-in [:borrowers (borrower-id borrower-type id) :status] :released))))

(defn evolve [state event]
  (case (:event/type event)
    :run/begun
    (let [run-id (:run/id event)
          bid (borrower-id :run run-id)
          run (-> event (dissoc :event/type) (assoc :status :running))]
      (-> state
          (assoc-in [:runs run-id] run)
          (assoc-in [:borrowers bid]
                    (shared/live-borrower
                     :run run-id event
                     [:generation/id :activation/id :lease-ids :root-ids]
                     {:parent (:parent event)}))))
    :run/completed
    (evolve-borrower-terminal state event :runs :run/id :run :completed :result)
    :run/cancelled
    (evolve-borrower-terminal state event :runs :run/id :run :cancelled :reason)
    :command/issued
    (let [record (:command event)
          id (:command/id record)
          bid (borrower-id :command id)]
      (-> state
          (update-in [:runs (:run/id record) :work/remaining]
                     #(max 0 (- (long (or % 0))
                                (long (or (:parent/work-consumed event) 0)))))
          (assoc-in [:commands id] record)
          (assoc-in [:borrowers bid]
                    (shared/live-borrower
                     :command id record
                     [:generation/id :activation/id :lease-ids :root-ids]
                     {:parent (borrower-id :run (:run/id record))}))))
    :command/completed
    (let [id (:command/id event)
          completed (-> (get-in state [:commands id])
                        (assoc :status :completed :result (:result event)))]
      (cond-> (-> state
                  (assoc-in [:commands id :status] :completed)
                  (assoc-in [:commands id :result] (:result event)))
        (not (result-obligation? state completed))
        (assoc-in [:borrowers (borrower-id :command id) :status] :released)))
    :command/cancelled
    (evolve-borrower-terminal state event :commands :command/id
                              :command :cancelled :reason)
    :command/manual
    (let [id (:command/id event)]
      (-> state
          (assoc-in [:commands id :status] :manual-reconciliation)
          (assoc-in [:commands id :manual]
                    {:reason (:reason event)
                     :evidence (:evidence event)
                     :allowed-actions (:allowed-actions event)})))
    :stream/opened
    (let [record (:stream event)
          id (:stream/id record)
          bid (borrower-id :stream id)]
      (-> state
          (assoc-in [:streams id] record)
          (assoc-in [:borrowers bid]
                    (shared/live-borrower
                     :stream id record
                     [:generation/id :activation/id :lease-ids :root-ids]
                     {:parent (borrower-id :run (:run/id record))}))))
    :stream/closed
    (evolve-borrower-terminal state event :streams :stream/id
                              :stream :closed :reason)
    (fail "Unknown Run/Command/Stream event"
          {:error/type :kernel/unknown-event :event/type (:event/type event)})))
