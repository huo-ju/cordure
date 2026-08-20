(ns ca.jhuo.cordure.kernel
  "Pure command decisions and event evolution for the immutable runtime kernel."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [clojure.set :as set]))

(def command-types
  "Application-facing command inventory. Trusted bootstrap commands are
   intentionally absent even though `decide` has a private composition path."
  #{:audit/record :program/register :build/register
    :transition/plan :transition/change-status
    :generation/stage :generation/fail :generation/ready
    :generation/activate :generation/retain :generation/drain
    :generation/release :generation/release-finalize
    :generation/release-resolve :generation/revoke
    :run/begin :run/complete :run/cancel
    :command/issue :command/complete :command/cancel :command/manual
    :stream/open :stream/close
    :intent/create :intent/dispatch :intent/manual :grant/register
    :lease/acquire :lease/acquire-from-receipt
    :lease/readiness-record
    :lease/release :lease/health
    :process/register :process/change-status :process/task-begin
    :process/task-complete :process/task-cancel
    :broker/publish-route :broker/delete-route
    :broker/request-begin :broker/request-complete
    :outbox/stage :outbox/begin-commit :outbox/discard
    :outbox/record-result :outbox/compensate :outbox/begin-compensation
    :outbox/compensation-result
    :progress/timeout})

(def checkpoint-schema-version
  "Current on-disk checkpoint State schema. It is intentionally independent
   from per-event schema migration."
  2)

(def generation-statuses
  #{:candidate :ready :active :draining :retained :release-planned
    :manual-reconciliation :failed :released :revoked})
(def activation-statuses
  #{:candidate :ready :active :draining :retained :release-planned
    :manual-reconciliation :failed :released :revoked})
(def grant-statuses #{:active :revoked :expired})
(def intent-statuses
  #{:pending :dispatched :succeeded :failed :cancelled
    :manual-reconciliation})
(def receipt-statuses #{:succeeded :failed})
(def lease-states
  #{:ready :degraded :failed :orphaned :releasing :release-succeeded
    :release-failed :release-blocked :released :revoked})

(defn physical-lease?
  [lease]
  (or (= :physical (:lease/type lease))
      (some? (:external-ref lease))
      (some? (:recovery-token lease))))
(def process-statuses
  #{:planned :starting :running :cleanup-required :draining :stopping
    :stopped :orphaned :manual-reconciliation :revoked :failed})
(def outbox-statuses
  #{:pending :committing :committed :failed :discarded :compensating
    :compensated :compensation-failed :manual-reconciliation})

(def special-intent-kinds
  #{:lease/release :outbox/commit :outbox/compensation :entity/inspect :recovery})

(def trusted-workflow-grammar
  "Kernel-owned finite work grammar. Public records may describe business
   inputs, but may not choose workflow fuel or the implementation responsible
   for consuming it. A spawning step consumes child potential plus one."
  {:run {:work-budget 4096 :handler/key :cordure.workflow/run :handler/version 1}
   :command {:work-budget 8 :handler/key :cordure.workflow/command
             :handler/version 1}
   :intent {:work-budget 1 :handler/key :cordure.workflow/intent
            :handler/version 1}
   :outbox {:work-budget 5 :handler/key :cordure.workflow/outbox
            :handler/version 1}
   :process {:work-budget 2 :handler/key :cordure.workflow/process
             :handler/version 1}
   :recovery {:handler/key :cordure.workflow/recovery :handler/version 1}
   :generation-release {:handler/key :cordure.workflow/generation-release
                        :handler/version 1}
   :lease-release {:work-budget 1
                   :handler/key :cordure.workflow/lease-release
                   :handler/version 1}
   :inspection {:work-budget 1
                :handler/key :cordure.workflow/inspection
                :handler/version 1}})

(def generation-release-max-attempts
  "Hard upper bound used when reserving drain potential. `:retry/max` is the
   total attempt count, including the initial attempt."
  3)

(defn- generation-release-drain-budget [lease-count]
  ;; One strict descent unit, three active obligations per physical Lease, and
  ;; four units reserved for each possible retry round. Counting every Lease
  ;; deliberately over-reserves when a Lease is virtual or shared.
  (+ 1 (* lease-count
          (+ 3 (* 4 (dec generation-release-max-attempts))))))

(def workflow-control-fields
  #{:work-budget :work/remaining :handler/key :handler/version
    :handler/registry-id})

(declare fail)

(defn trusted-workflow-handler?
  [kind record]
  (let [descriptor (get trusted-workflow-grammar kind)]
    (= (select-keys descriptor [:handler/key :handler/version])
       (select-keys record [:handler/key :handler/version]))))

(defn- reject-workflow-control!
  [record context]
  (when-let [fields (seq (set/intersection workflow-control-fields
                                            (set (keys record))))]
    (fail "Workflow budget and handler are Kernel-owned"
          {:error/type :progress/workflow-control-forbidden
           :context context :fields (set fields)})))

(defn- workflow-fields
  ([kind]
   (workflow-fields kind nil))
  ([kind work-budget]
   (let [descriptor (get trusted-workflow-grammar kind)
         budget (or work-budget (:work-budget descriptor))]
     (cond-> (select-keys descriptor [:handler/key :handler/version])
       budget (assoc :work-budget budget :work/remaining budget)))))

(defn- require-work-potential!
  [record consumed context]
  (when (< (long (or (:work/remaining record) 0)) consumed)
    (fail "Parent workflow exhausted its finite spawn budget"
          {:error/type :progress/work-budget-exhausted
           :context context :required consumed
           :remaining (:work/remaining record)})))

(defn ordinary-intent? [intent]
  (and (not= :entity/inspect (:intent/kind intent))
       (not (contains? special-intent-kinds (:intent/kind intent)))))

(defn generation-domain-admitted?
  "Shared Generation × domain admission matrix. `phase` is either :create or
   :dispatch; an already durable production Intent may finish while draining,
   but no new ordinary business Intent may be created there."
  [generation activation intent phase]
  (let [generation-status (:generation/status generation)
        activation-status (:status activation)
        domain (:domain intent)
        ordinary? (ordinary-intent? intent)
        inspection? (= :entity/inspect (:intent/kind intent))]
    (and generation activation
         (= (:generation/id generation) (:generation/id activation))
         (case domain
           :candidate
           (and (contains? (if inspection?
                             #{:candidate :ready :failed}
                             #{:candidate :ready})
                           generation-status)
                (contains? (if inspection?
                             #{:candidate :ready :failed}
                             #{:candidate :ready})
                           activation-status))

           :production
           (if (and (= phase :create) ordinary?)
             (and (= :active generation-status) (= :active activation-status))
             (and (contains? #{:active :draining :retained :release-planned}
                             generation-status)
                  (contains? #{:active :draining :retained :release-planned}
                             activation-status)))

           false))))

(defn grant-lifecycle-valid?
  [generation activation grant]
  (case (:domain grant)
    :candidate (and (contains? #{:candidate :ready}
                               (:generation/status generation))
                    (contains? #{:candidate :ready} (:status activation)))
    :production (and (contains? #{:active :draining :retained :release-planned}
                                (:generation/status generation))
                     (contains? #{:active :draining :retained :release-planned}
                                (:status activation)))
    false))

(defn intent-borrower-id [intent-id]
  [:intent intent-id])

(defn live-intent-borrower?
  [state intent]
  (let [borrower (get-in state [:borrowers (intent-borrower-id (:intent/id intent))])
        parent-id (:parent-borrower/id intent)
        parent (when parent-id (get-in state [:borrowers parent-id]))]
    (or (and (= :live (:status borrower))
             (= (:generation/id intent) (:generation/id borrower))
             (= (:activation/id intent) (:activation/id borrower)))
        (and (= :live (:status parent))
             (= (:generation/id intent) (:generation/id parent))
             (= (:activation/id intent) (:activation/id parent))))))

(defn intent-authority-errors
  "Pure effect-time revalidation shared by public dispatch and Dispatcher."
  [state intent grant]
  (let [generation (get-in state [:generations (:generation/id intent)])
        activation (get-in state [:activations (:activation/id intent)])
        effect-owner (:effect/owner intent)
        process (when (= :process (:owner/type effect-owner))
                  (get-in state [:processes (:owner/id effect-owner)]))]
    (vec
     (concat
      (when-not (= :active (:status grant)) [:grant-inactive])
      (when-not (= (:grant/id intent) (:grant/id grant)) [:grant-mismatch])
      (when-not (= (select-keys intent [:generation/id :activation/id :domain
                                        :fence :catalog/id])
                   (select-keys grant [:generation/id :activation/id :domain
                                       :fence :catalog/id]))
        [:grant-attribution])
      (when-not (contains? (:operations grant) (:operation intent)) [:operation])
      (when (and (= :process/start (:operation intent))
                 (nil? effect-owner))
        [:process-start-owner-required])
      (when-not (= (:fence intent) (:fence generation)) [:fence])
      (when-not (generation-domain-admitted? generation activation intent :dispatch)
        [:generation-domain])
      (when-not (live-intent-borrower? state intent) [:borrower])
      (when effect-owner
        (concat
         (when-not (= :process (:owner/type effect-owner)) [:effect-owner-type])
         (when-not process [:effect-owner-missing])
         (when-not (= :process/start (:operation intent)) [:effect-owner-operation])
         (when-not (= :starting (:status process)) [:effect-owner-status])
         (when-not (= (:intent/id intent) (:start/intent-id process))
           [:effect-owner-reservation])
         (when-not (= (:generation/id intent) (:generation/id process))
           [:effect-owner-generation])
         (when-not (= (:activation/id intent) (:activation/id process))
           [:effect-owner-activation])))))))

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
                 (not (generation-domain-admitted? generation activation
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

(defn special-intent-authority-errors
  "Validates the durable workflow provenance of a privileged Intent. Special
   kinds are capabilities created only by their owning Kernel workflow; their
   keyword is never sufficient authority. This function is also called by the
   Dispatcher immediately before an external effect."
  [state intent]
  (let [kind (:intent/kind intent)
        live? (contains? #{:pending :dispatched} (:status intent))]
    (vec
     (case kind
       :lease/release
       (let [lease-id (:lease/id intent)
             lease (get-in state [:leases lease-id])
             token (get-in intent [:payload :recovery-token])
             release-id (:generation-release/id intent)]
         (concat
          (when-not lease [:lease-missing])
          (when-not (= :lease/release (:operation intent)) [:operation])
          (when-not (= (:adapter lease) (:adapter intent)) [:adapter])
          (when-not (= (:recovery-token lease) (dissoc token :domain))
            [:recovery-token])
          (when-not (= (:domain lease) (:domain intent) (:domain token))
            [:domain])
          (when-not (and token
                         (some? (:handler token))
                         (pos-int? (:handler/version token))
                         (some? (:catalog-runtime/id token))
                         (= (:fence lease) (:fence token)))
            [:token-pinning])
          (if release-id
            (let [workflow (get-in state [:generation-releases release-id])
                  obligation (get-in workflow [:obligations lease-id])
                  generation (get-in state [:generations release-id])
                  expected-parent [:generation-release release-id]]
              (concat
               (when-not workflow [:workflow-missing])
               (when (and live? (not= :in-progress (:status workflow)))
                 [:workflow-status])
               (when-not (= :physical (:mode obligation)) [:obligation])
               (when-not (or (= (:intent/id intent) (:intent/id obligation))
                             (and (not live?)
                                  (= (:superseded-by intent)
                                     (:intent/id obligation))))
                 [:intent-id])
               (when-not (= (dissoc token :domain)
                            (:recovery-token obligation))
                 [:workflow-token])
               (when-not (= (:catalog-runtime/id token)
                            (:catalog-runtime/id obligation))
                 [:runtime-artifact])
               (when-not (= release-id (:generation/id intent)) [:generation])
               (when-not (= (:catalog/id generation) (:catalog/id intent)) [:catalog])
               (when-not (= (:fence obligation) (:fence intent)) [:fence])
               (when-not (= expected-parent (:parent-borrower/id intent)) [:parent])
               (when (and live?
                          (not= :live (get-in state [:borrowers expected-parent :status])))
                 [:borrower])))
            (concat
             (when-not (= (:intent/id intent) (:release-intent/id lease))
               [:intent-id])
             (when-not (:acquisition/provenance lease)
               [:acquisition-provenance])
             (when (seq (:owner-generations lease)) [:lease-owned])
             (when (:parent-borrower/id intent) [:parent])))))

       :outbox/commit
       (let [outbox-id (:outbox/id intent)
             item (get-in state [:outbox outbox-id])
             parent [:outbox-commit outbox-id]
             grant (get-in state [:grants (:grant/id intent)])]
         (concat
          (when-not item [:outbox-missing])
          (when-not (contains? (if live?
                                 #{:committing}
                                 #{:committing :committed :failed
                                   :manual-reconciliation :compensating
                                   :compensated :compensation-failed})
                               (:status item))
            [:outbox-status])
          (when-not (= (:intent/id intent) (:intent/id item)) [:intent-id])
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
          (when (and live? (seq (intent-authority-errors state intent grant)))
            [:grant-authority])))

       :outbox/compensation
       (let [outbox-id (:outbox/id intent)
             item (get-in state [:outbox outbox-id])
             parent [:outbox-compensation outbox-id]
             grant (get-in state [:grants (:grant/id intent)])]
         (concat
          (when-not item [:outbox-missing])
          (when-not (contains? (if live?
                                 #{:compensating}
                                 #{:compensating :compensated
                                   :compensation-failed :manual-reconciliation})
                               (:status item))
            [:outbox-status])
          (when-not (= (:intent/id intent) (:compensation-intent/id item))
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
          (when (and live? (seq (intent-authority-errors state intent grant)))
            [:grant-authority])))

       :entity/inspect
       (inspection-intent-authority-errors state intent)

       :recovery [:unsupported-recovery-intent]
       [:unknown-special-kind]))))

(defn- terminalize-generation-authority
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
         (let [dispatched? (= :dispatched (:status intent))
               result (assoc-in result [:intents intent-id :status]
                                (if dispatched? :manual-reconciliation :cancelled))]
           (if (and (not dispatched?)
                    (get-in result [:borrowers (intent-borrower-id intent-id)]))
             (assoc-in result [:borrowers (intent-borrower-id intent-id) :status]
                       :released)
             result))
         result))
     state (:intents state))))

(defn initial-state []
  {:kernel/root nil
   :journal/offset 0
   :catalog-trust-root nil
   :trusted-catalogs {}
   :programs {}
   :builds {}
   :generations {}
   :generation-releases {}
   :activations {}
   :transitions {}
   :intents {}
   :receipts {}
   :trusted-receipt-ids #{}
   :consumed-acquisition-receipts {}
   :effect-receipt-owners {}
   :recovery-tokens {}
   :recoveries {}
   :leases {}
   :processes {}
   :process-task-history []
   :borrowers {}
   :runs {}
   :commands {}
   :streams {}
   :outbox {}
   :grants {}
   :broker-routes {}
   :broker-revision-heads {}
   :broker-revision-history {}
   :checkpoint-anchors {}
   :active-generation nil
   :fence 0
   :errors {}
   :audit []
   :refinement/desired nil
   :request-tombstones {}
   :event-tombstones #{}
   :borrow-index {}
   :lease-owner-index {}
   :pending-intent-ids #{}
   :root-pin-counts {}})

(defn borrower-id [type id] [type id])

(defn rebuild-indexes [state]
  (let [borrow-index
        (reduce-kv
          (fn [index borrower-id borrower]
            (if (not= (:status borrower) :live)
              index
              (let [generation-id (:generation/id borrower)
                    activation-id (:activation/id borrower)]
                (cond-> index
                  generation-id
                  (update-in [:generation generation-id] (fnil conj #{}) borrower-id)

                  activation-id
                  (update-in [:activation activation-id] (fnil conj #{}) borrower-id)

                  (:parent borrower)
                  (update-in [:parent (:parent borrower)] (fnil conj #{}) borrower-id)

                  true
                  (as-> idx
                        (reduce #(update-in %1 [:lease %2] (fnil conj #{}) borrower-id)
                                idx (:lease-ids borrower)))))))
          {:generation {} :activation {} :lease {} :parent {}}
          (:borrowers state))
        lease-owner-index
        (reduce-kv (fn [index lease-id lease]
                     (reduce #(update %1 %2 (fnil conj #{}) lease-id)
                             index (:owner-generations lease)))
                   {} (:leases state))
        pending (set (for [[id intent] (:intents state)
                           :when (contains? #{:pending :dispatched} (:status intent))] id))
        generation-root-ids
        (mapcat (fn [[_ generation]]
                  (concat (map generation
                               [:entrypoint-root :fact-root :workspace-root
                                :policy-root :binding-root])
                          (vals (:state-roots generation))))
                (remove (fn [[_ generation]]
                          (= :released (:generation/status generation)))
                        (:generations state)))
        borrower-root-ids
        (mapcat :root-ids (filter #(= :live (:status %)) (vals (:borrowers state))))
        root-pins (frequencies (remove nil? (concat generation-root-ids
                                                    borrower-root-ids)))]
    (assoc state
           :borrow-index borrow-index
           :lease-owner-index lease-owner-index
           :pending-intent-ids pending
           :root-pin-counts root-pins)))

(defn borrowers-of [state resource-id]
  (set/union (get-in state [:borrow-index :generation resource-id] #{})
             (get-in state [:borrow-index :activation resource-id] #{})
             (get-in state [:borrow-index :lease resource-id] #{})
             (get-in state [:borrow-index :parent resource-id] #{})))

(defn active-resource? [state resource-id]
  (or (= resource-id (:active-generation state))
      (= :active (get-in state [:generations resource-id :generation/status]))
      (some #(and (= :active (:generation/status %))
                  (or (contains? (:activation-ids %) resource-id)
                      (contains? (:lease-ids %) resource-id)))
            (vals (:generations state)))))

(defn dependents-of [state resource-id]
  (set (for [[lease-id lease] (:leases state)
             :when (and (not= lease-id resource-id)
                        (not (contains? #{:released :revoked} (:state lease)))
                        (contains? (or (:depends-on lease) #{}) resource-id))]
         lease-id)))

(defn recovery-in-progress? [state resource-id]
  (boolean
   (some #(and (= :live (:status %))
               (= :recovery (:borrower/type %))
               (or (= resource-id (:generation/id %))
                   (contains? (:lease-ids %) resource-id)))
         (vals (:borrowers state)))))

(defn releasable? [state resource-id]
  (and (not (active-resource? state resource-id))
       (empty? (borrowers-of state resource-id))
       (empty? (dependents-of state resource-id))
       (not (recovery-in-progress? state resource-id))))

(defn generation-root-ids [generation]
  (set (remove nil?
               (concat (map generation
                            [:entrypoint-root :fact-root :workspace-root
                             :policy-root :binding-root])
                       (vals (:state-roots generation))))))

(defn- fail [message data]
  (throw (ex-info message data)))

(defn- assert-generation-manifest-ready!
  [state generation]
  (let [generation-id (:generation/id generation)]
    (doseq [lease-id (:lease-ids generation)]
      (let [lease (get-in state [:leases lease-id])
            receipt (:readiness/receipt lease)]
        (when-not (= :ready (:state lease))
          (fail "Generation lease is not ready"
                {:error/type :generation/lease-not-ready :lease/id lease-id}))
        (when-not (contains? (:owner-generations lease) generation-id)
          (fail "Generation lease ownership is not closed"
                {:error/type :generation/lease-owner-missing
                 :generation/id generation-id :lease/id lease-id}))
        (when (= :provider (:lease/type lease))
          (when-not receipt
            (fail "Provider lease lacks a durable readiness Receipt"
                  {:error/type :generation/provider-readiness-missing
                   :lease/id lease-id}))
          (canonical/assert-content-id! :readiness-receipt
                                        :readiness/receipt-id receipt)
          (when-not (and (= :ready (:status receipt))
                         (= lease-id (:lease/id receipt))
                         (or (nil? (:contract/id lease))
                             (= (:contract/id lease) (:contract/id receipt)))
                         (or (nil? (:fence receipt))
                             (= (:fence lease) (:fence receipt))))
            (fail "Provider readiness Receipt is stale or mismatched"
                  {:error/type :generation/provider-readiness-stale
                   :lease/id lease-id})))))
    (doseq [process-id (:process-ids generation)]
      (when-not (= :running (get-in state [:processes process-id :status]))
        (fail "Generation process is not running"
              {:error/type :generation/process-not-ready
               :process/id process-id})))
    generation))

(defn- release-order
  "Returns a deterministic dependents-before-dependencies order and rejects
   dependency cycles before a release workflow is admitted."
  [state lease-ids]
  (loop [remaining (set lease-ids) order []]
    (if (empty? remaining)
      order
      (let [ready (sort-by pr-str
                           (filter (fn [candidate]
                                     (not-any?
                                      (fn [other]
                                        (contains?
                                         (set (get-in state
                                                      [:leases other :depends-on]))
                                         candidate))
                                      (disj remaining candidate)))
                                   remaining))]
        (when (empty? ready)
          (fail "Generation Lease dependency graph contains a cycle"
                {:error/type :generation/release-dependency-cycle
                 :lease-ids remaining}))
        (recur (apply disj remaining ready) (into order ready))))))

(defn- acyclic-directed-graph? [graph]
  (let [nodes (set (concat (keys graph) (mapcat seq (vals graph))))]
    (loop [remaining nodes]
      (if (empty? remaining)
        true
        (let [ready (set (filter
                          (fn [node]
                            (empty? (set/intersection
                                     remaining
                                     (set (get graph node #{})))))
                          remaining))]
          (if (empty? ready)
            false
            (recur (apply disj remaining ready))))))))

(defn- generation-release-intent
  [generation lease requested token]
  (let [activation-id (first (sort-by pr-str (:activation-ids generation)))
        intent (merge requested
                      (workflow-fields :lease-release)
                      {:intent/kind :lease/release
                       :generation-release/id (:generation/id generation)
                       :generation/id (:generation/id generation)
                       :activation/id activation-id
                       :domain (:domain lease)
                       :fence (:fence generation)
                       :catalog/id (:catalog/id generation)
                       :lease/id (:lease/id lease)
                       :adapter (:adapter lease)
                       :operation :lease/release
                       :status :pending
                       :workflow/type :intent
                       :attempt (or (:attempt requested) 0)
                       :parent-borrower/id
                       (borrower-id :generation-release
                                    (:generation/id generation))
                       :payload {:recovery-token (assoc token
                                                       :domain (:domain lease))}})]
    (canonical/assert-edn! intent :generation-release-intent)
    intent))

(defn- require-entity [state table id]
  (or (get-in state [table id])
      (fail "Referenced kernel entity does not exist"
            {:error/type :kernel/not-found :table table :id id})))

(defn- catalog-runtime-ids [state catalog-id]
  (set (keep (fn [[_ build]]
               (when (= catalog-id (:catalog/id build))
                 (get-in build [:catalog-runtime :catalog-runtime/id])))
             (:builds state))))

(defn- pinned-recovery-token
  [state token]
  (if (and token (nil? (:catalog-runtime/id token)))
    (let [runtime-ids (catalog-runtime-ids state (:catalog/id token))]
      (when-not (= 1 (count runtime-ids))
        (fail "Recovery Token cannot be pinned to a unique Runtime Artifact"
              {:error/type :recovery/runtime-artifact-ambiguous
               :catalog/id (:catalog/id token)
               :catalog-runtime/ids runtime-ids}))
      (assoc token :catalog-runtime/id (first runtime-ids)))
    token))

(defn broker-route-root-id
  "Canonical content identity for Broker routing content. Kept in Kernel so
   public commands and invariants do not trust helper-produced ids."
  [routes]
  (let [semantic {:root/type :broker/routes
                  :root/schema :broker/v1
                  :root/content (canonical/canonical-value routes)}]
    (canonical/content-id :root semantic)))

(defn broker-route-revision-id
  [broker-id route previous-revision-id]
  (canonical/content-id
   :broker-route-revision
   {:revision/type :publish
    :broker/id broker-id :root/id (:root/id route)
    :generation/id (:generation/id route)
    :activation/id (:activation/id route)
    :catalog/id (:catalog/id route) :fence (:fence route)
    :previous-revision/id previous-revision-id}))

(defn broker-route-tombstone
  [broker-id route previous-revision-id reason next-fence]
  (canonical/with-content-id
   :broker-route-revision :revision/id
   {:revision/type :delete
    :broker/id broker-id
    :previous-revision/id previous-revision-id
    :previous-root/id (:root/id route)
    :generation/id (:generation/id route)
    :activation/id (:activation/id route)
    :catalog/id (:catalog/id route)
    :fence (:fence route)
    :next-fence next-fence
    :reason reason}))

(defn- broker-publish-revision-record
  [broker-id route]
  {:revision/id (:route/revision-id route)
   :revision/type :publish
   :broker/id broker-id
   :root/id (:root/id route)
   :generation/id (:generation/id route)
   :activation/id (:activation/id route)
   :catalog/id (:catalog/id route)
   :fence (:fence route)
   :previous-revision/id (:previous-revision/id route)})

(defn- broker-route-lease-ids [routes]
  (set (map (fn [[provider-id route]]
              (or (:lease/id route) provider-id))
            routes)))

(defn build-program-closure-errors
  "Pure, replayable closure check between the registered Program and every
   executable portion of its Build. Host Vars are deliberately outside this
   function and are checked only after this admission succeeds."
  [program build]
  (let [definitions (:definitions program)
        wiring (:wiring program)
        catalog (:catalog build)
        artifact (:catalog-runtime build)
        expected-artifact (when catalog
                            (catalog-runtime/runtime-artifact catalog))
        ir (:ir build)
        edges (reduce-kv
               (fn [result component-id node]
                 (reduce-kv
                  (fn [r local-key _]
                    (let [provider (get wiring
                                        (keyword (name component-id)
                                                 (name local-key)))]
                      (cond
                        (set? provider) (update r component-id into provider)
                        (some? provider) (update r component-id (fnil conj #{}) provider)
                        :else r)))
                  result (:requires node)))
               (zipmap (keys definitions) (repeat #{})) definitions)
        expected-functions
        (into {}
              (keep (fn [[component-id node]]
                      (when-let [form (:handler node)]
                        [component-id
                         {:artifact/type :sci/form
                          :artifact/hash (canonical/content-id :function form)
                          :entrypoint form}])))
              definitions)
        expected-bindings
        (into {}
              (mapcat
               (fn [[consumer-id consumer]]
                 (for [[dependency required] (:requires consumer)]
                   (let [wired (get wiring
                                    (keyword (name consumer-id)
                                             (name dependency)))
                         provider-ids (cond
                                        (set? wired) (sort-by pr-str wired)
                                        (nil? wired) []
                                        :else [wired])
                         resolved (mapv
                                   (fn [provider-id]
                                     {:provider provider-id
                                      :interface
                                      (get-in definitions
                                              [provider-id :provides dependency])})
                                   provider-ids)
                         selection (if (map? required)
                                     (:selection required :one) :one)]
                     [[consumer-id dependency]
                      (merge {:consumer consumer-id :dependency dependency
                              :selection selection}
                             (if (= :many selection)
                               {:providers resolved}
                               (or (first resolved)
                                   {:provider nil :interface nil})))])))
               definitions))
        expected-ir
        {:ir/program-id (:program/id program)
         :ir/nodes definitions
         :ir/edges edges
         :ir/bindings expected-bindings
         :ir/lifecycle-groups
         (group-by (comp :lifecycle-group val)
                   (filter (comp :lifecycle-group val) definitions))
         :ir/roots (set (keys definitions))
         :ir/fact-plan (into {} (filter (comp #{:fact-producer} :kind val))
                             definitions)
         :ir/resource-plan (:resources program)
         :ir/process-plan (into {} (filter (comp #{:process :legacy} :kind val))
                                definitions)
         :ir/scope-plan (:scopes program)
         :ir/state-plan (into {} (keep (fn [[id node]]
                                         (when-let [plan (:state-plan node)]
                                           [id plan])))
                              definitions)
         :ir/recovery-plan (into {} (keep (fn [[id node]]
                                            (when-let [mode (:recovery-mode node)]
                                              [id mode])))
                                 definitions)
         :ir/capability-plan (into {} (map (fn [[id node]]
                                             [id (or (:capabilities node) #{})]))
                                   definitions)
         :ir/candidate-policy
         (select-keys (:candidate-policies artifact)
                      (mapcat :capabilities (vals definitions)))}]
    (vec
     (concat
      (when-not (= (:catalog/id program) (:catalog/id build))
        [:program-catalog])
      (when-not (= (:program/id program) (:program/id build))
        [:program-id])
      (when-not (= (:catalog/id build) (:catalog/id catalog))
        [:catalog-preimage])
      (when-not (= expected-artifact artifact)
        [:catalog-runtime-artifact])
      (for [[field expected] expected-ir
            :when (not= expected (get ir field))]
        field)
      (when-not (= expected-functions (:function-artifacts build))
        [:function-artifacts])
      (when-not (= (:adapter-contracts artifact) (:adapter-contracts build))
        [:adapter-contracts])
      (when-not (= (:compiler/version artifact) (:compiler/version build))
        [:compiler-version])))))

(defn- event [type data]
  (assoc data :event/type type))

(defn- result [events reply]
  {:events (vec events) :reply reply})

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

(defn- process-start-provenance-value
  [process receipt intent]
  (let [receipt-id (:receipt/id receipt)
        token (:recovery-token receipt)
        semantic {:process/id (:process/id process)
                  :intent/id (:intent/id intent)
                  :receipt/id receipt-id
                  :operation/id (:operation/id intent)
                  :generation/id (:generation/id intent)
                  :activation/id (:activation/id intent)
                  :adapter (:adapter intent)
                  :domain (:domain intent)
                  :fence (:fence intent)
                  :subject/id (:subject/id receipt)
                  :external-ref (:external-ref receipt)
                  :recovery-token token}]
    (canonical/with-content-id :process-start :process-start/id semantic)))

(def ^:private process-identity-keys
  #{:pid :start-instant :operation/id :intent/id :effect/owner :subject/id})

(def ^:private process-recovery-token-keys
  #{:recovery/id :recovery/type :adapter :handler :handler/version
    :catalog/id :catalog-runtime/id :payload :fence})

(defn- assert-process-receipt-subject!
  "Closes a Process Receipt over the exact object consumed by its recovery
   handler. Top-level authority cannot substitute for payload identity."
  [state process receipt intent]
  (let [generation (get-in state [:generations (:generation/id process)])
        build (get-in state [:builds (:build/id generation)])
        artifact (:catalog-runtime build)
        contract (catalog-runtime/adapter-contract
                  artifact (:adapter intent) (:operation intent) :release)
        result (:result receipt)
        identity (:process/identity result)
        token (:recovery-token receipt)
        payload (:payload token)
        subject-fields
        (select-keys intent
                     [:intent/id :operation/id :generation/id :activation/id
                      :domain :fence :catalog/id :grant/id :adapter :operation
                      :idempotency-key :effect/owner])
        expected-process-subject
        (canonical/content-id :process-subject subject-fields)]
    (when-not (and (map? result)
                   (= #{:pid :process/identity} (set (keys result)))
                   (map? identity)
                   (= process-identity-keys (set (keys identity)))
                   (= (:pid result) (:pid identity))
                   (= (:intent/id intent) (:intent/id identity))
                   (= (:operation/id intent) (:operation/id identity))
                   (= (:effect/owner intent) (:effect/owner identity))
                   (= expected-process-subject (:subject/id identity))
                   (= (:process/id process)
                      (get-in identity [:effect/owner :owner/id]))
                   (map? token)
                   (= process-recovery-token-keys (set (keys token)))
                   (some? (:recovery/id token))
                   (= :release (:recovery/type token))
                   (= (:adapter intent) (:adapter token))
                   (= (:catalog/id intent) (:catalog/id token))
                   (some? (:catalog-runtime/id token))
                   (= (:fence intent) (:fence token))
                   (= (:catalog-runtime/id artifact)
                      (:catalog-runtime/id token))
                   (= (:handler contract) (:handler token))
                   (= (:handler/version contract) (:handler/version token))
                   (map? payload)
                   (= #{:external-ref :process/identity}
                      (set (keys payload)))
                   (= (:external-ref receipt) (:external-ref payload))
                   (= identity (:process/identity payload)))
      (fail "Process Receipt and Recovery payload name different subjects"
            {:error/type :process/receipt-token-subject-mismatch
             :process/id (:process/id process)
             :receipt/id (:receipt/id receipt)}))
    true))

(defn- process-start-provenance
  "Builds the immutable Process effect subject from an already trusted,
   consume-once start Receipt. No caller-supplied authority participates."
  [state process receipt-id]
  (let [receipt (get-in state [:receipts receipt-id])
        intent (get-in state [:intents (:intent/id receipt)])
        token (:recovery-token receipt)]
    (when-not (and receipt intent
                   (contains? (:trusted-receipt-ids state) receipt-id)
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
      (fail "Process start Receipt does not define its effect subject"
            {:error/type :process/start-provenance
             :process/id (:process/id process) :receipt/id receipt-id}))
    (process-start-provenance-value process receipt intent)))

(defn- process-token-authorized?
  "True when a normalized Recovery token names exactly the object created by
   this Process's trusted start Receipt."
  [process token]
  (let [provenance (:start/provenance process)
        original (:recovery-token provenance)
        expected-identity (get-in original [:payload :process/identity])]
    (and provenance (:recovery-token provenance)
         (= (select-keys token
                         [:receipt/id :intent/id :operation/id :generation/id
                          :activation/id :adapter :domain :fence
                          :resource/external-ref])
            {:receipt/id (:receipt/id provenance)
             :intent/id (:intent/id provenance)
             :operation/id (:operation/id provenance)
             :generation/id (:generation/id provenance)
             :activation/id (:activation/id provenance)
             :adapter (:adapter provenance)
             :domain (:domain provenance)
             :fence (:fence provenance)
             :resource/external-ref (:external-ref provenance)})
         (= (:adapter original) (:adapter token))
         (= (:recovery/id original) (:recovery/id token))
         (= (:recovery/type original) (:recovery/type token))
         (= (:handler original) (:handler token))
         (= (:handler/version original) (:handler/version token))
         (= (:catalog/id original) (:catalog/id token))
         (= (:catalog-runtime/id original) (:catalog-runtime/id token))
         (= (:fence original) (:fence token))
         (= (:external-ref provenance)
            (get-in token [:payload :external-ref]))
         (= expected-identity (get-in token [:payload :process/identity])))))

(defn- completed-process-cleanup?
  "A completed Recovery is terminal evidence for a Process when at least one
   durable token preimage names that Process's exact start subject. The
   Recovery may be Process-owned or shared by a Transition abort."
  [process recovery]
  (and (= :completed (:status recovery))
       (some #(process-token-authorized? process %)
             (vals (:recovery/tokens recovery)))))

(defn assert-recovery-current-authority!
  "Revalidates a Recovery's durable parent and current Generation fence. This
   is called at plan/reserve/effect boundaries; token provenance alone is not
   current-use authority."
  ([state recovery] (assert-recovery-current-authority! state recovery nil))
  ([state recovery token-id]
   (let [generation (get-in state [:generations (:generation/id recovery)])
         parent (:parent recovery)
         cleanup-fence
         (when (= :late-command (:parent/type parent))
           (get-in state [:commands (:parent/id parent) :fence]))
         required-fence (or cleanup-fence (:fence generation))
         authorized?
         (case (:parent/type parent)
           :transition
           (let [transition (get-in state [:transitions (:parent/id parent)])
                 candidate (get-in state [:generations
                                          (:candidate-generation transition)])]
             (and (= :aborting (:status transition))
                  (= (:recovery/id recovery) (:recovery/id transition))
                  (= (:generation/id recovery) (:candidate-generation transition))
                  (contains? #{:candidate :ready :failed}
                             (:generation/status candidate))))

           :process
           (let [process (get-in state [:processes (:parent/id parent)])]
             (and (= :stopping (:status process))
                  (= (:recovery/id recovery) (:recovery/id process))
                  (= (:generation/id recovery) (:generation/id process))
                  (= (:activation/id recovery) (:activation/id process))
                  (= (set (:lease-ids recovery)) (set (:lease-ids process)))
                  (some? (:external-ref process))
                  (:start/provenance process)
                  (or (nil? token-id)
                      (process-token-authorized?
                       process (get-in recovery [:recovery/tokens token-id])))))

           :late-command
           (let [command (get-in state [:commands (:parent/id parent)])
                 run (get-in state [:runs (:run/id parent)])]
             (and (= :completed (:status command))
                  (= (:recovery/id recovery) (:late-recovery/id command))
                  (= (:run/id parent) (:run/id command))
                  (= (:generation/id recovery) (:generation/id command))
                  (= (:activation/id recovery) (:activation/id command))
                  (or (not= :running (:status run))
                      (= :revoked
                         (get-in state [:generations (:generation/id recovery)
                                        :generation/status])))))

           false)
         token (when token-id (get-in recovery [:recovery/tokens token-id]))]
     (when-not (and generation authorized?
                    (= required-fence (:fence recovery))
                    (or (nil? token)
                        (and (= required-fence (:fence token))
                             (case (:parent/type parent)
                               :late-command
                               (= (:intent/id token)
                                  (get-in state [:commands (:parent/id parent)
                                                 :intent/id]))
                               true))))
       (fail "Recovery lacks a live durable parent or current fence"
             {:error/type :recovery/parent-authority
              :recovery/id (:recovery/id recovery)
              :parent parent :token/id token-id}))
     true)))

(defn- assert-recovery-parent-admission!
  [state recovery admission]
  (let [parent (:parent recovery)
        authorized?
        (case (:parent/type parent)
          :transition
          (let [transition (get-in state [:transitions (:parent/id parent)])
                candidate (get-in state [:generations (:generation/id recovery)])]
            (and (= (:parent/id parent) (:transition/id admission))
                 (= (:generation/id recovery) (:candidate-generation admission))
                 (contains? #{:candidate :ready :failed}
                            (:generation/status candidate))
                 (contains? #{:planned :applying :ready :committing
                              :recovery-failed}
                            (:status transition))))

          :process
          (let [process (get-in state [:processes (:parent/id parent)])]
            (and (= (:parent/id parent) (:process/id admission))
                 (contains? #{:running :cleanup-required :draining :failed
                              :revoked :orphaned}
                            (:status process))
                 (= (:generation/id recovery) (:generation/id process))
                 (= (:activation/id recovery) (:activation/id process))
                 (= (set (:lease-ids recovery)) (set (:lease-ids process)))
                 (some? (:external-ref process))
                 (:start/provenance process)
                 (every? #(process-token-authorized? process %)
                         (vals (:recovery/tokens recovery)))))

          :late-command
          (let [command (get-in state [:commands (:parent/id parent)])
                run (get-in state [:runs (:run/id parent)])]
            (and (= (:parent/id parent) (:command/id admission))
                 (= (:run/id parent) (:run/id admission) (:run/id command))
                 (= :completed (:status command))
                 (nil? (:late-recovery/id command))
                 (= (:generation/id recovery) (:generation/id command))
                 (= (:activation/id recovery) (:activation/id command))
                 (every? #(= (:intent/id command) (:intent/id %))
                         (vals (:recovery/tokens recovery)))
                 (or (not= :running (:status run))
                     (= :revoked
                        (get-in state [:generations (:generation/id recovery)
                                       :generation/status])))))

          false)]
    (when-not authorized?
      (fail "Recovery admission lacks its durable parent workflow"
            {:error/type :recovery/parent-authority
             :recovery/id (:recovery/id recovery) :parent parent}))))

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
    (let [parent-process-id
          (when (= :process (get-in recovery [:parent :parent/type]))
            (get-in recovery [:parent :parent/id]))
          parent-process (get-in state [:processes parent-process-id])]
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
        parent-process-id
        (when (= :process (get-in recovery [:parent :parent/type]))
          (get-in recovery [:parent :parent/id]))
        parent-process (get-in state [:processes parent-process-id])]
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
              (conj (event :process/status-changed
                           {:process/id parent-process-id
                            :from (:status parent-process)
                            :to :manual-reconciliation
                            :recovery/id id
                            :reason {:error/type :process/recovery-manual
                                     :recovery/id id
                                     :reason :retry-exhausted}})))
            {:recovery/id id :token/id token-id :status (:status command)})))

(defn- decide-recovery-manual [state command]
  (let [id (:recovery/id command)
        recovery (require-entity state :recoveries id)
        parent-process-id
        (when (= :process (get-in recovery [:parent :parent/type]))
          (get-in recovery [:parent :parent/id]))
        parent-process (get-in state [:processes parent-process-id])]
    (when (= :completed (:status recovery))
      (fail "Completed Recovery cannot enter Manual"
            {:error/type :recovery/already-completed}))
    (result (cond-> [(event :recovery/manual
                            {:recovery/id id :reason (:reason command)
                             :evidence (:evidence command)})]
              (and parent-process-id
                   (contains? #{:cleanup-required :failed :revoked :stopping}
                              (:status parent-process)))
              (conj (event :process/status-changed
                           {:process/id parent-process-id
                            :from (:status parent-process)
                            :to :manual-reconciliation
                            :recovery/id id
                            :reason {:error/type :process/recovery-manual
                                     :recovery/id id}})))
            {:recovery/id id :status :manual-reconciliation})))

(defn- decide-command-result-delivery-reserve [state command]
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
             :command/id id :receipt/id receipt-id
             :delivery/id delivery-id}))
    (let [reservation {:delivery/id delivery-id :receipt/id receipt-id
                       :application/authority-id
                       (:application/authority-id target)}]
      (cond
        (:result/delivery record)
        (result [] {:command/id id :status :delivered :duplicate? true})

        (:result/manual record)
        (result [] {:command/id id :status :manual-reconciliation
                    :duplicate? true})

        (:result/delivery-reservation record)
        (do
          (when-not (= reservation (:result/delivery-reservation record))
            (fail "Command result reservation is owned by another authority"
                  {:error/type :command/result-delivery-conflict
                   :command/id id
                   :prior (:result/delivery-reservation record)}))
          (result [] {:command/id id :status :reserved :duplicate? true}))

        :else
        (result [(event :command/result-delivery-reserved
                        (assoc reservation :command/id id))]
                {:command/id id :status :reserved :duplicate? false})))))

(def ^:private application-effect-receipt-keys
  #{:application-effect-receipt/id :application/authority-id
    :application-log/id :domain/registration-id :domain :delivery/id
    :input/event-id :input/offset :previous-root :next-root
    :writer/schema :writer/fence})

(defn- decide-command-result-delivered [state command]
  (let [id (:command/id command)
        record (require-entity state :commands id)
        target (:result/target record)
        reservation (:result/delivery-reservation record)
        evidence (:application/effect-receipt command)
        semantic (dissoc evidence :application-effect-receipt/id)]
    (when-not (and (= :completed (:status record))
                   (:application/trusted-boundary? command)
                   target reservation (map? evidence)
                   (= application-effect-receipt-keys (set (keys evidence)))
                   (= (:application-effect-receipt/id evidence)
                      (canonical/content-id :application-effect-receipt
                                            semantic))
                   (= (select-keys target
                                   [:application/authority-id
                                    :application-log/id
                                    :domain/registration-id :domain
                                    :delivery/id :writer/schema :writer/fence])
                      (select-keys evidence
                                   [:application/authority-id
                                    :application-log/id
                                    :domain/registration-id :domain
                                    :delivery/id :writer/schema :writer/fence]))
                   (= (:delivery/id reservation) (:delivery/id evidence))
                   (= (:receipt/id reservation) (:receipt/id command)))
      (fail "Command result terminal evidence does not close its reservation"
            {:error/type :command/result-delivery-evidence
             :command/id id}))
    (if-let [prior (:result/delivery record)]
      (do
        (when-not (= (:application-effect-receipt/id evidence)
                     (:application-effect-receipt/id prior))
          (fail "Command result was delivered under another effect Receipt"
                {:error/type :command/result-delivery-conflict
                 :command/id id :prior prior}))
        (result [] {:command/id id :status :delivered :duplicate? true}))
      (result [(event :command/result-delivered
                      {:command/id id
                       :delivery/id (:delivery/id evidence)
                       :receipt/id (:receipt/id command)
                       :application/effect-receipt evidence})]
              {:command/id id :status :delivered :duplicate? false}))))

(defn command-result-obligation?
  "A result-bearing Command remains live until one durable terminal closes
   delivery, cleanup, or Manual reconciliation."
  [state command]
  (let [recovery (get-in state [:recoveries (:late-recovery/id command)])
        cleanup-receipt?
        (some (fn [receipt-id]
                (let [receipt (get-in state [:receipts receipt-id])]
                  (and (= (:intent/id command) (:intent/id receipt))
                       (:recovery-token receipt))))
              (:trusted-receipt-ids state))]
    (and (= :completed (:status command))
         (or (:result/target command) cleanup-receipt?)
         (nil? (:result/delivery command))
         (nil? (:result/manual command))
         (not (contains? #{:completed :manual-reconciliation}
                         (:status recovery))))))

(defn late-command-result?
  "The single late predicate shared by Application, Supervisor and progress:
   a closed Run or revoked Generation forbids business-state use but preserves
   the exact cleanup continuation."
  [state command]
  (let [run (get-in state [:runs (:run/id command)])
        generation (get-in state [:generations (:generation/id command)])]
    (and (= :completed (:status command))
         (nil? (:result/delivery command))
         run
         (or (not= :running (:status run))
             (= :revoked (:generation/status generation))))))

(defn- decide-command-result-manual [state command]
  (let [id (:command/id command)
        record (require-entity state :commands id)]
    (when-not (and (:application/trusted-boundary? command)
                   (command-result-obligation? state record))
      (fail "Command result Manual lacks a live trusted obligation"
            {:error/type :command/result-manual-authority
             :command/id id}))
    (result [(event :command/result-manual
                    {:command/id id :reason (:reason command)
                     :evidence (:evidence command)})]
            {:command/id id :status :manual-reconciliation})))

(declare decide)

(def ^:private process-register-public-keys
  "Exact public Process construction grammar. Effect, inspection, Recovery,
   workflow, task and lifecycle fields are Kernel-owned."
  #{:process/id :generation/id :activation/id :process/type :handoff-mode
    :lease-ids :root-ids :adapter :fence :parent :deadline :timeout-policy})

(defn- decide-process-register [state command]
  (let [requested (:process command)
        generation (require-entity state :generations (:generation/id requested))
        authoritative {:fence (:fence generation)
                       :domain (if (contains? #{:candidate :ready :failed}
                                              (:generation/status generation))
                                 :candidate :production)}
        _ (reject-workflow-control! requested :process/register)
        extra-fields (set/difference (set (keys requested))
                                     process-register-public-keys)
        _ (when (seq extra-fields)
            (fail "Process registration contains Kernel-owned fields"
                  {:error/type :process/raw-provenance
                   :process/id (:process/id requested)
                   :fields extra-fields}))
        process (merge requested authoritative
                       (workflow-fields :process)
                       {:status :planned :workflow/type :process :attempt 0
                        :task-ids #{} :in-flight #{}})
        id (:process/id process)]
    (when (get-in state [:processes id])
      (fail "Process id already exists" {:error/type :process/duplicate}))
    (result [(event :process/registered {:process process})]
            {:process/id id :status :planned})))

(defn- process-absent-inspection?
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
      (fail "Process orphaning lacks current trusted absent inspection"
            {:error/type :process/orphan-inspection-required
             :process/id (:process/id process)
             :receipt/id receipt-id}))
    receipt-id))

(defn- decide-process-change-status [state command]
  (let [id (:process/id command)
        process (require-entity state :processes id)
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
            (fail "Process external reference must come from a trusted Receipt"
                  {:error/type :process/raw-external-ref :process/id id}))
        start-provenance
        (when (and (= :running to) (:start/receipt-id command))
          (process-start-provenance state process (:start/receipt-id command)))
        inspection-receipt-id
        (when (= :orphaned to)
          (assert-process-absent-inspection! state process command))]
    (when-not (contains? (get allowed from #{}) to)
      (fail "Illegal process status change"
            {:error/type :process/illegal-state :from from :to to}))
    (when (and (= :stopping to) (:external-ref process)
               (nil? requested-recovery)
               (not (completed-process-cleanup? process completed-parent)))
      (fail "Stopping an external Process must atomically bind Recovery"
            {:error/type :process/recovery-preimage-required :process/id id}))
    (when (and (= :stopping to) requested-recovery existing-recovery)
      (fail "Process stop Recovery identity is already owned"
            {:error/type :process/recovery-id-conflict
             :process/id id :recovery/id recovery-id
             :existing-parent (:parent existing-recovery)}))
    (when (and (= to :stopped) (seq (:in-flight process)))
      (fail "Process still has in-flight tasks"
            {:error/type :process/in-flight :tasks (:in-flight process)}))
    (when (and (= to :stopped)
               (seq (borrowers-of state (borrower-id :process id))))
      (fail "Process still has live child borrowers"
            {:error/type :process/borrowed
             :borrowers (borrowers-of state (borrower-id :process id))}))
    (when (and (= to :stopped) (:external-ref process)
               (not (completed-process-cleanup? process completed-parent))
               (not (process-absent-inspection?
                     state process (:orphan/inspection-receipt-id process))))
      (fail "External Process cannot stop without terminal cleanup evidence"
            {:error/type :process/terminal-evidence-required
             :process/id id}))
    (let [recovery-events
          (when (and (= :stopping to) requested-recovery
                     (nil? existing-recovery))
            (:events (decide state {:command/type :recovery/plan
                                    :recovery requested-recovery
                                    :parent/admission {:process/id id}})))
          status-event (event :process/status-changed
                              {:process/id id :from from :to to
                               :start/provenance start-provenance
                               :external-ref (:external-ref start-provenance)
                               :recovery/id
                               (or (when (= :stopping to) recovery-id)
                                   (when (and (contains? #{:stopping :stopped} to)
                                              (completed-process-cleanup?
                                               process completed-parent))
                                     (:recovery/id completed-parent)))
                               :inspection/receipt-id inspection-receipt-id
                               :reason (:reason command)})]
      (result (conj (vec recovery-events) status-event)
              {:process/id id :status to}))))

(defn- decide-inspection-plan [state command]
  (let [entity-kind (:entity/kind command)
        entity-id (:entity/id command)
        _ (when-not (true? (:inspection/trusted-boundary? command))
            (fail "Inspection planning requires trusted Dispatcher ingress"
                  {:error/type :inspection/trusted-ingress-required}))
        _ (canonical/assert-strict-edn! entity-kind :inspection/entity-kind)
        _ (canonical/assert-strict-edn! entity-id :inspection/entity-id)
        entity (case entity-kind
                 :lease (get-in state [:leases entity-id])
                 :process (get-in state [:processes entity-id])
                 (fail "Unsupported inspection entity"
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
                   (merge (workflow-fields :inspection))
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
      (fail "Inspection subject is not backed by unique effect authority"
            {:error/type :inspection/entity-authority
             :entity/kind entity-kind :entity/id entity-id
             :errors (vec errors)}))
    (when (get-in state [:intents intent-id])
      (fail "Inspection Intent id already exists"
            {:error/type :intent/duplicate :intent/id intent-id}))
    (result [(event :intent/created {:intent intent})]
            {:intent/id intent-id :status :pending})))

(defn- decide-receipt-record [state command]
  (let [receipt (:receipt command)
        intent (require-entity state :intents (:intent/id receipt))
        effect-owner (:effect/owner intent)
        process (when (= :process (:owner/type effect-owner))
                  (get-in state [:processes (:owner/id effect-owner)]))
        expected-runtime-id
        (get-in state
                [:builds
                 (get-in state [:generations (:generation/id intent) :build/id])
                 :catalog-runtime :catalog-runtime/id])]
    (when-not (true? (:receipt/trusted-boundary? command))
      (fail "Receipt does not originate at the trusted Dispatcher boundary"
            {:error/type :receipt/trusted-ingress-required}))
    (canonical/assert-edn! receipt :receipt)
    (canonical/assert-content-id! :receipt :receipt/id receipt)
    (when-not (contains? receipt-statuses (:status receipt))
      (fail "Receipt status is not a registered terminal status"
            {:error/type :receipt/unknown-status :status (:status receipt)}))
    (when-not (contains? #{:pending :dispatched :manual-reconciliation}
                         (:status intent))
      (fail "Intent already has a terminal receipt"
            {:error/type :receipt/duplicate}))
    (when-not (= (:operation/id intent) (:operation/id receipt))
      (fail "Receipt operation does not match its intent"
            {:error/type :receipt/operation-mismatch}))
    (when (= :execute (:result/type receipt))
      (let [expected-subject
            (canonical/content-id
             :intent-subject
             (select-keys intent
                          [:intent/id :operation/id :generation/id
                           :activation/id :domain :fence :catalog/id :grant/id
                           :adapter :operation :idempotency-key :effect/owner]))]
        (when-not (and (= 2 (:result/version receipt))
                       (= expected-subject (:subject/id receipt)))
          (fail "Execute Receipt does not bind the complete current subject"
                {:error/type :receipt/subject-mismatch
                 :expected expected-subject :actual (:subject/id receipt)}))))
    (when (and (= :process/start (:operation intent))
               (nil? effect-owner))
      (fail "Process start Receipt requires a reserved durable owner"
            {:error/type :process/start-owner-required
             :intent/id (:intent/id intent)}))
    (when (and (= :possibly-applied (:effect/status receipt))
               (not= :process (:owner/type effect-owner)))
      (fail "Possibly-applied Receipt requires a durable Process owner"
            {:error/type :receipt/possibly-applied-owner-required
             :intent/id (:intent/id intent)}))
    (when (and (= :succeeded (:status receipt))
               (contains? #{:required :release :custom}
                          (:recovery-policy intent))
               (nil? (:recovery-token receipt)))
      (fail "Recoverable operation succeeded without a recovery token"
            {:error/type :receipt/missing-recovery-token}))
    (when (and effect-owner (= :failed (:status receipt)))
      (case (:effect/status receipt)
        :not-applied
        (when (or (contains? receipt :external-ref)
                  (contains? receipt :result)
                  (contains? receipt :recovery-token))
          (fail "A not-applied Process failure cannot report an external effect"
                {:error/type :receipt/failed-effect-contradiction}))

        :possibly-applied
        (when-not (and (some? (:external-ref receipt))
                       (map? (:result receipt))
                       (map? (:recovery-token receipt)))
          (fail "A possibly-applied Process failure requires recovery provenance"
                {:error/type :receipt/partial-effect-recovery-required}))

        (fail "Failed Process Receipt lacks an exact effect status"
              {:error/type :receipt/failed-effect-status
               :effect/status (:effect/status receipt)})))
    (when-let [token (:recovery-token receipt)]
      (when-not (and (= (:catalog/id intent) (:catalog/id token))
                     (= expected-runtime-id (:catalog-runtime/id token))
                     (some? (:handler token))
                     (pos-int? (:handler/version token)))
        (fail "Recovery Token lacks pinned Catalog or handler version"
              {:error/type :recovery/token-unpinned
               :intent/catalog (:catalog/id intent)
               :token/catalog (:catalog/id token)
               :expected-runtime/id expected-runtime-id
               :token-runtime/id (:catalog-runtime/id token)
               :handler (:handler token)
               :handler/version (:handler/version token)})))
    (when (and process
               (or (= :succeeded (:status receipt))
                   (= :possibly-applied (:effect/status receipt))))
      (assert-process-receipt-subject! state process receipt intent))
    (when effect-owner
      (when-not (and (= :process (:owner/type effect-owner))
                     process
                     (= :starting (:status process))
                     (= (:intent/id intent) (:start/intent-id process))
                     (= :process/start (:operation intent))
                     (= (:generation/id process) (:generation/id intent))
                     (= (:activation/id process) (:activation/id intent)))
        (fail "Receipt cannot complete a different effect owner"
              {:error/type :receipt/effect-owner-mismatch
               :effect/owner effect-owner}))
      (when-let [existing (get-in state
                                  [:effect-receipt-owners (:receipt/id receipt)])]
        (fail "Effect Receipt has already been consumed"
              {:error/type :receipt/already-consumed
               :receipt/id (:receipt/id receipt)
               :existing-owner existing})))
    (let [process-provenance
          (when (and effect-owner
                     (or (= :succeeded (:status receipt))
                         (and (= :failed (:status receipt))
                              (= :possibly-applied (:effect/status receipt)))))
            (when-not (:external-ref receipt)
              (fail "Successful Process start Receipt has no external identity"
                    {:error/type :process/start-external-ref-required
                     :process/id (:process/id process)}))
            (when-let [[other-id _]
                       (some (fn [[other-id other]]
                               (when (and (not= other-id (:process/id process))
                                          (= (:external-ref receipt)
                                             (:external-ref other))
                                          (not (contains? #{:stopped :orphaned}
                                                          (:status other))))
                                 [other-id other]))
                             (:processes state))]
              (fail "Process external identity is already owned"
                    {:error/type :process/external-ref-conflict
                     :process/id (:process/id process)
                     :other-process/id other-id
                     :external-ref (:external-ref receipt)}))
            (process-start-provenance-value process receipt intent))
          base-events
          [(event :receipt/recorded
                  {:receipt receipt
                   :receipt/trusted-boundary?
                   (true? (:receipt/trusted-boundary? command))})]
          base-events
          (cond-> base-events
            process-provenance
            (conj (event :effect-receipt/claimed
                         {:receipt/id (:receipt/id receipt)
                          :owner effect-owner})
                  (event :process/status-changed
                         {:process/id (:process/id process)
                          :from :starting
                          :to (if (= :succeeded (:status receipt))
                                :running :cleanup-required)
                          :start/provenance process-provenance
                          :external-ref (:external-ref process-provenance)
                          :reason (when (= :failed (:status receipt))
                                    {:error/type
                                     :process/start-possibly-applied})}))

            (and effect-owner (= :failed (:status receipt))
                 (nil? process-provenance))
            (conj (event :process/status-changed
                         {:process/id (:process/id process)
                          :from :starting :to :failed
                          :reason {:error/type :process/start-failed}})))]
      (result (cond-> base-events
                (= :lease/release (:intent/kind intent))
                (conj (event :lease/release-result
                             {:lease/id (:lease/id intent)
                              :intent/id (:intent/id intent)
                              :receipt/id (:receipt/id receipt)
                              :status (:status receipt)
                              :error (:error receipt)}))

                (and (= :failed (:status receipt))
                     (:generation-release/id intent))
                (conj (event :generation/release-blocked
                             {:generation/id (:generation-release/id intent)
                              :lease/id (:lease/id intent)
                              :intent/id (:intent/id intent)
                              :receipt/id (:receipt/id receipt)
                              :reason (or (:error receipt)
                                          (:result receipt))})))
              {:receipt/id (:receipt/id receipt) :status (:status receipt)}))))

(defn decide
  "Purely validates a command and returns the event batch and reply.
   IDs and time are explicit command inputs so replay has no hidden randomness."
  [state command]
  (case (:command/type command)
    :audit/record
    (let [record (:record command)]
      (canonical/assert-edn! record :audit-record)
      (when-not (map? record)
        (fail "Audit record must be a map"
              {:error/type :audit/record-grammar}))
      (when (contains? #{:process/task-result :process/task-cancelled}
                       (:audit/type record))
        (fail "Kernel-reserved Process task audit type is not public"
              {:error/type :audit/reserved-type
               :audit/type (:audit/type record)}))
      (when (= :refinement/desired-state (:audit/type record))
        (let [current (:refinement/desired state)
              expected-sequence (inc (long (or (:desired/sequence current) 0)))
              expected-root (canonical/content-id
                             :desired-components (:desired/components record))]
          (when-not (and (= expected-sequence (:desired/sequence record))
                         (= (:desired/root-id current)
                            (:desired/previous-root-id record))
                         (= expected-root (:desired/root-id record)))
            (fail "Desired pointer update failed ordered CAS validation"
                  {:error/type :refinement/desired-cas
                   :expected-sequence expected-sequence
                   :actual-sequence (:desired/sequence record)
                   :expected-previous (:desired/root-id current)
                   :actual-previous (:desired/previous-root-id record)
                   :expected-root expected-root
                   :actual-root (:desired/root-id record)}))))
      (result [(event :audit/recorded {:record record})] {:status :recorded}))

    :catalog/bootstrap
    (let [supplied-catalogs (:catalogs command)
          _ (when-not (vector? supplied-catalogs)
              (fail "Catalog registry must be a strict EDN vector"
                    {:error/type :catalog/non-strict-input
                     :class (some-> supplied-catalogs class str)}))
          _ (canonical/assert-strict-edn! supplied-catalogs :catalog-registry)
          catalogs (vec (sort-by :catalog/id supplied-catalogs))
          catalog-map (into {} (map (juxt :catalog/id identity)) catalogs)
          authority-id (:bootstrap/authority-id command)
          root-id (canonical/content-id :catalog-trust-root catalogs)]
      (doseq [catalog catalogs]
        (canonical/assert-edn! catalog :catalog)
        (canonical/assert-content-id! :catalog :catalog/id catalog))
      (when-not (= (count catalogs) (count catalog-map))
        (fail "Catalog bootstrap contains duplicate identities"
              {:error/type :catalog/trust-root-duplicate}))
      (when-not (= root-id (:catalog-trust-root/id command))
        (fail "Catalog trust root does not match its exact Catalog set"
              {:error/type :catalog/trust-root-mismatch
               :expected root-id
               :actual (:catalog-trust-root/id command)}))
      (when (:catalog-trust-root state)
        (fail "Catalog trust root is immutable after initial bootstrap"
              {:error/type :catalog/trust-root-already-configured}))
      (when (seq (:trusted-catalogs state))
        (fail "Legacy Catalog trust registry has no authenticated root"
              {:error/type :catalog/legacy-trust-root-unverified}))
      (result (into [(event :catalog/trust-root-configured
                            {:bootstrap/authority-id authority-id
                             :catalog-trust-root/id root-id})]
                    (map #(event :catalog/trusted {:catalog %}) catalogs))
              {:catalog-trust-root/id root-id :status :configured}))

    :checkpoint/anchor
    (let [anchor (:checkpoint command)
          trust (:catalog-trust-root state)
          authoritative {:kernel/root (:kernel/root state)
                         :journal/offset (:journal/offset state)
                         :schema/version checkpoint-schema-version
                         :bootstrap/authority-id (:bootstrap/authority-id trust)
                         :catalog-trust-root/id (:catalog-trust-root/id trust)}]
      (canonical/assert-strict-edn! anchor :checkpoint-anchor)
      (when-not (and (:checkpoint/id anchor)
                     (nat-int? (:journal/offset anchor))
                     (string? (:checkpoint/hash anchor))
                     (= authoritative
                        (select-keys anchor (keys authoritative))))
        (fail "Checkpoint anchor does not describe the current Kernel State"
              {:error/type :checkpoint/anchor-mismatch
               :checkpoint anchor
               :state/offset (:journal/offset state)
               :state/root (:kernel/root state)}))
      (when (get-in state [:checkpoint-anchors (:checkpoint/id anchor)])
        (fail "Checkpoint id is already anchored"
              {:error/type :checkpoint/duplicate
               :checkpoint/id (:checkpoint/id anchor)}))
      (result [(event :checkpoint/anchored anchor)]
              {:checkpoint/id (:checkpoint/id anchor)
               :checkpoint/hash (:checkpoint/hash anchor)
               :status :anchored}))

    :program/register
    (let [program (:program command)]
      (canonical/assert-edn! program :program)
      (canonical/assert-content-id! :program :program/id program)
      (when-not (get-in state [:trusted-catalogs (:catalog/id program)])
        (fail "Program Catalog is not authorized by the deployment registry"
              {:error/type :catalog/untrusted
               :catalog/id (:catalog/id program)}))
      (when-let [old (get-in state [:programs (:program/id program)])]
        (when-not (= old program)
          (fail "Program id is immutable" {:error/type :program/immutable})))
      (result [(event :program/registered {:program program})]
              {:program/id (:program/id program)}))

    :build/register
    (let [build (:build command)
          registered-program (require-entity state :programs (:program/id build))
          trusted-catalog (get-in state [:trusted-catalogs (:catalog/id build)])]
      (canonical/assert-edn! build :build)
      (canonical/assert-content-id! :build :build/id build)
      (catalog-runtime/assert-build-runtime! build)
      (when-not (= trusted-catalog (:catalog build))
        (fail "Build Catalog is not the immutable deployment-authorized preimage"
              {:error/type :catalog/untrusted
               :catalog/id (:catalog/id build)}))
      (when-let [errors (seq (build-program-closure-errors registered-program build))]
        (fail "Build is not the closed compilation of its registered Program"
              {:error/type :build/program-closure :errors (vec errors)
               :program/id (:program/id build) :build/id (:build/id build)}))
      (when-let [old (get-in state [:builds (:build/id build)])]
        (when-not (= old build)
          (fail "Build id is immutable" {:error/type :build/immutable})))
      (result [(event :build/registered {:build build})]
              {:build/id (:build/id build)}))

    :transition/plan
    (let [tx (:transition command)]
      (when (get-in state [:transitions (:transition/id tx)])
        (fail "Transition already exists" {:error/type :transition/duplicate}))
      (result [(event :transition/planned
                      {:transition (assoc tx :status :planned)})]
              {:transition/id (:transition/id tx)}))

    :transition/change-status
    (let [id (:transition/id command)
          tx (require-entity state :transitions id)
          to (:status command)
          allowed {:planned #{:applying :aborting}
                   :applying #{:ready :aborting}
                   :ready #{:committing :aborting}
                   :committing #{:committed :aborting}
                   :aborting #{:aborted :recovery-failed
                               :manual-reconciliation}
                   :recovery-failed #{:aborting :manual-reconciliation}}
          from (:status tx)
          requested-recovery
          (when-let [recovery (:recovery command)]
            (assoc recovery :parent {:parent/type :transition
                                     :parent/id id}))
          recovery-id (:recovery/id requested-recovery)
          existing-recovery (get-in state [:recoveries recovery-id])]
      (when-not (contains? (get allowed from #{}) to)
        (fail "Illegal transition status change"
              {:error/type :transition/illegal-state :from from :to to}))
      (when (and (= :aborting to)
                 (nil? (:candidate-generation command)))
        (fail "Aborting transition must bind its Candidate Generation"
              {:error/type :transition/candidate-generation-required
               :transition/id id}))
      (when-let [generation-id (:candidate-generation command)]
        (require-entity state :generations generation-id))
      (when (and (= :aborting to) (nil? requested-recovery))
        (fail "Aborting transition must atomically persist its Recovery preimage"
              {:error/type :transition/recovery-preimage-required
               :transition/id id}))
      (when (= :aborting to)
        (when-not (= (:candidate-generation command)
                     (:generation/id requested-recovery))
          (fail "Abort Recovery belongs to another Generation"
                {:error/type :transition/recovery-generation-mismatch
                 :transition/id id :recovery/id recovery-id}))
        (when (and existing-recovery
                   (not= (select-keys existing-recovery
                                      [:recovery/id :generation/id :activation/id
                                       :lease-ids :recovery/graph :recovery/tokens])
                         (select-keys requested-recovery
                                      [:recovery/id :generation/id :activation/id
                                       :lease-ids :recovery/graph :recovery/tokens])))
          (fail "Abort Recovery identity is immutable"
                {:error/type :transition/recovery-preimage-mismatch
                 :transition/id id :recovery/id recovery-id})))
      (let [recovery-events
            (when (and (= :aborting to) (nil? existing-recovery))
              (:events (decide state {:command/type :recovery/plan
                                      :recovery requested-recovery
                                      :parent/admission
                                      {:transition/id id
                                       :candidate-generation
                                       (:candidate-generation command)}})))
            transition-event
            (event :transition/status-changed
                   {:transition/id id :from from :to to
                    :failure (:failure command)
                    :candidate-generation (:candidate-generation command)
                    :recovery/id (when (= :aborting to) recovery-id)
                    :work/remaining
                    (when (= :aborting to)
                      (generation-release-drain-budget
                       (count (get-in state
                                      [:generations
                                       (:candidate-generation command)
                                       :lease-ids]))))})]
        (result (conj (vec recovery-events) transition-event)
                {:transition/id id :status to})))

    :generation/stage
    (let [requested (:generation command)
          build (require-entity state :builds (:build/id requested))
          authoritative {:program/id (:program/id build)
                         :catalog/id (:catalog/id build)
                         :binding-snapshot (get-in build [:ir :ir/bindings])
                         :fence (:fence state)}
          _ (doseq [[field expected] authoritative
                    :when (and (contains? requested field)
                               (not= expected (get requested field)))]
              (fail "Generation field does not match its Build Manifest"
                    {:error/type :generation/manifest-mismatch
                     :field field :expected expected :actual (get requested field)}))
          generation (-> requested
                         (merge authoritative)
                         (assoc :generation/status :candidate))
          id (:generation/id generation)]
      (canonical/assert-edn! generation :generation)
      (doseq [lease-id (:lease-ids generation)]
        (let [lease (require-entity state :leases lease-id)]
          (when (and (physical-lease? lease)
                     (seq (:owner-generations lease)))
            (fail "Candidate cannot stage an already-owned physical Lease"
                  {:error/type :generation/physical-lease-domain-conflict
                   :generation/id id :lease/id lease-id
                   :owners (:owner-generations lease)}))))
      (when (and (:program/id generation)
                 (not= (:program/id generation)
                       (get-in state [:builds (:build/id generation) :program/id])))
        (fail "Generation Program does not match its Build"
              {:error/type :generation/program-mismatch}))
      (let [activations (vec (:activations command))]
        (when-not (= (count activations) (count (set (map :activation/id activations))))
          (fail "Activation ids must be unique within a Generation"
                {:error/type :generation/duplicate-activation}))
        (when-let [activation-id (some #(when (contains? (:activations state) %) %)
                                      (map :activation/id activations))]
          (fail "Activation id is globally immutable"
                {:error/type :generation/activation-duplicate
                 :activation/id activation-id}))
        (when-not (= (set (:activation-ids generation))
                     (set (map :activation/id activations)))
          (fail "Generation activation manifest is inconsistent"
                {:error/type :generation/activation-set}))
        (when-let [invalid (some #(when-not (= id (:generation/id %)) %) activations)]
          (fail "Activation belongs to another Generation"
                {:error/type :generation/activation-attribution
                 :activation/id (:activation/id invalid)})))
      (when (get-in state [:generations id])
        (fail "Generation already exists" {:error/type :generation/duplicate :id id}))
      (result [(event :generation/staged
                      {:generation generation
                       :activations (vec (:activations command))})]
              {:generation/id id :status :candidate}))

    :generation/fail
    (let [id (:generation/id command)
          generation (require-entity state :generations id)]
      (when-not (contains? #{:candidate :ready} (:generation/status generation))
        (fail "Only an unpublished generation can fail"
              {:error/type :generation/illegal-state}))
      (result [(event :generation/failed {:generation/id id
                                          :reason (:reason command)})]
              {:generation/id id :status :failed}))

    :generation/ready
    (let [id (:generation/id command)
          generation (require-entity state :generations id)]
      (when-not (= :candidate (:generation/status generation))
        (fail "Only a candidate generation can become ready"
              {:error/type :generation/illegal-state}))
      (assert-generation-manifest-ready! state generation)
      (result [(event :generation/ready {:generation/id id})]
              {:generation/id id :status :ready}))

    :generation/activate
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          previous (:active-generation state)]
      (when-not (contains? #{:ready :retained} (:generation/status generation))
        (fail "Only ready or retained generations can be activated"
              {:error/type :generation/not-ready :id id}))
      (assert-generation-manifest-ready! state generation)
      (when-let [intent-id
                 (some (fn [[intent-id intent]]
                         (when (and (= id (:generation/id intent))
                                    (contains? #{:pending :dispatched}
                                               (:status intent)))
                           intent-id))
                       (:intents state))]
        (fail "Generation has an unfinished Intent"
              {:error/type :generation/pending-intent :intent/id intent-id}))
      (result [(event :generation/activated
                      {:new-generation id
                       :previous-generation previous
                       :transition/id (:transition/id command)})]
              {:generation/id id :previous-generation previous}))

    :generation/retain
    (let [id (:generation/id command)
          generation (require-entity state :generations id)]
      (when-not (= :draining (:generation/status generation))
        (fail "Only a draining generation can be retained"
              {:error/type :generation/illegal-state}))
      (when-not (empty? (borrowers-of state id))
        (fail "Generation still has live borrowers"
              {:error/type :generation/borrowed :borrowers (borrowers-of state id)}))
      (result [(event :generation/retained {:generation/id id
                                            :policy (:policy command)})]
              {:generation/id id :status :retained}))

    :generation/drain
    (let [id (:generation/id command)
          generation (require-entity state :generations id)]
      (when-not (contains? #{:active :ready} (:generation/status generation))
        (fail "Generation cannot enter draining"
              {:error/type :generation/illegal-state}))
      (result [(event :generation/draining {:generation/id id
                                            :reason (:reason command)
                                            :deadline (:deadline command)
                                            :timeout-policy
                                            (or (:timeout-policy command)
                                                :manual-reconciliation)
                                            :on-unknown
                                            (or (:on-unknown command)
                                                :manual-reconciliation)
                                            :workflow/type :generation-release
                                            ;; A physical child contributes one
                                            ;; Intent, one releasing Lease and
                                            ;; up to one unit retained in the
                                            ;; release workflow. Reserve all of
                                            ;; them plus a strict descent unit.
                                            :work-budget
                                            (generation-release-drain-budget
                                             (count (:lease-ids generation)))
                                            :work/remaining
                                            (generation-release-drain-budget
                                             (count (:lease-ids generation)))})]
              {:generation/id id :status :draining}))

    :generation/release
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          provenance (:release/provenance command)
          source (:source provenance)
          order (release-order state (:lease-ids generation))
          requested-intents (or (:release-intents command) {})
          retry-max (or (:retry/max command) 2)]
      (case source
        :external
        (when-not (and (some? (:admission/id provenance))
                       (contains? #{:failed :retained :revoked}
                                  (:generation/status generation)))
          (fail "External release requires an explicit root admission"
                {:error/type :generation/release-external-admission
                 :generation/id id :provenance provenance}))

        :generation-drain
        (when-not (and (= id (:generation/id provenance))
                       (= :draining (:generation/status generation)))
          (fail "Drain release provenance does not identify the live parent"
                {:error/type :generation/release-drain-provenance
                 :generation/id id :provenance provenance}))

        :transition-abort
        (let [transition (get-in state [:transitions (:transition/id provenance)])]
          (when-not (and (= :aborting (:status transition))
                         (= id (:candidate-generation transition))
                         (pos-int? (:work/remaining transition)))
            (fail "Abort release provenance does not identify a live transition parent"
                  {:error/type :generation/release-abort-provenance
                   :generation/id id :provenance provenance})))

        (fail "Generation release provenance is required"
              {:error/type :generation/release-provenance-required
               :generation/id id}))
      (when-not (and (pos-int? retry-max)
                     (<= retry-max generation-release-max-attempts))
        (fail "Generation release total attempt limit is outside the trusted bound"
              {:error/type :generation/release-retry-limit
               :retry/max retry-max
               :maximum generation-release-max-attempts}))
      (when-not (contains? #{:draining :retained :failed :revoked}
                           (:generation/status generation))
        (fail "Generation state does not allow release"
              {:error/type :generation/illegal-state}))
      (when-not (releasable? state id)
        (fail "Generation is protected from release"
              {:error/type :generation/not-releasable
               :borrowers (borrowers-of state id)}))
      (let [obligations
            (into {}
                  (map (fn [lease-id]
                         (let [lease (require-entity state :leases lease-id)
                               other-owners (disj (set (:owner-generations lease)) id)]
                           (cond
                             (seq other-owners)
                             [lease-id {:lease/id lease-id :mode :shared
                                        :status :completed}]

                             (nil? (:external-ref lease))
                             [lease-id {:lease/id lease-id :mode :virtual
                                        :status :completed}]

                             :else
                             (let [token (:recovery-token lease)
                                   supplied-token
                                   (when-let [supplied
                                              (get (:release-tokens command) lease-id)]
                                     (pinned-recovery-token state supplied))
                                   _ (when (and supplied-token (not= token supplied-token))
                                       (fail "Caller-supplied release token does not match Lease"
                                             {:error/type :generation/release-token-mismatch
                                              :lease/id lease-id}))
                                   _ (when-not token
                                       (fail "Physical Lease has no pinned Recovery Token"
                                             {:error/type :generation/release-token-missing
                                              :lease/id lease-id}))
                                   _ (when-not (and (= (:catalog/id generation)
                                                      (:catalog/id token))
                                                    (= (get-in state
                                                               [:builds
                                                                (:build/id generation)
                                                                :catalog-runtime
                                                                :catalog-runtime/id])
                                                       (:catalog-runtime/id token))
                                                    (some? (:handler token))
                                                    (pos-int? (:handler/version token))
                                                    (= (:fence lease) (:fence token)))
                                       (fail "Physical Lease Recovery Token is not pinned"
                                             {:error/type :generation/release-token-unpinned
                                              :lease/id lease-id}))
                                   requested (get requested-intents lease-id)
                                   _ (when-not (:intent/id requested)
                                       (fail "Physical Lease release requires a durable Intent identity"
                                             {:error/type :generation/release-intent-missing
                                              :lease/id lease-id}))
                                   intent (generation-release-intent
                                           generation lease
                                           (merge requested
                                                  {:deadline
                                                   (or (:deadline requested)
                                                       (:deadline command))
                                                   :timeout-policy
                                                   (or (:timeout-policy requested)
                                                       (:timeout-policy command)
                                                       :manual-reconciliation)
                                                   :on-unknown
                                                   (or (:on-unknown requested)
                                                       (:on-unknown command)
                                                       :manual-reconciliation)
                                                   :attempt 1
                                                   :retry/max retry-max})
                                           token)]
                               [lease-id {:lease/id lease-id :mode :physical
                                          :status :pending
                                          :intent/id (:intent/id intent)
                                          :recovery-token token
                                          :catalog/id (:catalog/id token)
                                          :catalog-runtime/id
                                          (:catalog-runtime/id token)
                                          :handler (:handler token)
                                          :handler/version (:handler/version token)
                                          :fence (:fence generation)
                                          :attempt 1
                                          :deadline (or (:deadline command)
                                                        (:deadline intent))
                                          :retry/max retry-max
                                          :on-unknown (or (:on-unknown command)
                                                          (:on-unknown intent)
                                                          :manual-reconciliation)
                                          :intent intent}]))))
                       order))
            physical (keep (fn [lease-id]
                             (let [obligation (get obligations lease-id)]
                               (when (= :physical (:mode obligation))
                                 [lease-id obligation])))
                           order)
            workflow (merge
                      (workflow-fields :generation-release
                                       (max 1 (count physical)))
                      {:generation-release/id id
                       :generation/id id
                       :status :in-progress
                       :lease-order order
                       :obligations obligations
                       :attempt 1
                       :deadline (:deadline command)
                       :retry/max retry-max
                       :retry/remaining (dec retry-max)
                       :timeout-policy (or (:timeout-policy command)
                                           :manual-reconciliation)
                       :on-unknown (or (:on-unknown command)
                                       :manual-reconciliation)
                       :workflow/type :generation-release
                       :work/remaining (max 1 (count physical))})
            plan-event (event :generation/release-planned
                              {:generation/id id :workflow workflow
                               :release/provenance provenance})
            lease-events
            (mapv (fn [[lease-id obligation]]
                    (event :lease/release-planned
                           {:lease/id lease-id :intent (:intent obligation)
                            :generation-release/id id
                            :attempt 1 :attempted-at (:attempted-at command)
                            :deadline (:deadline obligation)
                            :timeout-policy (:timeout-policy workflow)
                            :on-unknown (:on-unknown obligation)}))
                  physical)
            final? (empty? physical)
            events (cond-> (into [plan-event] lease-events)
                     final? (conj (event :generation/release-finalized
                                         {:generation/id id :status :released})))]
        (result events {:generation/id id
                        :status (if final? :released :release-planned)
                        :release/obligations (count obligations)})))

    :generation/release-block
    (let [id (:generation/id command)
          intent-id (:intent/id command)
          workflow (require-entity state :generation-releases id)
          intent (require-entity state :intents intent-id)
          lease-id (:lease/id intent)
          obligation (get-in workflow [:obligations lease-id])
          reason (:reason command)
          evidence (:evidence command)]
      (when-not (= :in-progress (:status workflow))
        (fail "Generation release workflow is not in progress"
              {:error/type :generation/release-not-planned
               :generation/id id}))
      (when-not (and (= :lease/release (:intent/kind intent))
                     (= id (:generation-release/id intent))
                     (= intent-id (:intent/id obligation))
                     (= :physical (:mode obligation))
                     (contains? #{:pending :dispatched} (:status intent)))
        (fail "Dispatch failure does not identify a pending release obligation"
              {:error/type :generation/release-block-attribution
               :generation/id id :intent/id intent-id}))
      (when-not (contains? #{:missing-adapter :missing-handler
                             :special-authority-rejected :registry-mismatch
                             :dispatch-failed :invalid-adapter-result}
                           reason)
        (fail "Release dispatch failure reason is not registered"
              {:error/type :generation/release-block-reason :reason reason}))
      (canonical/assert-edn! evidence :generation-release-block-evidence)
      (result [(event :intent/manual
                      {:intent/id intent-id :reason reason
                       :evidence evidence :allowed-actions #{:retry :abandon}})
               (event :lease/release-result
                      {:lease/id lease-id :intent/id intent-id
                       :receipt/id nil :status :failed
                       :error {:error/type reason :evidence evidence}})
               (event :generation/release-blocked
                      {:generation/id id :lease/id lease-id
                       :intent/id intent-id :receipt/id nil
                       :reason {:error/type reason :evidence evidence}})]
              {:generation/id id :intent/id intent-id
               :status :manual-reconciliation}))

    :generation/release-finalize
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          workflow (require-entity state :generation-releases id)
          obligations (:obligations workflow)
          physical (filter (fn [[_ obligation]]
                             (= :physical (:mode obligation))) obligations)
          unfinished (into {}
                           (remove (fn [[lease-id _]]
                                     (contains? #{:release-succeeded :released}
                                                (get-in state [:leases lease-id :state]))))
                           physical)
          manual? (boolean (:manual? command))]
      (when-not (= :release-planned (:generation/status generation))
        (fail "Generation has no release workflow to finalize"
              {:error/type :generation/release-not-planned}))
      (when (and (seq unfinished) (not manual?))
        (fail "Generation release still has unfinished physical obligations"
              {:error/type :generation/release-incomplete
               :lease-ids (set (keys unfinished))}))
      (result [(event :generation/release-finalized
                      {:generation/id id
                       :status (if (seq unfinished)
                                 :manual-reconciliation :released)
                       :manual-lease-ids (set (keys unfinished))
                       :reason (:reason command)})]
              {:generation/id id
               :status (if (seq unfinished)
                         :manual-reconciliation :released)}))

    :generation/release-resolve
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          workflow (require-entity state :generation-releases id)
          action (:action command)
          operator (:operator/id command)
          evidence (:evidence command)
          obligations (:obligations workflow)
          unfinished (set (for [[lease-id obligation] obligations
                                :when (and (= :physical (:mode obligation))
                                           (not= :completed (:status obligation)))]
                            lease-id))]
      (when-not (and (= :manual-reconciliation (:generation/status generation))
                     (= :manual-reconciliation (:status workflow)))
        (fail "Generation release is not awaiting Manual resolution"
              {:error/type :generation/release-not-manual
               :generation/id id}))
      (when-not (qualified-keyword? operator)
        (fail "Manual release resolution requires an attributed operator"
              {:error/type :generation/release-operator :operator/id operator}))
      (canonical/assert-edn! evidence :generation-release-resolution-evidence)
      (case action
        :retry
        (let [attempt (:attempt workflow)
              retry-max (:retry/max workflow)
              retry-remaining (:retry/remaining workflow)
              _ (when-not (and (pos-int? retry-remaining)
                               (< attempt retry-max))
                  (fail "Generation release retry fuel is exhausted"
                        {:error/type :generation/release-retry-exhausted
                         :generation/id id :attempt attempt
                         :retry/max retry-max
                         :retry/remaining retry-remaining}))
              next-attempt (inc attempt)
              requested (:release-intents command)
              _ (when-not (= unfinished (set (keys requested)))
                  (fail "Retry must replace every unfinished release Intent"
                        {:error/type :generation/release-retry-coverage
                         :unfinished unfinished :provided (set (keys requested))}))
              intents
              (into {}
                    (map (fn [lease-id]
                           (let [lease (require-entity state :leases lease-id)
                                 requested-intent (get requested lease-id)
                                 _ (when-not (:intent/id requested-intent)
                                     (fail "Retry requires a fresh durable Intent id"
                                           {:error/type
                                            :generation/release-intent-missing
                                            :lease/id lease-id}))
                                 _ (when (get-in state
                                                 [:intents
                                                  (:intent/id requested-intent)])
                                     (fail "Retry Intent id is not fresh"
                                           {:error/type :intent/duplicate
                                            :intent/id
                                            (:intent/id requested-intent)}))
                                 intent (generation-release-intent
                                         generation lease
                                         (merge requested-intent
                                                {:attempt next-attempt
                                                 :retry/max retry-max
                                                 :deadline
                                                 (or (:deadline requested-intent)
                                                     (:deadline workflow))
                                                 :timeout-policy
                                                 (or (:timeout-policy requested-intent)
                                                     (:timeout-policy workflow)
                                                     :manual-reconciliation)
                                                 :on-unknown
                                                 (or (:on-unknown requested-intent)
                                                     (:on-unknown workflow)
                                                     :manual-reconciliation)})
                                         (:recovery-token lease))]
                             [lease-id intent])))
                    unfinished)]
          (when-not (= (count intents)
                       (count (set (map (comp :intent/id val) intents))))
            (fail "Retry Intent ids must be unique"
                  {:error/type :generation/release-retry-duplicate-intent}))
          (result [(event :generation/release-retry-planned
                          {:generation/id id :intents intents
                           :attempt next-attempt
                           :retry/remaining (dec retry-remaining)
                           :operator/id operator :evidence evidence})]
                  {:generation/id id :status :release-planned
                   :retry-count (count intents)}))

        :confirm-external-state
        (let [observations (:observations command)
              confirmed (set (keys observations))]
          (when-not (and (seq confirmed) (set/subset? confirmed unfinished))
            (fail "Manual confirmation must target unfinished Lease obligations"
                  {:error/type :generation/release-confirmation-coverage
                   :unfinished unfinished :confirmed confirmed}))
          (doseq [[lease-id observation] observations]
            (canonical/assert-edn! observation :external-state-observation)
            (canonical/assert-content-id! :external-observation
                                          :observation/id observation)
            (when-not (and (= :absent (:status observation))
                           (= lease-id (:lease/id observation)))
              (fail "Manual confirmation must prove the external object absent"
                    {:error/type :generation/release-observation
                     :lease/id lease-id})))
          (let [remaining (set/difference unfinished confirmed)
                events (into
                        (mapv (fn [[lease-id observation]]
                                (event :generation/release-confirmed
                                       {:generation/id id :lease/id lease-id
                                        :observation observation
                                        :operator/id operator}))
                              observations)
                        (when (empty? remaining)
                          [(event :generation/release-finalized
                                  {:generation/id id :status :released
                                   :reason :manual-confirmation})]))]
            (result events {:generation/id id
                            :status (if (empty? remaining)
                                      :released :manual-reconciliation)
                            :remaining remaining})))

        :abandon
        (result [(event :generation/release-abandoned
                        {:generation/id id :operator/id operator
                         :reason (:reason command) :evidence evidence})]
                {:generation/id id :status :manual-reconciliation
                 :consequence :resources-remain-owned})

        (fail "Unsupported Manual release resolution action"
              {:error/type :generation/release-resolution-action
               :action action})))

    :generation/revoke
    (let [id (:generation/id command)]
      (require-entity state :generations id)
      (result [(event :generation/revoked
                      {:generation/id id :reason (:reason command)})]
              {:generation/id id :status :revoked}))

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
                               (generation-root-ids generation))
          (fail "Run may only pin Roots declared by its Generation"
                {:error/type :run/root-manifest-mismatch
                 :requested (set (:root-ids command))
                 :declared (generation-root-ids generation)}))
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
          child-budget (get-in trusted-workflow-grammar [:command :work-budget])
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
                :application/authority-id
                (:application/authority-id target)
                :application-log/id (:application-log/id target)
                :domain/registration-id
                (:domain/registration-id target)})]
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

    :command/result-delivery-reserve
    (decide-command-result-delivery-reserve state command)

    :command/result-delivered
    (decide-command-result-delivered state command)

    :command/result-manual
    (decide-command-result-manual state command)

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

    :inspection/plan
    (decide-inspection-plan state command)

    :intent/create
    (let [requested (:intent command)
          _ (reject-workflow-control! requested :intent/create)
          _ (when (contains? special-intent-kinds (:intent/kind requested))
              (fail "Privileged Intent kinds are internal to durable workflows"
                    {:error/type :intent/special-kind-internal
                     :intent/kind (:intent/kind requested)}))
          effect-owner (:effect/owner requested)
          effect-process (when (= :process (:owner/type effect-owner))
                           (get-in state [:processes (:owner/id effect-owner)]))
          _ (when (and (= :process/start (:operation requested))
                       (nil? effect-owner))
              (fail "Process start Intent requires a durable Process owner"
                    {:error/type :process/start-owner-required
                     :intent/id (:intent/id requested)}))
          _ (when (and effect-owner
                       (not= :process (:owner/type effect-owner)))
              (fail "Unknown effect owner type"
                    {:error/type :intent/effect-owner-type
                     :effect/owner effect-owner}))
          _ (when effect-owner
              (when-not (and effect-process
                             (= :starting (:status effect-process))
                             (nil? (:start/intent-id effect-process))
                             (= :process/start (:operation requested))
                             (= (:generation/id effect-process)
                                (:generation/id requested))
                             (= (:activation/id effect-process)
                                (:activation/id requested)))
                (fail "Process start Intent must prebind its starting owner"
                      {:error/type :process/start-owner-preimage
                       :effect/owner effect-owner
                       :existing-intent/id (:start/intent-id effect-process)})))
          grant (require-entity state :grants (:grant/id requested))
          generation (require-entity state :generations (:generation/id grant))
          activation (require-entity state :activations (:activation/id grant))
          authority (merge (select-keys grant
                                        [:generation/id :activation/id :domain :fence])
                           {:catalog/id (:catalog/id generation)})
          _ (when-not (= (select-keys requested
                                      [:generation/id :activation/id :domain :fence])
                         (select-keys authority
                                      [:generation/id :activation/id :domain :fence]))
              (fail "Intent attribution must be derived from its Grant"
                    {:error/type :intent/grant-mismatch
                     :expected authority
                     :actual (select-keys requested (keys authority))}))
          _ (when (and (contains? requested :catalog/id)
                       (not= (:catalog/id requested) (:catalog/id authority)))
              (fail "Intent Catalog does not match its Generation"
                    {:error/type :intent/catalog-mismatch}))
          intent (merge requested authority
                        (workflow-fields :intent)
                        {:status :pending
                         :workflow/type :intent
                         :attempt 0})]
      (canonical/assert-edn! intent :intent)
      (when (get-in state [:intents (:intent/id intent)])
        (fail "Intent id already exists" {:error/type :intent/duplicate}))
      (when-not (= (select-keys intent [:generation/id :activation/id :domain :fence])
                   (select-keys grant [:generation/id :activation/id :domain :fence]))
        (fail "Intent attribution does not match its grant"
              {:error/type :intent/grant-mismatch}))
      (when-not (contains? (:operations grant) (:operation intent))
        (fail "Intent operation is not granted" {:error/type :intent/not-granted}))
      (when-not (= :active (:status grant))
        (fail "Intent grant is inactive" {:error/type :intent/grant-inactive}))
      (when-not (generation-domain-admitted? generation activation intent :create)
        (fail "Generation lifecycle does not authorize this new Intent"
              {:error/type :intent/generation-inactive
               :generation/status (:generation/status generation)
               :activation/status (:status activation)
               :domain (:domain intent)
               :intent/kind (:intent/kind intent)}))
      (when-not (set/subset? (set (:lease-ids intent))
                             (set (:lease-ids generation)))
        (fail "Intent leases are outside its Generation Manifest"
              {:error/type :intent/lease-manifest}))
      (when-not (set/subset? (set (:root-ids intent))
                             (generation-root-ids generation))
        (fail "Intent Roots are outside its Generation Manifest"
              {:error/type :intent/root-manifest}))
      (when-let [parent-id (:parent-borrower/id intent)]
        (let [parent (require-entity state :borrowers parent-id)]
          (when-not (and (= :live (:status parent))
                         (= (:generation/id intent) (:generation/id parent))
                         (= (:activation/id intent) (:activation/id parent)))
            (fail "Intent parent borrower is not live or correctly attributed"
                  {:error/type :intent/parent-borrower :parent parent-id}))
          (when (= :command (first parent-id))
            (require-work-potential!
             (require-entity state :commands (second parent-id)) 2
             :intent/create))))
      (result (cond-> [(event :intent/created
                              {:intent intent
                               :parent/work-consumed
                               (when (= :command
                                        (first (:parent-borrower/id intent)))
                                 2)})]
                effect-owner
                (conj (event :process/start-reserved
                             {:process/id (:owner/id effect-owner)
                              :intent/id (:intent/id intent)})))
              {:intent/id (:intent/id intent) :status :pending}))

    :intent/dispatch
    (let [id (:intent/id command)
          intent (require-entity state :intents id)
          grant (when (ordinary-intent? intent)
                  (require-entity state :grants (:grant/id intent)))]
      (when-not (= :pending (:status intent))
        (fail "Intent is not pending" {:error/type :intent/not-pending}))
      (when (contains? special-intent-kinds (:intent/kind intent))
        (when-let [errors (seq (special-intent-authority-errors state intent))]
          (fail "Privileged Intent workflow authority is invalid"
                {:error/type :intent/special-authority-invalid
                 :intent/id id :errors (vec errors)})))
      (when-let [release-id (:generation-release/id intent)]
        (let [workflow (require-entity state :generation-releases release-id)
              lease-id (:lease/id intent)
              order (:lease-order workflow)
              predecessors (take-while #(not= lease-id %) order)
              unfinished (set (filter
                               (fn [prior-id]
                                 (let [obligation (get-in workflow
                                                          [:obligations prior-id])]
                                   (and (= :physical (:mode obligation))
                                        (not (contains?
                                              #{:release-succeeded :released}
                                              (get-in state
                                                      [:leases prior-id :state]))))))
                               predecessors))]
          (when-not (= :live (get-in state
                                     [:borrowers
                                      (borrower-id :generation-release release-id)
                                      :status]))
            (fail "Generation release borrower is not live"
                  {:error/type :generation/release-unprotected
                   :generation/id release-id}))
          (when (seq unfinished)
            (fail "Lease release dependency order is not satisfied"
                  {:error/type :generation/release-order
                   :lease/id lease-id :unfinished unfinished}))))
      (when-let [errors (and grant
                             (seq (intent-authority-errors state intent grant)))]
        (fail "Intent authority is no longer valid"
              {:error/type :intent/authority-invalid :errors (vec errors)}))
      (result [(event :intent/dispatched {:intent/id id})]
              {:intent/id id :status :dispatched}))

    :intent/manual
    (let [id (:intent/id command)
          intent (require-entity state :intents id)]
      (when-not (contains? #{:pending :dispatched} (:status intent))
        (fail "Intent is not awaiting reconciliation"
              {:error/type :intent/not-pending :intent/id id}))
      (result [(event :intent/manual
                      {:intent/id id :reason (:reason command)
                       :evidence (:evidence command)
                       :allowed-actions (set (:allowed-actions command))})]
              {:intent/id id :status :manual-reconciliation}))

    :receipt/record
    (decide-receipt-record state command)

    :grant/register
    (let [requested (:grant command)
          generation (require-entity state :generations (:generation/id requested))
          activation (require-entity state :activations (:activation/id requested))
          grant (assoc requested :catalog/id (:catalog/id generation))]
      (canonical/assert-edn! grant :grant)
      (when (get-in state [:grants (:grant/id grant)])
        (fail "Grant id already exists" {:error/type :grant/duplicate
                                          :grant/id (:grant/id grant)}))
      (when-not (contains? (:activation-ids generation) (:activation/id grant))
        (fail "Grant activation does not belong to its generation"
              {:error/type :grant/activation-mismatch}))
      (when-not (= (:fence generation) (:fence grant))
        (fail "Grant fence does not match its generation"
              {:error/type :grant/fence-mismatch}))
      (when-not (generation-domain-admitted?
                 generation activation
                 {:domain (:domain grant) :intent/kind nil} :create)
        (fail "Generation lifecycle does not authorize a new Grant"
              {:error/type :grant/generation-inactive
               :generation/status (:generation/status generation)
               :activation/status (:status activation)
               :domain (:domain grant)}))
      (result [(event :grant/registered {:grant (assoc grant :status :active)})]
              {:grant/id (:grant/id grant)}))

    :lease/acquire
    (let [requested (:lease command)
          lease (cond-> (assoc requested :state :ready)
                  (:recovery-token requested)
                  (update :recovery-token #(pinned-recovery-token state %)))]
      (canonical/assert-edn! lease :lease)
      (when (or (= :physical (:lease/type requested))
                (:external-ref requested)
                (:recovery-token requested))
        (fail "Physical Lease requires a trusted acquisition Receipt"
              {:error/type :lease/acquisition-receipt-required
               :lease/id (:lease/id requested)}))
      (when (seq (:owner-generations requested))
        (fail "Lease owners are attached only by Generation workflows"
              {:error/type :lease/owner-command-internal
               :lease/id (:lease/id requested)}))
      (when (get-in state [:leases (:lease/id lease)])
        (fail "Lease id already exists" {:error/type :lease/duplicate
                                          :lease/id (:lease/id lease)}))
      (result [(event :lease/acquired {:lease lease})]
              {:lease/id (:lease/id lease) :state :ready}))

    :lease/acquire-from-receipt
    (let [receipt (require-entity state :receipts (:receipt/id command))
          intent (require-entity state :intents (:intent/id receipt))
          requested (:lease command)
          token (:recovery-token receipt)
          provenance-semantic
          {:receipt/id (:receipt/id receipt)
           :intent/id (:intent/id intent)
           :operation/id (:operation/id intent)
           :generation/id (:generation/id intent)
           :activation/id (:activation/id intent)
           :fence (:fence intent)
           :catalog/id (:catalog/id intent)
          :catalog-runtime/id (:catalog-runtime/id token)
           :domain (:domain intent)
           :adapter (:adapter intent)
           :external-ref (:external-ref receipt)}
          provenance (canonical/with-content-id
                      :lease-acquisition :acquisition/id provenance-semantic)
          lease (-> requested
                    (dissoc :external-ref :recovery-token :adapter :domain
                            :receipt/id :acquisition/provenance)
                    (assoc :lease/type :physical
                           :state :ready
                           :adapter (:adapter intent)
                           :domain (:domain intent)
                           :external-ref (:external-ref receipt)
                           :receipt/id (:receipt/id receipt)
                           :recovery-token token
                           :fence (:fence intent)
                           :owner-generations #{}
                           :acquisition/provenance provenance))]
      (when-not (= :succeeded (:status receipt))
        (fail "Only a successful Receipt can establish a Lease"
              {:error/type :lease/receipt-failed :receipt/id (:receipt/id receipt)}))
      (when-not (:external-ref receipt)
        (fail "Lease acquisition Receipt has no external reference"
              {:error/type :lease/receipt-external-ref}))
      (when-not (contains? (:trusted-receipt-ids state) (:receipt/id receipt))
        (fail "Physical Lease Receipt was not recorded by Dispatcher"
              {:error/type :lease/untrusted-acquisition-receipt
               :receipt/id (:receipt/id receipt)}))
      (when-not (and (ordinary-intent? intent)
                     (= :succeeded (:status intent))
                     (contains? #{:required :release :custom}
                                (:recovery-policy intent))
                     token
                     (= (:adapter intent) (:adapter token))
                     (= (:catalog/id intent) (:catalog/id token))
                     (= (:fence intent) (:fence token))
                     ;; Adapters derive the token from the durable, pending
                     ;; Intent handed to them. Receipt evolution later changes
                     ;; only its lifecycle status.
                     (= (canonical/content-id :recovery
                                              (assoc intent :status :pending))
                        (:recovery/id token)))
        (fail "Physical Lease acquisition Intent/Token provenance is invalid"
              {:error/type :lease/acquisition-provenance-invalid
               :intent/id (:intent/id intent)
               :intent/kind (:intent/kind intent)
               :recovery/id (:recovery/id token)}))
      (when (or (seq (:owner-generations requested))
                (some #(contains? requested %)
                      [:external-ref :recovery-token :adapter :domain
                       :receipt/id :acquisition/provenance]))
        (fail "Physical Lease authority fields are derived from its Receipt"
              {:error/type :lease/acquisition-fields-derived
               :lease/id (:lease/id requested)}))
      (when (get-in state [:leases (:lease/id lease)])
        (fail "Lease id already exists" {:error/type :lease/duplicate
                                          :lease/id (:lease/id lease)}))
      (when-let [existing-id
                 (get-in state
                         [:consumed-acquisition-receipts (:receipt/id receipt)])]
        (fail "Acquisition Receipt has already been consumed"
              {:error/type :lease/acquisition-already-consumed
               :receipt/id (:receipt/id receipt)
               :existing-lease/id existing-id}))
      (when-let [existing-owner
                 (get-in state [:effect-receipt-owners (:receipt/id receipt)])]
        (fail "Effect Receipt has already been consumed by an owner"
              {:error/type :receipt/already-consumed
               :receipt/id (:receipt/id receipt)
               :existing-owner existing-owner}))
      (when-let [[existing-id _]
                 (some (fn [[existing-id existing]]
                         (when (and (physical-lease? existing)
                                    (not (contains? #{:released :revoked}
                                                    (:state existing)))
                                    (or (= (:receipt/id existing)
                                           (:receipt/id receipt))
                                        (and (:external-ref existing)
                                             (= (:external-ref existing)
                                                (:external-ref receipt)))))
                           [existing-id existing]))
                       (:leases state))]
        (fail "Acquisition Receipt/external identity already backs a live Lease"
              {:error/type :lease/acquisition-already-consumed
               :receipt/id (:receipt/id receipt)
               :existing-lease/id existing-id}))
      (canonical/assert-edn! lease :lease)
      (result [(event :lease/acquired {:lease lease})]
              {:lease/id (:lease/id lease) :state :ready
               :receipt/id (:receipt/id receipt)}))

    :lease/attach-owner
    (fail "Lease owner mutation is internal to Generation workflows"
          {:error/type :lease/owner-command-internal})

    :lease/detach-owner
    (fail "Lease owner mutation is internal to Generation workflows"
          {:error/type :lease/owner-command-internal})

    :lease/readiness-record
    (let [lease-id (:lease/id command)
          lease (require-entity state :leases lease-id)
          receipt (:receipt command)]
      (when-not (= :provider (:lease/type lease))
        (fail "Readiness Receipt applies only to provider Leases"
              {:error/type :lease/not-provider :lease/id lease-id}))
      (when-not (= :ready (:state lease))
        (fail "Unavailable provider cannot record readiness"
              {:error/type :lease/not-ready :lease/id lease-id}))
      (canonical/assert-edn! receipt :readiness-receipt)
      (canonical/assert-content-id! :readiness-receipt
                                    :readiness/receipt-id receipt)
      (when-not (and (= lease-id (:lease/id receipt))
                     (= :ready (:status receipt))
                     (:contract/id receipt))
        (fail "Readiness Receipt attribution or contract is invalid"
              {:error/type :lease/readiness-invalid :lease/id lease-id}))
      (result [(event :lease/readiness-recorded
                      {:lease/id lease-id :receipt receipt})]
              {:lease/id lease-id
               :readiness/receipt-id (:readiness/receipt-id receipt)}))

    :lease/plan-release
    (let [lease-id (:lease/id command)
          lease (require-entity state :leases lease-id)
          requested (:intent command)
          _ (reject-workflow-control! requested :lease/plan-release)
          pinned-token (:recovery-token lease)
          supplied-token (when-let [supplied
                                    (get-in requested [:payload :recovery-token])]
                           (pinned-recovery-token state supplied))
          _ (when (and supplied-token (not= pinned-token supplied-token))
              (fail "Release Intent token must be derived from its Lease"
                    {:error/type :lease/release-token-mismatch
                     :lease/id lease-id}))
          intent (-> (merge requested (workflow-fields :lease-release))
                     (assoc :intent/kind :lease/release
                            :lease/id lease-id
                            :adapter (:adapter lease)
                            :domain (:domain lease)
                            :operation :lease/release
                            :status :pending
                            :deadline (or (:deadline command)
                                          (:deadline requested))
                            :timeout-policy
                            (or (:timeout-policy command)
                                (:timeout-policy requested)
                                :manual-reconciliation)
                            :on-unknown
                            (or (:on-unknown command)
                                (:on-unknown requested)
                                :manual-reconciliation)
                            :payload {:recovery-token
                                      (assoc pinned-token :domain (:domain lease))})
                     (dissoc :generation-release/id :parent-borrower/id))]
      (when-not (contains? #{:ready :degraded :failed :orphaned :release-failed}
                           (:state lease))
        (fail "Lease is not eligible to begin release"
              {:error/type :lease/release-state :state (:state lease)}))
      (when-not (releasable? state lease-id)
        (fail "Lease is protected from release"
              {:error/type :lease/not-releasable
               :borrowers (borrowers-of state lease-id)}))
      (when (get-in state [:intents (:intent/id intent)])
        (fail "Release Intent id already exists"
              {:error/type :intent/duplicate :intent/id (:intent/id intent)}))
      (when-not pinned-token
        (fail "Physical Lease release requires a Recovery Token"
              {:error/type :lease/missing-recovery-token :lease/id lease-id}))
      (canonical/assert-edn! intent :release-intent)
      (result [(event :lease/release-planned
                      {:lease/id lease-id :intent intent
                       :attempt (inc (or (:release/attempt lease) 0))
                       :attempted-at (:attempted-at command)
                       :deadline (or (:deadline command) (:deadline intent))
                       :timeout-policy (or (:timeout-policy command)
                                           (:timeout-policy intent))
                       :on-unknown (or (:on-unknown command)
                                       (:on-unknown intent))})]
              {:lease/id lease-id :state :releasing
               :intent/id (:intent/id intent)}))

    :lease/release
    (let [lease-id (:lease/id command)
          lease (require-entity state :leases lease-id)]
      (when (seq (:owner-generations lease))
        (fail "Lease still has generation owners"
              {:error/type :lease/owned :owners (:owner-generations lease)}))
      (when-not (releasable? state lease-id)
        (fail "Lease is protected from release"
              {:error/type :lease/not-releasable
               :borrowers (borrowers-of state lease-id)}))
      (when (and (:external-ref lease) (nil? (:release-receipt/id lease)))
        (fail "Physical Lease cannot be released without a durable Receipt"
              {:error/type :lease/release-receipt-required :lease/id lease-id}))
      (result [(event :lease/released {:lease/id lease-id})]
              {:lease/id lease-id :state :released}))

    :lease/health
    (let [lease-id (:lease/id command)
          lease (require-entity state :leases lease-id)]
      (when (contains? #{:released :revoked} (:state lease))
        (fail "Terminal Lease health cannot change"
              {:error/type :lease/terminal :lease/id lease-id}))
      (when-not (contains? #{:ready :degraded :failed :release-failed :orphaned
                             :revoked} (:to command))
        (fail "Unknown Lease health state"
              {:error/type :lease/state :state (:to command)}))
      (result [(event :lease/health-changed
                      {:lease/id lease-id :from (:state lease)
                       :to (:to command) :reason (:reason command)})]
              {:lease/id lease-id :state (:to command)}))

    :recovery/plan
    (decide-recovery-plan state command)

    :recovery/reserve-step
    (decide-recovery-reserve-step state command)

    :recovery/complete
    (decide-recovery-complete state command)

    :recovery/step-result
    (decide-recovery-step-result state command)

    :recovery/manual
    (decide-recovery-manual state command)

    :process/register
    (decide-process-register state command)

    :process/change-status
    (decide-process-change-status state command)

    :process/task-begin
    (let [task-id (:task/id command)
          _ (canonical/assert-strict-edn! task-id :process/task-id)
          _ (when (nil? task-id)
              (fail "Process task id cannot be nil"
                    {:error/type :process/task-id-required}))
          id (:process/id command)
          process (require-entity state :processes id)]
      (when-not (= :running (:status process))
        (fail "Process is not accepting tasks" {:error/type :process/not-running}))
      (when (contains? (:task-ids process #{}) task-id)
        (fail "Process task identity has already been consumed"
              {:error/type :process/task-duplicate :task/id task-id}))
      (result [(event :process/task-begun
                      {:process/id id :task/id task-id})]
              {:process/id id :task/id task-id}))

    :process/task-complete
    (let [task-id (:task/id command)
          _ (canonical/assert-strict-edn! task-id :process/task-id)
          _ (when (nil? task-id)
              (fail "Process task id cannot be nil"
                    {:error/type :process/task-id-required}))
          id (:process/id command)
          process (require-entity state :processes id)]
      (when-not (contains? (:in-flight process) task-id)
        (fail "Process task is not in flight" {:error/type :process/task-missing}))
      (result [(event :process/task-completed
                      {:process/id id :task/id task-id
                       :result (:result command)})]
              {:process/id id :task/id task-id}))

    :process/task-cancel
    (let [task-id (:task/id command)
          _ (canonical/assert-strict-edn! task-id :process/task-id)
          _ (when (nil? task-id)
              (fail "Process task id cannot be nil"
                    {:error/type :process/task-id-required}))
          id (:process/id command)
          process (require-entity state :processes id)]
      (when-not (contains? (:in-flight process) task-id)
        (fail "Process task is not in flight" {:error/type :process/task-missing}))
      (result [(event :process/task-cancelled
                      {:process/id id :task/id task-id
                       :reason (:reason command)})]
              {:process/id id :task/id task-id :status :cancelled}))

    :broker/publish-route
    (let [broker-id (:broker/id command)
          requested (:route command)
          generation (require-entity state :generations (:generation/id requested))
          activation (require-entity state :activations (:activation/id requested))
          current (get-in state [:broker-routes broker-id])
          routes (canonical/canonical-value (:routes requested))
          computed-root-id (broker-route-root-id routes)
          lease-ids (broker-route-lease-ids routes)
          previous-revision-id (get-in state [:broker-revision-heads broker-id])
          route-base (merge requested
                            {:root/type :broker/routes
                             :root/schema :broker/v1
                             :root/content routes
                             :root/id computed-root-id
                             :routes routes
                             :lease-ids lease-ids
                             :generation/id (:generation/id generation)
                             :activation/id (:activation/id activation)
                             :fence (:fence generation)
                             :catalog/id (:catalog/id generation)
                             :previous-revision/id previous-revision-id})
          revision-id (broker-route-revision-id
                       broker-id route-base previous-revision-id)
          route (assoc route-base :route/revision-id revision-id)]
      (canonical/assert-edn! requested :broker-route)
      (doseq [[field expected]
              [[:root/id computed-root-id]
               [:root/type :broker/routes]
               [:root/schema :broker/v1]
               [:root/content routes]
               [:lease-ids lease-ids]
               [:fence (:fence generation)]
               [:catalog/id (:catalog/id generation)]
               [:previous-revision/id previous-revision-id]
               [:route/revision-id revision-id]]
              :when (and (contains? requested field)
                         (not= expected (get requested field)))]
        (fail "Broker Route declaration does not match derived authority/content"
              {:error/type (if (= field :root/id)
                             :broker/root-mismatch
                             :broker/route-attribution-mismatch)
               :field field :expected expected :actual (get requested field)}))
      (when-not (contains? command :expected-revision/id)
        (fail "Broker Route CAS requires an authority revision"
              {:error/type :broker/revision-required :broker/id broker-id}))
      (when-not (= (:expected-revision/id command) previous-revision-id)
        (fail "Broker Route authority revision changed"
              {:error/type :broker/revision-conflict
               :expected (:expected-revision/id command)
               :actual previous-revision-id}))
      (when-not (contains? #{:active :ready} (:generation/status generation))
        (fail "Broker route Generation is not publishable"
              {:error/type :broker/generation-inactive}))
      (when-not (and (= (:generation/id generation) (:generation/id activation))
                     (contains? #{:active :ready} (:status activation)))
        (fail "Broker route Activation is not publishable"
              {:error/type :broker/activation-inactive
               :activation/id (:activation/id activation)}))
      (when-not (set/subset? lease-ids (set (:lease-ids generation)))
        (fail "Broker route references Leases outside its Generation"
              {:error/type :broker/lease-manifest}))
      (doseq [lease-id lease-ids]
        (when-not (= :ready (get-in state [:leases lease-id :state]))
          (fail "Broker provider Lease is not ready"
                {:error/type :broker/provider-not-ready :lease/id lease-id}))
        (when (and (= :provider (get-in state [:leases lease-id :lease/type]))
                   (nil? (get-in state [:leases lease-id :readiness/receipt])))
          (fail "Broker provider Lease lacks readiness evidence"
                {:error/type :broker/provider-readiness-missing
                 :lease/id lease-id})))
      (result [(event :broker/route-published
                      {:broker/id broker-id :route route
                       :previous-root/id (:root/id current)
                       :previous-revision/id previous-revision-id})]
              {:broker/id broker-id :root/id (:root/id route)
               :route/revision-id revision-id}))

    :broker/delete-route
    (let [broker-id (:broker/id command)
          current (require-entity state :broker-routes broker-id)
          current-revision (get-in state [:broker-revision-heads broker-id])
          tombstone (broker-route-tombstone
                     broker-id current current-revision
                     (or (:reason command) :explicit-delete)
                     (:fence state))]
      (when-not (contains? command :expected-revision/id)
        (fail "Broker Route delete requires an authority revision"
              {:error/type :broker/revision-required :broker/id broker-id}))
      (when-not (= (:expected-revision/id command) current-revision)
        (fail "Broker Route authority revision changed"
              {:error/type :broker/revision-conflict
               :expected (:expected-revision/id command)
               :actual current-revision}))
      (result [(event :broker/route-deleted
                      {:broker/id broker-id :tombstone tombstone})]
              {:broker/id broker-id :status :deleted
               :route/revision-id (:revision/id tombstone)}))

    :broker/request-begin
    (let [broker-id (:broker/id command)
          route (require-entity state :broker-routes broker-id)
          request-id (:request/id command)
          lease-id (:lease/id command)
          generation (require-entity state :generations (:generation/id route))
          activation (require-entity state :activations (:activation/id route))
          lease (require-entity state :leases lease-id)
          route-borrower (get-in state
                                 [:borrowers (borrower-id :broker-route broker-id)])]
      (when-not (contains? (set (:lease-ids route)) lease-id)
        (fail "Broker request selected an unbound provider Lease"
              {:error/type :broker/provider-unbound :lease/id lease-id}))
      ;; A :ready route is a deliberate pre-publication endpoint. Requests pin
      ;; its authority revision/fence exactly, so later activation is distinct.
      (when-not (and (contains? #{:active :ready}
                                (:generation/status generation))
                     (contains? #{:active :ready} (:status activation))
                     (= (:fence route) (:fence generation)))
        (fail "Broker route Generation is not accepting requests"
              {:error/type :broker/generation-inactive
               :generation/id (:generation/id route)
               :route/fence (:fence route)
               :generation/fence (:fence generation)}))
      (when-not (= :ready (:state lease))
        (fail "Broker provider Lease is not ready"
              {:error/type :broker/provider-not-ready :lease/id lease-id}))
      (when (and (= :provider (:lease/type lease))
                 (nil? (:readiness/receipt lease)))
        (fail "Broker provider Lease lacks readiness evidence"
              {:error/type :broker/provider-readiness-missing :lease/id lease-id}))
      (when-not (and (= :live (:status route-borrower))
                     (= (:generation/id route) (:generation/id route-borrower))
                     (= (:route/revision-id route)
                        (:route/revision-id route-borrower))
                     (contains? (:lease-ids route-borrower) lease-id))
        (fail "Broker route has no live durable borrower"
              {:error/type :broker/route-unprotected :broker/id broker-id}))
      (when (get-in state [:borrowers (borrower-id :broker-request request-id)])
        (fail "Broker request id already exists"
              {:error/type :broker/request-duplicate :request/id request-id}))
      (result [(event :broker/request-begun
                      {:broker/id broker-id :request/id request-id
                       :generation/id (:generation/id route)
                       :activation/id (:activation/id route)
                       :fence (:fence route)
                       :catalog/id (:catalog/id route)
                       :lease/id lease-id :root/id (:root/id route)
                       :route/revision-id (:route/revision-id route)
                       :deadline (:deadline command)
                       :timeout-policy (:timeout-policy command)
                       :on-unknown (:on-unknown command)})]
              {:request/id request-id :root/id (:root/id route)
               :route/revision-id (:route/revision-id route)}))

    :broker/request-complete
    (let [request-id (:request/id command)
          borrower (require-entity state :borrowers
                                   (borrower-id :broker-request request-id))]
      (when-not (= :live (:status borrower))
        (fail "Broker request is not in flight"
              {:error/type :broker/request-not-live}))
      (result [(event :broker/request-completed
                      {:request/id request-id :result (:result command)})]
              {:request/id request-id :status :completed}))

    :outbox/stage
    (let [requested (:outbox command)
          run (require-entity state :runs (:run/id requested))
          _ (reject-workflow-control! requested :outbox/stage)
          child-budget (get-in trusted-workflow-grammar [:outbox :work-budget])
          spawn-cost (inc child-budget)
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
                      {:status :pending
                       :workflow/type :outbox
                       :attempt 0})]
      (canonical/assert-edn! item :outbox)
      (when-not (= (:generation/id run) (:generation/id item))
        (fail "Outbox generation does not match run"
              {:error/type :outbox/generation-mismatch}))
      (when (get-in state [:outbox (:outbox/id item)])
        (fail "Outbox id already exists" {:error/type :outbox/duplicate}))
      (result [(event :outbox/staged {:outbox item
                                      :parent/work-consumed spawn-cost})]
              {:outbox/id (:outbox/id item) :status :pending}))

    :outbox/begin-commit
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          generation (require-entity state :generations (:generation/id item))
          requested (:intent command)
          _ (reject-workflow-control! requested :outbox/begin-commit)
          grant (require-entity state :grants (:grant/id requested))
          authority (merge (select-keys grant
                                        [:generation/id :activation/id :domain :fence])
                           {:catalog/id (:catalog/id generation)})
          intent (merge requested authority
                        (workflow-fields :intent)
                        {:status :pending
                         :intent/kind :outbox/commit
                         :outbox/id id
                         :parent-borrower/id (borrower-id :outbox-commit id)
                         :workflow/type :intent
                         :attempt (or (:attempt requested) 0)})]
      (when-not (= :pending (:status item))
        (fail "Outbox item is not pending" {:error/type :outbox/not-pending}))
      (when (= :candidate (:domain item))
        (fail "Candidate Outbox cannot enter production commit"
              {:error/type :outbox/candidate-commit}))
      (when-not (contains? #{:active :draining :retained}
                           (:generation/status generation))
        (fail "Outbox generation cannot commit"
              {:error/type :outbox/generation-inactive}))
      (canonical/assert-edn! intent :outbox-commit-intent)
      (when (get-in state [:intents (:intent/id intent)])
        (fail "Outbox commit Intent already exists"
              {:error/type :intent/duplicate :intent/id (:intent/id intent)}))
      (when-not (= (select-keys item [:generation/id :activation/id :domain])
                   (select-keys intent [:generation/id :activation/id :domain]))
        (fail "Outbox Intent attribution differs from its staged item"
              {:error/type :outbox/intent-attribution}))
      (when-not (= (select-keys requested
                                [:generation/id :activation/id :domain :fence])
                   (select-keys authority
                                [:generation/id :activation/id :domain :fence]))
        (fail "Outbox Intent attribution must come from its Grant"
              {:error/type :intent/grant-mismatch}))
      (when-not (and (= :active (:status grant))
                     (contains? (:operations grant) (:operation intent)))
        (fail "Outbox Intent is not authorized by an active Grant"
              {:error/type :intent/not-granted}))
      (result [(event :outbox/commit-begun {:outbox/id id :intent intent})]
              {:outbox/id id :status :committing}))

    :outbox/discard
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)]
      (when-not (and (= :candidate (:domain item))
                     (= :pending (:status item)))
        (fail "Only a pending Candidate Outbox item can be discarded"
              {:error/type :outbox/not-discardable}))
      (result [(event :outbox/discarded {:outbox/id id
                                         :reason (:reason command)})]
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
          _ (when requested
              (reject-workflow-control! requested :outbox/compensate))
          intent
          (when requested
            (let [generation (require-entity state :generations
                                             (:generation/id item))
                  grant (require-entity state :grants (:grant/id requested))
                  authority (merge (select-keys grant
                                                [:generation/id :activation/id
                                                 :domain :fence])
                                   {:catalog/id (:catalog/id generation)})
                  derived (merge requested authority
                                 (workflow-fields :intent)
                                 {:status :pending
                                  :intent/kind :outbox/compensation
                                  :outbox/id id
                                  :parent-borrower/id
                                  (borrower-id :outbox-compensation id)
                                  :workflow/type :intent
                                  :attempt (or (:attempt requested) 0)})]
              (canonical/assert-edn! derived :outbox-compensation-intent)
              (when (get-in state [:intents (:intent/id derived)])
                (fail "Outbox compensation Intent already exists"
                      {:error/type :intent/duplicate
                       :intent/id (:intent/id derived)}))
              (when-not (= (select-keys item
                                        [:generation/id :activation/id :domain])
                           (select-keys derived
                                        [:generation/id :activation/id :domain]))
                (fail "Compensation Intent attribution differs from its Outbox item"
                      {:error/type :outbox/compensation-intent-attribution}))
              (when-not (= (select-keys requested
                                        [:generation/id :activation/id :domain :fence])
                           (select-keys authority
                                        [:generation/id :activation/id :domain :fence]))
                (fail "Compensation Intent attribution must come from its Grant"
                      {:error/type :intent/grant-mismatch}))
              (when-not (and (= :active (:status grant))
                             (contains? (:operations grant) (:operation derived)))
                (fail "Compensation Intent is not authorized by an active Grant"
                      {:error/type :intent/not-granted}))
              derived))]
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
          requested (:intent command)
          _ (reject-workflow-control! requested :outbox/begin-compensation)
          generation (require-entity state :generations (:generation/id item))
          grant (require-entity state :grants (:grant/id requested))
          authority (merge (select-keys grant
                                        [:generation/id :activation/id :domain :fence])
                           {:catalog/id (:catalog/id generation)})
          intent (merge requested authority
                        (workflow-fields :intent)
                        {:status :pending
                         :intent/kind :outbox/compensation
                         :outbox/id id
                         :parent-borrower/id
                         (borrower-id :outbox-compensation id)
                         :workflow/type :intent
                         :attempt (or (:attempt requested) 0)})]
      (when-not (= :compensating (:status item))
        (fail "Outbox item is not compensating"
              {:error/type :outbox/not-compensating}))
      (when (:compensation-intent/id item)
        (fail "Outbox item already has a compensation Intent"
              {:error/type :outbox/compensation-intent-exists}))
      (canonical/assert-edn! intent :outbox-compensation-intent)
      (when (get-in state [:intents (:intent/id intent)])
        (fail "Outbox compensation Intent already exists"
              {:error/type :intent/duplicate :intent/id (:intent/id intent)}))
      (when-not (= (select-keys item [:generation/id :activation/id :domain])
                   (select-keys intent [:generation/id :activation/id :domain]))
        (fail "Compensation Intent attribution differs from its Outbox item"
              {:error/type :outbox/compensation-intent-attribution}))
      (when-not (= (select-keys requested
                                [:generation/id :activation/id :domain :fence])
                   (select-keys authority
                                [:generation/id :activation/id :domain :fence]))
        (fail "Compensation Intent attribution must come from its Grant"
              {:error/type :intent/grant-mismatch}))
      (when-not (and (= :active (:status grant))
                     (contains? (:operations grant) (:operation intent)))
        (fail "Compensation Intent is not authorized by an active Grant"
              {:error/type :intent/not-granted}))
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
                     (not= (:compensation-intent/id item)
                           (:intent/id receipt))))
        (fail "Successful compensation requires its durable Receipt"
              {:error/type :outbox/compensation-receipt-mismatch
               :receipt/id receipt-id}))
      (result [(event :outbox/compensation-recorded
                      {:outbox/id id :status status
                       :receipt/id receipt-id :error (:error command)})]
              {:outbox/id id :status status}))

    :progress/timeout
    (let [kind (:kind command)
          id (:id command)
          now (:now command)
          record (case kind
                   :run (require-entity state :runs id)
                   :command (require-entity state :commands id)
                   :stream (require-entity state :streams id)
                   :intent (require-entity state :intents id)
                   :outbox (require-entity state :outbox id)
                   :recovery (require-entity state :recoveries id)
                   :release (require-entity state :leases id)
                   :drain (require-entity state :generations id)
                   :generation-release
                   (require-entity state :generation-releases id)
                   :transition (require-entity state :transitions id)
                   :process (require-entity state :processes id)
                   :broker-request
                   (require-entity state :borrowers
                                   (borrower-id :broker-request id))
                   (fail "Unsupported progress obligation"
                         {:error/type :progress/unsupported-kind :kind kind}))
          deadline (:deadline record)
          policy (:timeout-policy record)
          pending? (case kind
                     :run (= :running (:status record))
                     :command (or (contains? #{:pending :dispatched}
                                             (:status record))
                                  (command-result-obligation? state record))
                     :stream (= :open (:status record))
                     :intent (contains? #{:pending :dispatched} (:status record))
                     :outbox (contains? #{:pending :committing :compensating}
                                        (:status record))
                     :recovery (not (contains? #{:completed :manual-reconciliation}
                                               (:status record)))
                     :release (= :releasing (:state record))
                     :drain (= :draining (:generation/status record))
                     :generation-release (= :in-progress (:status record))
                     :transition (not (contains? #{:committed :aborted
                                                  :manual-reconciliation}
                                                (:status record)))
                     :process (or (contains? #{:planned :starting
                                              :cleanup-required :draining
                                              :stopping}
                                            (:status record))
                                  (and (:external-ref record)
                                       (contains? #{:failed :revoked}
                                                  (:status record))))
                     :broker-request (= :live (:status record)))]
      (when-not pending?
        (fail "Progress obligation is already terminal"
              {:error/type :progress/already-terminal :kind kind :id id}))
      (when-not (number? now)
        (fail "Progress timeout requires an explicit logical time"
              {:error/type :progress/invalid-now :now now}))
      (when-not (number? deadline)
        (fail "Progress obligation has no numeric deadline"
              {:error/type :progress/missing-deadline :kind kind :id id}))
      (when (< now deadline)
        (fail "Progress obligation has not reached its deadline"
              {:error/type :progress/not-due :kind kind :id id
               :now now :deadline deadline}))
      (when-not (contains? #{:cancel :revoke :manual-reconciliation} policy)
        (fail "Progress obligation has no supported timeout policy"
              {:error/type :progress/invalid-timeout-policy
               :kind kind :id id :timeout-policy policy}))
      (if (and (= :drain kind) (= :revoke policy))
        (result [(event :generation/revoked
                        {:generation/id id :reason :deadline-exceeded})]
                {:kind kind :id id :status :revoked})
        (result [(event :progress/timed-out
                        {:kind kind :id id :now now :deadline deadline
                         :timeout-policy policy
                         :reason (or (:reason command) :deadline-exceeded)})]
                {:kind kind :id id
                 :status (if (and (= :process kind)
                                  (:external-ref record))
                           :manual-reconciliation
                           (case policy
                             :cancel :cancelled
                             :revoke :revoked
                             :manual-reconciliation))})))

    (fail "Unknown kernel command"
          {:error/type :kernel/unknown-command :command/type (:command/type command)})))

(defn evolve [state event]
  (let [next-state
        (case (:event/type event)
          :audit/recorded
          (let [record (:record event)]
            (cond-> (update state :audit conj record)
              (= :refinement/desired-state (:audit/type record))
              (assoc :refinement/desired record)))

          :request/committed
          (assoc-in state [:request-tombstones (:request-key event)]
                    (:reply event))

          :catalog/trusted
          (assoc-in state [:trusted-catalogs
                           (get-in event [:catalog :catalog/id])]
                    (:catalog event))

          :catalog/trust-root-configured
          (assoc state :catalog-trust-root
                 {:bootstrap/authority-id (:bootstrap/authority-id event)
                  :catalog-trust-root/id (:catalog-trust-root/id event)})

          :checkpoint/anchored
          (assoc-in state [:checkpoint-anchors (:checkpoint/id event)]
                    (select-keys event [:checkpoint/id :checkpoint/hash
                                        :journal/offset :kernel/root
                                        :schema/version
                                        :bootstrap/authority-id
                                        :catalog-trust-root/id]))

          :program/registered
          (assoc-in state [:programs (get-in event [:program :program/id])] (:program event))

          :build/registered
          (assoc-in state [:builds (get-in event [:build :build/id])] (:build event))

          :transition/planned
          (assoc-in state [:transitions (get-in event [:transition :transition/id])]
                    (:transition event))

          :transition/status-changed
          (-> state
              (assoc-in [:transitions (:transition/id event) :status] (:to event))
              (assoc-in [:transitions (:transition/id event) :failure] (:failure event))
              (cond-> (:candidate-generation event)
                (assoc-in [:transitions (:transition/id event)
                           :candidate-generation]
                          (:candidate-generation event)))
              (cond-> (:recovery/id event)
                (assoc-in [:transitions (:transition/id event) :recovery/id]
                          (:recovery/id event)))
              (cond-> (some? (:work/remaining event))
                (assoc-in [:transitions (:transition/id event) :work/remaining]
                          (:work/remaining event))))

          :generation/staged
          (let [generation (:generation event)
                generation-id (:generation/id generation)]
            (reduce (fn [s activation]
                      (assoc-in s [:activations (:activation/id activation)]
                                (assoc activation :status :candidate)))
                    (reduce #(update-in %1 [:leases %2 :owner-generations]
                                        (fnil conj #{}) generation-id)
                            (assoc-in state [:generations generation-id] generation)
                            (:lease-ids generation))
                    (:activations event)))

          :generation/failed
          (let [id (:generation/id event)]
            (reduce #(assoc-in %1 [:activations %2 :status] :failed)
                    (-> (terminalize-generation-authority state id)
                        (assoc-in [:generations id :generation/status] :failed)
                        (assoc-in [:generations id :failure] (:reason event)))
                    (get-in state [:generations id :activation-ids])))

          :generation/ready
          (let [id (:generation/id event)]
            (reduce #(assoc-in %1 [:activations %2 :status] :ready)
                    (assoc-in state [:generations id :generation/status] :ready)
                    (get-in state [:generations id :activation-ids])))

          :generation/activated
          (let [new (:new-generation event)
                previous (:previous-generation event)
                next-fence (inc (:fence state))
                state (reduce-kv
                       (fn [s broker-id route]
                         (if (= new (:generation/id route))
                           (let [tombstone
                                 (broker-route-tombstone
                                  broker-id route (:route/revision-id route)
                                  :generation-activation next-fence)]
                             (-> s
                               (update :broker-routes dissoc broker-id)
                               (assoc-in [:broker-revision-heads broker-id]
                                         (:revision/id tombstone))
                               (assoc-in [:broker-revision-history
                                          (:revision/id tombstone)]
                                         tombstone)
                               (assoc-in [:borrowers
                                          (borrower-id :broker-route broker-id)
                                          :status]
                                         :released)))
                           s))
                       state (:broker-routes state))]
            (cond-> (reduce #(assoc-in %1 [:activations %2 :status] :active)
                            (-> (reduce-kv
                                 (fn [s grant-id grant]
                                   (if (and (= new (:generation/id grant))
                                            (= :active (:status grant)))
                                     (assoc-in s [:grants grant-id :status] :revoked)
                                     s))
                                 state (:grants state))
                                (assoc :active-generation new :fence next-fence)
                                (assoc-in [:generations new :generation/status] :active)
                                (assoc-in [:generations new :fence] next-fence))
                            (get-in state [:generations new :activation-ids]))
              (and previous (not= previous new))
              (as-> s
                    (let [lease-count (count (get-in s [:generations previous
                                                        :lease-ids]))
                          budget (generation-release-drain-budget lease-count)]
                      (reduce #(assoc-in %1 [:activations %2 :status] :draining)
                            (-> s
                                (assoc-in [:generations previous
                                           :generation/status] :draining)
                                (assoc-in [:generations previous :on-unknown]
                                          :manual-reconciliation)
                                (assoc-in [:generations previous :timeout-policy]
                                          :manual-reconciliation)
                                (assoc-in [:generations previous :workflow/type]
                                          :generation-release)
                                (update-in [:generations previous]
                                           merge
                                           (workflow-fields
                                            :generation-release budget)))
                            (get-in state [:generations previous :activation-ids]))))))

          :generation/retained
          (let [id (:generation/id event)]
            (reduce #(assoc-in %1 [:activations %2 :status] :retained)
                    (-> state
                        (assoc-in [:generations id :generation/status] :retained)
                        (assoc-in [:generations id :retention-policy]
                                  (:policy event)))
                    (get-in state [:generations id :activation-ids])))

          :generation/draining
          (let [id (:generation/id event)]
            (reduce #(assoc-in %1 [:activations %2 :status] :draining)
                    (-> state
                        (assoc-in [:generations id :generation/status] :draining)
                        (assoc-in [:generations id :drain-reason] (:reason event))
                        (assoc-in [:generations id :deadline] (:deadline event))
                        (assoc-in [:generations id :timeout-policy]
                                  (:timeout-policy event))
                        (assoc-in [:generations id :on-unknown] (:on-unknown event))
                        (assoc-in [:generations id :workflow/type]
                                  (:workflow/type event))
                        (assoc-in [:generations id :work-budget]
                                  (:work-budget event))
                        (assoc-in [:generations id :work/remaining]
                                  (:work/remaining event))
                        (cond-> (= id (:active-generation state))
                          (assoc :active-generation nil)))
                    (get-in state [:generations id :activation-ids])))

          :generation/release-planned
          (let [id (:generation/id event)
                workflow (:workflow event)
                obligations (:obligations workflow)
                bid (borrower-id :generation-release id)
                provenance (:release/provenance event)
                planned
                (-> (reduce-kv
                     (fn [s lease-id obligation]
                       (case (:mode obligation)
                         :shared
                         (update-in s [:leases lease-id :owner-generations] disj id)

                         :virtual
                         (-> s
                             (update-in [:leases lease-id :owner-generations] disj id)
                             (assoc-in [:leases lease-id :state] :released))

                         s))
                     state obligations)
                    (assoc-in [:generations id :generation/status] :release-planned)
                    (assoc-in [:generation-releases id] workflow)
                    (assoc-in [:borrowers bid]
                              {:borrower/id bid
                               :borrower/type :generation-release
                               :generation/id id
                               :activation/id
                               (first (sort-by pr-str
                                               (get-in state
                                                       [:generations id
                                                        :activation-ids])))
                               :lease-ids (set (for [[lease-id obligation] obligations
                                                     :when (= :physical
                                                              (:mode obligation))]
                                                 lease-id))
                               :root-ids (generation-root-ids
                                          (get-in state [:generations id]))
                               :status :live}))]
            (reduce #(assoc-in %1 [:activations %2 :status] :release-planned)
                    (cond-> planned
                      (= :transition-abort (:source provenance))
                      (assoc-in [:transitions (:transition/id provenance)
                                 :work/remaining] 0))
                    (get-in state [:generations id :activation-ids])))

          :generation/release-finalized
          (let [id (:generation/id event)
                status (:status event)
                workflow (get-in state [:generation-releases id])
                manual-ids (set (:manual-lease-ids event))
                finished
                (reduce-kv
                 (fn [s lease-id obligation]
                   (if (and (= :physical (:mode obligation))
                            (not (contains? manual-ids lease-id)))
                     (-> s
                         (update-in [:leases lease-id :owner-generations] disj id)
                         (assoc-in [:leases lease-id :state] :released))
                     s))
                 state (:obligations workflow))
                finished (-> finished
                             (assoc-in [:generations id :generation/status] status)
                             (assoc-in [:generation-releases id :status]
                                       (if (= :released status)
                                         :completed :manual-reconciliation))
                             (assoc-in [:generation-releases id :reason]
                                       (:reason event))
                             (cond-> (= :released status)
                               (assoc-in [:borrowers
                                          (borrower-id :generation-release id)
                                          :status]
                                         :released)))
                finished (terminalize-generation-authority finished id)]
            (reduce #(assoc-in %1 [:activations %2 :status] status)
                    finished
                    (get-in state [:generations id :activation-ids])))

          :generation/release-blocked
          (let [id (:generation/id event)
                failed-lease (:lease/id event)
                workflow (get-in state [:generation-releases id])
                order (:lease-order workflow)
                after-failure (set (rest (drop-while #(not= failed-lease %) order)))
                blocked
                (reduce
                 (fn [s lease-id]
                   (let [obligation (get-in s
                                            [:generation-releases id
                                             :obligations lease-id])]
                     (if (and (= :physical (:mode obligation))
                              (not= :completed (:status obligation)))
                       (-> s
                           (assoc-in [:generation-releases id :obligations
                                      lease-id :status]
                                     (if (= lease-id failed-lease)
                                       :failed :blocked))
                           (cond-> (contains? after-failure lease-id)
                             (assoc-in [:leases lease-id :state]
                                       :release-blocked)))
                       s)))
                 state order)
                blocked (-> (terminalize-generation-authority blocked id)
                            (assoc-in [:generations id :generation/status]
                                      :manual-reconciliation)
                            (assoc-in [:generation-releases id :status]
                                      :manual-reconciliation)
                            (assoc-in [:generation-releases id :reason]
                                      (:reason event))
                            (assoc-in [:generation-releases id :failed-lease/id]
                                      failed-lease))]
            (reduce #(assoc-in %1 [:activations %2 :status]
                               :manual-reconciliation)
                    blocked
                    (get-in state [:generations id :activation-ids])))

          :generation/release-retry-planned
          (let [id (:generation/id event)
                intents (:intents event)
                retry-state
                (reduce-kv
                 (fn [s lease-id intent]
                   (let [old-intent-id (get-in s
                                               [:generation-releases id
                                                :obligations lease-id :intent/id])]
                     (-> s
                       (cond-> old-intent-id
                         (assoc-in [:intents old-intent-id :superseded-by]
                                   (:intent/id intent)))
                       (assoc-in [:intents (:intent/id intent)] intent)
                       (assoc-in [:leases lease-id :state] :releasing)
                       (assoc-in [:leases lease-id :release-intent/id]
                                 (:intent/id intent))
                       (assoc-in [:generation-releases id :obligations lease-id
                                  :status]
                                 :pending)
                       (assoc-in [:generation-releases id :obligations lease-id
                                  :intent/id]
                                 (:intent/id intent))
                       (assoc-in [:generation-releases id :obligations lease-id
                                  :intent]
                                 intent)
                       (assoc-in [:generation-releases id :obligations lease-id
                                  :attempt]
                                 (:attempt event)))))
                 state intents)
                retry-state (-> retry-state
                                (assoc-in [:generations id :generation/status]
                                          :release-planned)
                                (assoc-in [:generation-releases id :status]
                                          :in-progress)
                                (assoc-in [:generation-releases id :reason] nil)
                                (assoc-in [:generation-releases id :failed-lease/id]
                                          nil)
                                (assoc-in [:generation-releases id :attempt]
                                          (:attempt event))
                                (assoc-in [:generation-releases id
                                           :retry/remaining]
                                          (:retry/remaining event))
                                (assoc-in [:generation-releases id :work/remaining]
                                          (max 1 (count intents))))]
            (reduce #(assoc-in %1 [:activations %2 :status] :release-planned)
                    retry-state
                    (get-in state [:generations id :activation-ids])))

          :generation/release-confirmed
          (let [id (:generation/id event)
                lease-id (:lease/id event)]
            (-> state
                (assoc-in [:generation-releases id :obligations lease-id :status]
                          :completed)
                (assoc-in [:generation-releases id :obligations lease-id
                           :manual-observation]
                          (:observation event))
                (update-in [:leases lease-id :owner-generations] disj id)
                (assoc-in [:leases lease-id :external-ref] nil)
                (assoc-in [:leases lease-id :state] :released)))

          :generation/release-abandoned
          (-> state
              (assoc-in [:generation-releases (:generation/id event) :resolution]
                        {:action :abandon :operator/id (:operator/id event)
                         :reason (:reason event) :evidence (:evidence event)})
              (update :audit conj
                      {:audit/type :generation/release-abandoned
                       :generation/id (:generation/id event)
                       :operator/id (:operator/id event)
                       :reason (:reason event)}))

          :generation/released
          (let [id (:generation/id event)]
            (reduce #(assoc-in %1 [:activations %2 :status] :released)
                    (reduce #(update-in %1 [:leases %2 :owner-generations] disj id)
                            (assoc-in (terminalize-generation-authority state id)
                                      [:generations id :generation/status] :released)
                            (get-in state [:generations id :lease-ids]))
                    (get-in state [:generations id :activation-ids])))

          :generation/revoked
          (let [id (:generation/id event)
                next-fence (inc (:fence state))]
            (-> (reduce #(assoc-in %1 [:activations %2 :status] :revoked)
                        (terminalize-generation-authority
                         (reduce-kv
                          (fn [s process-id process]
                            (if (and (= id (:generation/id process))
                                     (not (contains? #{:stopped :orphaned}
                                                     (:status process))))
                              (assoc-in s [:processes process-id :status] :revoked)
                              s))
                          state (:processes state))
                         id)
                        (get-in state [:generations id :activation-ids]))
                (assoc-in [:generations id :generation/status] :revoked)
                (assoc-in [:generations id :fence] next-fence)
                (assoc-in [:generations id :revoke-reason] (:reason event))
                (assoc :fence next-fence)
                (cond-> (= id (:active-generation state))
                  (assoc :active-generation nil))))

          :run/begun
          (let [run-id (:run/id event)
                bid (borrower-id :run run-id)
                run (-> event (dissoc :event/type) (assoc :status :running))]
            (-> state
                (assoc-in [:runs run-id] run)
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :run
                           :generation/id (:generation/id event)
                           :activation/id (:activation/id event)
                           :lease-ids (:lease-ids event)
                           :root-ids (:root-ids event)
                           :parent (:parent event) :status :live})))

          :run/completed
          (let [id (:run/id event)]
            (-> state
                (assoc-in [:runs id :status] :completed)
                (assoc-in [:runs id :result] (:result event))
                (assoc-in [:borrowers (borrower-id :run id) :status] :released)))

          :run/cancelled
          (let [id (:run/id event)]
            (-> state
                (assoc-in [:runs id :status] :cancelled)
                (assoc-in [:runs id :reason] (:reason event))
                (assoc-in [:borrowers (borrower-id :run id) :status] :released)))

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
                          {:borrower/id bid :borrower/type :command
                           :generation/id (:generation/id record)
                           :activation/id (:activation/id record)
                           :lease-ids (:lease-ids record)
                           :root-ids (:root-ids record)
                           :parent (borrower-id :run (:run/id record))
                           :status :live})))

          :command/completed
          (let [id (:command/id event)
                completed (-> (get-in state [:commands id])
                                (assoc :status :completed
                                       :result (:result event)))]
            (cond-> (-> state
                        (assoc-in [:commands id :status] :completed)
                        (assoc-in [:commands id :result] (:result event)))
              (not (command-result-obligation? state completed))
              (assoc-in [:borrowers (borrower-id :command id) :status]
                        :released)))

          :command/cancelled
          (let [id (:command/id event)]
            (-> state
                (assoc-in [:commands id :status] :cancelled)
                (assoc-in [:commands id :reason] (:reason event))
                (assoc-in [:borrowers (borrower-id :command id) :status] :released)))

          :command/result-delivery-reserved
          (assoc-in state
                    [:commands (:command/id event)
                     :result/delivery-reservation]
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
                           :application/effect-receipt
                           (:application/effect-receipt event)})
                (assoc-in [:borrowers (borrower-id :command id) :status]
                          :released)))

          :command/result-manual
          (let [id (:command/id event)]
            (-> state
                (assoc-in [:commands id :result/manual]
                          {:reason (:reason event) :evidence (:evidence event)})
                (assoc-in [:borrowers (borrower-id :command id) :status]
                          :released)))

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
                          {:borrower/id bid :borrower/type :stream
                           :generation/id (:generation/id record)
                           :activation/id (:activation/id record)
                           :lease-ids (:lease-ids record)
                           :root-ids (:root-ids record)
                           :parent (borrower-id :run (:run/id record))
                           :status :live})))

          :stream/closed
          (let [id (:stream/id event)]
            (-> state
                (assoc-in [:streams id :status] :closed)
                (assoc-in [:streams id :reason] (:reason event))
                (assoc-in [:borrowers (borrower-id :stream id) :status] :released)))

          :intent/created
          (let [intent (:intent event)
                intent-id (:intent/id intent)
                bid (intent-borrower-id intent-id)
                parent (:parent-borrower/id intent)
                state (if (= :command (first parent))
                        (update-in state [:commands (second parent) :work/remaining]
                                   #(max 0 (- (long (or % 0))
                                              (long (or (:parent/work-consumed event) 0)))))
                        state)]
            (-> state
                (assoc-in [:intents intent-id] intent)
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :intent
                           :generation/id (:generation/id intent)
                           :activation/id (:activation/id intent)
                           :lease-ids (set (:lease-ids intent))
                           :root-ids (set (:root-ids intent))
                           :parent (:parent-borrower/id intent)
                           :status :live})))

          :intent/dispatched
          (assoc-in state [:intents (:intent/id event) :status] :dispatched)

          :intent/manual
          (let [id (:intent/id event)]
            (cond-> (-> state
                        (assoc-in [:intents id :status] :manual-reconciliation)
                        (assoc-in [:intents id :manual]
                                  {:reason (:reason event)
                                   :evidence (:evidence event)
                                   :allowed-actions (:allowed-actions event)}))
              (= :lease/release (get-in state [:intents id :intent/kind]))
              (assoc-in [:leases (get-in state [:intents id :lease/id]) :state]
                        :orphaned)))

          :receipt/recorded
          (let [receipt (:receipt event)
                intent-id (:intent/id receipt)
                bid (intent-borrower-id intent-id)
                state (cond-> state
                        (get-in state [:borrowers bid])
                        (assoc-in [:borrowers bid :status] :released))]
            (cond-> (-> state
                        (assoc-in [:receipts (:receipt/id receipt)] receipt)
                        (assoc-in [:intents intent-id :status] (:status receipt)))
              (:receipt/trusted-boundary? event)
              (update :trusted-receipt-ids (fnil conj #{}) (:receipt/id receipt))

              (:recovery-token receipt)
              (assoc-in [:recovery-tokens
                         (or (get-in receipt [:recovery-token :recovery/id])
                             (:receipt/id receipt))]
                        (:recovery-token receipt))))

          :effect-receipt/claimed
          (assoc-in state [:effect-receipt-owners (:receipt/id event)]
                    (:owner event))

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
          (assoc-in state [:leases (:lease/id event) :readiness/receipt]
                    (:receipt event))

          :lease/release-planned
          (-> state
              (assoc-in [:intents (get-in event [:intent :intent/id])]
                        (:intent event))
              (assoc-in [:leases (:lease/id event) :state] :releasing)
              (assoc-in [:leases (:lease/id event) :release/attempt]
                        (:attempt event))
              (assoc-in [:leases (:lease/id event) :release/attempted-at]
                        (:attempted-at event))
              (assoc-in [:leases (:lease/id event) :deadline] (:deadline event))
              (assoc-in [:leases (:lease/id event) :timeout-policy]
                        (:timeout-policy event))
              (assoc-in [:leases (:lease/id event) :on-unknown]
                        (:on-unknown event))
              (assoc-in [:leases (:lease/id event) :release-intent/id]
                        (get-in event [:intent :intent/id])))

          :lease/release-result
          (let [lease-id (:lease/id event)
                generation-release-id
                (get-in state [:intents (:intent/id event)
                               :generation-release/id])
                owners (get-in state [:leases lease-id :owner-generations])]
            (if (= :succeeded (:status event))
              (cond-> (-> state
                          (assoc-in [:leases lease-id :state]
                                    (if (seq owners)
                                      :release-succeeded :released))
                          (assoc-in [:leases lease-id :release-receipt/id]
                                    (:receipt/id event))
                          (assoc-in [:leases lease-id :external-ref] nil)
                          (assoc-in [:leases lease-id :error] nil))
                generation-release-id
                (assoc-in [:generation-releases generation-release-id
                           :obligations lease-id :status]
                          :completed)

                generation-release-id
                (update-in [:generation-releases generation-release-id
                            :work/remaining]
                           #(max 1 (dec (long (or % 1))))))
              (cond-> (-> state
                          (assoc-in [:leases lease-id :state] :release-failed)
                          (assoc-in [:leases lease-id :release-receipt/id]
                                    (:receipt/id event))
                          (assoc-in [:leases lease-id :error]
                                    (:error event)))
                generation-release-id
                (assoc-in [:generation-releases generation-release-id
                           :obligations lease-id :status]
                          :failed))))

          :lease/released
          (assoc-in state [:leases (:lease/id event) :state] :released)

          :lease/health-changed
          (-> state
              (assoc-in [:leases (:lease/id event) :state] (:to event))
              (assoc-in [:leases (:lease/id event) :error] (:reason event)))

          :recovery/planned
          (let [recovery (:recovery event)
                id (:recovery/id recovery)
                bid (borrower-id :recovery id)]
            (cond-> (-> state
                (assoc-in [:recoveries id] recovery)
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :recovery
                           :generation/id (:generation/id recovery)
                           :activation/id (:activation/id recovery)
                           :lease-ids (set (:lease-ids recovery))
                           :status :live}))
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
                (assoc-in [:borrowers (borrower-id :recovery id) :status] :released))
              command-id
              (assoc-in [:borrowers (borrower-id :command command-id) :status]
                        :released)))

          :recovery/step-reserved
          (let [id (:recovery/id event)
                token-id (:token/id event)]
            (-> state
                (assoc-in [:recoveries id :status] :in-progress)
                (assoc-in [:recoveries id :step-attempts token-id]
                          (:attempt event))
                (assoc-in [:recoveries id :step-reservations token-id]
                          (select-keys event [:recovery/id :token/id :attempt
                                              :dispatch/idempotency-key
                                              :status]))))

          :recovery/step-recorded
          (let [id (:recovery/id event)
                token-id (:token/id event)]
            (cond-> (-> state
                        (update-in [:recoveries id :step-reservations]
                                   dissoc token-id)
                        (assoc-in [:recoveries id :status]
                                  (cond
                                    (= :succeeded (:status event)) :in-progress
                                    (:retry/exhausted? event)
                                    :manual-reconciliation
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
              (assoc-in [:borrowers (borrower-id :command command-id) :status]
                        :released)))

          :process/registered
          (let [process (:process event)
                id (:process/id process)
                bid (borrower-id :process id)]
            (-> state
                (assoc-in [:processes id]
                          (-> process
                              (assoc :in-flight #{} :task-ids #{})))
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :process
                           :generation/id (:generation/id process)
                           :activation/id (:activation/id process)
                           :lease-ids (set (:lease-ids process))
                           :root-ids (set (:root-ids process))
                           :parent (:parent process)
                           :status :live})))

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
                          :external-ref
                          (get-in event [:start/provenance :external-ref])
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
              (assoc-in [:borrowers (borrower-id :process id) :status] :released)))

          :process/task-begun
          (-> state
              (update-in [:processes (:process/id event) :in-flight]
                         (fnil conj #{}) (:task/id event))
              (update-in [:processes (:process/id event) :task-ids]
                         (fnil conj #{}) (:task/id event)))

          :process/task-completed
          (-> state
              (update-in [:processes (:process/id event) :in-flight]
                         disj (:task/id event))
              (update :process-task-history conj
                      {:event/type :process/task-completed
                       :process/id (:process/id event)
                       :task/id (:task/id event)
                       :result (:result event)}))

          :process/task-cancelled
          (-> state
              (update-in [:processes (:process/id event) :in-flight]
                         disj (:task/id event))
              (update :process-task-history conj
                      {:event/type :process/task-cancelled
                       :process/id (:process/id event)
                       :task/id (:task/id event)
                       :reason (:reason event)}))

          :broker/route-published
          (let [broker-id (:broker/id event)
                route (:route event)
                bid (borrower-id :broker-route broker-id)]
            (-> state
                (assoc-in [:broker-routes broker-id] route)
                (assoc-in [:broker-revision-heads broker-id]
                          (:route/revision-id route))
                (assoc-in [:broker-revision-history (:route/revision-id route)]
                          (broker-publish-revision-record broker-id route))
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :broker-route
                           :broker/id broker-id
                           :generation/id (:generation/id route)
                           :activation/id (:activation/id route)
                           :fence (:fence route)
                           :catalog/id (:catalog/id route)
                           :route/revision-id (:route/revision-id route)
                           :lease-ids (set (:lease-ids route))
                           :root-ids #{(:root/id route)} :status :live})))

          :broker/route-deleted
          (let [broker-id (:broker/id event)
                tombstone (:tombstone event)]
            (-> state
                (update :broker-routes dissoc broker-id)
                (assoc-in [:broker-revision-heads broker-id]
                          (:revision/id tombstone))
                (assoc-in [:broker-revision-history (:revision/id tombstone)]
                          tombstone)
                (assoc-in [:borrowers (borrower-id :broker-route broker-id)
                           :status] :released)))

          :broker/request-begun
          (let [request-id (:request/id event)
                bid (borrower-id :broker-request request-id)]
            (assoc-in state [:borrowers bid]
                      {:borrower/id bid :borrower/type :broker-request
                       :broker/id (:broker/id event)
                       :generation/id (:generation/id event)
                       :activation/id (:activation/id event)
                       :fence (:fence event)
                       :catalog/id (:catalog/id event)
                       :route/revision-id (:route/revision-id event)
                       :lease-ids #{(:lease/id event)}
                       :root-ids #{(:root/id event)} :status :live
                       :deadline (:deadline event)
                       :timeout-policy (:timeout-policy event)
                       :on-unknown (:on-unknown event)}))

          :broker/request-completed
          (assoc-in state
                    [:borrowers (borrower-id :broker-request (:request/id event))
                     :status]
                    :released)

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
                          {:borrower/id bid :borrower/type :outbox-commit
                           :generation/id (:generation/id item)
                           :activation/id (:activation/id item)
                           :lease-ids (set (:lease-ids item)) :status :live})))

          :outbox/discarded
          (-> state
              (assoc-in [:outbox (:outbox/id event) :status] :discarded)
              (assoc-in [:outbox (:outbox/id event) :discard-reason]
                        (:reason event)))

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
                        (assoc-in [:outbox id :compensation]
                                  (:compensation event))
                        (assoc-in [:outbox id :compensation-attempt]
                                  (:attempt event))
                        (assoc-in [:borrowers bid]
                                  {:borrower/id bid
                                   :borrower/type :outbox-compensation
                                   :generation/id (:generation/id item)
                                   :activation/id (:activation/id item)
                                   :lease-ids (set (:lease-ids item))
                                   :status :live})
                        (update :audit conj
                                {:audit/type :outbox/compensation
                                 :outbox/id id :reason (:reason event)}))
              intent
              (assoc-in [:outbox id :compensation-intent/id]
                        (:intent/id intent))

              intent
              (assoc-in [:intents (:intent/id intent)] intent)))

          :outbox/compensation-intent-created
          (let [id (:outbox/id event)
                intent (:intent event)]
            (-> state
                (assoc-in [:outbox id :compensation-intent/id]
                          (:intent/id intent))
                (assoc-in [:intents (:intent/id intent)] intent)))

          :outbox/compensation-recorded
          (let [id (:outbox/id event)]
            (-> state
                (assoc-in [:outbox id :status] (:status event))
                (assoc-in [:outbox id :compensation-receipt/id]
                          (:receipt/id event))
                (assoc-in [:outbox id :compensation-error]
                          (:error event))
                (assoc-in [:borrowers (borrower-id :outbox-compensation id)
                           :status]
                          :released)))

          :progress/timed-out
          (let [kind (:kind event)
                id (:id event)
                policy (:timeout-policy event)
                terminal (case policy
                           :cancel :cancelled
                           :revoke :revoked
                           :manual-reconciliation)]
            (case kind
              :run (-> state
                       (assoc-in [:runs id :status] terminal)
                       (assoc-in [:runs id :timeout]
                                 (select-keys event [:now :deadline :reason]))
                       (assoc-in [:borrowers (borrower-id :run id) :status]
                                 :released))
              :command (let [result-obligation?
                             (command-result-obligation?
                              state (get-in state [:commands id]))
                             unknown? (= :dispatched
                                         (get-in state [:commands id :status]))
                             manual? (or unknown?
                                         result-obligation?
                                         (= :manual-reconciliation policy))]
                         (cond-> (-> state
                                     (assoc-in [:commands id :status]
                                               (if manual?
                                                 :manual-reconciliation terminal))
                                     (assoc-in [:commands id :timeout]
                                               (select-keys event
                                                            [:now :deadline :reason])))
                           result-obligation?
                           (assoc-in [:commands id :result/manual]
                                     {:reason (:reason event)
                                      :evidence {:source :progress/timeout
                                                 :now (:now event)}})

                           (or result-obligation? (not manual?))
                           (assoc-in [:borrowers (borrower-id :command id) :status]
                                     :released)))
              :stream (-> state
                          (assoc-in [:streams id :status] :closed)
                          (assoc-in [:streams id :timeout]
                                    (select-keys event [:now :deadline :reason]))
                          (assoc-in [:borrowers (borrower-id :stream id) :status]
                                    :released))
              :intent (cond-> (-> state
                                  (assoc-in [:intents id :status]
                                            :manual-reconciliation)
                                  (assoc-in [:intents id :timeout]
                                            (select-keys event
                                                         [:now :deadline :reason])))
                        (= :lease/release (get-in state [:intents id :intent/kind]))
                        (assoc-in [:leases (get-in state [:intents id :lease/id]) :state]
                                  :orphaned))
              :outbox (let [external? (contains? #{:committing :compensating}
                                                   (get-in state [:outbox id :status]))]
                        (cond-> (-> state
                                    (assoc-in [:outbox id :status]
                                              (if external?
                                                :manual-reconciliation terminal))
                                    (assoc-in [:outbox id :timeout]
                                              (select-keys event
                                                           [:now :deadline :reason])))
                          (and (not external?)
                               (get-in state
                                       [:borrowers
                                        (borrower-id :outbox-commit id)]))
                          (assoc-in [:borrowers (borrower-id :outbox-commit id) :status]
                                    :released)))
              :recovery (-> state
                            (assoc-in [:recoveries id :status]
                                      :manual-reconciliation)
                            (assoc-in [:recoveries id :timeout]
                                      (select-keys event [:now :deadline :reason])))
              :drain
              (let [generation-status
                    (case policy
                      :cancel :retained
                      :revoke :revoked
                      :manual-reconciliation :manual-reconciliation)
                    activation-status
                    (if (= :cancel policy)
                      :retained
                      generation-status)
                    terminalized
                    (-> (terminalize-generation-authority state id)
                        (assoc-in [:generations id :generation/status]
                                  generation-status)
                        (assoc-in [:generations id :timeout]
                                  (select-keys event [:now :deadline :reason]))
                        (as-> s
                            (reduce #(assoc-in %1 [:activations %2 :status]
                                               activation-status)
                                    s
                                    (get-in state
                                            [:generations id :activation-ids]))))]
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
                                       (assoc-in [:leases lease-id :state]
                                                 :orphaned)
                                       (assoc-in [:generation-releases id
                                                  :obligations lease-id :status]
                                                 :manual-reconciliation))
                             (contains? #{:pending :dispatched}
                                        (get-in s [:intents intent-id :status]))
                             (assoc-in [:intents intent-id :status]
                                       :manual-reconciliation)))
                         s))
                     state (:obligations workflow))
                    (assoc-in [:generation-releases id :status]
                              :manual-reconciliation)
                    (assoc-in [:generation-releases id :timeout]
                              (select-keys event [:now :deadline :reason]))
                    (assoc-in [:generations id :generation/status]
                              :manual-reconciliation)
                    (as-> s
                        (reduce #(assoc-in %1 [:activations %2 :status]
                                           :manual-reconciliation)
                                s
                                (get-in state
                                        [:generations id :activation-ids])))))
              :release (let [intent-id (get-in state [:leases id :release-intent/id])]
                         (cond-> (-> state
                                     (assoc-in [:leases id :state] :orphaned)
                                     (assoc-in [:leases id :timeout]
                                               (select-keys event
                                                            [:now :deadline :reason])))
                           intent-id
                           (assoc-in [:intents intent-id :status]
                                     :manual-reconciliation)))
              :transition (-> state
                              (assoc-in [:transitions id :status]
                                        :manual-reconciliation)
                              (assoc-in [:transitions id :timeout]
                                        (select-keys event [:now :deadline :reason])))
              :process (let [physical? (some? (get-in state
                                                       [:processes id :external-ref]))]
                         (-> state
                             (assoc-in [:processes id :status]
                                       (if physical?
                                         :manual-reconciliation terminal))
                             (assoc-in [:processes id :timeout]
                                       (select-keys event
                                                    [:now :deadline :reason]))
                             (assoc-in [:borrowers (borrower-id :process id) :status]
                                       :released)))
              :broker-request
              (-> state
                  (assoc-in [:borrowers (borrower-id :broker-request id)
                             :manual-reconciliation?] true)
                  (assoc-in [:borrowers (borrower-id :broker-request id) :timeout]
                            (select-keys event [:now :deadline :reason]))
                  (update :audit conj
                          {:audit/type :broker/request-timeout
                           :request/id id :timeout-policy policy
                           :now (:now event) :deadline (:deadline event)}))))

          (fail "Unknown kernel event"
                {:error/type :kernel/unknown-event :event/type (:event/type event)}))]
    (cond-> (rebuild-indexes next-state)
      (:event/id event) (update :event-tombstones (fnil conj #{}) (:event/id event)))))

(defn state-root [state]
  (canonical/content-id :kernel (dissoc state :kernel/root)))

(defn invariant-errors
  "Returns machine-readable violations of the core Phase 2/3 invariants."
  [state]
  (let [rebuilt-state (rebuild-indexes (dissoc state :borrow-index
                                               :lease-owner-index
                                               :pending-intent-ids
                                               :root-pin-counts))
        active (:active-generation state)]
    (vec
     (concat
      (when (and active
                 (not= :active (get-in state [:generations active :generation/status])))
        [{:invariant :generation/active-pointer :generation/id active}])
      (when (> (count (filter #(= :active (:generation/status %))
                              (vals (:generations state)))) 1)
        [{:invariant :generation/single-active}])
      (when-not (= (:borrow-index rebuilt-state) (:borrow-index state))
        [{:invariant :borrow-index/rebuildable}])
      (when-not (= (:lease-owner-index rebuilt-state) (:lease-owner-index state))
        [{:invariant :lease-owner-index/rebuildable}])
      (when-not (= (:pending-intent-ids rebuilt-state) (:pending-intent-ids state))
        [{:invariant :pending-intent-index/rebuildable}])
      (when-not (= (:root-pin-counts rebuilt-state) (:root-pin-counts state))
        [{:invariant :root-pin-index/rebuildable}])
      (when-not (canonical/edn-value? state)
        [{:invariant :kernel/canonical-edn}])
      (for [[id generation] (:generations state)
            :when (not (contains? generation-statuses
                                  (:generation/status generation)))]
        {:invariant :generation/unknown-status :generation/id id
         :status (:generation/status generation)})
      (for [[id activation] (:activations state)
            :when (not (contains? activation-statuses (:status activation)))]
        {:invariant :activation/unknown-status :activation/id id
         :status (:status activation)})
      (for [[id grant] (:grants state)
            :when (not (contains? grant-statuses (:status grant)))]
        {:invariant :grant/unknown-status :grant/id id :status (:status grant)})
      (for [[id intent] (:intents state)
            :when (not (contains? intent-statuses (:status intent)))]
        {:invariant :intent/unknown-status :intent/id id :status (:status intent)})
      (for [[id receipt] (:receipts state)
            :when (not (contains? receipt-statuses (:status receipt)))]
        {:invariant :receipt/unknown-status :receipt/id id :status (:status receipt)})
      (for [[id lease] (:leases state)
            :when (not (contains? lease-states (:state lease)))]
        {:invariant :lease/unknown-state :lease/id id :state (:state lease)})
      (for [[id process] (:processes state)
            :when (not (contains? process-statuses (:status process)))]
        {:invariant :process/unknown-status :process/id id :status (:status process)})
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
                       (not (or (completed-process-cleanup? process recovery)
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
      (for [[id recovery] (:recoveries state)
            :let [required (set (concat (keys (:recovery/graph recovery))
                                        (mapcat seq
                                                (vals (:recovery/graph recovery)))))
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
            :when (and (= :late-command
                          (get-in recovery [:parent :parent/type]))
                       (or (not (map? preimage))
                           (not= id
                                 (canonical/content-id
                                  :late-command-recovery preimage))
                           (not= (select-keys recovery
                                             [:parent :generation/id
                                              :activation/id :intent/id
                                              :receipt/id :lease-ids
                                              :recovery/graph])
                                 (select-keys preimage
                                             [:parent :generation/id
                                              :activation/id :intent/id
                                              :receipt/id :lease-ids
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
                      (not= (:adapter (:recovery-token receipt))
                            (:adapter token))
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
      (for [[id command] (:commands state)
            :let [delivery (:result/delivery command)
                  target (:result/target command)
                  reservation (:result/delivery-reservation command)
                  effect-receipt (:application/effect-receipt delivery)
                  receipt (get-in state [:receipts (:receipt/id delivery)])]
            :when (and delivery
                       (or (nil? target)
                           (nil? reservation)
                           (not= (:delivery/id target)
                                 (:delivery/id delivery))
                           (not= (:delivery/id reservation)
                                 (:delivery/id delivery))
                           (not= (:receipt/id reservation)
                                 (:receipt/id delivery))
                           (not (contains? (:trusted-receipt-ids state)
                                           (:receipt/id delivery)))
                           (not= (:intent/id command) (:intent/id receipt))
                           (not= application-effect-receipt-keys
                                 (set (keys effect-receipt)))
                           (not= (:application-effect-receipt/id effect-receipt)
                                 (:application-effect-receipt/id delivery))
                           (not= (:application-effect-receipt/id effect-receipt)
                                 (canonical/content-id
                                  :application-effect-receipt
                                  (dissoc effect-receipt
                                          :application-effect-receipt/id)))
                           (not= (select-keys target
                                             [:application/authority-id
                                              :application-log/id
                                              :domain/registration-id :domain
                                              :delivery/id :writer/schema
                                              :writer/fence])
                                 (select-keys effect-receipt
                                             [:application/authority-id
                                              :application-log/id
                                              :domain/registration-id :domain
                                              :delivery/id :writer/schema
                                              :writer/fence]))))]
        {:invariant :command/result-delivery-closure
         :command/id id :delivery delivery :target target})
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
      (for [[id recovery] (:recoveries state)
            :let [generation (get-in state [:generations (:generation/id recovery)])
                  parent (:parent recovery)
                  parent-record
                  (case (:parent/type parent)
                    :transition (get-in state [:transitions (:parent/id parent)])
                    :process (get-in state [:processes (:parent/id parent)])
                    :late-command (get-in state [:commands (:parent/id parent)])
                    nil)
                  required-fence
                  (if (= :late-command (:parent/type parent))
                    (:fence parent-record)
                    (:fence generation))
                  nonterminal? (not (contains? #{:completed :manual-reconciliation}
                                               (:status recovery)))]
            :when (or (nil? parent-record)
                      (and nonterminal?
                           (not= (:fence recovery) required-fence))
                      (case (:parent/type parent)
                        :transition
                        (or (not= id (:recovery/id parent-record))
                            (not= (:generation/id recovery)
                                  (:candidate-generation parent-record)))
                        :process
                        (or (not= (:generation/id recovery)
                                  (:generation/id parent-record))
                            (not= (:activation/id recovery)
                                  (:activation/id parent-record))
                            (some #(not (process-token-authorized?
                                        parent-record %))
                                  (vals (:recovery/tokens recovery))))
                        :late-command
                        (or (not= id (:late-recovery/id parent-record))
                            (not= (:run/id parent) (:run/id parent-record))
                            (not= (:generation/id recovery)
                                  (:generation/id parent-record))
                            (some #(not= (:intent/id parent-record)
                                         (:intent/id %))
                                  (vals (:recovery/tokens recovery))))
                        true))]
        {:invariant :recovery/parent-current-authority
         :recovery/id id :parent parent})
      (for [[process-id process] (:processes state)
            :let [recovery-id (:recovery/id process)
                  recovery (get-in state [:recoveries recovery-id])]
            :when (and recovery-id
                       (or (nil? recovery)
                           (not (or (= {:parent/type :process
                                       :parent/id process-id}
                                      (:parent recovery))
                                    (completed-process-cleanup?
                                     process recovery)))))]
        {:invariant :process/stop-recovery-closure
         :process/id process-id :recovery/id recovery-id})
      (for [[recovery-id recovery] (:recoveries state)
            :let [parent (:parent recovery)
                  process (when (= :process (:parent/type parent))
                            (get-in state [:processes (:parent/id parent)]))]
            :when (and (= :process (:parent/type parent))
                       (or (nil? process)
                           (not= recovery-id (:recovery/id process))))]
        {:invariant :recovery/process-parent-closure
         :recovery/id recovery-id :parent parent})
      (for [[command-id command] (:commands state)
            :let [recovery-id (:late-recovery/id command)
                  recovery (get-in state [:recoveries recovery-id])]
            :when (and recovery-id
                       (or (nil? recovery)
                           (not= {:parent/type :late-command
                                  :parent/id command-id
                                  :run/id (:run/id command)}
                                 (:parent recovery))
                           (not= (:generation/id command)
                                 (:generation/id recovery))
                           (not= (:activation/id command)
                                 (:activation/id recovery))
                           (some #(not= (:intent/id command) (:intent/id %))
                                 (vals (:recovery/tokens recovery)))))]
        {:invariant :command/late-recovery-closure
         :command/id command-id :recovery/id recovery-id})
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
         :results results :completions completions})
      (for [[id transition] (:transitions state)
            :when (= :aborting (:status transition))
            :let [recovery-id (:recovery/id transition)
                  recovery (get-in state [:recoveries recovery-id])]
            :when (or (nil? recovery-id)
                      (nil? recovery)
                      (not= (:candidate-generation transition)
                            (:generation/id recovery)))]
        {:invariant :transition/abort-recovery-closure
         :transition/id id :recovery/id recovery-id})
      (for [[id item] (:outbox state)
            :when (not (contains? outbox-statuses (:status item)))]
        {:invariant :outbox/unknown-status :outbox/id id :status (:status item)})
      (for [[id program] (:programs state)
            :when (or (not= id (:program/id program))
                      (not= id (canonical/content-id :program
                                                     (dissoc program :program/id))))]
        {:invariant :program/content-identity :program/id id})
      (for [[id catalog] (:trusted-catalogs state)
            :when (or (not= id (:catalog/id catalog))
                      (not= id (canonical/content-id :catalog
                                                     (dissoc catalog :catalog/id))))]
        {:invariant :catalog/trust-identity :catalog/id id})
      (let [root (:catalog-trust-root state)
            expected (canonical/content-id
                      :catalog-trust-root
                      (vec (sort-by :catalog/id
                                    (vals (:trusted-catalogs state)))))]
        (when (or (and (seq (:trusted-catalogs state)) (nil? root))
                  (and root
                       (or (not= expected (:catalog-trust-root/id root))
                           (not (canonical/content-id?
                                 :bootstrap-authority
                                 (:bootstrap/authority-id root))))))
          [{:invariant :catalog/trust-root-closure
            :expected expected
            :actual (:catalog-trust-root/id root)}]))
      (for [[id program] (:programs state)
            :when (nil? (get-in state [:trusted-catalogs
                                       (:catalog/id program)]))]
        {:invariant :program/untrusted-catalog :program/id id
         :catalog/id (:catalog/id program)})
      (let [records (vec (filter #(= :refinement/desired-state
                                     (:audit/type %))
                                 (:audit state)))
            valid-chain?
            (loop [remaining records sequence 1 previous nil]
              (if-let [record (first remaining)]
                (if (and (= sequence (:desired/sequence record))
                         (= previous (:desired/previous-root-id record))
                         (= (canonical/content-id
                             :desired-components (:desired/components record))
                            (:desired/root-id record)))
                  (recur (rest remaining) (inc sequence)
                         (:desired/root-id record))
                  false)
                true))]
        (when (or (not valid-chain?)
                  (not= (:refinement/desired state) (last records)))
          [{:invariant :refinement/desired-pointer}]))
      (for [[id build] (:builds state)
            :let [registered-program
                  (get-in state [:programs (:program/id build)])]
            :when (or (not= id (:build/id build))
                      (not= id (canonical/content-id :build
                                                     (dissoc build :build/id)))
                      (nil? registered-program)
                      (seq (when registered-program
                             (build-program-closure-errors
                              registered-program build))))]
        {:invariant :build/content-identity :build/id id
         :closure-errors
         (when registered-program
           (build-program-closure-errors registered-program build))})
      (for [[id build] (:builds state)
            :when (not= (:catalog build)
                        (get-in state [:trusted-catalogs (:catalog/id build)]))]
        {:invariant :build/untrusted-catalog :build/id id
         :catalog/id (:catalog/id build)})
      (for [[id generation] (:generations state)
            :let [build (when-let [build-id (:build/id generation)]
                          (get-in state [:builds build-id]))]
            :when (and (:build/id generation)
                       (or (nil? build)
                           (not= (:program/id generation) (:program/id build))
                           (not= (:catalog/id generation) (:catalog/id build))
                           (not= (:binding-snapshot generation)
                                 (get-in build [:ir :ir/bindings]))))]
        {:invariant :generation/build-closure :generation/id id})
      (for [[id generation] (:generations state)
            :let [actual (set (for [[activation-id activation] (:activations state)
                                    :when (= id (:generation/id activation))]
                                activation-id))]
            :when (not= (set (:activation-ids generation)) actual)]
        {:invariant :generation/activation-closure :generation/id id
         :declared (set (:activation-ids generation)) :actual actual})
      (for [[id borrower] (:borrowers state)
            :when (and (= :live (:status borrower))
                       (nil? (get-in state [:generations (:generation/id borrower)])))]
        {:invariant :borrower/generation-attribution :borrower/id id})
      (for [[id borrower] (:borrowers state)
            lease-id (:lease-ids borrower)
            :when (and (= :live (:status borrower))
                       (nil? (get-in state [:leases lease-id])))]
        {:invariant :borrower/lease-attribution :borrower/id id :lease/id lease-id})
      (for [[id borrower] (:borrowers state)
            :when (and (= :live (:status borrower))
                       (:activation/id borrower)
                       (not= (:generation/id borrower)
                             (get-in state [:activations (:activation/id borrower)
                                            :generation/id])))]
        {:invariant :borrower/activation-attribution :borrower/id id})
      (for [[id run] (:runs state)
            :when (not= (:generation/id run)
                        (get-in state [:borrowers (borrower-id :run id) :generation/id]))]
        {:invariant :run/version-pinning :run/id id})
      (for [[id run] (:runs state)
            :let [generation (get-in state [:generations (:generation/id run)])]
            :when (or (nil? generation)
                      (not= (:generation/id run)
                            (get-in state [:activations (:activation/id run)
                                           :generation/id]))
                      (not (set/subset? (set (:lease-ids run))
                                        (set (:lease-ids generation))))
                      (not (set/subset? (set (:root-ids run))
                                        (generation-root-ids generation)))
                      (and (:build/id generation)
                           (not= (:binding-snapshot run)
                                 (:binding-snapshot generation))))]
        {:invariant :run/manifest-closure :run/id id})
      (for [[id command] (:commands state)
            :let [run (get-in state [:runs (:run/id command)])]
            :when (or (nil? run)
                      (not= [(:generation/id command) (:activation/id command)]
                            [(:generation/id run) (:activation/id run)])
                      (not (set/subset? (set (:lease-ids command))
                                        (set (:lease-ids run))))
                      (not (set/subset? (set (:root-ids command))
                                        (set (:root-ids run)))))]
        {:invariant :command/run-closure :command/id id})
      (for [[id stream] (:streams state)
            :let [run (get-in state [:runs (:run/id stream)])]
            :when (or (nil? run)
                      (not= [(:generation/id stream) (:activation/id stream)]
                            [(:generation/id run) (:activation/id run)])
                      (not (set/subset? (set (:lease-ids stream))
                                        (set (:lease-ids run)))))]
        {:invariant :stream/run-closure :stream/id id})
      (for [[id grant] (:grants state)
            :let [generation (get-in state [:generations (:generation/id grant)])]
            :when (or (not= id (:grant/id grant))
                      (nil? generation)
                      (not= (:generation/id grant)
                            (get-in state [:activations (:activation/id grant)
                                           :generation/id]))
                      (not= (:catalog/id grant) (:catalog/id generation))
                      (and (= :active (:status grant))
                           (or (not= (:fence grant) (:fence generation))
                               (not (grant-lifecycle-valid?
                                     generation
                                     (get-in state
                                             [:activations (:activation/id grant)])
                                     grant)))))]
        {:invariant :grant/manifest-closure :grant/id id})
      (for [[id intent] (:intents state)
            :let [grant (get-in state [:grants (:grant/id intent)])]
            :when (if (contains? special-intent-kinds (:intent/kind intent))
                    (or (not= id (:intent/id intent))
                        (seq (special-intent-authority-errors state intent)))
                    (or (not= id (:intent/id intent))
                        (nil? grant)
                        (not= (select-keys intent
                                          [:generation/id :activation/id :domain
                                           :fence :catalog/id])
                              (select-keys grant
                                          [:generation/id :activation/id :domain
                                           :fence :catalog/id]))
                        (not (contains? (:operations grant) (:operation intent)))))]
        {:invariant :intent/grant-closure :intent/id id})
      (for [[id intent] (:intents state)
            :let [grant (get-in state [:grants (:grant/id intent)])]
            :when (and (contains? #{:pending :dispatched} (:status intent))
                       (ordinary-intent? intent)
                       (seq (intent-authority-errors state intent grant)))]
        {:invariant :intent/live-authority :intent/id id
         :errors (intent-authority-errors state intent grant)})
      (for [[id receipt] (:receipts state)
            :let [intent (get-in state [:intents (:intent/id receipt)])]
            :when (or (nil? intent)
                      (not= id (:receipt/id receipt))
                      (not= id (canonical/content-id :receipt
                                                     (dissoc receipt :receipt/id)))
                      (not= (:operation/id intent) (:operation/id receipt)))]
        {:invariant :receipt/attribution :receipt/id id})
      (for [receipt-id (:trusted-receipt-ids state)
            :when (nil? (get-in state [:receipts receipt-id]))]
        {:invariant :receipt/trusted-provenance-closure
         :receipt/id receipt-id})
      (for [[receipt-id owner] (:effect-receipt-owners state)
            :let [receipt (get-in state [:receipts receipt-id])
                  entity (case (:owner/type owner)
                           :lease (get-in state [:leases (:owner/id owner)])
                           :process (get-in state [:processes (:owner/id owner)])
                           nil)
                  provenance (case (:owner/type owner)
                               :lease (:acquisition/provenance entity)
                               :process (:start/provenance entity)
                               nil)]
            :when (or (nil? receipt)
                      (nil? entity)
                      (not (contains? (:trusted-receipt-ids state) receipt-id))
                      (not= receipt-id (:receipt/id provenance)))]
        {:invariant :receipt/effect-owner-closure
         :receipt/id receipt-id :owner owner})
      (for [[receipt-id lease-id] (:consumed-acquisition-receipts state)
            :let [receipt (get-in state [:receipts receipt-id])
                  lease (get-in state [:leases lease-id])]
            :when (or (nil? receipt)
                      (nil? lease)
                      (not (contains? (:trusted-receipt-ids state) receipt-id))
                      (not= receipt-id (:receipt/id lease))
                      (not= receipt-id
                            (get-in lease [:acquisition/provenance :receipt/id])))]
        {:invariant :lease/acquisition-consumption-closure
         :receipt/id receipt-id :lease/id lease-id})
      (for [[lease-id lease] (:leases state)
            :when (physical-lease? lease)
            :let [provenance (:acquisition/provenance lease)
                  receipt-id (:receipt/id provenance)
                  receipt (get-in state [:receipts receipt-id])
                  intent (get-in state [:intents (:intent/id provenance)])
                  expected (when provenance
                             (canonical/content-id
                              :lease-acquisition
                              (dissoc provenance :acquisition/id)))]
            :when (or (nil? provenance)
                      (not= expected (:acquisition/id provenance))
                      (not (contains? (:trusted-receipt-ids state) receipt-id))
                      (nil? receipt)
                      (nil? intent)
                      (not= (:receipt/id lease) receipt-id)
                      (not= (:recovery-token lease) (:recovery-token receipt))
                      (not= (:adapter lease) (:adapter provenance))
                      (not= (:domain lease) (:domain provenance))
                      (not= (:domain intent) (:domain lease))
                      (not= (:adapter intent)
                            (get-in receipt [:recovery-token :adapter]))
                      (not= (:catalog/id intent)
                            (get-in receipt [:recovery-token :catalog/id]))
                      (not= (:fence intent)
                            (get-in receipt [:recovery-token :fence]))
                      (and (not (contains? #{:release-succeeded :released :revoked}
                                           (:state lease)))
                           (not= (:external-ref lease) (:external-ref receipt)))
                      (not= lease-id
                            (get-in state
                                    [:consumed-acquisition-receipts receipt-id]))
                      (not= (:intent/id intent) (:intent/id provenance))
                      (not= (:operation/id intent) (:operation/id provenance))
                      (not= (:generation/id intent) (:generation/id provenance))
                      (not= (:activation/id intent) (:activation/id provenance))
                      (not= (:fence intent) (:fence provenance))
                      (not= (:catalog/id intent) (:catalog/id provenance))
                      (not= (:catalog-runtime/id (:recovery-token receipt))
                            (:catalog-runtime/id provenance)))]
        {:invariant :lease/acquisition-provenance
         :lease/id lease-id :receipt/id receipt-id})
      (for [[lease-id lease] (:leases state)
            :when (and (physical-lease? lease)
                       (not (contains? #{:released :revoked} (:state lease))))
            :let [duplicates
                  (set (for [[other-id other] (:leases state)
                             :when (and (not= lease-id other-id)
                                        (physical-lease? other)
                                        (not (contains? #{:released :revoked}
                                                        (:state other)))
                                        (or (= (:receipt/id lease)
                                               (:receipt/id other))
                                            (and (:external-ref lease)
                                                 (= (:external-ref lease)
                                                    (:external-ref other)))))]
                         other-id))]
            :when (seq duplicates)]
        {:invariant :lease/acquisition-unique
         :lease/id lease-id :duplicates duplicates})
      (for [[id generation] (:generations state)
            activation-id (:activation-ids generation)
            :when (not= id (get-in state [:activations activation-id :generation/id]))]
        {:invariant :generation/manifest-consistency
         :generation/id id :activation/id activation-id})
      (for [[id generation] (:generations state)
            lease-id (:lease-ids generation)
            :when (nil? (get-in state [:leases lease-id]))]
        {:invariant :generation/lease-missing :generation/id id :lease/id lease-id})
      (for [[id generation] (:generations state)
            lease-id (:lease-ids generation)
            :let [lease (get-in state [:leases lease-id])]
            :when (and lease
                       (not (contains? #{:released :manual-reconciliation}
                                       (:generation/status generation)))
                       (not (and (= :release-planned
                                    (:generation/status generation))
                                 (= :completed
                                    (get-in state
                                            [:generation-releases id
                                             :obligations lease-id :status]))))
                       (not (contains? (:owner-generations lease) id)))]
        {:invariant :generation/lease-owner-closure
         :generation/id id :lease/id lease-id})
      (for [[lease-id lease] (:leases state)
            generation-id (:owner-generations lease)
            :let [generation (get-in state [:generations generation-id])]
            :when (or (nil? generation)
                      (not (contains? (set (:lease-ids generation)) lease-id)))]
        {:invariant :lease/generation-owner-closure
         :generation/id generation-id :lease/id lease-id})
      (for [[id generation] (:generations state)
            lease-id (:lease-ids generation)
            :let [lease (get-in state [:leases lease-id])]
            :when (and (contains? #{:ready :active :draining :retained}
                                  (:generation/status generation))
                       (= :provider (:lease/type lease))
                       (nil? (:readiness/receipt lease)))]
        {:invariant :generation/provider-readiness
         :generation/id id :lease/id lease-id})
      (for [[id lease] (:leases state)
            :let [receipt (:readiness/receipt lease)]
            :when (and receipt
                       (or (not= id (:lease/id receipt))
                           (not= :ready (:status receipt))
                           (nil? (:contract/id receipt))
                           (not= (:readiness/receipt-id receipt)
                                 (canonical/content-id
                                  :readiness-receipt
                                  (dissoc receipt :readiness/receipt-id)))))]
        {:invariant :lease/readiness-receipt :lease/id id})
      (for [[id lease] (:leases state)
            :when (and (= :released (:state lease))
                       (or (seq (:owner-generations lease))
                           (seq (borrowers-of state id))))]
        {:invariant :lease/released-while-protected :lease/id id})
      (for [[id generation] (:generations state)
            :when (and (= :released (:generation/status generation))
                       (seq (borrowers-of state id)))]
        {:invariant :generation/released-while-borrowed :generation/id id})
      (for [[id generation] (:generations state)
            :let [workflow (get-in state [:generation-releases id])
                  borrower (get-in state
                                   [:borrowers
                                    (borrower-id :generation-release id)])]
            :when (and (= :release-planned (:generation/status generation))
                       (or (not= :in-progress (:status workflow))
                           (not= :live (:status borrower))))]
        {:invariant :generation/release-workflow-closure :generation/id id})
      (for [[id generation] (:generations state)
            :let [workflow (get-in state [:generation-releases id])
                  borrower (get-in state
                                   [:borrowers
                                    (borrower-id :generation-release id)])]
            :when (and (= :manual-reconciliation
                          (:generation/status generation))
                       ;; A drain deadline may transfer the Generation itself
                       ;; directly to Manual without first admitting a physical
                       ;; release workflow. Its durable timeout record is that
                       ;; distinct custody path.
                       (nil? (:timeout generation))
                       (or (not= :manual-reconciliation (:status workflow))
                           (not= :live (:status borrower))))]
        {:invariant :generation/manual-release-workflow-closure
         :generation/id id})
      (for [[id workflow] (:generation-releases state)
            :when (or (not (pos-int? (:retry/max workflow)))
                      (> (:retry/max workflow)
                         generation-release-max-attempts)
                      (not (pos-int? (:attempt workflow)))
                      (> (:attempt workflow) (:retry/max workflow))
                      (not (nat-int? (:retry/remaining workflow)))
                      (not= (:retry/remaining workflow)
                            (- (:retry/max workflow) (:attempt workflow))))]
        {:invariant :generation/release-retry-fuel
         :generation/id id :attempt (:attempt workflow)
         :retry/max (:retry/max workflow)
         :retry/remaining (:retry/remaining workflow)})
      (for [[id workflow] (:generation-releases state)
            [lease-id obligation] (:obligations workflow)
            :let [intent (get-in state [:intents (:intent/id obligation)])
                  lease (get-in state [:leases lease-id])]
            :when (and (= :physical (:mode obligation))
                       (or (nil? intent)
                           (not= id (:generation-release/id intent))
                           (not= lease-id (:lease/id intent))
                           (not= (:recovery-token obligation)
                                 (dissoc (get-in intent [:payload :recovery-token])
                                         :domain))
                           (not= (:recovery-token obligation)
                                 (:recovery-token lease))
                           (not= (:catalog/id obligation)
                                 (:catalog/id intent))
                           (not= (:handler obligation)
                                 (get-in intent [:payload :recovery-token
                                                 :handler]))
                           (not= (:handler/version obligation)
                                 (get-in intent [:payload :recovery-token
                                                 :handler/version]))
                           (not= (:fence lease)
                                 (get-in intent [:payload :recovery-token
                                                 :fence]))
                           (not= (:domain lease) (:domain intent)
                                 (get-in intent [:payload :recovery-token
                                                 :domain]))))]
        {:invariant :generation/release-intent-closure
         :generation/id id :lease/id lease-id :intent/id (:intent/id obligation)})
      (for [[broker-id route] (:broker-routes state)
            :let [borrower (get-in state
                                   [:borrowers
                                    (borrower-id :broker-route broker-id)])
                  generation (get-in state [:generations (:generation/id route)])
                  activation (get-in state [:activations (:activation/id route)])
                  routes (canonical/canonical-value (:routes route))
                  lease-ids (broker-route-lease-ids routes)]
            :when (or (not= :broker/routes (:root/type route))
                      (not= :broker/v1 (:root/schema route))
                      (not= routes (:root/content route))
                      (not= (:root/id route) (broker-route-root-id routes))
                      (not= (:route/revision-id route)
                            (broker-route-revision-id
                             broker-id route (:previous-revision/id route)))
                      (not= (:route/revision-id route)
                            (get-in state [:broker-revision-heads broker-id]))
                      (not= lease-ids (set (:lease-ids route)))
                      (nil? generation)
                      (nil? activation)
                      (not= (:generation/id route) (:generation/id activation))
                      (not= (:catalog/id generation) (:catalog/id route))
                      (not= (:fence generation) (:fence route))
                      (not= :live (:status borrower))
                      (not= (:generation/id route) (:generation/id borrower))
                      (not= (:activation/id route) (:activation/id borrower))
                      (not= (:fence route) (:fence borrower))
                      (not= (:route/revision-id route)
                            (:route/revision-id borrower))
                      (not= #{(:root/id route)} (set (:root-ids borrower)))
                      (not= (set (:lease-ids route))
                            (set (:lease-ids borrower))))]
        {:invariant :broker/route-content-authority :broker/id broker-id})
      (for [[broker-id revision-id] (:broker-revision-heads state)
            :let [record (get-in state [:broker-revision-history revision-id])
                  route (get-in state [:broker-routes broker-id])]
            :when (or (nil? record)
                      (not= broker-id (:broker/id record))
                      (not= revision-id (:revision/id record))
                      (not= revision-id
                            (canonical/content-id
                             :broker-route-revision
                             (dissoc record :revision/id)))
                      (and route
                           (or (not= :publish (:revision/type record))
                               (not= revision-id (:route/revision-id route))))
                      (and (nil? route)
                           (not= :delete (:revision/type record))))]
        {:invariant :broker/revision-head-closure
         :broker/id broker-id :revision/id revision-id})
      (for [[revision-id record] (:broker-revision-history state)
            :let [previous (:previous-revision/id record)]
            :when (or (not= revision-id (:revision/id record))
                      (not= revision-id
                            (canonical/content-id
                             :broker-route-revision
                             (dissoc record :revision/id)))
                      (and previous
                           (nil? (get-in state
                                        [:broker-revision-history previous]))))]
        {:invariant :broker/revision-history-closure
         :revision/id revision-id :previous-revision/id previous})
      (for [[id item] (:outbox state)
            :let [borrower (get-in state [:borrowers (borrower-id :outbox-commit id)])]
            :when (or (and (or (= :committing (:status item))
                               (and (= :manual-reconciliation (:status item))
                                    (:intent/id item)))
                           (not= :live (:status borrower)))
                      (and (contains? #{:committed :failed}
                                      (:status item))
                           (= :live (:status borrower))))]
        {:invariant :outbox/commit-borrower :outbox/id id})
      (for [[id item] (:outbox state)
            :let [borrower (get-in state
                                   [:borrowers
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
         :receipt/id receipt-id})))))

(defn validate-next-state
  "The admission barrier used by the Coordinator before durable append.
   It validates durable data and proves, by executable invariant checks, that
   applying the proposed events cannot commit an invalid Kernel State."
  [state command events]
  (canonical/assert-edn! command :kernel-command)
  (canonical/assert-edn! events :kernel-events)
  (let [event-ids (set (keep :event/id events))
        duplicates (set/intersection event-ids (set (:event-tombstones state)))
        _ (when (seq duplicates)
            (fail "Event identity was already committed"
                  {:error/type :kernel/duplicate-event :event/ids duplicates}))
        next-state (reduce evolve state events)
        errors (invariant-errors next-state)]
    (when (seq errors)
      (fail "Command would violate Kernel invariants"
            {:error/type :kernel/invariant-violation
             :command/type (:command/type command)
             :errors errors}))
    next-state))

(defn valid-state? [state]
  (empty? (invariant-errors state)))

(defn replay
  ([events] (replay (initial-state) events))
  ([checkpoint events]
   (let [state (reduce evolve checkpoint events)]
     (assoc state :kernel/root (state-root state)))))
