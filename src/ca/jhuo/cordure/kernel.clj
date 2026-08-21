(ns ca.jhuo.cordure.kernel
  "Pure command decisions and event evolution for the immutable runtime kernel."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.kernel.outbox :as kernel-outbox]
            [ca.jhuo.cordure.kernel.event-types :as kernel-event-types]
            [ca.jhuo.cordure.kernel.generation :as kernel-generation]
            [ca.jhuo.cordure.kernel.generation-release :as generation-release]
            [ca.jhuo.cordure.kernel.process-inspection :as process-inspection]
            [ca.jhuo.cordure.kernel.recovery :as kernel-recovery]
            [ca.jhuo.cordure.kernel.resource :as kernel-resource]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [borrower-id event fail reject-workflow-control!
                     require-entity require-work-potential! result
                     workflow-fields]]
            [ca.jhuo.cordure.progress-spec :as progress-spec]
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
(def event-types kernel-event-types/event-types)
(def checkpoint-schema-version
  "Current on-disk checkpoint State schema. It is intentionally independent
   from per-event schema migration."
  3)
(def ^:private generation-statuses
  #{:candidate :ready :active :draining :retained :release-planned :manual-reconciliation :failed :released :revoked})
(def ^:private activation-statuses generation-statuses)
(def ^:private grant-statuses #{:active :revoked :expired})
(def ^:private intent-statuses #{:pending :dispatched :succeeded :failed :cancelled :manual-reconciliation})
(def ^:private receipt-statuses #{:succeeded :failed})
(def ^:private lease-states
  #{:ready :degraded :failed :orphaned :releasing :release-succeeded :release-failed :release-blocked :released :revoked})
(defn- physical-lease? [lease]
  (boolean (or (= :physical (:lease/type lease)) (:external-ref lease) (:recovery-token lease))))
(def ^:private process-statuses
  #{:planned :starting :running :cleanup-required :draining :stopping :stopped :orphaned :manual-reconciliation :revoked :failed})
(def ^:private outbox-statuses
  #{:pending :committing :committed :failed :discarded :compensating :compensated :compensation-failed :manual-reconciliation})
(def ^:private enum-invariant-specs
  [[:generations generation-statuses :generation/status :generation/id
    :generation/unknown-status :status]
   [:activations activation-statuses :status :activation/id
    :activation/unknown-status :status]
   [:grants grant-statuses :status :grant/id :grant/unknown-status :status]
   [:intents intent-statuses :status :intent/id :intent/unknown-status :status]
   [:receipts receipt-statuses :status :receipt/id :receipt/unknown-status :status]
   [:leases lease-states :state :lease/id :lease/unknown-state :state]
   [:processes process-statuses :status :process/id :process/unknown-status :status]
   [:outbox outbox-statuses :status :outbox/id :outbox/unknown-status :status]])
(defn- enum-invariant-errors [state]
  (for [[table allowed value-key id-key invariant output-key] enum-invariant-specs
        [id record] (get state table)
        :let [value (get record value-key)]
        :when (not (contains? allowed value))]
    {:invariant invariant id-key id output-key value}))
(def special-intent-kinds kernel-generation/special-intent-kinds)
(def trusted-workflow-grammar shared/trusted-workflow-grammar)
(def ^:private generation-release-drain-budget generation-release/drain-budget)
(def trusted-workflow-handler? shared/trusted-workflow-handler?)
(def assert-recovery-current-authority!
  kernel-recovery/assert-recovery-current-authority!)
(def ^:private ordinary-intent? kernel-generation/ordinary-intent?)
(def ^:private generation-domain-admitted? kernel-generation/domain-admitted?)
(defn- grant-lifecycle-valid?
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
(defn- intent-borrower-id [intent-id]
  [:intent intent-id])
(defn- live-intent-borrower?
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
       (:outbox/commit :outbox/compensation)
       (kernel-outbox/intent-authority-errors state intent intent-authority-errors)
       :entity/inspect
       (process-inspection/inspection-intent-authority-errors state intent)
       :recovery [:unsupported-recovery-intent]
       [:unknown-special-kind]))))
(def ^:private terminalize-generation-authority kernel-generation/terminalize-authority)
(def ^:private set-generation-lifecycle kernel-generation/set-lifecycle)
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
   :event-tombstones #{}})
(defn pending-intent-ids [state]
  (set (for [[id intent] (:intents state)
             :when (contains? #{:pending :dispatched} (:status intent))]
         id)))
(defn root-pin-counts [state]
  (let [generation-root-ids
        (mapcat (fn [[_ generation]]
                  (concat (map generation
                               [:entrypoint-root :fact-root :workspace-root
                                :policy-root :binding-root])
                          (vals (:state-roots generation))))
                (remove (fn [[_ generation]]
                          (= :released (:generation/status generation)))
                        (:generations state)))
        borrower-root-ids
        (mapcat :root-ids (filter #(= :live (:status %))
                                  (vals (:borrowers state))))]
    (frequencies (remove nil? (concat generation-root-ids
                                      borrower-root-ids)))))
(defn- without-legacy-derived-indexes [state]
  (dissoc state :borrow-index :lease-owner-index
                :pending-intent-ids :root-pin-counts))
(def borrowers-of kernel-resource/borrowers-of)
(def borrow-graph kernel-resource/borrow-graph)
(def releasable? kernel-resource/releasable?)
(def ^:private generation-root-ids kernel-generation/root-ids)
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
(defn- broker-route-root-id
  "Canonical content identity for Broker routing content. Kept in Kernel so
   public commands and invariants do not trust helper-produced ids."
  [routes]
  (let [semantic {:root/type :broker/routes
                  :root/schema :broker/v1
                  :root/content (canonical/canonical-value routes)}]
    (canonical/content-id :root semantic)))
(defn- broker-route-revision-id
  [broker-id route previous-revision-id]
  (canonical/content-id
   :broker-route-revision
   {:revision/type :publish
    :broker/id broker-id :root/id (:root/id route)
    :generation/id (:generation/id route)
    :activation/id (:activation/id route)
    :catalog/id (:catalog/id route) :fence (:fence route)
    :previous-revision/id previous-revision-id}))
(defn- broker-route-tombstone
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
(defn- build-program-closure-errors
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
(defn- command-result-obligation?
  "A result-bearing Command remains live until one durable terminal closes
   delivery, cleanup, or Manual reconciliation."
  ([state command]
   (command-result-obligation? state command
                               (progress-spec/authority-view state)))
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
(defn pending-obligation?
  "The single liveness predicate shared by progress discovery and timeout
   admission. `record` is the entity selected for `kind`."
  ([state kind record]
   (pending-obligation? state kind record
                        (progress-spec/authority-view state)))
  ([state kind record authority-view]
   (case kind
     :run (= :running (:status record))
     :command (or (contains? #{:pending :dispatched} (:status record))
                  (command-result-obligation? state record authority-view))
     :stream (= :open (:status record))
     :intent (contains? #{:pending :dispatched} (:status record))
     :outbox (contains? #{:pending :committing :compensating} (:status record))
     :recovery (not (contains? #{:completed :manual-reconciliation}
                               (:status record)))
     :release (= :releasing (:state record))
     :drain (= :draining (:generation/status record))
     :generation-release (= :in-progress (:status record))
     :transition (not (contains? #{:committed :aborted :manual-reconciliation}
                                 (:status record)))
     :process (or (contains? #{:planned :starting :cleanup-required
                               :draining :stopping}
                             (:status record))
                  (and (:external-ref record)
                       (contains? #{:failed :revoked} (:status record))))
     :broker-request (and (= :live (:status record))
                          (not (:manual-reconciliation? record)))
     false)))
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
      (process-inspection/assert-receipt-subject! state process receipt intent))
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
            (process-inspection/start-provenance-value process receipt intent))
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
              (:events (kernel-recovery/decide
                        state {:command/type :recovery/plan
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
          generation (require-entity state :generations id)
          budget (generation-release-drain-budget
                  (count (:lease-ids generation)))]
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
                                            :work-budget budget
                                            :work/remaining budget})]
              {:generation/id id :status :draining}))
    (:generation/release :generation/release-block
     :generation/release-finalize :generation/release-resolve)
    (generation-release/decide state command)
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
    (process-inspection/decide state command kernel-recovery/decide)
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
                  (update :recovery-token #(kernel-recovery/pin-token state %)))]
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
                           (kernel-recovery/pin-token state supplied))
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
    (:recovery/plan :recovery/reserve-step :recovery/complete
     :recovery/step-result :recovery/manual)
    (kernel-recovery/decide state command)
    (:process/register :process/change-status :process/task-begin
     :process/task-complete :process/task-cancel)
    (process-inspection/decide state command kernel-recovery/decide)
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
    (:outbox/stage :outbox/begin-commit :outbox/discard
     :outbox/record-result :outbox/compensate
     :outbox/begin-compensation :outbox/compensation-result)
    (kernel-outbox/decide state command)
    :progress/timeout
    (let [kind (:kind command)
          id (:id command)
          now (:now command)
          record (progress-spec/record state kind id)
          deadline (:deadline record)
          policy (:timeout-policy record)]
      (when-not (pending-obligation? state kind record)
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
(defn- evolve-borrower-terminal
  [state event table id-key borrower-type status detail-key]
  (let [id (get event id-key)]
    (-> state
        (assoc-in [table id :status] status)
        (assoc-in [table id detail-key] (get event detail-key))
        (assoc-in [:borrowers (borrower-id borrower-type id) :status] :released))))
(defn- evolve-one
  "Applies one event without rebuilding derived indexes. Use `evolve` for a
   standalone event or `evolve-batch` when applying a committed event batch."
  [state event]
  (when-not (contains? event-types (:event/type event))
    (fail "Unknown kernel event" {:error/type :kernel/unknown-event :event/type (:event/type event)}))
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
            (-> (terminalize-generation-authority state id)
                (set-generation-lifecycle id :failed)
                (assoc-in [:generations id :failure] (:reason event))))
          :generation/ready
          (set-generation-lifecycle state (:generation/id event) :ready)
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
            (cond-> (set-generation-lifecycle
                     (-> (reduce-kv
                                 (fn [s grant-id grant]
                                   (if (and (= new (:generation/id grant))
                                            (= :active (:status grant)))
                                     (assoc-in s [:grants grant-id :status] :revoked)
                                     s))
                                 state (:grants state))
                                (assoc :active-generation new :fence next-fence)
                                (assoc-in [:generations new :fence] next-fence))
                     new :active)
              (and previous (not= previous new))
              (as-> s
                    (let [lease-count (count (get-in s [:generations previous
                                                        :lease-ids]))
                          budget (generation-release-drain-budget lease-count)]
                      (set-generation-lifecycle
                       (-> s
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
                       previous :draining)))))
          :generation/retained
          (let [id (:generation/id event)]
            (-> (set-generation-lifecycle state id :retained)
                (assoc-in [:generations id :retention-policy] (:policy event))))
          :generation/draining
          (let [id (:generation/id event)]
            (set-generation-lifecycle
             (-> state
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
             id :draining))
          (:generation/release-planned :generation/release-finalized
           :generation/release-blocked :generation/release-retry-planned
           :generation/release-confirmed :generation/release-abandoned)
          (generation-release/evolve state event)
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
                                (assoc :status :completed
                                       :result (:result event)))]
            (cond-> (-> state
                        (assoc-in [:commands id :status] :completed)
                        (assoc-in [:commands id :result] (:result event)))
              (not (command-result-obligation? state completed))
              (assoc-in [:borrowers (borrower-id :command id) :status]
                        :released)))
          :command/cancelled
          (evolve-borrower-terminal state event :commands :command/id
                                    :command :cancelled :reason)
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
                          (shared/live-borrower
                           :stream id record
                           [:generation/id :activation/id :lease-ids :root-ids]
                           {:parent (borrower-id :run (:run/id record))}))))
          :stream/closed
          (evolve-borrower-terminal state event :streams :stream/id :stream :closed :reason)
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
                          (shared/live-borrower
                           :intent intent-id
                           (-> intent (update :lease-ids set) (update :root-ids set))
                           [:generation/id :activation/id :lease-ids :root-ids]
                           {:parent (:parent-borrower/id intent)}))))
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
          (:recovery/planned :recovery/completed :recovery/step-reserved
           :recovery/step-recorded :recovery/manual)
          (kernel-recovery/evolve state event)
          (:process/registered :process/start-reserved :process/status-changed
           :process/task-begun :process/task-completed :process/task-cancelled)
          (process-inspection/evolve state event)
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
          (:outbox/staged :outbox/commit-begun :outbox/discarded
           :outbox/result-recorded :outbox/compensation-planned
           :outbox/compensation-intent-created :outbox/compensation-recorded)
          (kernel-outbox/evolve state event)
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
                       (assoc-in [:runs id :timeout] (shared/timeout-evidence event))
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
                                               (shared/timeout-evidence event)))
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
                                    (shared/timeout-evidence event))
                          (assoc-in [:borrowers (borrower-id :stream id) :status]
                                    :released))
              :intent (cond-> (-> state
                                  (assoc-in [:intents id :status]
                                            :manual-reconciliation)
                                  (assoc-in [:intents id :timeout]
                                            (shared/timeout-evidence event)))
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
                                              (shared/timeout-evidence event)))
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
                                      (shared/timeout-evidence event)))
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
                                (shared/timeout-evidence event))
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
                              (shared/timeout-evidence event))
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
                                               (shared/timeout-evidence event)))
                           intent-id
                           (assoc-in [:intents intent-id :status]
                                     :manual-reconciliation)))
              :transition (-> state
                              (assoc-in [:transitions id :status]
                                        :manual-reconciliation)
                              (assoc-in [:transitions id :timeout]
                                        (shared/timeout-evidence event)))
              :process (let [physical? (some? (get-in state
                                                       [:processes id :external-ref]))]
                         (-> state
                             (assoc-in [:processes id :status]
                                       (if physical?
                                         :manual-reconciliation terminal))
                             (assoc-in [:processes id :timeout]
                                       (shared/timeout-evidence event))
                             (assoc-in [:borrowers (borrower-id :process id) :status]
                                       :released)))
              :broker-request
              (-> state
                  (assoc-in [:borrowers (borrower-id :broker-request id)
                             :manual-reconciliation?] true)
                  (assoc-in [:borrowers (borrower-id :broker-request id) :timeout]
                            (shared/timeout-evidence event))
                  (update :audit conj
                          {:audit/type :broker/request-timeout
                           :request/id id :timeout-policy policy
                           :now (:now event) :deadline (:deadline event)}))))
          (fail "Unknown kernel event"
                {:error/type :kernel/unknown-event :event/type (:event/type event)}))]
    (cond-> next-state
      (:event/id event) (update :event-tombstones (fnil conj #{}) (:event/id event)))))
(defn evolve [state event]
  (without-legacy-derived-indexes (evolve-one state event)))
(defn- evolve-batch [state events]
  (without-legacy-derived-indexes (reduce evolve-one state events)))
(defn state-root [state]
  (canonical/content-id :kernel (dissoc state :kernel/root)))
(defn- global-and-cross-domain-invariant-errors
  "Global facts and closures whose ownership crosses Kernel domains."
  [state]
  (let [active (:active-generation state)]
    (vec
     (concat
      (when (and active
                 (not= :active (get-in state [:generations active :generation/status])))
        [{:invariant :generation/active-pointer :generation/id active}])
      (when (> (count (filter #(= :active (:generation/status %))
                              (vals (:generations state)))) 1)
        [{:invariant :generation/single-active}])
      (when-not (canonical/edn-value? state)
        [{:invariant :kernel/canonical-edn}])
      (enum-invariant-errors state)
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
            :let [parent (:parent recovery)]
            :when (seq (kernel-recovery/parent-errors
                        state recovery {:phase :invariant}))]
        {:invariant :recovery/parent-current-authority
         :recovery/id id :parent parent})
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
                  (get-in state [:programs (:program/id build)])
                  closure-errors
                  (when registered-program
                    (build-program-closure-errors registered-program build))]
            :when (or (not= id (:build/id build))
                      (not= id (canonical/content-id :build
                                                     (dissoc build :build/id)))
                      (nil? registered-program)
                      (seq closure-errors))]
        {:invariant :build/content-identity :build/id id
         :closure-errors closure-errors})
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
            :let [live? (contains? #{:pending :dispatched} (:status intent))
                  ordinary? (ordinary-intent? intent)
                  grant (when (and live? ordinary?)
                          (get-in state [:grants (:grant/id intent)]))
                  authority-errors (when (and live? ordinary?)
                                     (intent-authority-errors state intent grant))]
            :when (seq authority-errors)]
        {:invariant :intent/live-authority :intent/id id
         :errors authority-errors})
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
         :revision/id revision-id :previous-revision/id previous})))))
(defn invariant-errors
  "Aggregates machine-readable violations from global and domain owners."
  [state]
  (vec
   (concat (global-and-cross-domain-invariant-errors state)
           (kernel-recovery/invariant-errors state)
           (generation-release/invariant-errors state)
           (process-inspection/invariant-errors state)
           (kernel-outbox/invariant-errors state))))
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
        next-state (evolve-batch state events)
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
   (let [state (evolve-batch checkpoint events)]
     (assoc state :kernel/root (state-root state)))))
