(ns ca.jhuo.cordure.kernel
  "Pure command decisions and event evolution for the immutable runtime kernel."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.kernel.broker :as broker]
            [ca.jhuo.cordure.kernel.outbox :as kernel-outbox]
            [ca.jhuo.cordure.kernel.event-types :as kernel-event-types]
            [ca.jhuo.cordure.kernel.generation :as kernel-generation]
            [ca.jhuo.cordure.kernel.generation-release :as generation-release]
            [ca.jhuo.cordure.kernel.process-inspection :as process-inspection]
            [ca.jhuo.cordure.kernel.progress-timeout :as progress-timeout]
            [ca.jhuo.cordure.kernel.recovery :as kernel-recovery]
            [ca.jhuo.cordure.kernel.resource :as kernel-resource]
            [ca.jhuo.cordure.kernel.run-command :as run-command]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [borrower-id event fail reject-workflow-control!
                     require-absent! require-condition! require-entity
                     require-work-potential! result
                     workflow-fields]]
            [ca.jhuo.cordure.module-seam :as module-seam]
            [clojure.set :as set]))
(def command-types
  "Application-facing command inventory. Trusted composition commands are excluded."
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
    :lease/acquire :lease/acquire-from-receipt :lease/readiness-record
    :lease/release :lease/health
    :process/register :process/change-status :process/task-begin
    :process/task-complete :process/task-cancel
    :broker/publish-route :broker/delete-route
    :broker/request-begin :broker/request-complete
    :outbox/stage :outbox/begin-commit :outbox/discard
    :outbox/record-result :outbox/compensate :outbox/begin-compensation
    :outbox/compensation-result :progress/timeout
    :module/install :module/command :module/upgrade :module/retire})
(def event-types kernel-event-types/event-types)
(def checkpoint-schema-version
  "The single current Checkpoint State schema."
  checkpoint-schema/current-schema-version)
(def ^:private generation-statuses
  #{:candidate :ready :active :draining :retained :release-planned :manual-reconciliation :failed :released :revoked})
(def ^:private grant-statuses #{:active :revoked :expired})
(def ^:private intent-statuses #{:pending :dispatched :succeeded :failed :cancelled :manual-reconciliation})
(def ^:private receipt-statuses #{:succeeded :failed})
(def ^:private lease-states
  #{:ready :degraded :failed :orphaned :releasing :release-succeeded :release-failed :release-blocked :released :revoked})
(defn- physical-lease? [lease]
  (boolean (or (= :physical (:lease/type lease)) (:external-ref lease) (:recovery-token lease))))
(defn- content-identity-valid? [content-type id-key id record]
  (= id (get record id-key)
     (canonical/content-id content-type (dissoc record id-key))))
(defn- physical-lease-conflicts [state lease-id lease]
  (set (for [[other-id other] (:leases state)
             :when (and (not= lease-id other-id) (physical-lease? other)
                        (not (contains? #{:released :revoked} (:state other)))
                        (or (= (:receipt/id lease) (:receipt/id other))
                            (and (:external-ref lease)
                                 (= (:external-ref lease) (:external-ref other)))))]
         other-id)))
(def ^:private process-statuses
  #{:planned :starting :running :cleanup-required :draining :stopping :stopped :orphaned :manual-reconciliation :revoked :failed})
(def ^:private outbox-statuses
  #{:pending :committing :committed :failed :discarded :compensating :compensated :compensation-failed :manual-reconciliation})
(def ^:private enum-invariant-specs
  [[:generations generation-statuses :generation/status :generation/id
    :generation/unknown-status :status]
   [:activations generation-statuses :status :activation/id
    :activation/unknown-status :status]
   [:grants grant-statuses :status :grant/id :grant/unknown-status :status]
   [:intents intent-statuses :status :intent/id :intent/unknown-status :status]
   [:receipts receipt-statuses :status :receipt/id :receipt/unknown-status :status]
   [:leases lease-states :state :lease/id :lease/unknown-state :state]
   [:processes process-statuses :status :process/id :process/unknown-status :status]
   [:outbox outbox-statuses :status :outbox/id :outbox/unknown-status :status]])
(def ^:private table-key-closure-tables #{:leases :processes})
(defn- enum-invariant-errors [state]
  (for [[table allowed value-key id-key invariant output-key] enum-invariant-specs
        [id record] (get state table)
        :let [value (get record value-key)
              key-mismatch? (and (contains? table-key-closure-tables table)
                                 (not= id (get record id-key)))]
        :when (or key-mismatch? (not (contains? allowed value)))]
    (if key-mismatch?
      {:invariant :entity/table-key-closure id-key id :record/id (get record id-key)}
      {:invariant invariant id-key id output-key value})))
(def special-intent-kinds kernel-generation/special-intent-kinds)
(def trusted-workflow-grammar shared/trusted-workflow-grammar)
(def ^:private generation-release-drain-budget generation-release/drain-budget)
(def trusted-workflow-handler? shared/trusted-workflow-handler?)
(def assert-recovery-current-authority!
  kernel-recovery/assert-recovery-current-authority!)
(def ^:private ordinary-intent? kernel-generation/ordinary-intent?)
(defn- acquisition-token-valid? [intent token]
  (and (ordinary-intent? intent) (= :succeeded (:status intent))
       (contains? #{:required :release :custom} (:recovery-policy intent)) token
       (= (select-keys intent [:adapter :catalog/id :fence])
          (select-keys token [:adapter :catalog/id :fence]))
       (= (canonical/content-id :recovery (assoc intent :status :pending))
          (:recovery/id token))))
(defn- acquisition-provenance [receipt intent]
  (canonical/with-content-id
   :lease-acquisition :acquisition/id
   {:receipt/id (:receipt/id receipt) :intent/id (:intent/id intent)
    :operation/id (:operation/id intent) :generation/id (:generation/id intent)
    :activation/id (:activation/id intent) :fence (:fence intent)
    :catalog/id (:catalog/id intent)
    :catalog-runtime/id (get-in receipt [:recovery-token :catalog-runtime/id])
    :domain (:domain intent) :adapter (:adapter intent)
    :external-ref (:external-ref receipt)}))
(defn- acquisition-claims [state]
  (set (concat (:consumed-acquisition-receipts state)
               (for [[receipt-id owner] (:effect-receipt-owners state)
                     :when (= :lease (:owner/type owner))] [receipt-id (:owner/id owner)])
               (for [[lease-id lease] (:leases state)
                     :when (physical-lease? lease)]
                 [(get-in lease [:acquisition/provenance :receipt/id]) lease-id]))))
(def ^:private acquisition-lease-core-keys [:receipt/id :adapter :domain :fence])
(def ^:private generation-domain-admitted? kernel-generation/domain-admitted?)
(defn- live-intent-borrower?
  [state intent]
  (let [borrower (get-in state [:borrowers [:intent (:intent/id intent)]])
        parent-id (:parent-borrower/id intent)
        parent (when parent-id (get-in state [:borrowers parent-id]))]
    (or (and (= :live (:status borrower))
             (= (:generation/id intent) (:generation/id borrower))
             (= (:activation/id intent) (:activation/id borrower)))
        (and (= :live (:status parent))
             (= (:generation/id intent) (:generation/id parent))
             (= (:activation/id intent) (:activation/id parent))))))
(defn- intent-grant-attributed? [intent grant]
  (and (= (:grant/id intent) (:grant/id grant))
       (= (select-keys intent [:generation/id :activation/id :domain
                               :fence :catalog/id])
          (select-keys grant [:generation/id :activation/id :domain
                              :fence :catalog/id]))
       (contains? (:operations grant) (:operation intent))))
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
      (when-not (intent-grant-attributed? intent grant) [:grant-attribution])
      (when (and (= :process/start (:operation intent))
                 (nil? effect-owner))
        [:process-start-owner-required])
      (when-not (= (:fence intent) (:fence generation)) [:fence])
      (when-not (generation-domain-admitted? generation activation intent :dispatch)
        [:generation-domain])
      (when-not (live-intent-borrower? state intent) [:borrower])
      (when effect-owner
        (when-not (and (= :process (:owner/type effect-owner)) process
                       (= :process/start (:operation intent))
                       (= :starting (:status process))
                       (= [(:intent/id intent) (:generation/id intent)
                           (:activation/id intent)]
                          [(:start/intent-id process) (:generation/id process)
                           (:activation/id process)]))
          [:effect-owner]))))))
(defn special-intent-authority-errors
  "Checks Kernel-owned Intent provenance before admission or effect."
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
          (when-not (and lease (= :lease/release (:operation intent))
                         (= (:adapter lease) (:adapter intent))
                         (= (:recovery-token lease) (dissoc token :domain))
                         (= (:domain lease) (:domain intent) (:domain token))
                         token
                         (some? (:handler token))
                         (pos-int? (:handler/version token))
                         (some? (:catalog-runtime/id token))
                         (= (:fence lease) (:fence token)))
            [:lease-authority])
          (if release-id
            (let [workflow (get-in state [:generation-releases release-id])
                  obligation (get-in workflow [:obligations lease-id])
                  generation (get-in state [:generations release-id])
                  expected-parent [:generation-release release-id]]
              (when-not
               (and workflow (or (not live?) (= :in-progress (:status workflow)))
                    (= :physical (:mode obligation))
                    (or (= (:intent/id intent) (:intent/id obligation))
                        (and (not live?) (= (:superseded-by intent)
                                            (:intent/id obligation))))
                    (= (dissoc token :domain) (:recovery-token obligation))
                    (= (:catalog-runtime/id token) (:catalog-runtime/id obligation))
                    (= release-id (:generation/id intent))
                    (= (:catalog/id generation) (:catalog/id intent))
                    (= (:fence obligation) (:fence intent))
                    (= expected-parent (:parent-borrower/id intent))
                    (or (not live?)
                        (= :live (get-in state [:borrowers expected-parent :status]))))
               [:workflow-authority]))
            (when-not (and (= (:intent/id intent) (:release-intent/id lease))
                           (:acquisition/provenance lease)
                           (empty? (:owner-generations lease))
                           (nil? (:parent-borrower/id intent)))
              [:lease-authority]))))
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
   :kernel/modules {:records {}
                    :active-ids #{}
                    :history-root checkpoint-schema/empty-module-history-root}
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
(defn pending-intent-ids [state] (progress-timeout/pending-intent-ids state))
(defn root-pin-counts [state] (kernel-resource/root-pin-counts state))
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
(defn- build-program-closure-errors
  "Checks the pure, replayable Program-to-Build closure."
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
(defn pending-obligation?
  "Shared liveness predicate for Progress discovery and timeout admission."
  ([state kind record]
   (progress-timeout/pending-obligation? state kind record))
  ([state kind record authority-view]
   (progress-timeout/pending-obligation? state kind record authority-view)))
(defn late-command-result?
  "Shared late-result predicate for Application, Supervisor, and Progress."
  [state command]
  (run-command/late-result? state command))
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
(defn- decide-deployment-generation
  ([state command]
   (decide-deployment-generation state command checkpoint-schema-version))
  ([state command anchor-schema-version]
  (case (:command/type command)
    :audit/record
    (let [record (:record command)]
      (canonical/assert-edn! record :audit-record)
      (require-condition! (map? record) "Audit record must be a map"
                          {:error/type :audit/record-grammar})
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
          _ (require-condition!
             (vector? supplied-catalogs) "Catalog registry must be a strict EDN vector"
             {:error/type :catalog/non-strict-input
              :class (some-> supplied-catalogs class str)})
          _ (canonical/assert-strict-edn! supplied-catalogs :catalog-registry)
          catalogs (vec (sort-by :catalog/id supplied-catalogs))
          catalog-map (into {} (map (juxt :catalog/id identity)) catalogs)
          authority-id (:bootstrap/authority-id command)
          root-id (canonical/content-id :catalog-trust-root catalogs)]
      (doseq [catalog catalogs]
        (canonical/assert-edn! catalog :catalog)
        (canonical/assert-content-id! :catalog :catalog/id catalog))
      (require-condition! (= (count catalogs) (count catalog-map))
                          "Catalog bootstrap contains duplicate identities"
                          {:error/type :catalog/trust-root-duplicate})
      (require-condition! (= root-id (:catalog-trust-root/id command))
                          "Catalog trust root does not match its exact Catalog set"
                          {:error/type :catalog/trust-root-mismatch :expected root-id
                           :actual (:catalog-trust-root/id command)})
      (when (:catalog-trust-root state)
        (fail "Catalog trust root is immutable after initial bootstrap"
              {:error/type :catalog/trust-root-already-configured}))
      (when (seq (:trusted-catalogs state))
        (fail "Catalog trust registry has no authenticated root"
              {:error/type :catalog/trust-root-unverified}))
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
                         :schema/version anchor-schema-version
                         :bootstrap/authority-id (:bootstrap/authority-id trust)
                         :catalog-trust-root/id (:catalog-trust-root/id trust)}]
      (canonical/assert-strict-edn! anchor :checkpoint-anchor)
      (require-condition!
       (and (:checkpoint/id anchor) (nat-int? (:journal/offset anchor))
            (string? (:checkpoint/hash anchor))
            (= authoritative (select-keys anchor (keys authoritative))))
       "Checkpoint anchor does not describe the current Kernel State"
       {:error/type :checkpoint/anchor-mismatch :checkpoint anchor
        :state/offset (:journal/offset state) :state/root (:kernel/root state)})
      (require-absent! state :checkpoint-anchors (:checkpoint/id anchor) "Checkpoint id is already anchored"
                       {:error/type :checkpoint/duplicate :checkpoint/id (:checkpoint/id anchor)})
      (result [(event :checkpoint/anchored anchor)]
              {:checkpoint/id (:checkpoint/id anchor)
               :checkpoint/hash (:checkpoint/hash anchor)
               :status :anchored}))
    :program/register
    (let [program (:program command)]
      (canonical/assert-edn! program :program)
      (canonical/assert-content-id! :program :program/id program)
      (require-condition!
       (get-in state [:trusted-catalogs (:catalog/id program)])
       "Program Catalog is not authorized by the deployment registry"
       {:error/type :catalog/untrusted :catalog/id (:catalog/id program)})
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
      (require-condition!
       (= trusted-catalog (:catalog build))
       "Build Catalog is not the immutable deployment-authorized preimage"
       {:error/type :catalog/untrusted :catalog/id (:catalog/id build)})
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
      (require-absent! state :transitions (:transition/id tx) "Transition already exists"
                       {:error/type :transition/duplicate})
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
      (require-condition! (contains? (get allowed from #{}) to)
                          "Illegal transition status change"
                          {:error/type :transition/illegal-state :from from :to to})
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
        (require-condition!
         (= (:candidate-generation command) (:generation/id requested-recovery))
         "Abort Recovery belongs to another Generation"
         {:error/type :transition/recovery-generation-mismatch
          :transition/id id :recovery/id recovery-id})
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
        (require-condition!
         (= (count activations) (count (set (map :activation/id activations))))
         "Activation ids must be unique within a Generation"
         {:error/type :generation/duplicate-activation})
        (when-let [activation-id (some #(when (contains? (:activations state) %) %)
                                      (map :activation/id activations))]
          (fail "Activation id is globally immutable"
                {:error/type :generation/activation-duplicate
                 :activation/id activation-id}))
        (require-condition! (= (set (:activation-ids generation))
                               (set (map :activation/id activations)))
                            "Generation activation manifest is inconsistent"
                            {:error/type :generation/activation-set})
        (when-let [invalid (some #(when-not (= id (:generation/id %)) %) activations)]
          (fail "Activation belongs to another Generation"
                {:error/type :generation/activation-attribution
                 :activation/id (:activation/id invalid)})))
      (require-absent! state :generations id "Generation already exists"
                       {:error/type :generation/duplicate :id id})
      (result [(event :generation/staged
                      {:generation generation
                       :activations (vec (:activations command))})]
              {:generation/id id :status :candidate}))
    :generation/fail
    (let [id (:generation/id command)
          generation (require-entity state :generations id)]
      (require-condition! (contains? #{:candidate :ready}
                                     (:generation/status generation))
                          "Only an unpublished generation can fail"
                          {:error/type :generation/illegal-state})
      (result [(event :generation/failed {:generation/id id
                                          :reason (:reason command)})]
              {:generation/id id :status :failed}))
    :generation/ready
    (let [id (:generation/id command)
          generation (require-entity state :generations id)]
      (require-condition! (= :candidate (:generation/status generation))
                          "Only a candidate generation can become ready"
                          {:error/type :generation/illegal-state})
      (assert-generation-manifest-ready! state generation)
      (result [(event :generation/ready {:generation/id id})]
              {:generation/id id :status :ready}))
    :generation/activate
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          previous (:active-generation state)]
      (require-condition! (contains? #{:ready :retained}
                                     (:generation/status generation))
                          "Only ready or retained generations can be activated"
                          {:error/type :generation/not-ready :id id})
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
      (require-condition! (= :draining (:generation/status generation))
                          "Only a draining generation can be retained"
                          {:error/type :generation/illegal-state})
      (require-condition! (empty? (borrowers-of state id))
                          "Generation still has live borrowers"
                          {:error/type :generation/borrowed
                           :borrowers (borrowers-of state id)})
      (result [(event :generation/retained {:generation/id id
                                            :policy (:policy command)})]
              {:generation/id id :status :retained}))
    :generation/drain
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          budget (generation-release-drain-budget
                  (count (:lease-ids generation)))]
      (require-condition! (contains? #{:active :ready}
                                     (:generation/status generation))
                          "Generation cannot enter draining"
                          {:error/type :generation/illegal-state})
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
                                            ;; Reserve each physical child plus
                                            ;; one strict descent unit.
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
              {:generation/id id :status :revoked})))))
(defn- decide-intent-lease [state command]
  (case (:command/type command)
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
      (require-absent! state :intents (:intent/id intent) "Intent id already exists"
                       {:error/type :intent/duplicate})
      (require-condition! (contains? (:operations grant) (:operation intent))
                          "Intent operation is not granted"
                          {:error/type :intent/not-granted})
      (require-condition! (= :active (:status grant)) "Intent grant is inactive"
                          {:error/type :intent/grant-inactive})
      (require-condition!
       (generation-domain-admitted? generation activation intent :create)
       "Generation lifecycle does not authorize this new Intent"
       {:error/type :intent/generation-inactive
        :generation/status (:generation/status generation)
        :activation/status (:status activation) :domain (:domain intent)
        :intent/kind (:intent/kind intent)})
      (require-condition! (set/subset? (set (:lease-ids intent))
                                       (set (:lease-ids generation)))
                          "Intent leases are outside its Generation Manifest"
                          {:error/type :intent/lease-manifest})
      (require-condition! (set/subset? (set (:root-ids intent))
                                       (generation-root-ids generation))
                          "Intent Roots are outside its Generation Manifest"
                          {:error/type :intent/root-manifest})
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
      (require-condition! (= :pending (:status intent)) "Intent is not pending"
                          {:error/type :intent/not-pending})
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
      (require-condition! (contains? #{:pending :dispatched} (:status intent))
                          "Intent is not awaiting reconciliation"
                          {:error/type :intent/not-pending :intent/id id})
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
      (require-absent! state :grants (:grant/id grant) "Grant id already exists"
                       {:error/type :grant/duplicate :grant/id (:grant/id grant)})
      (require-condition! (contains? (:activation-ids generation)
                                     (:activation/id grant))
                          "Grant activation does not belong to its generation"
                          {:error/type :grant/activation-mismatch})
      (require-condition! (= (:fence generation) (:fence grant))
                          "Grant fence does not match its generation"
                          {:error/type :grant/fence-mismatch})
      (require-condition!
       (generation-domain-admitted? generation activation
                                     {:domain (:domain grant) :intent/kind nil}
                                     :create)
       "Generation lifecycle does not authorize a new Grant"
       {:error/type :grant/generation-inactive
        :generation/status (:generation/status generation)
        :activation/status (:status activation) :domain (:domain grant)})
      (result [(event :grant/registered {:grant (assoc grant :status :active)})]
              {:grant/id (:grant/id grant)}))
    :lease/acquire
    (let [requested (:lease command)
          lease (assoc requested :state :ready)]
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
      (require-absent! state :leases (:lease/id lease) "Lease id already exists"
                       {:error/type :lease/duplicate :lease/id (:lease/id lease)})
      (result [(event :lease/acquired {:lease lease})]
              {:lease/id (:lease/id lease) :state :ready}))
    :lease/acquire-from-receipt
    (let [receipt (require-entity state :receipts (:receipt/id command))
          intent (require-entity state :intents (:intent/id receipt))
          requested (:lease command)
          token (:recovery-token receipt)
          provenance (acquisition-provenance receipt intent)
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
      (require-condition! (= :succeeded (:status receipt))
                          "Only a successful Receipt can establish a Lease"
                          {:error/type :lease/receipt-failed
                           :receipt/id (:receipt/id receipt)})
      (require-condition! (:external-ref receipt)
                          "Lease acquisition Receipt has no external reference"
                          {:error/type :lease/receipt-external-ref})
      (require-condition! (contains? (:trusted-receipt-ids state)
                                     (:receipt/id receipt))
                          "Physical Lease Receipt was not recorded by Dispatcher"
                          {:error/type :lease/untrusted-acquisition-receipt
                           :receipt/id (:receipt/id receipt)})
      (when-not (acquisition-token-valid? intent token)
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
      (require-absent! state :leases (:lease/id lease) "Lease id already exists"
                       {:error/type :lease/duplicate :lease/id (:lease/id lease)})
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
      (when-let [existing-id (first (physical-lease-conflicts
                                    state (:lease/id lease) lease))]
        (fail "Acquisition Receipt/external identity already backs a live Lease"
              {:error/type :lease/acquisition-already-consumed
               :receipt/id (:receipt/id receipt)
               :existing-lease/id existing-id}))
      (canonical/assert-edn! lease :lease)
      (result [(event :lease/acquired {:lease lease})]
              {:lease/id (:lease/id lease) :state :ready
               :receipt/id (:receipt/id receipt)}))
    (:lease/attach-owner :lease/detach-owner)
    (fail "Lease owner mutation is internal to Generation workflows"
          {:error/type :lease/owner-command-internal})
    :lease/readiness-record
    (let [lease-id (:lease/id command)
          lease (require-entity state :leases lease-id)
          receipt (:receipt command)]
      (require-condition! (= :provider (:lease/type lease))
                          "Readiness Receipt applies only to provider Leases"
                          {:error/type :lease/not-provider :lease/id lease-id})
      (require-condition! (= :ready (:state lease))
                          "Unavailable provider cannot record readiness"
                          {:error/type :lease/not-ready :lease/id lease-id})
      (canonical/assert-edn! receipt :readiness-receipt)
      (canonical/assert-content-id! :readiness-receipt
                                    :readiness/receipt-id receipt)
      (require-condition! (and (= lease-id (:lease/id receipt))
                               (= :ready (:status receipt))
                               (:contract/id receipt))
                          "Readiness Receipt attribution or contract is invalid"
                          {:error/type :lease/readiness-invalid :lease/id lease-id})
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
          _ (when (contains? (:payload requested) :recovery-token)
              (fail "Release Intent token is derived from its Lease"
                    {:error/type :lease/release-token-derived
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
      (require-condition!
       (contains? #{:ready :degraded :failed :orphaned :release-failed}
                  (:state lease))
       "Lease is not eligible to begin release"
       {:error/type :lease/release-state :state (:state lease)})
      (require-condition! (releasable? state lease-id)
                          "Lease is protected from release"
                          {:error/type :lease/not-releasable
                           :borrowers (borrowers-of state lease-id)})
      (require-absent! state :intents (:intent/id intent) "Release Intent id already exists"
                       {:error/type :intent/duplicate :intent/id (:intent/id intent)})
      (require-condition! pinned-token
                          "Physical Lease release requires a Recovery Token"
                          {:error/type :lease/missing-recovery-token
                           :lease/id lease-id})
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
      (require-condition! (releasable? state lease-id)
                          "Lease is protected from release"
                          {:error/type :lease/not-releasable
                           :borrowers (borrowers-of state lease-id)})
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
      (require-condition! (contains? #{:ready :degraded :failed :release-failed
                                       :orphaned :revoked} (:to command))
                          "Unknown Lease health state"
                          {:error/type :lease/state :state (:to command)})
      (result [(event :lease/health-changed
                      {:lease/id lease-id :from (:state lease)
                       :to (:to command) :reason (:reason command)})]
              {:lease/id lease-id :state (:to command)}))))
(defn- decide-base
  "Validates a command and returns its event batch and reply. Module commands
   require the runtime-only Context and exact Host resolution."
  ([state command] (decide-base state command nil))
  ([state command runtime-context]
   (case (:command/type command)
    (:audit/record :catalog/bootstrap :checkpoint/anchor :program/register
     :build/register :transition/plan :transition/change-status
     :generation/stage :generation/fail :generation/ready :generation/activate
     :generation/retain :generation/drain :generation/revoke
     :generation/release :generation/release-block
     :generation/release-finalize :generation/release-resolve)
    (decide-deployment-generation state command)
    (:run/begin :run/complete :run/cancel :command/issue :command/complete
     :command/cancel :command/manual :command/result-delivery-reserve
     :command/result-delivered :command/result-manual :stream/open :stream/close)
    (run-command/decide state command)
    :inspection/plan
    (process-inspection/decide state command kernel-recovery/decide)
    (:intent/create :intent/dispatch :intent/manual :receipt/record
     :grant/register :lease/acquire :lease/acquire-from-receipt
     :lease/attach-owner :lease/detach-owner :lease/readiness-record
     :lease/plan-release :lease/release :lease/health)
    (decide-intent-lease state command)
    (:recovery/plan :recovery/reserve-step :recovery/complete
     :recovery/step-result :recovery/manual)
    (kernel-recovery/decide state command)
    (:process/register :process/change-status :process/task-begin
     :process/task-complete :process/task-cancel)
    (process-inspection/decide state command kernel-recovery/decide)
    (:broker/publish-route :broker/delete-route
     :broker/request-begin :broker/request-complete)
    (broker/decide state command)
    (:outbox/stage :outbox/begin-commit :outbox/discard
     :outbox/record-result :outbox/compensate
     :outbox/begin-compensation :outbox/compensation-result)
    (kernel-outbox/decide state command)
    :progress/timeout
    (if (= :module (:kind command))
      (module-seam/decide-timeout runtime-context state command)
      (progress-timeout/decide state command))
    (:module/install :module/upgrade :module/retire)
    (module-seam/decide runtime-context state command)
    :module/signal
    (module-seam/decide-signal runtime-context state command)
    :module/command
    (let [decision (module-seam/decide runtime-context state command)
          instance-id (:module/instance-id decision)
          record (get-in state [:kernel/modules :records instance-id])
          intent-payload-keys #{:adapter :operation :payload :recovery-policy}
          derived-intent-payload-keys
          (conj intent-payload-keys :idempotency-policy)
          borrower-payload-keys #{:lease-ids :root-ids}
          mediate
          (fn [index request]
            (case (:request/type request)
              :kernel/intent-request
              (let [payload (:payload request)
                    payload-keys (when (map? payload) (set (keys payload)))
                    derive-idempotency?
                    (and (= derived-intent-payload-keys payload-keys)
                         (= :derived-intent-id
                            (:idempotency-policy payload)))]
                (when-not (or (= intent-payload-keys payload-keys)
                              derive-idempotency?)
                  (fail "Module Intent request has an inexact payload"
                        {:error/type :module/intent-request-grammar}))
                (let [identity {:module/instance-id instance-id
                                :correlation/key (:correlation/key request)
                                :request/index index
                                :module/command (:module/command command)}
                      intent-id (canonical/content-id :intent identity)
                      operation-id
                      (canonical/content-id
                       :operation {:intent/id intent-id
                                   :operation (:operation payload)})
                      grant (require-entity state :grants (:grant/id record))
                      requested
                      (cond->
                       {:intent/id intent-id :operation/id operation-id
                        :adapter (:adapter payload)
                        :operation (:operation payload)
                        :payload (:payload payload)
                        :recovery-policy (:recovery-policy payload)
                        :on-unknown :manual-reconciliation
                        :grant/id (:grant/id record)
                        :generation/id (:generation/id record)
                        :activation/id (:activation/id record)
                        :domain (:domain grant) :fence (:fence record)
                        :catalog/id (:catalog/id record)
                        :lease-ids #{} :root-ids #{}
                        :parent-borrower/id [:module instance-id]
                        :module/correlation
                        {:module/instance-id instance-id
                         :module/spec-id (:module/spec-id record)
                         :module/version (:module/version record)
                         :correlation/key (:correlation/key request)}}
                        derive-idempotency?
                        (assoc :idempotency-key intent-id))]
                  (:events (decide-intent-lease
                            state {:command/type :intent/create
                                   :intent requested}))))

              :kernel/borrower-request
              (let [payload (:payload request)
                    generation (require-entity
                                state :generations (:generation/id record))]
                (when-not (and (map? payload)
                               (= borrower-payload-keys (set (keys payload)))
                               (set? (:lease-ids payload))
                               (set? (:root-ids payload)))
                  (fail "Module Borrower request has an inexact payload"
                        {:error/type :module/borrower-request-grammar}))
                (when-not (and (set/subset? (:lease-ids payload)
                                            (set (:lease-ids generation)))
                               (set/subset? (:root-ids payload)
                                            (generation-root-ids generation)))
                  (fail "Module Borrower request exceeds its Generation manifest"
                        {:error/type :module/borrower-authority}))
                [(event :module/borrower-updated
                        {:module/instance-id instance-id
                         :lease-ids (:lease-ids payload)
                         :root-ids (:root-ids payload)})])))
          mediated-events (mapcat mediate (range)
                                  (:kernel/requests decision))]
      (result (into (vec (:events decision)) mediated-events)
              (:reply decision)))
    (fail "Unknown kernel command"
          {:error/type :kernel/unknown-command
           :command/type (:command/type command)}))))

(defn- evolve-one
  "Applies one current event and validates the exact successor State."
  [state event runtime-context]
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
                state (broker/retire-routes-for-generation
                       state new next-fence)]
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
          (:run/begun :run/completed :run/cancelled :command/issued
           :command/completed :command/cancelled :command/result-delivery-reserved
           :command/result-delivered :command/result-manual :command/manual
           :stream/opened :stream/closed)
          (run-command/evolve state event)
          :intent/created
          (let [intent (:intent event)
                intent-id (:intent/id intent)
                bid [:intent intent-id]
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
                bid [:intent intent-id]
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
                         (get-in receipt [:recovery-token :recovery/id])]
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
          (:broker/route-published :broker/route-deleted
           :broker/request-begun :broker/request-completed)
          (broker/evolve state event)
          (:outbox/staged :outbox/commit-begun :outbox/discarded
           :outbox/result-recorded :outbox/compensation-planned
           :outbox/compensation-intent-created :outbox/compensation-recorded)
          (kernel-outbox/evolve state event)
          :progress/timed-out
          (if (= :module (:kind event))
            (module-seam/evolve runtime-context state event)
            (progress-timeout/evolve state event))
          (:module/installed :module/emitted :module/upgraded :module/retired
           :module/borrower-updated :module/notification-failed)
          (module-seam/evolve runtime-context state event))]
    (cond-> next-state
      (:event/id event) (update :event-tombstones (fnil conj #{}) (:event/id event)))))
(defn evolve
  [state event runtime-context]
  (checkpoint-schema/assert-runtime-context! runtime-context)
  (checkpoint-schema/state-schema-version state)
  (evolve-one state event runtime-context))
(defn- evolve-batch [state events runtime-context]
  (reduce #(evolve-one %1 %2 runtime-context) state events))
(defn decide
  "Validates a command, mediates Module requests, and appends at most one
   bounded pass of explicit lifecycle notification events."
  [state command runtime-context]
  (checkpoint-schema/assert-runtime-context! runtime-context)
  (checkpoint-schema/state-schema-version state)
  (let [decision (decide-base state command runtime-context)
        lifecycle-events
        (if (and (:module-host runtime-context)
                 (seq (get-in state [:kernel/modules :records])))
          (into (module-seam/receipt-notifications
                 runtime-context state (:events decision))
                (module-seam/lifecycle-notifications
                 runtime-context state (:events decision)))
          [])]
    (result (into (vec (:events decision)) lifecycle-events)
            (:reply decision))))
(defn state-root [state]
  (checkpoint-schema/state-root-for-schema
   (checkpoint-schema/state-schema-version state) state))
(defn- borrower-invariant-records [state]
  (:borrowers state))

(defn- global-and-cross-domain-invariant-errors
  "Global facts and closures whose ownership crosses Kernel domains."
  [state borrower-records validate-canonical-state?]
  (let [active (:active-generation state)]
    (vec
     (concat
      (when (and active
                 (not= :active (get-in state [:generations active :generation/status])))
        [{:invariant :generation/active-pointer :generation/id active}])
      (when (> (count (filter #(= :active (:generation/status %))
                              (vals (:generations state)))) 1)
        [{:invariant :generation/single-active}])
      (when (and validate-canonical-state?
                 (not (canonical/edn-value? state)))
        [{:invariant :kernel/canonical-edn}])
      (enum-invariant-errors state)
      (for [[id recovery] (:recoveries state)
            :let [parent (:parent recovery)]
            :when (not (kernel-recovery/recovery-parent-authorized?
                        state recovery {:phase :invariant}))]
        {:invariant :recovery/parent-current-authority
         :recovery/id id :parent parent})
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
            :when (not (content-identity-valid? :program :program/id id program))]
        {:invariant :program/content-identity :program/id id})
      (for [[id catalog] (:trusted-catalogs state)
            :when (not (content-identity-valid? :catalog :catalog/id id catalog))]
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
            :when (or (not (content-identity-valid? :build :build/id id build))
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
      (for [[id borrower] borrower-records
            :when (and (= :live (:status borrower))
                       (nil? (get-in state [:generations (:generation/id borrower)])))]
        {:invariant :borrower/generation-attribution :borrower/id id})
      (for [[id borrower] borrower-records
            lease-id (:lease-ids borrower)
            :when (and (= :live (:status borrower))
                       (nil? (get-in state [:leases lease-id])))]
        {:invariant :borrower/lease-attribution :borrower/id id :lease/id lease-id})
      (for [[id borrower] borrower-records
            :when (and (= :live (:status borrower))
                       (:activation/id borrower)
                       (not= (:generation/id borrower)
                             (get-in state [:activations (:activation/id borrower)
                                            :generation/id])))]
        {:invariant :borrower/activation-attribution :borrower/id id})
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
                               (not (generation-domain-admitted?
                                     generation
                                     (get-in state
                                             [:activations (:activation/id grant)])
                                     (assoc grant :intent/kind nil)
                                     :dispatch)))))]
        {:invariant :grant/manifest-closure :grant/id id})
      (for [[id intent] (:intents state)
            :let [grant (get-in state [:grants (:grant/id intent)])
                  live-ordinary? (and (ordinary-intent? intent)
                                      (contains? #{:pending :dispatched}
                                                 (:status intent)))]
            :when (if (contains? special-intent-kinds (:intent/kind intent))
                    (or (not= id (:intent/id intent))
                        (seq (special-intent-authority-errors state intent)))
                    (and (not live-ordinary?)
                         (or (not= id (:intent/id intent))
                             (not (intent-grant-attributed? intent grant)))))]
        {:invariant :intent/grant-closure :intent/id id})
      (for [[id intent] (:intents state)
            :let [live? (contains? #{:pending :dispatched} (:status intent))
                  ordinary? (ordinary-intent? intent)
                  grant (when (and live? ordinary?)
                          (get-in state [:grants (:grant/id intent)]))
                  authority-errors (when (and live? ordinary?)
                                     (intent-authority-errors state intent grant))]
            :when (or (and live? ordinary? (not= id (:intent/id intent)))
                      (seq authority-errors))]
        {:invariant :intent/live-authority :intent/id id
         :errors authority-errors})
      (for [[id receipt] (:receipts state)
            :let [intent (get-in state [:intents (:intent/id receipt)])]
            :when (or (nil? intent)
                      (not (content-identity-valid? :receipt :receipt/id id receipt))
                      (not= (:operation/id intent) (:operation/id receipt)))]
        {:invariant :receipt/attribution :receipt/id id})
      (for [receipt-id (:trusted-receipt-ids state)
            :when (nil? (get-in state [:receipts receipt-id]))]
        {:invariant :receipt/trusted-provenance-closure
         :receipt/id receipt-id})
      (for [[receipt-id owner] (:effect-receipt-owners state)
            :when (= :process (:owner/type owner))
            :let [receipt (get-in state [:receipts receipt-id])
                  entity (get-in state [:processes (:owner/id owner)])
                  provenance (:start/provenance entity)]
            :when (or (nil? receipt)
                      (nil? entity)
                      (not (contains? (:trusted-receipt-ids state) receipt-id))
                      (not= receipt-id (:receipt/id provenance)))]
        {:invariant :receipt/effect-owner-closure
         :receipt/id receipt-id :owner owner})
      (for [[receipt-id lease-id] (acquisition-claims state)
            :let [lease (get-in state [:leases lease-id])
                  provenance (:acquisition/provenance lease)
                  receipt (get-in state [:receipts receipt-id])
                  intent (get-in state [:intents (:intent/id provenance)])
                  expected (acquisition-provenance receipt intent)]
            :when (or (not= :physical (:lease/type lease))
                      (not= provenance expected)
                      (not (contains? (:trusted-receipt-ids state) receipt-id))
                      (not (acquisition-token-valid?
                            intent (:recovery-token receipt)))
                      (not= (select-keys lease acquisition-lease-core-keys)
                            (select-keys provenance acquisition-lease-core-keys))
                      (and (not (contains? #{:release-succeeded :released :revoked} (:state lease)))
                           (not= (:external-ref lease)
                                 (:external-ref provenance)))
                      (not= (:recovery-token lease) (:recovery-token receipt))
                      (not= [{:owner/type :lease :owner/id lease-id} lease-id]
                            [(get-in state [:effect-receipt-owners receipt-id])
                             (get-in state [:consumed-acquisition-receipts receipt-id])]))]
        {:invariant :lease/acquisition-provenance
         :lease/id lease-id :receipt/id receipt-id})
      (for [[lease-id lease] (:leases state)
            :when (and (physical-lease? lease)
                       (not (contains? #{:released :revoked} (:state lease))))
            :let [duplicates (physical-lease-conflicts state lease-id lease)]
            :when (seq duplicates)]
        {:invariant :lease/acquisition-unique
         :lease/id lease-id :duplicates duplicates})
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
        {:invariant :generation/released-while-borrowed :generation/id id})))))
(defn invariant-errors
  "Aggregates machine-readable violations from global and domain owners."
  [state runtime-context]
  (checkpoint-schema/assert-runtime-context! runtime-context)
  (checkpoint-schema/state-schema-version state)
  (vec
   (concat (global-and-cross-domain-invariant-errors
            state (borrower-invariant-records state) true)
           (broker/invariant-errors state)
           (run-command/invariant-errors state)
           (kernel-recovery/invariant-errors state)
           (generation-release/invariant-errors state)
           (process-inspection/invariant-errors state)
           (kernel-outbox/invariant-errors state)
           (module-seam/borrower-orphan-errors state)
           (when (seq (get-in state [:kernel/modules :records]))
             (module-seam/invariant-errors runtime-context state)))))
(defn- runtime-invariant-errors
  [state runtime-context]
  ;; The prior Coordinator State has already passed complete replay/checkpoint
  ;; admission. Domain invariants and exact event evolvers validate their
  ;; touched records. The three global Borrower attribution closures therefore
  ;; receive no historical table here; complete admission still checks every
  ;; Borrower through `invariant-errors`.
  (vec
   (concat (global-and-cross-domain-invariant-errors state {} false)
           (broker/invariant-errors state)
           (run-command/invariant-errors state)
           (kernel-recovery/invariant-errors state)
           (generation-release/invariant-errors state)
           (process-inspection/invariant-errors state)
           (kernel-outbox/invariant-errors state)
           (when (seq (get-in state [:kernel/modules :records]))
             (module-seam/runtime-invariant-errors runtime-context state)))))
(defn validate-next-state
  "Validates data and invariants before the Coordinator's durable append."
  [state command events runtime-context]
  (canonical/assert-edn! command :kernel-command)
  (canonical/assert-edn! events :kernel-events)
  (let [event-ids (set (keep :event/id events))
        duplicates (set/intersection event-ids (set (:event-tombstones state)))
        _ (when (seq duplicates)
            (fail "Event identity was already committed"
                  {:error/type :kernel/duplicate-event :event/ids duplicates}))
        next-state (evolve-batch state events runtime-context)
        errors (runtime-invariant-errors next-state runtime-context)]
    (when (seq errors)
      (fail "Command would violate Kernel invariants"
            {:error/type :kernel/invariant-violation
             :command/type (:command/type command)
             :errors errors}))
    next-state))
(defn valid-state?
  [state runtime-context]
  (try
    (checkpoint-schema/assert-state-structure! runtime-context state)
    (empty? (invariant-errors state runtime-context))
    (catch clojure.lang.ExceptionInfo error
      (if (= :module/runtime-required (:error/type (ex-data error)))
        (throw error)
        false))))
(defn replay
  [checkpoint events runtime-context]
  (checkpoint-schema/assert-runtime-context! runtime-context)
  (checkpoint-schema/state-schema-version checkpoint)
  (let [state (evolve-batch checkpoint events runtime-context)]
    ;; Raw Event replay has no authenticated Journal batch identity and
    ;; therefore cannot manufacture a transition-chain head. Call state-root
    ;; explicitly for the independent State content root.
    (assoc state :kernel/root nil)))
