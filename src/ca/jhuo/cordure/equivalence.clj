(ns ca.jhuo.cordure.equivalence
  "Pure v0.6 canonical-build and observable projections."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.fold :as fold]
            [ca.jhuo.cordure.module-seam :as module-seam]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.provider :as provider]))

(def equivalence-contract-id :cordure/equivalence-v0.6)

(def empty-effect-observable
  {:roots {} :intents {} :receipts {} :leases {} :processes {}
   :process-task-history []
   :authority {:grants {} :intent-borrowers {}
               :effect-receipt-owners {}
               :consumed-acquisition-receipts {}}
   :manual {:generations #{} :commands #{} :intents #{} :recoveries #{}
            :outbox #{} :generation-releases #{}}
   :boundary-observations {}})

(def effect-event-schema
  "Auditable inventory of durable event kinds that can change the v0.6 effect
   observable. Adding an effectful event requires an explicit fold branch and
   a differential test. Generation terminal events share the independently
   implemented authority-terminalization rule below."
  {:generation #{:generation/staged :generation/failed :generation/ready
                 :generation/activated :generation/retained
                 :generation/draining :generation/revoked
                 :generation/release-planned
                 :generation/release-finalized
                 :generation/release-blocked
                 :generation/release-retry-planned
                 :generation/release-confirmed :generation/released}
   :command #{:command/issued :command/completed :command/cancelled
              :command/manual :command/result-delivery-reserve
              :command/result-delivered :command/result-manual}
   :authority #{:grant/registered :intent/created :intent/dispatched
                :intent/manual :receipt/recorded :effect-receipt/claimed}
   :lease #{:lease/acquired :lease/owner-attached :lease/owner-detached
            :lease/readiness-recorded :lease/release-planned
            :lease/release-result :lease/released :lease/health-changed}
   :process #{:process/registered :process/start-reserved
              :process/status-changed :process/task-begun
              :process/task-completed :process/task-cancelled}
   :recovery #{:recovery/planned :recovery/step-reserved
               :recovery/step-recorded :recovery/manual
               :recovery/completed}
   :outbox #{:outbox/staged :outbox/commit-begun :outbox/discarded
             :outbox/result-recorded :outbox/compensation-planned
             :outbox/compensation-intent-created
             :outbox/compensation-recorded}
   :progress #{:progress/timed-out}})

(defn- edn-compare [left right]
  (compare (pr-str (canonical/canonical-value left))
           (pr-str (canonical/canonical-value right))))

(defn- ordered-map [entries]
  (into (sorted-map-by edn-compare) entries))

(defn- ordered-set [entries]
  (into (sorted-set-by edn-compare) entries))

(defn- manual-record? [record]
  (or (= :manual-reconciliation (:status record))
      (= :manual-reconciliation (:generation/status record))))

(defn- terminalize-generation-authority
  "Independent transcription of the Generation terminal-event effect schema.
   This intentionally does not call Kernel helpers."
  [state generation-id]
  (let [state (reduce-kv
               (fn [result grant-id grant]
                 (if (and (= generation-id (:generation/id grant))
                          (= :active (:status grant)))
                   (assoc-in result [:grants grant-id :status] :revoked)
                   result))
               state (:grants state))]
    (reduce-kv
     (fn [result intent-id intent]
       (if (and (= generation-id (:generation/id intent))
                (contains? #{:pending :dispatched} (:status intent)))
         (let [dispatched? (= :dispatched (:status intent))]
           (cond-> (assoc-in result [:intents intent-id :status]
                             (if dispatched? :manual-reconciliation :cancelled))
             (and (not dispatched?)
                  (get-in result [:borrowers [:intent intent-id]]))
             (assoc-in [:borrowers [:intent intent-id] :status] :released)))
         result))
     state (:intents state))))

(defn- fold-effect-event
  "Independent event-spec interpreter for the v0.6 effect schema. It only
   reconstructs fields exposed by `kernel-effect-observable`; it never calls
   Kernel/evolve or reads a Kernel State."
  [state event]
  (case (:event/type event)
    :generation/staged
    (let [generation (:generation event)
          id (:generation/id generation)]
      (reduce (fn [s lease-id]
                (update-in s [:leases lease-id :owner-generations]
                           (fnil conj #{}) id))
              (assoc-in state [:generations id] generation)
              (:lease-ids generation)))
    :generation/failed
    (-> (terminalize-generation-authority state (:generation/id event))
        (assoc-in [:generations (:generation/id event) :generation/status] :failed)
        (assoc-in [:generations (:generation/id event) :failure] (:reason event)))
    :generation/ready
    (assoc-in state [:generations (:generation/id event) :generation/status] :ready)
    :generation/activated
    (let [new (:new-generation event)
          previous (:previous-generation event)]
      (cond-> (-> (reduce-kv
                   (fn [s grant-id grant]
                     (if (and (= new (:generation/id grant))
                              (= :active (:status grant)))
                       (assoc-in s [:grants grant-id :status] :revoked)
                       s))
                   state (:grants state))
                  (assoc :active-generation new)
                  (assoc-in [:generations new :generation/status] :active))
        (and previous (not= previous new))
        (assoc-in [:generations previous :generation/status] :draining)))
    :generation/retained
    (assoc-in state [:generations (:generation/id event) :generation/status] :retained)
    :generation/draining
    (let [id (:generation/id event)]
      (cond-> (assoc-in state [:generations id :generation/status] :draining)
        (= id (:active-generation state))
        (assoc :active-generation nil)))
    :generation/revoked
    (let [id (:generation/id event)]
      (cond-> (-> (terminalize-generation-authority state id)
                  (assoc-in [:generations id :generation/status] :revoked))
        (= id (:active-generation state))
        (assoc :active-generation nil)))
    :generation/release-planned
    (let [id (:generation/id event)
          workflow (:workflow event)]
      (-> (reduce-kv
           (fn [s lease-id obligation]
             (case (:mode obligation)
               :shared (update-in s [:leases lease-id :owner-generations] disj id)
               :virtual (-> s
                            (update-in [:leases lease-id :owner-generations] disj id)
                            (assoc-in [:leases lease-id :state] :released))
               s))
           state (:obligations workflow))
          (assoc-in [:generations id :generation/status] :release-planned)
          (assoc-in [:generation-releases id] workflow)))
    :generation/release-finalized
    (let [id (:generation/id event)
          status (:status event)
          workflow (get-in state [:generation-releases id])
          manual-ids (set (:manual-lease-ids event))]
      (-> (reduce-kv
           (fn [s lease-id obligation]
             (if (and (= :physical (:mode obligation))
                      (not (contains? manual-ids lease-id)))
               (-> s
                   (update-in [:leases lease-id :owner-generations] disj id)
                   (assoc-in [:leases lease-id :state] :released))
               s))
           state (:obligations workflow))
          (terminalize-generation-authority id)
          (assoc-in [:generations id :generation/status] status)
          (assoc-in [:generation-releases id :status]
                    (if (= :released status) :completed :manual-reconciliation))
          (assoc-in [:generation-releases id :reason] (:reason event))))
    :generation/release-blocked
    (let [id (:generation/id event)
          failed-lease (:lease/id event)
          workflow (get-in state [:generation-releases id])
          order (:lease-order workflow)
          after-failure (set (rest (drop-while #(not= failed-lease %) order)))
          blocked
          (reduce
           (fn [s lease-id]
             (let [obligation (get-in s [:generation-releases id
                                         :obligations lease-id])]
               (if (and (= :physical (:mode obligation))
                        (not= :completed (:status obligation)))
                 (cond-> (assoc-in s [:generation-releases id :obligations
                                      lease-id :status]
                                   (if (= lease-id failed-lease)
                                     :failed :blocked))
                   (contains? after-failure lease-id)
                   (assoc-in [:leases lease-id :state] :release-blocked))
                 s)))
           state order)]
      (-> (terminalize-generation-authority blocked id)
          (assoc-in [:generations id :generation/status] :manual-reconciliation)
          (assoc-in [:generation-releases id :status] :manual-reconciliation)
          (assoc-in [:generation-releases id :reason] (:reason event))
          (assoc-in [:generation-releases id :failed-lease/id] failed-lease)))

    :generation/released
    (let [id (:generation/id event)]
      (reduce (fn [s lease-id]
                (update-in s [:leases lease-id :owner-generations] disj id))
              (-> (terminalize-generation-authority state id)
                  (assoc-in [:generations id :generation/status] :released))
              (get-in state [:generations id :lease-ids])))
    :generation/release-retry-planned
    (let [id (:generation/id event)]
      (-> (reduce-kv
           (fn [s lease-id intent]
             (let [old-id (get-in s [:generation-releases id :obligations
                                     lease-id :intent/id])]
               (cond-> (-> s
                           (assoc-in [:intents (:intent/id intent)] intent)
                           (assoc-in [:leases lease-id :state] :releasing)
                           (assoc-in [:leases lease-id :release-intent/id]
                                     (:intent/id intent))
                           (assoc-in [:generation-releases id :obligations lease-id
                                      :status] :pending)
                           (assoc-in [:generation-releases id :obligations lease-id
                                      :intent/id] (:intent/id intent))
                           (assoc-in [:generation-releases id :obligations lease-id
                                      :intent] intent))
                 old-id (assoc-in [:intents old-id :superseded-by]
                                  (:intent/id intent)))))
           state (:intents event))
          (assoc-in [:generations id :generation/status] :release-planned)
          (assoc-in [:generation-releases id :status] :in-progress)
          (assoc-in [:generation-releases id :attempt] (:attempt event))
          (assoc-in [:generation-releases id :retry/remaining]
                    (:retry/remaining event))))
    :generation/release-confirmed
    (let [id (:generation/id event) lease-id (:lease/id event)]
      (-> state
          (assoc-in [:generation-releases id :obligations lease-id :status]
                    :completed)
          (assoc-in [:generation-releases id :obligations lease-id
                     :manual-observation] (:observation event))
          (update-in [:leases lease-id :owner-generations] disj id)
          (assoc-in [:leases lease-id :external-ref] nil)
          (assoc-in [:leases lease-id :state] :released)))

    :command/issued
    (assoc-in state [:commands (get-in event [:command :command/id])] (:command event))
    :command/completed
    (assoc-in state [:commands (:command/id event) :status] :completed)
    :command/cancelled
    (assoc-in state [:commands (:command/id event) :status] :cancelled)
    :command/result-delivery-reserved
    (assoc-in state [:commands (:command/id event) :result/delivery-reservation]
              (select-keys event [:delivery/id :receipt/id
                                  :application/authority-id]))
    :command/result-delivered
    (assoc-in state [:commands (:command/id event) :result/delivery]
              {:delivery/id (:delivery/id event)
               :receipt/id (:receipt/id event)
               :application-effect-receipt/id
               (get-in event [:application/effect-receipt
                              :application-effect-receipt/id])
               :application/effect-receipt
               (:application/effect-receipt event)})
    :command/result-manual
    (assoc-in state [:commands (:command/id event) :result/manual]
              {:reason (:reason event) :evidence (:evidence event)})
    :command/manual
    (assoc-in state [:commands (:command/id event) :status] :manual-reconciliation)

    :intent/created
    (let [intent (:intent event)
          id (:intent/id intent)]
      (-> state
          (assoc-in [:intents id] intent)
          (assoc-in [:borrowers [:intent id]]
                    {:borrower/id [:intent id]
                     :borrower/type :intent
                     :generation/id (:generation/id intent)
                     :activation/id (:activation/id intent)
                     :lease-ids (set (:lease-ids intent))
                     :root-ids (set (:root-ids intent))
                     :parent (:parent-borrower/id intent)
                     :status :live})))
    :intent/dispatched
    (assoc-in state [:intents (:intent/id event) :status] :dispatched)
    :intent/manual
    (let [intent-id (:intent/id event)]
      (cond-> (-> state
                  (assoc-in [:intents intent-id :status]
                            :manual-reconciliation)
                  (assoc-in [:intents intent-id :manual]
                            {:reason (:reason event) :evidence (:evidence event)
                             :allowed-actions (:allowed-actions event)}))
        (= :lease/release (get-in state [:intents intent-id :intent/kind]))
        (assoc-in [:leases (get-in state [:intents intent-id :lease/id]) :state]
                  :orphaned)))
    :receipt/recorded
    (let [receipt (:receipt event)]
      (cond-> (-> state
          (assoc-in [:receipts (:receipt/id receipt)] receipt)
          (assoc-in [:intents (:intent/id receipt) :status] (:status receipt)))
        (get-in state [:borrowers [:intent (:intent/id receipt)]])
        (assoc-in [:borrowers [:intent (:intent/id receipt)] :status] :released)))
    :effect-receipt/claimed
    (assoc-in state [:effect-receipt-owners (:receipt/id event)] (:owner event))

    :grant/registered
    (assoc-in state [:grants (get-in event [:grant :grant/id])] (:grant event))

    :lease/acquired
    (let [lease (:lease event)
          lease-id (:lease/id lease)
          receipt-id (get-in lease [:acquisition/provenance :receipt/id])]
      (cond-> (assoc-in state [:leases lease-id] lease)
        receipt-id
        (assoc-in [:consumed-acquisition-receipts receipt-id] lease-id)
        receipt-id
        (assoc-in [:effect-receipt-owners receipt-id]
                  {:owner/type :lease :owner/id lease-id})))
    :lease/owner-attached
    (update-in state [:leases (:lease/id event) :owner-generations]
               (fnil conj #{}) (:generation/id event))
    :lease/owner-detached
    (update-in state [:leases (:lease/id event) :owner-generations]
               disj (:generation/id event))
    :lease/readiness-recorded
    (assoc-in state [:leases (:lease/id event) :readiness/receipt] (:receipt event))
    :lease/release-planned
    (-> state
        (assoc-in [:intents (get-in event [:intent :intent/id])] (:intent event))
        (assoc-in [:leases (:lease/id event) :state] :releasing)
        (assoc-in [:leases (:lease/id event) :release/attempt] (:attempt event))
        (assoc-in [:leases (:lease/id event) :release/attempted-at]
                  (:attempted-at event))
        (assoc-in [:leases (:lease/id event) :deadline] (:deadline event))
        (assoc-in [:leases (:lease/id event) :timeout-policy] (:timeout-policy event))
        (assoc-in [:leases (:lease/id event) :on-unknown] (:on-unknown event))
        (assoc-in [:leases (:lease/id event) :release-intent/id]
                  (get-in event [:intent :intent/id])))
    :lease/release-result
    (let [lease-id (:lease/id event)
          generation-release-id
          (get-in state [:intents (:intent/id event) :generation-release/id])
          owners (get-in state [:leases lease-id :owner-generations])]
      (if (= :succeeded (:status event))
        (cond-> (-> state
                    (assoc-in [:leases lease-id :state]
                              (if (seq owners) :release-succeeded :released))
                    (assoc-in [:leases lease-id :release-receipt/id]
                              (:receipt/id event))
                    (assoc-in [:leases lease-id :external-ref] nil)
                    (assoc-in [:leases lease-id :error] nil))
          generation-release-id
          (assoc-in [:generation-releases generation-release-id
                     :obligations lease-id :status] :completed)
          generation-release-id
          (update-in [:generation-releases generation-release-id :work/remaining]
                     #(max 1 (dec (long (or % 1))))))
        (cond-> (-> state
                    (assoc-in [:leases lease-id :state] :release-failed)
                    (assoc-in [:leases lease-id :release-receipt/id]
                              (:receipt/id event))
                    (assoc-in [:leases lease-id :error] (:error event)))
          generation-release-id
          (assoc-in [:generation-releases generation-release-id
                     :obligations lease-id :status] :failed))))
    :lease/released
    (assoc-in state [:leases (:lease/id event) :state] :released)
    :lease/health-changed
    (-> state
        (assoc-in [:leases (:lease/id event) :state] (:to event))
        (assoc-in [:leases (:lease/id event) :error] (:reason event)))

    :process/registered
    (let [process (:process event)
          id (:process/id process)]
      (-> state
          (assoc-in [:processes id]
                    (-> process
                        (assoc :in-flight #{} :task-ids #{})))
          (assoc-in [:borrowers [:process id]]
                    {:borrower/id [:process id] :borrower/type :process
                     :generation/id (:generation/id process)
                     :activation/id (:activation/id process)
                     :lease-ids (set (:lease-ids process))
                     :root-ids (set (:root-ids process))
                     :parent (:parent process) :status :live})))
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
        (update-in [:processes id] merge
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
        (assoc-in [:borrowers [:process id] :status] :released)))
    :process/task-begun
    (let [process-id (:process/id event)
          task-id (:task/id event)]
      (when-not (and (get-in state [:processes process-id])
                     (not (contains? (get-in state
                                              [:processes process-id :task-ids]
                                              #{})
                                     task-id)))
        (throw (ex-info "Invalid Process task begin trace"
                        {:error/type :equivalence/invalid-process-task-trace
                         :event event})))
      (-> state
          (update-in [:processes process-id :in-flight]
                     (fnil conj #{}) task-id)
          (update-in [:processes process-id :task-ids]
                     (fnil conj #{}) task-id)))
    :process/task-completed
    (let [process-id (:process/id event)
          task-id (:task/id event)]
      (when-not (contains? (get-in state [:processes process-id :in-flight]
                                   #{})
                           task-id)
        (throw (ex-info "Process task completed without an active begin"
                        {:error/type :equivalence/invalid-process-task-trace
                         :event event})))
      (-> state
          (update-in [:processes process-id :in-flight] disj task-id)
          (update :process-task-history conj
                  {:event/type :process/task-completed
                   :process/id process-id :task/id task-id
                   :result (:result event)})))
    :process/task-cancelled
    (let [process-id (:process/id event)
          task-id (:task/id event)]
      (when-not (contains? (get-in state [:processes process-id :in-flight]
                                   #{})
                           task-id)
        (throw (ex-info "Process task cancelled without an active begin"
                        {:error/type :equivalence/invalid-process-task-trace
                         :event event})))
      (-> state
          (update-in [:processes process-id :in-flight] disj task-id)
          (update :process-task-history conj
                  {:event/type :process/task-cancelled
                   :process/id process-id :task/id task-id
                   :reason (:reason event)})))

    :recovery/planned
    (assoc-in state [:recoveries (get-in event [:recovery :recovery/id])]
              (:recovery event))
    :recovery/completed
    (assoc-in state [:recoveries (:recovery/id event) :status] :completed)
    :recovery/step-reserved
    (assoc-in state [:recoveries (:recovery/id event) :status] :in-progress)
    :recovery/step-recorded
    (assoc-in state [:recoveries (:recovery/id event) :status]
              (cond
                (= :succeeded (:status event)) :in-progress
                (:retry/exhausted? event) :manual-reconciliation
                :else :failed))
    :recovery/manual
    (assoc-in state [:recoveries (:recovery/id event) :status]
              :manual-reconciliation)

    :outbox/staged
    (assoc-in state [:outbox (get-in event [:outbox :outbox/id])] (:outbox event))
    :outbox/commit-begun
    (-> state
        (assoc-in [:outbox (:outbox/id event) :status] :committing)
        (assoc-in [:intents (get-in event [:intent :intent/id])] (:intent event)))
    :outbox/discarded
    (assoc-in state [:outbox (:outbox/id event) :status] :discarded)
    :outbox/result-recorded
    (assoc-in state [:outbox (:outbox/id event) :status] (:status event))
    :outbox/compensation-planned
    (cond-> (assoc-in state [:outbox (:outbox/id event) :status] :compensating)
      (:intent event)
      (assoc-in [:intents (get-in event [:intent :intent/id])] (:intent event)))
    :outbox/compensation-intent-created
    (assoc-in state [:intents (get-in event [:intent :intent/id])] (:intent event))
    :outbox/compensation-recorded
    (assoc-in state [:outbox (:outbox/id event) :status] (:status event))

    :progress/timed-out
    (let [kind (:kind event)
          id (:id event)
          policy (:timeout-policy event)
          timeout (select-keys event [:now :deadline :reason])
          terminal (case policy
                     :cancel :cancelled
                     :revoke :revoked
                     :manual-reconciliation)]
      ;; This is an independent transcription of the effect-facing timeout
      ;; contract.  Keep every supported kind explicit: silently treating a
      ;; newly effectful timeout kind as a no-op would make the oracle partial.
      (case kind
        :run (-> state
                 (assoc-in [:runs id :status] terminal)
                 (assoc-in [:runs id :timeout] timeout))
        :command
        (let [unknown? (= :dispatched (get-in state [:commands id :status]))
              manual? (or unknown? (= :manual-reconciliation policy))]
          (-> state
              (assoc-in [:commands id :status]
                        (if manual? :manual-reconciliation terminal))
              (assoc-in [:commands id :timeout] timeout)))
        :stream (-> state
                    (assoc-in [:streams id :status] :closed)
                    (assoc-in [:streams id :timeout] timeout))
        :intent (cond-> (-> state
                            (assoc-in [:intents id :status]
                                      :manual-reconciliation)
                            (assoc-in [:intents id :timeout] timeout))
                  (= :lease/release
                     (get-in state [:intents id :intent/kind]))
                  (assoc-in [:leases (get-in state [:intents id :lease/id])
                             :state]
                            :orphaned))
        :outbox
        (let [external? (contains? #{:committing :compensating}
                                    (get-in state [:outbox id :status]))]
          (-> state
              (assoc-in [:outbox id :status]
                        (if external? :manual-reconciliation terminal))
              (assoc-in [:outbox id :timeout] timeout)))
        :recovery (-> state
                      (assoc-in [:recoveries id :status]
                                :manual-reconciliation)
                      (assoc-in [:recoveries id :timeout] timeout))
        :drain
        (let [generation-status
              (case policy
                :cancel :retained
                :revoke :revoked
                :manual-reconciliation :manual-reconciliation)
              terminalized
              (-> (terminalize-generation-authority state id)
                  (assoc-in [:generations id :generation/status]
                            generation-status)
                  (assoc-in [:generations id :timeout] timeout))]
          (cond-> terminalized
            (= id (:active-generation state))
            (assoc :active-generation nil)))
        :generation-release
        (let [workflow (get-in state [:generation-releases id])]
          (-> (reduce-kv
               (fn [s lease-id obligation]
                 (if (= :physical (:mode obligation))
                   (let [intent-id (:intent/id obligation)]
                     (cond-> (-> s
                                 (assoc-in [:leases lease-id :state] :orphaned)
                                 (assoc-in [:generation-releases id :obligations
                                            lease-id :status]
                                           :manual-reconciliation))
                       (contains? #{:pending :dispatched}
                                  (get-in s [:intents intent-id :status]))
                       (assoc-in [:intents intent-id :status]
                                 :manual-reconciliation)))
                   s))
               state (:obligations workflow))
              (assoc-in [:generation-releases id :status]
                        :manual-reconciliation)
              (assoc-in [:generation-releases id :timeout] timeout)
              (assoc-in [:generations id :generation/status]
                        :manual-reconciliation)))
        :release
        (let [intent-id (get-in state [:leases id :release-intent/id])]
          (cond-> (-> state
                      (assoc-in [:leases id :state] :orphaned)
                      (assoc-in [:leases id :timeout] timeout))
            intent-id
            (assoc-in [:intents intent-id :status]
                      :manual-reconciliation)))
        :transition (-> state
                        (assoc-in [:transitions id :status]
                                  :manual-reconciliation)
                        (assoc-in [:transitions id :timeout] timeout))
        :process
        (let [physical? (some? (get-in state [:processes id :external-ref]))]
          (-> state
              (assoc-in [:processes id :status]
                        (if physical? :manual-reconciliation terminal))
              (assoc-in [:processes id :timeout] timeout)
              (assoc-in [:borrowers [:process id] :status] :released)))
        :broker-request
        (assoc-in state [:borrowers [:broker-request id]
                         :manual-reconciliation?] true)
        (throw (ex-info "Effect oracle does not know this timeout kind"
                        {:error/type :equivalence/unknown-timeout-kind
                         :kind kind :id id}))))
    state))

(defn journal-effect-observable
  "Independent fold over durable events. It intentionally does not call
   Kernel/evolve or kernel-effect-observable; the canonical side therefore
   cannot inherit a faulty Kernel projection by construction."
  ([events] (journal-effect-observable events nil))
  ([events expected-boundary-observations]
  (let [folded
        (reduce
         fold-effect-event
         {:generations {} :active-generation nil
          :commands {} :intents {} :receipts {} :leases {} :processes {}
          :process-task-history []
          :recoveries {} :outbox {} :generation-releases {}
          :grants {} :borrowers {} :effect-receipt-owners {}
          :consumed-acquisition-receipts {}}
         events)
        generation (get-in folded [:generations (:active-generation folded)])
        manual-ids (fn [table]
                     (ordered-set
                      (keep (fn [[id record]]
                              (when (manual-record? record) id))
                            table)))
        manual-intents (ordered-set
                        (keep (fn [[id intent]]
                                (when (= :manual-reconciliation
                                         (:status intent)) id))
                              (:intents folded)))]
    {:roots (ordered-map
             (remove (comp nil? val)
                     (merge (select-keys generation
                                         [:entrypoint-root :fact-root
                                          :workspace-root :policy-root
                                          :binding-root])
                            (:state-roots generation)
                            (:canonical-roots generation))))
     :intents (ordered-map (:intents folded))
     :receipts (ordered-map (:receipts folded))
     :leases (ordered-map (:leases folded))
     :processes (ordered-map (:processes folded))
     :process-task-history (:process-task-history folded)
     :authority
     {:grants (ordered-map (:grants folded))
      :intent-borrowers
      (ordered-map
       (filter (fn [[_ borrower]] (= :intent (:borrower/type borrower)))
               (:borrowers folded)))
      :effect-receipt-owners
      (ordered-map (:effect-receipt-owners folded))
      :consumed-acquisition-receipts
      (ordered-map (:consumed-acquisition-receipts folded))}
     :manual {:generations (manual-ids (:generations folded))
              :commands (manual-ids (:commands folded))
              :intents manual-intents
              :recoveries (manual-ids (:recoveries folded))
              :outbox (manual-ids (:outbox folded))
              :generation-releases
              (manual-ids (:generation-releases folded))}
     :boundary-observations
     (or expected-boundary-observations
         (ordered-map
          (map (fn [[receipt-id receipt]]
                 (let [intent (get-in folded [:intents (:intent/id receipt)])]
                   [receipt-id
                    {:intent/id (:intent/id receipt)
                     :adapter (:adapter intent)
                     :operation (:operation intent)
                     :status (:status receipt)
                     :result (:result receipt)
                     :error (:error receipt)}]))
               (:receipts folded))))})))

(defn kernel-effect-observable
  "Durable effect surface shared with the canonical oracle. Boundary
   observations are the successful/failed Adapter results durably captured by
   Receipts, rather than an in-process Adapter handle or test atom."
  [state]
  (let [generation (get-in state [:generations (:active-generation state)])
        manual? (fn [record]
                  (or (= :manual-reconciliation (:status record))
                      (= :manual-reconciliation (:generation/status record))))
        manual-ids (fn [table]
                     (ordered-set
                      (keep (fn [[id record]] (when (manual? record) id))
                            table)))]
    {:roots (ordered-map
             (remove (comp nil? val)
                     (merge (select-keys generation
                                         [:entrypoint-root :fact-root
                                          :workspace-root :policy-root
                                          :binding-root])
                            (:state-roots generation)
                            (:canonical-roots generation))))
     :intents (ordered-map (:intents state))
     :receipts (ordered-map (:receipts state))
     :leases (ordered-map (:leases state))
     :processes (ordered-map (:processes state))
     :process-task-history (:process-task-history state)
     :authority
     {:grants (ordered-map (:grants state))
      :intent-borrowers
      (ordered-map
       (filter (fn [[_ borrower]] (= :intent (:borrower/type borrower)))
               (:borrowers state)))
      :effect-receipt-owners
      (ordered-map (:effect-receipt-owners state))
      :consumed-acquisition-receipts
      (ordered-map (:consumed-acquisition-receipts state))}
     :manual {:generations (manual-ids (:generations state))
              :commands (manual-ids (:commands state))
              :intents (manual-ids (:intents state))
              :recoveries (manual-ids (:recoveries state))
              :outbox (manual-ids (:outbox state))
              :generation-releases
              (manual-ids (:generation-releases state))}
     :boundary-observations
     (ordered-map
      (map (fn [[receipt-id receipt]]
             (let [intent (get-in state [:intents (:intent/id receipt)])]
               [receipt-id
                {:intent/id (:intent/id receipt)
                 :adapter (:adapter intent)
                 :operation (:operation intent)
                 :status (:status receipt)
                 :result (:result receipt)
                 :error (:error receipt)}]))
           (:receipts state)))}))

(defn canonical-module-observable
  "Folds a strict, data-only Module oracle trace. The trace is an independent
   specification input: it cannot contain the final `:modules` projection and
   this function never reads Kernel State or calls Module handlers."
  [{:keys [oracle/type initial steps] :as oracle}]
  (canonical/assert-strict-edn! oracle :module-oracle)
  (when-not (and (= #{:oracle/type :initial :steps} (set (keys oracle)))
                 (= :module/observable-trace-v3 type)
                 (= {} initial)
                 (vector? steps))
    (throw (ex-info "Module oracle has an invalid exact grammar"
                    {:error/type :equivalence/module-oracle-grammar})))
  (let [result
        (reduce
         (fn [modules step]
           (canonical/assert-strict-edn! step :module-oracle-step)
           (case (:op step)
             :module/install
             (do
               (when-not (= #{:op :module/instance-id :module/status
                              :module/observable :borrower/holdings}
                            (set (keys step)))
                 (throw (ex-info "Module install oracle step is inexact"
                                 {:error/type
                                  :equivalence/module-oracle-grammar})))
               (when (contains? modules (:module/instance-id step))
                 (throw (ex-info "Module oracle installs an existing instance"
                                 {:error/type
                                  :equivalence/module-oracle-duplicate})))
               (when-not (and (= #{:lease-ids :root-ids}
                                  (set (keys (:borrower/holdings step))))
                              (set? (get-in step
                                            [:borrower/holdings :lease-ids]))
                              (set? (get-in step
                                            [:borrower/holdings :root-ids])))
                 (throw (ex-info "Module borrower holdings are inexact"
                                 {:error/type
                                  :equivalence/module-oracle-grammar})))
               (assoc modules (:module/instance-id step)
                      (select-keys step [:module/status :module/observable
                                         :borrower/holdings])))

             :module/borrower-holdings
             (do
               (when-not (and (= #{:op :module/instance-id
                                   :lease-ids :root-ids}
                                 (set (keys step)))
                              (contains? modules (:module/instance-id step))
                              (set? (:lease-ids step))
                              (set? (:root-ids step)))
                 (throw (ex-info "Module borrower holdings oracle step is inexact"
                                 {:error/type
                                  :equivalence/module-oracle-grammar})))
               (assoc-in modules
                         [(:module/instance-id step) :borrower/holdings]
                         (select-keys step [:lease-ids :root-ids])))

             :module/observable-assoc-in
             (do
               (when-not (and (= #{:op :module/instance-id :path :value}
                                  (set (keys step)))
                              (vector? (:path step)) (seq (:path step))
                              (contains? modules (:module/instance-id step)))
                 (throw (ex-info "Module observable oracle step is inexact"
                                 {:error/type
                                  :equivalence/module-oracle-grammar})))
               (assoc-in modules
                         (into [(:module/instance-id step) :module/observable]
                               (:path step))
                         (:value step)))

             :module/status
             (do
               (when-not (and (= #{:op :module/instance-id :module/status}
                                  (set (keys step)))
                              (contains? modules (:module/instance-id step)))
                 (throw (ex-info "Module status oracle step is inexact"
                                 {:error/type
                                  :equivalence/module-oracle-grammar})))
               (assoc-in modules [(:module/instance-id step) :module/status]
                         (:module/status step)))

             :module/transfer
             (let [expected-keys
                   #{:op :source/module-instance-id
                     :target/module-instance-id}
                   source-id (:source/module-instance-id step)
                   target-id (:target/module-instance-id step)
                   source (get modules source-id)
                   target (get modules target-id)]
               (when-not
                (and (= expected-keys (set (keys step)))
                     source target (not= source-id target-id)
                     (= :retired (:module/status source))
                     (not (contains? source :module/transfer-manifest)))
                 (throw (ex-info "Module transfer oracle step is inexact"
                                 {:error/type
                                  :equivalence/module-oracle-grammar})))
               (assoc-in
                modules [source-id :module/transfer-manifest]
                {:target/module-instance-id target-id}))

             (throw (ex-info "Module oracle operation is unknown"
                             {:error/type :equivalence/module-oracle-operation
                              :op (:op step)}))))
         initial steps)]
    (ordered-map result)))

(defn canonical-build
  "Builds the from-scratch logical oracle without runtime caches, old
   Generation pointers, Adapter handles or I/O. durable-inputs may contain
   :fold-contracts, :contributions, :roots, :state and :desired-boundary."
  [final-program durable-inputs catalog-id]
  (canonical/assert-content-id! :program :program/id final-program)
  (when-not (= catalog-id (:catalog/id final-program))
    (throw (ex-info "Canonical build Catalog differs from Program"
                    {:error/type :equivalence/catalog-mismatch})))
  (when (contains? durable-inputs :effect-observable)
    (throw (ex-info "Canonical effects must come from the independent event fold"
                    {:error/type :equivalence/circular-effect-oracle})))
  (when (contains? durable-inputs :modules)
    (throw (ex-info "Canonical Modules require an independently folded oracle"
                    {:error/type :equivalence/circular-module-oracle})))
  (let [definitions (:definitions final-program)
        bindings (provider/compile-bindings definitions (:wiring final-program))
        folded (when-let [contracts (:fold-contracts durable-inputs)]
                 (fold/full-refold contracts (:contributions durable-inputs)))]
    (cond->
     {:contract/id equivalence-contract-id
     :program/id (:program/id final-program)
     :catalog/id catalog-id
     :components (set (keys definitions))
     :bindings bindings
     :contributions (vec (:contributions durable-inputs))
     :canonical-roots (or (:target-roots folded) (:roots durable-inputs) {})
     :state (:state durable-inputs)
     :desired-boundary (:desired-boundary durable-inputs)
     :effect-observable (if (contains? durable-inputs :effect-events)
                          (journal-effect-observable
                           (:effect-events durable-inputs)
                           (:boundary-observations durable-inputs))
                          empty-effect-observable)}
      (contains? durable-inputs :module-oracle)
      (assoc :modules
             (canonical-module-observable (:module-oracle durable-inputs))))))

(defn kernel-observable
  ([state] (kernel-observable state nil))
  ([state runtime-context]
  (let [manual (fn [table]
                 (ordered-map
                  (filter (fn [[_ record]]
                            (or (= :manual-reconciliation (:status record))
                                (= :manual-reconciliation
                                   (:generation/status record))))
                          table)))
        manual-modules
        (ordered-map
         (keep (fn [[instance-id record]]
                 (when (= :manual-reconciliation (:module/status record))
                   [instance-id
                    (select-keys record
                                 [:module/id :module/version :module/spec-id
                                  :module/status])]))
               (get-in state [:kernel/modules :records])))
        candidate? #(= :candidate (:domain %))
        base-observable
   {:contract/id equivalence-contract-id
   :active-generation (:active-generation state) :fence (:fence state)
   :trusted-catalogs (ordered-map (:trusted-catalogs state))
   :generations (into {}
                      (filter (fn [[_ generation]]
                                (contains? #{:candidate :ready :active :draining
                                             :retained :release-planned
                                             :manual-reconciliation}
                                           (:generation/status generation))))
                      (:generations state))
   :activations (:activations state)
   :runs (:runs state)
   :commands (:commands state)
   :streams (:streams state)
   :intents (:intents state)
   :receipts (:receipts state)
   :leases (:leases state)
   :processes (:processes state)
   :recoveries (:recoveries state)
   :generation-releases (:generation-releases state)
   :transitions (:transitions state)
   :outbox (:outbox state)
   :grants (:grants state)
   :broker-routes (:broker-routes state)
   :effects {:intent-keys (ordered-set (keys (:intents state)))
             :receipt-keys (ordered-set (keys (:receipts state)))
             :outbox-keys (ordered-set (keys (:outbox state)))}
   :manual (cond-> {:generations (manual (:generations state))
                    :commands (manual (:commands state))
                    :intents (manual (:intents state))
                    :recoveries (manual (:recoveries state))
                    :outbox (manual (:outbox state))}
             (seq manual-modules) (assoc :modules manual-modules))
   :candidate {:generations
               (ordered-map
                (filter (fn [[_ generation]]
                          (= :candidate (:generation/status generation)))
                        (:generations state)))
               :grants (ordered-map (filter (comp candidate? val)
                                            (:grants state)))
               :intents (ordered-map (filter (comp candidate? val)
                                             (:intents state)))}
   :borrowers (ordered-map
               (filter (fn [[_ borrower]] (= :live (:status borrower)))
                       (:borrowers state)))}]
    (cond-> base-observable
      (seq (get-in state [:kernel/modules :records]))
      (assoc :modules (module-seam/observable runtime-context state))))))

(defn k-equivalent?
  ([left right] (k-equivalent? left right nil))
  ([left right runtime-context]
   (= (canonical/canonical-value (kernel-observable left runtime-context))
      (canonical/canonical-value (kernel-observable right runtime-context)))))

(defn spec-observe [canonical-state]
  (select-keys canonical-state
               [:contract/id :program/id :catalog/id :components :bindings
                :canonical-roots :state :desired-boundary
                :effect-observable :modules]))

(defn kernel-spec-observe
  "Projects a real Kernel State into the portion produced by canonical-build.
   It derives Program/Build/Generation identities from closed Kernel relations;
   callers cannot supply a pre-fabricated dynamic observable."
  ([state] (kernel-spec-observe state nil nil))
  ([state boundary-observations]
   (kernel-spec-observe state boundary-observations nil))
  ([state boundary-observations runtime-context]
  (let [generation (get-in state [:generations (:active-generation state)])
        program (get-in state [:programs (:program/id generation)])
        projection
        {:contract/id equivalence-contract-id
     :program/id (:program/id generation)
     :catalog/id (:catalog/id generation)
     :components (set (keys (:definitions program)))
     :bindings (:binding-snapshot generation)
     :canonical-roots (or (:canonical-roots generation) {})
     :state (:spec/state state)
     :desired-boundary (:spec/desired-boundary state)
     :effect-observable
     (cond-> (kernel-effect-observable state)
       boundary-observations
       (assoc :boundary-observations boundary-observations))}]
    (cond-> projection
      (seq (get-in state [:kernel/modules :records]))
      (assoc :modules (module-seam/observable runtime-context state))))))

(defn p-equivalent?
  "Compares canonical-build only with a real, valid, quiescent Kernel State.
   Passing two caller-fabricated observables is rejected by structural closure
   checks rather than accepted as evidence."
  [kernel-state canonical-state boundary-observations runtime-context]
   (when-not (and (map? (:programs kernel-state))
                  (map? (:builds kernel-state))
                  (contains? kernel-state :journal/offset)
                  (progress/quiescent? kernel-state runtime-context))
     (throw (ex-info "P-equivalence requires a valid quiescent Kernel State"
                     {:error/type :equivalence/kernel-state-required})))
   (when-not (= equivalence-contract-id (:contract/id canonical-state))
     (throw (ex-info "Canonical observable uses a different contract"
                     {:error/type :equivalence/contract-mismatch})))
   (= (canonical/canonical-value
       (kernel-spec-observe kernel-state boundary-observations runtime-context))
      (canonical/canonical-value (spec-observe canonical-state))))
