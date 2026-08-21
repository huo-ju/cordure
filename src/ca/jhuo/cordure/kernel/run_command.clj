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
(def ^:private application-effect-receipt-keys
  #{:application-effect-receipt/id :application/authority-id
    :application-log/id :domain/registration-id :domain :delivery/id
    :input/event-id :input/offset :previous-root :next-root
    :writer/schema :writer/fence})
(def ^:private effect-authority-fields
  [:application/authority-id :application-log/id :domain/registration-id
   :domain :delivery/id :writer/schema :writer/fence])
(defn- effect-evidence-valid? [target reservation evidence receipt-id]
  (and target reservation (map? evidence)
       (= application-effect-receipt-keys (set (keys evidence)))
       (= (:application-effect-receipt/id evidence)
          (canonical/content-id :application-effect-receipt
                                (dissoc evidence :application-effect-receipt/id)))
       (= (select-keys target effect-authority-fields)
          (select-keys evidence effect-authority-fields))
       (= (:delivery/id reservation) (:delivery/id evidence))
       (= (:receipt/id reservation) receipt-id)))
(defn- decide-delivery-reserve [state command]
  (let [id (:command/id command)
        record (require-entity state :commands id)
        target (:result/target record)
        receipt-id (:receipt/id command)
        receipt (get-in state [:receipts receipt-id])
        delivery-id (:delivery/id command)]
    (when-not (and (= :completed (:status record))
                   (:application/trusted-boundary? command)
                   target
                   (= delivery-id (:delivery/id target))
                   (= (:application/authority-id command)
                      (:application/authority-id target))
                   (contains? (:trusted-receipt-ids state) receipt-id)
                   (= (:intent/id record) (:intent/id receipt)))
      (fail "Command result reservation lacks trusted target authority or Receipt"
            {:error/type :command/result-delivery-provenance
             :command/id id :receipt/id receipt-id :delivery/id delivery-id}))
    (let [reservation {:delivery/id delivery-id :receipt/id receipt-id
                       :application/authority-id (:application/authority-id target)}]
      (cond
        (:result/delivery record)
        (result [] {:command/id id :status :delivered :duplicate? true})
        (:result/manual record)
        (result [] {:command/id id :status :manual-reconciliation :duplicate? true})
        (:result/delivery-reservation record)
        (do
          (when-not (= reservation (:result/delivery-reservation record))
            (fail "Command result reservation is owned by another authority"
                  {:error/type :command/result-delivery-conflict
                   :command/id id :prior (:result/delivery-reservation record)}))
          (result [] {:command/id id :status :reserved :duplicate? true}))
        :else
        (result [(event :command/result-delivery-reserved
                        (assoc reservation :command/id id))]
                {:command/id id :status :reserved :duplicate? false})))))
(defn- decide-delivered [state command]
  (let [id (:command/id command)
        record (require-entity state :commands id)
        target (:result/target record)
        reservation (:result/delivery-reservation record)
        evidence (:application/effect-receipt command)]
    (when-not (and (= :completed (:status record))
                   (:application/trusted-boundary? command)
                   (effect-evidence-valid? target reservation evidence
                                           (:receipt/id command)))
      (fail "Command result terminal evidence does not close its reservation"
            {:error/type :command/result-delivery-evidence :command/id id}))
    (if-let [prior (:result/delivery record)]
      (do
        (when-not (= (:application-effect-receipt/id evidence)
                     (:application-effect-receipt/id prior))
          (fail "Command result was delivered under another effect Receipt"
                {:error/type :command/result-delivery-conflict
                 :command/id id :prior prior}))
        (result [] {:command/id id :status :delivered :duplicate? true}))
      (result [(event :command/result-delivered
                      {:command/id id :delivery/id (:delivery/id evidence)
                       :receipt/id (:receipt/id command)
                       :application/effect-receipt evidence})]
              {:command/id id :status :delivered :duplicate? false}))))
(defn- decide-result-manual [state command]
  (let [id (:command/id command)
        record (require-entity state :commands id)]
    (when-not (and (:application/trusted-boundary? command)
                   (result-obligation? state record))
      (fail "Command result Manual lacks a live trusted obligation"
            {:error/type :command/result-manual-authority :command/id id}))
    (result [(event :command/result-manual
                    {:command/id id :reason (:reason command)
                     :evidence (:evidence command)})]
            {:command/id id :status :manual-reconciliation})))
(defn late-result? [state command]
  (let [run (get-in state [:runs (:run/id command)])
        generation (get-in state [:generations (:generation/id command)])]
    (and (= :completed (:status command))
         (nil? (:result/delivery command))
         run
         (or (not= :running (:status run))
             (= :revoked (:generation/status generation))))))
(def ^:private result-target-keys
  #{:domain :writer/schema :writer/fence :delivery/id :intent/id
    :application/authority-id :application-log/id :domain/registration-id})
(defn- result-target-valid? [run-id command target]
  (let [semantic (merge {:run/id run-id :command/id (:command/id command)
                         :intent/id (:intent/id command)}
                        (select-keys target [:domain :writer/schema :writer/fence
                                             :application/authority-id
                                             :application-log/id
                                             :domain/registration-id]))]
    (and (= result-target-keys (set (keys target)))
         (some? (:domain target)) (some? (:writer/schema target))
         (integer? (:writer/fence target))
         (= (:intent/id command) (:intent/id target))
         (every? some? ((juxt :application/authority-id :application-log/id
                              :domain/registration-id) target))
         (= (canonical/content-id :command-result-delivery semantic)
            (:delivery/id target)))))
(defn- decide-terminal
  [state command table id-key allowed message error-type event-type detail-key status]
  (let [id (get command id-key)
        record (require-entity state table id)]
    (when-not (contains? allowed (:status record))
      (fail message {:error/type error-type}))
    (result [(event event-type {id-key id detail-key (get command detail-key)})]
            {id-key id :status status})))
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
    (decide-terminal state command :runs :run/id #{:running}
                     "Run is not running" :run/not-running
                     :run/completed :result :completed)
    :run/cancel
    (decide-terminal state command :runs :run/id #{:running}
                     "Run is not running" :run/not-running
                     :run/cancelled :reason :cancelled)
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
      (when (and target
                 (not (result-target-valid? (:run/id command)
                                            command-record target)))
        (fail "Command result target is not an exact Kernel-owned preimage"
              {:error/type :command/result-target
               :command/id (:command/id command-record)}))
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
                                       (select-keys run
                                                    [:generation/id :activation/id
                                                     :fence :binding-snapshot])
                                       {:run/id (:run/id command)
                                        :lease-ids (set (:lease-ids command-record))
                                        :root-ids (set (:root-ids command-record))
                                        :status :pending
                                        :workflow/type :command
                                        :attempt 0})})]
              {:command/id (:command/id command-record) :status :pending}))
    :command/complete
    (decide-terminal state command :commands :command/id #{:pending :dispatched}
                     "Command is not pending" :command/not-pending
                     :command/completed :result :completed)
    :command/cancel
    (decide-terminal state command :commands :command/id #{:pending :dispatched}
                     "Command is not cancellable" :command/not-pending
                     :command/cancelled :reason :cancelled)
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
                                      (select-keys run
                                                   [:generation/id :activation/id
                                                    :fence :binding-snapshot])
                                      {:run/id (:run/id command)
                                       :lease-ids (set (:lease-ids stream))
                                       :root-ids (set (:root-ids stream))
                                       :status :open})})]
              {:stream/id (:stream/id stream) :status :open}))
    :stream/close
    (decide-terminal state command :streams :stream/id #{:open}
                     "Stream is not open" :stream/not-open
                     :stream/closed :reason :closed)
    :command/result-delivery-reserve (decide-delivery-reserve state command)
    :command/result-delivered (decide-delivered state command)
    :command/result-manual (decide-result-manual state command)))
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
    :command/result-delivery-reserved
    (assoc-in state
              [:commands (:command/id event) :result/delivery-reservation]
              (select-keys event [:delivery/id :receipt/id
                                  :application/authority-id]))
    :command/result-delivered
    (let [id (:command/id event)]
      (-> state
          (assoc-in [:commands id :result/delivery]
                    {:delivery/id (:delivery/id event)
                     :receipt/id (:receipt/id event)
                     :application-effect-receipt/id
                     (get-in event [:application/effect-receipt
                                    :application-effect-receipt/id])
                     :application/effect-receipt (:application/effect-receipt event)})
          (assoc-in [:borrowers (borrower-id :command id) :status] :released)))
    :command/result-manual
    (let [id (:command/id event)]
      (-> state
          (assoc-in [:commands id :result/manual]
                    {:reason (:reason event) :evidence (:evidence event)})
          (assoc-in [:borrowers (borrower-id :command id) :status] :released)))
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
                              :stream :closed :reason)))
(defn evolve-command-timeout [state event]
  (let [id (:id event)
        policy (:timeout-policy event)
        result-obligation? (result-obligation? state (get-in state [:commands id]))
        unknown? (= :dispatched (get-in state [:commands id :status]))
        manual? (or unknown? result-obligation? (= :manual-reconciliation policy))
        terminal (case policy :cancel :cancelled :revoke :revoked
                       :manual-reconciliation)]
    (cond-> (-> state
                (assoc-in [:commands id :status]
                          (if manual? :manual-reconciliation terminal))
                (assoc-in [:commands id :timeout] (shared/timeout-evidence event)))
      result-obligation?
      (assoc-in [:commands id :result/manual]
                {:reason (:reason event)
                 :evidence {:source :progress/timeout :now (:now event)}})
      (or result-obligation? (not manual?))
      (assoc-in [:borrowers (borrower-id :command id) :status] :released))))
(defn- child-run-errors [run child check-roots?]
  (cond-> []
    (nil? run) (conj :run-missing)
    (not= [(:generation/id child) (:activation/id child)]
          [(:generation/id run) (:activation/id run)]) (conj :authority)
    (not (set/subset? (set (:lease-ids child)) (set (:lease-ids run))))
    (conj :lease-snapshot)
    (and check-roots?
         (not (set/subset? (set (:root-ids child)) (set (:root-ids run)))))
    (conj :root-snapshot)))
(defn invariant-errors [state]
  (vec
   (concat
    (for [[id command] (:commands state)
          :let [delivery (:result/delivery command)
                target (:result/target command)
                reservation (:result/delivery-reservation command)
                effect-receipt (:application/effect-receipt delivery)
                receipt (get-in state [:receipts (:receipt/id delivery)])]
          :when (and delivery
                     (or (nil? target)
                         (nil? reservation)
                         (not (effect-evidence-valid?
                               target reservation effect-receipt
                               (:receipt/id delivery)))
                         (not (contains? (:trusted-receipt-ids state)
                                         (:receipt/id delivery)))
                         (not= (:intent/id command) (:intent/id receipt))
                         (not= (:application-effect-receipt/id effect-receipt)
                               (:application-effect-receipt/id delivery))))]
      {:invariant :command/result-delivery-closure
       :command/id id :delivery delivery :target target})
    (for [[command-id command] (:commands state)
          :let [recovery-id (:late-recovery/id command)
                recovery (get-in state [:recoveries recovery-id])]
          :when (and recovery-id
                     (or (nil? recovery)
                         (not= {:parent/type :late-command
                                :parent/id command-id
                                :run/id (:run/id command)}
                               (:parent recovery))
                         (not= (:generation/id command) (:generation/id recovery))
                         (not= (:activation/id command) (:activation/id recovery))
                         (some #(not= (:intent/id command) (:intent/id %))
                               (vals (:recovery/tokens recovery)))))]
      {:invariant :command/late-recovery-closure
       :command/id command-id :recovery/id recovery-id})
    (for [[id run] (:runs state)
          :when (not= (:generation/id run)
                      (get-in state [:borrowers (borrower-id :run id)
                                     :generation/id]))]
      {:invariant :run/version-pinning :run/id id})
    (for [[id run] (:runs state)
          :let [generation-record
                (get-in state [:generations (:generation/id run)])]
          :when (or (nil? generation-record)
                    (not= (:generation/id run)
                          (get-in state [:activations (:activation/id run)
                                         :generation/id]))
                    (not (set/subset? (set (:lease-ids run))
                                      (set (:lease-ids generation-record))))
                    (not (set/subset? (set (:root-ids run))
                                      (generation/root-ids generation-record)))
                    (and (:build/id generation-record)
                         (not= (:binding-snapshot run)
                               (:binding-snapshot generation-record))))]
      {:invariant :run/manifest-closure :run/id id})
    (for [[id command] (:commands state)
          :let [run (get-in state [:runs (:run/id command)])]
          :when (seq (child-run-errors run command true))]
      {:invariant :command/run-closure :command/id id})
    (for [[id stream] (:streams state)
          :let [run (get-in state [:runs (:run/id stream)])]
          :when (seq (child-run-errors run stream false))]
      {:invariant :stream/run-closure :stream/id id}))))
