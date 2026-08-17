(ns ca.jhuo.cordure.kernel
  "Pure command decisions and event evolution for the immutable runtime kernel."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [clojure.set :as set]))

(def command-types
  #{:audit/record :program/register :build/register
    :transition/plan :transition/change-status
    :generation/stage :generation/fail :generation/ready
    :generation/activate :generation/retain :generation/drain
    :generation/release :generation/release-finalize :generation/revoke
    :run/begin :run/complete :run/cancel
    :command/issue :command/complete :command/cancel :command/manual
    :stream/open :stream/close
    :intent/create :intent/dispatch :intent/manual :receipt/record :grant/register
    :lease/acquire :lease/acquire-from-receipt
    :lease/readiness-record :lease/plan-release
    :lease/release :lease/health
    :recovery/plan :recovery/complete :recovery/step-result
    :process/register :process/change-status :process/task-begin
    :process/task-complete :process/task-cancel
    :broker/publish-route :broker/request-begin :broker/request-complete
    :outbox/stage :outbox/begin-commit :outbox/discard
    :outbox/record-result :outbox/compensate :outbox/begin-compensation
    :outbox/compensation-result
    :progress/timeout})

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
    :release-failed :released :revoked})
(def process-statuses
  #{:planned :starting :running :draining :stopping :stopped :orphaned
    :revoked :failed})
(def outbox-statuses
  #{:pending :committing :committed :failed :discarded :compensating
    :compensated :compensation-failed :manual-reconciliation})

(def special-intent-kinds
  #{:lease/release :outbox/commit :outbox/compensation :recovery})

(defn ordinary-intent? [intent]
  (not (contains? special-intent-kinds (:intent/kind intent))))

(defn generation-domain-admitted?
  "Shared Generation × domain admission matrix. `phase` is either :create or
   :dispatch; an already durable production Intent may finish while draining,
   but no new ordinary business Intent may be created there."
  [generation activation intent phase]
  (let [generation-status (:generation/status generation)
        activation-status (:status activation)
        domain (:domain intent)
        ordinary? (ordinary-intent? intent)]
    (and generation activation
         (= (:generation/id generation) (:generation/id activation))
         (case domain
           :candidate
           (and (contains? #{:candidate :ready} generation-status)
                (contains? #{:candidate :ready} activation-status))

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
        activation (get-in state [:activations (:activation/id intent)])]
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
      (when-not (= (:fence intent) (:fence generation)) [:fence])
      (when-not (generation-domain-admitted? generation activation intent :dispatch)
        [:generation-domain])
      (when-not (live-intent-borrower? state intent) [:borrower])))))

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
   :programs {}
   :builds {}
   :generations {}
   :generation-releases {}
   :activations {}
   :transitions {}
   :intents {}
   :receipts {}
   :recovery-tokens {}
   :recoveries {}
   :leases {}
   :processes {}
   :borrowers {}
   :runs {}
   :commands {}
   :streams {}
   :outbox {}
   :grants {}
   :broker-routes {}
   :active-generation nil
   :fence 0
   :errors {}
   :audit []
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
                      {:intent/kind :lease/release
                       :generation-release/id (:generation/id generation)
                       :generation/id (:generation/id generation)
                       :activation/id activation-id
                       :domain :production
                       :fence (:fence generation)
                       :catalog/id (:catalog/id generation)
                       :lease/id (:lease/id lease)
                       :adapter (:adapter lease)
                       :operation :lease/release
                       :status :pending
                       :workflow/type :intent
                       :handler/key :lease/release
                       :work-budget 1 :work/remaining 1
                       :attempt (or (:attempt requested) 0)
                       :parent-borrower/id
                       (borrower-id :generation-release
                                    (:generation/id generation))
                       :payload {:recovery-token token}})]
    (canonical/assert-edn! intent :generation-release-intent)
    intent))

(defn- require-entity [state table id]
  (or (get-in state [table id])
      (fail "Referenced kernel entity does not exist"
            {:error/type :kernel/not-found :table table :id id})))

(defn- event [type data]
  (assoc data :event/type type))

(defn- result [events reply]
  {:events (vec events) :reply reply})

(defn decide
  "Purely validates a command and returns the event batch and reply.
   IDs and time are explicit command inputs so replay has no hidden randomness."
  [state command]
  (case (:command/type command)
    :audit/record
    (let [record (:record command)]
      (canonical/assert-edn! record :audit-record)
      (result [(event :audit/recorded {:record record})] {:status :recorded}))

    :program/register
    (let [program (:program command)]
      (canonical/assert-edn! program :program)
      (canonical/assert-content-id! :program :program/id program)
      (when-let [old (get-in state [:programs (:program/id program)])]
        (when-not (= old program)
          (fail "Program id is immutable" {:error/type :program/immutable})))
      (result [(event :program/registered {:program program})]
              {:program/id (:program/id program)}))

    :build/register
    (let [build (:build command)]
      (canonical/assert-edn! build :build)
      (canonical/assert-content-id! :build :build/id build)
      (catalog-runtime/assert-build-runtime! build)
      (require-entity state :programs (:program/id build))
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
                   :aborting #{:aborted :recovery-failed}
                   :recovery-failed #{:aborting :manual-reconciliation}}
          from (:status tx)]
      (when-not (contains? (get allowed from #{}) to)
        (fail "Illegal transition status change"
              {:error/type :transition/illegal-state :from from :to to}))
      (result [(event :transition/status-changed
                      {:transition/id id :from from :to to
                       :failure (:failure command)})]
              {:transition/id id :status to}))

    :generation/stage
    (let [requested (:generation command)
          build (require-entity state :builds (:build/id requested))
          authoritative {:program/id (:program/id build)
                         :catalog/id (:catalog/id build)
                         :binding-snapshot (get-in build [:ir :ir/bindings])}
          _ (doseq [[field expected] authoritative
                    :when (and (contains? requested field)
                               (not= expected (get requested field)))]
              (fail "Generation field does not match its Build Manifest"
                    {:error/type :generation/manifest-mismatch
                     :field field :expected expected :actual (get requested field)}))
          generation (-> requested
                         (merge authoritative)
                         (assoc :generation/status :candidate)
                         (update :fence #(or % (:fence state))))
          id (:generation/id generation)]
      (canonical/assert-edn! generation :generation)
      (doseq [lease-id (:lease-ids generation)]
        (require-entity state :leases lease-id))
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
                                            :timeout-policy (:timeout-policy command)
                                            :on-unknown (:on-unknown command)
                                            :workflow/type :generation-release
                                            :work-budget (+ 2 (* 2 (count (:lease-ids generation))))
                                            :work/remaining (+ 2 (* 2 (count (:lease-ids generation))))})]
              {:generation/id id :status :draining}))

    :generation/release
    (let [id (:generation/id command)
          generation (require-entity state :generations id)
          order (release-order state (:lease-ids generation))
          requested-intents (or (:release-intents command) {})]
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
                                   supplied-token (get (:release-tokens command) lease-id)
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
                                           generation lease requested token)]
                               [lease-id {:lease/id lease-id :mode :physical
                                          :status :pending
                                          :intent/id (:intent/id intent)
                                          :recovery-token token
                                          :catalog/id (:catalog/id token)
                                          :handler (:handler token)
                                          :handler/version (:handler/version token)
                                          :fence (:fence generation)
                                          :attempt 1
                                          :deadline (or (:deadline command)
                                                        (:deadline intent))
                                          :retry/max (or (:retry/max command)
                                                         (:retry/max intent) 0)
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
            workflow {:generation-release/id id
                      :generation/id id
                      :status :in-progress
                      :lease-order order
                      :obligations obligations
                      :attempt 1
                      :deadline (:deadline command)
                      :retry/max (max 1 (or (:retry/max command) 1))
                      :timeout-policy (or (:timeout-policy command)
                                          :manual-reconciliation)
                      :on-unknown (or (:on-unknown command)
                                      :manual-reconciliation)
                      :workflow/type :generation-release
                      :handler/key :generation/release
                      :work-budget (+ 1 (* 2 (count physical)))
                      :work/remaining (+ 1 (count physical))}
            plan-event (event :generation/release-planned
                              {:generation/id id :workflow workflow})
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
                         :work-budget (or (:work-budget command) 1)
                         :work/remaining (or (:work-budget command) 1)
                         :attempt 0})]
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
          command-record (:command command)]
      (canonical/assert-edn! command-record :command)
      (when-not (= :running (:status run))
        (fail "Cannot issue command for a finished run"
              {:error/type :command/run-finished}))
      (when (= :revoked (:generation/status generation))
        (fail "Revoked generation cannot issue commands"
              {:error/type :command/revoked}))
      (when (get-in state [:commands (:command/id command-record)])
        (fail "Command id already exists" {:error/type :command/duplicate}))
      (when-not (set/subset? (set (:lease-ids command-record))
                             (set (:lease-ids run)))
        (fail "Command may only borrow Leases pinned by its Run"
              {:error/type :command/lease-snapshot-mismatch}))
      (when-not (set/subset? (set (:root-ids command-record))
                             (set (:root-ids run)))
        (fail "Command may only borrow Roots pinned by its Run"
              {:error/type :command/root-snapshot-mismatch}))
      (result [(event :command/issued
                      {:command (merge command-record
                                        {:run/id (:run/id command)
                                        :generation/id (:generation/id run)
                                        :activation/id (:activation/id run)
                                        :fence (:fence run)
                                        :binding-snapshot (:binding-snapshot run)
                                        :lease-ids (set (:lease-ids command-record))
                                        :root-ids (set (:root-ids command-record))
                                        :status :pending
                                        :workflow/type :command
                                        :handler/key (:command/type command-record)
                                        :work-budget (or (:work-budget command-record) 4)
                                        :work/remaining (or (:work-budget command-record) 4)
                                        :attempt (or (:attempt command-record) 0)})})]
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

    :intent/create
    (let [requested (:intent command)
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
                        {:status :pending
                         :workflow/type :intent
                         :handler/key (:operation requested)
                         :work-budget (or (:work-budget requested) 1)
                         :work/remaining (or (:work-budget requested) 1)
                         :attempt (or (:attempt requested) 0)})]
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
                  {:error/type :intent/parent-borrower :parent parent-id}))))
      (result [(event :intent/created {:intent intent})]
              {:intent/id (:intent/id intent) :status :pending}))

    :intent/dispatch
    (let [id (:intent/id command)
          intent (require-entity state :intents id)
          grant (when-not (= :lease/release (:intent/kind intent))
                  (require-entity state :grants (:grant/id intent)))]
      (when-not (= :pending (:status intent))
        (fail "Intent is not pending" {:error/type :intent/not-pending}))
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
    (let [receipt (:receipt command)
          intent (require-entity state :intents (:intent/id receipt))]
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
      (when (and (= :succeeded (:status receipt))
                 (contains? #{:required :release :custom}
                            (:recovery-policy intent))
                 (nil? (:recovery-token receipt)))
        (fail "Recoverable operation succeeded without a recovery token"
              {:error/type :receipt/missing-recovery-token}))
      (when-let [token (:recovery-token receipt)]
        (when-not (and (= (:catalog/id intent) (:catalog/id token))
                       (some? (:handler token))
                       (pos-int? (:handler/version token)))
          (fail "Recovery Token lacks pinned Catalog or handler version"
                {:error/type :recovery/token-unpinned
                 :intent/catalog (:catalog/id intent)
                 :token/catalog (:catalog/id token)
                 :handler (:handler token)
                 :handler/version (:handler/version token)})))
      (result (cond-> [(event :receipt/recorded {:receipt receipt})]
                (= :lease/release (:intent/kind intent))
                (conj (event :lease/release-result
                             {:lease/id (:lease/id intent)
                              :intent/id (:intent/id intent)
                              :receipt/id (:receipt/id receipt)
                              :status (:status receipt)
                              :error (:error receipt)})))
              {:receipt/id (:receipt/id receipt) :status (:status receipt)}))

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
    (let [lease (assoc (:lease command) :state :ready)]
      (canonical/assert-edn! lease :lease)
      (when (get-in state [:leases (:lease/id lease)])
        (fail "Lease id already exists" {:error/type :lease/duplicate
                                          :lease/id (:lease/id lease)}))
      (result [(event :lease/acquired {:lease lease})]
              {:lease/id (:lease/id lease) :state :ready}))

    :lease/acquire-from-receipt
    (let [receipt (require-entity state :receipts (:receipt/id command))
          intent (require-entity state :intents (:intent/id receipt))
          lease (-> (:lease command)
                    (assoc :state :ready
                           :adapter (:adapter intent)
                           :external-ref (:external-ref receipt)
                           :receipt/id (:receipt/id receipt)
                           :recovery-token (:recovery-token receipt)))]
      (when-not (= :succeeded (:status receipt))
        (fail "Only a successful Receipt can establish a Lease"
              {:error/type :lease/receipt-failed :receipt/id (:receipt/id receipt)}))
      (when-not (:external-ref receipt)
        (fail "Lease acquisition Receipt has no external reference"
              {:error/type :lease/receipt-external-ref}))
      (when (get-in state [:leases (:lease/id lease)])
        (fail "Lease id already exists" {:error/type :lease/duplicate
                                          :lease/id (:lease/id lease)}))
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
          intent (-> (:intent command)
                     (assoc :intent/kind :lease/release
                            :lease/id lease-id
                            :adapter (:adapter lease)
                            :operation :lease/release
                            :status :pending))]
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
      (when-not (get-in intent [:payload :recovery-token])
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
    (let [requested (:recovery command)
          step-count (count (set (concat (keys (:recovery/graph requested))
                                         (mapcat seq (vals (:recovery/graph requested))))))
          recovery (merge requested
                          {:status :pending
                           :workflow/type :recovery
                           :handler/key :recovery/execute
                           :work-budget (or (:work-budget requested)
                                            (inc step-count))
                           :work/remaining (or (:work-budget requested)
                                               (inc step-count))
                           :retry/max (or (:retry/max requested) 3)
                           :attempt (or (:attempt requested) 0)})
          id (:recovery/id recovery)]
      (canonical/assert-edn! recovery :recovery)
      (when-not (acyclic-directed-graph? (:recovery/graph recovery))
        (fail "Recovery graph must be finite and acyclic"
              {:error/type :recovery/cycle :recovery/id id}))
      (when (get-in state [:recoveries id])
        (fail "Recovery id already exists" {:error/type :recovery/duplicate}))
      (result [(event :recovery/planned {:recovery recovery})]
              {:recovery/id id :status :pending}))

    :recovery/complete
    (let [id (:recovery/id command)
          recovery (require-entity state :recoveries id)
          required (set (concat (keys (:recovery/graph recovery))
                                (mapcat seq (vals (:recovery/graph recovery)))))
          completed (set (keys (:step-results recovery)))]
      (when-not (set/subset? required completed)
        (fail "Recovery graph still has incomplete steps"
              {:error/type :recovery/incomplete
               :remaining (set/difference required completed)}))
      (result [(event :recovery/completed
                      {:recovery/id id :result (:result command)})]
              {:recovery/id id :status :completed}))

    :recovery/step-result
    (let [id (:recovery/id command)
          recovery (require-entity state :recoveries id)
          token-id (:token/id command)
          required (set (concat (keys (:recovery/graph recovery))
                                (mapcat seq (vals (:recovery/graph recovery)))))
          expected-attempt (inc (get-in recovery
                                        [:step-attempts token-id] 0))]
      (when (= :completed (:status recovery))
        (fail "Recovery is already completed"
              {:error/type :recovery/already-completed}))
      (when-not (contains? required token-id)
        (fail "Recovery step is outside the admitted graph"
              {:error/type :recovery/unknown-step :token/id token-id}))
      (when-not (contains? #{:succeeded :failed} (:status command))
        (fail "Unknown Recovery step status"
              {:error/type :recovery/step-status :status (:status command)}))
      (when-not (= expected-attempt (:attempt command))
        (fail "Recovery attempt is not the next finite attempt"
              {:error/type :recovery/attempt
               :expected expected-attempt :actual (:attempt command)}))
      (when (> (:attempt command) (:retry/max recovery))
        (fail "Recovery retry budget is exhausted"
              {:error/type :recovery/retry-exhausted
               :retry/max (:retry/max recovery)}))
      (result [(event :recovery/step-recorded
                      {:recovery/id id :token/id token-id
                       :status (:status command) :result (:result command)
                       :error (:error command) :attempt (:attempt command)})]
              {:recovery/id id :token/id token-id :status (:status command)}))

    :process/register
    (let [requested (:process command)
          process (merge requested
                         {:status :planned
                          :workflow/type :process
                          :handler/key (or (:handler/key requested)
                                           :process/supervise)
                          :work-budget (or (:work-budget requested) 2)
                          :work/remaining (or (:work-budget requested) 2)
                          :attempt (or (:attempt requested) 0)})
          id (:process/id process)]
      (require-entity state :generations (:generation/id process))
      (when (get-in state [:processes id])
        (fail "Process id already exists" {:error/type :process/duplicate}))
      (result [(event :process/registered {:process process})]
              {:process/id id :status :planned}))

    :process/change-status
    (let [id (:process/id command)
          process (require-entity state :processes id)
          from (:status process)
          to (:status command)
          allowed {:planned #{:starting :failed}
                   :starting #{:running :failed :orphaned}
                   :running #{:draining :stopping :failed :revoked :orphaned}
                   :draining #{:stopping :revoked :orphaned}
                   :stopping #{:stopped :orphaned}
                   :failed #{:stopping :stopped}
                   :revoked #{:stopping :stopped}
                   :orphaned #{:stopping :stopped}}]
      (when-not (contains? (get allowed from #{}) to)
        (fail "Illegal process status change"
              {:error/type :process/illegal-state :from from :to to}))
      (when (and (= to :stopped) (seq (:in-flight process)))
        (fail "Process still has in-flight tasks"
              {:error/type :process/in-flight :tasks (:in-flight process)}))
      (when (and (= to :stopped)
                 (seq (borrowers-of state (borrower-id :process id))))
        (fail "Process still has live child borrowers"
              {:error/type :process/borrowed
               :borrowers (borrowers-of state (borrower-id :process id))}))
      (result [(event :process/status-changed
                      {:process/id id :from from :to to
                       :external-ref (:external-ref command)
                       :reason (:reason command)})]
              {:process/id id :status to}))

    :process/task-begin
    (let [id (:process/id command)
          process (require-entity state :processes id)]
      (when-not (= :running (:status process))
        (fail "Process is not accepting tasks" {:error/type :process/not-running}))
      (result [(event :process/task-begun
                      {:process/id id :task/id (:task/id command)})]
              {:process/id id :task/id (:task/id command)}))

    :process/task-complete
    (let [id (:process/id command)
          process (require-entity state :processes id)]
      (when-not (contains? (:in-flight process) (:task/id command))
        (fail "Process task is not in flight" {:error/type :process/task-missing}))
      (result [(event :process/task-completed
                      {:process/id id :task/id (:task/id command)
                       :result (:result command)})]
              {:process/id id :task/id (:task/id command)}))

    :process/task-cancel
    (let [id (:process/id command)
          process (require-entity state :processes id)]
      (when-not (contains? (:in-flight process) (:task/id command))
        (fail "Process task is not in flight" {:error/type :process/task-missing}))
      (result [(event :process/task-cancelled
                      {:process/id id :task/id (:task/id command)
                       :reason (:reason command)})]
              {:process/id id :task/id (:task/id command) :status :cancelled}))

    :broker/publish-route
    (let [broker-id (:broker/id command)
          route (:route command)
          generation (require-entity state :generations (:generation/id route))
          current (get-in state [:broker-routes broker-id])
          lease-ids (set (:lease-ids route))]
      (canonical/assert-edn! route :broker-route)
      (when-not (= (:expected-root/id command) (:root/id current))
        (fail "Broker Route Root changed"
              {:error/type :broker/root-conflict
               :expected (:expected-root/id command) :actual (:root/id current)}))
      (when-not (contains? #{:active :ready} (:generation/status generation))
        (fail "Broker route Generation is not publishable"
              {:error/type :broker/generation-inactive}))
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
                       :previous-root/id (:root/id current)})]
              {:broker/id broker-id :root/id (:root/id route)}))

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
      (when-not (and (contains? #{:active :ready}
                                (:generation/status generation))
                     (contains? #{:active :ready} (:status activation)))
        (fail "Broker route Generation is not accepting requests"
              {:error/type :broker/generation-inactive
               :generation/id (:generation/id route)}))
      (when-not (= :ready (:state lease))
        (fail "Broker provider Lease is not ready"
              {:error/type :broker/provider-not-ready :lease/id lease-id}))
      (when (and (= :provider (:lease/type lease))
                 (nil? (:readiness/receipt lease)))
        (fail "Broker provider Lease lacks readiness evidence"
              {:error/type :broker/provider-readiness-missing :lease/id lease-id}))
      (when-not (and (= :live (:status route-borrower))
                     (= (:generation/id route) (:generation/id route-borrower))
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
                       :lease/id lease-id :root/id (:root/id route)
                       :deadline (:deadline command)
                       :timeout-policy (:timeout-policy command)
                       :on-unknown (:on-unknown command)})]
              {:request/id request-id :root/id (:root/id route)}))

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
                      {:status :pending
                       :workflow/type :outbox
                       :handler/key :outbox/commit
                       :work-budget (or (:work-budget requested) 5)
                       :work/remaining (or (:work-budget requested) 5)
                       :attempt (or (:attempt requested) 0)})]
      (canonical/assert-edn! item :outbox)
      (when-not (= (:generation/id run) (:generation/id item))
        (fail "Outbox generation does not match run"
              {:error/type :outbox/generation-mismatch}))
      (when (get-in state [:outbox (:outbox/id item)])
        (fail "Outbox id already exists" {:error/type :outbox/duplicate}))
      (result [(event :outbox/staged {:outbox item})]
              {:outbox/id (:outbox/id item) :status :pending}))

    :outbox/begin-commit
    (let [id (:outbox/id command)
          item (require-entity state :outbox id)
          generation (require-entity state :generations (:generation/id item))
          requested (:intent command)
          grant (require-entity state :grants (:grant/id requested))
          authority (merge (select-keys grant
                                        [:generation/id :activation/id :domain :fence])
                           {:catalog/id (:catalog/id generation)})
          intent (merge requested authority
                        {:status :pending
                         :intent/kind :outbox/commit
                         :parent-borrower/id (borrower-id :outbox-commit id)
                         :workflow/type :intent
                         :handler/key (:operation requested)
                         :work-budget 1 :work/remaining 1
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
                                 {:status :pending
                                  :intent/kind :outbox/compensation
                                  :parent-borrower/id
                                  (borrower-id :outbox-compensation id)
                                  :workflow/type :intent
                                  :handler/key (:operation requested)
                                  :work-budget 1 :work/remaining 1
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
          generation (require-entity state :generations (:generation/id item))
          grant (require-entity state :grants (:grant/id requested))
          authority (merge (select-keys grant
                                        [:generation/id :activation/id :domain :fence])
                           {:catalog/id (:catalog/id generation)})
          intent (merge requested authority
                        {:status :pending
                         :intent/kind :outbox/compensation
                         :parent-borrower/id
                         (borrower-id :outbox-compensation id)
                         :workflow/type :intent
                         :handler/key (:operation requested)
                         :work-budget 1 :work/remaining 1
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
                     :command (contains? #{:pending :dispatched} (:status record))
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
                     :process (contains? #{:planned :starting :draining :stopping}
                                        (:status record))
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
                 :status (case policy
                           :cancel :cancelled
                           :revoke :revoked
                           :manual-reconciliation)})))

    (fail "Unknown kernel command"
          {:error/type :kernel/unknown-command :command/type (:command/type command)})))

(defn evolve [state event]
  (let [next-state
        (case (:event/type event)
          :audit/recorded
          (update state :audit conj (:record event))

          :request/committed
          (assoc-in state [:request-tombstones (:request-key event)]
                    (:reply event))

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
              (assoc-in [:transitions (:transition/id event) :failure] (:failure event)))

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
                next-fence (inc (:fence state))]
            (cond-> (reduce #(assoc-in %1 [:activations %2 :status] :active)
                            (-> (reduce-kv
                                 (fn [s grant-id grant]
                                   (if (and (= new (:generation/id grant))
                                            (= :candidate (:domain grant)))
                                     (assoc-in s [:grants grant-id :status] :revoked)
                                     s))
                                 state (:grants state))
                                (assoc :active-generation new :fence next-fence)
                                (assoc-in [:generations new :generation/status] :active)
                                (assoc-in [:generations new :fence] next-fence))
                            (get-in state [:generations new :activation-ids]))
              (and previous (not= previous new))
              (as-> s
                    (reduce #(assoc-in %1 [:activations %2 :status] :draining)
                            (assoc-in s [:generations previous :generation/status] :draining)
                            (get-in state [:generations previous :activation-ids])))))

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
                    planned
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
                finished (if (= :released status)
                           (terminalize-generation-authority finished id)
                           finished)]
            (reduce #(assoc-in %1 [:activations %2 :status] status)
                    finished
                    (get-in state [:generations id :activation-ids])))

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
            (-> (terminalize-generation-authority
                 (reduce-kv
                  (fn [s process-id process]
                    (if (and (= id (:generation/id process))
                             (not (contains? #{:stopped :orphaned} (:status process))))
                      (assoc-in s [:processes process-id :status] :revoked)
                      s))
                  state (:processes state))
                 id)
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
          (let [id (:command/id event)]
            (-> state
                (assoc-in [:commands id :status] :completed)
                (assoc-in [:commands id :result] (:result event))
                (assoc-in [:borrowers (borrower-id :command id) :status] :released)))

          :command/cancelled
          (let [id (:command/id event)]
            (-> state
                (assoc-in [:commands id :status] :cancelled)
                (assoc-in [:commands id :reason] (:reason event))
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
                                   #(max 0 (- (long (or % 0)) 2)))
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
              (:recovery-token receipt)
              (assoc-in [:recovery-tokens
                         (or (get-in receipt [:recovery-token :recovery/id])
                             (:receipt/id receipt))]
                        (:recovery-token receipt))))

          :grant/registered
          (assoc-in state [:grants (get-in event [:grant :grant/id])] (:grant event))

          :lease/acquired
          (assoc-in state [:leases (get-in event [:lease :lease/id])] (:lease event))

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
            (-> state
                (assoc-in [:recoveries id] recovery)
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :recovery
                           :generation/id (:generation/id recovery)
                           :activation/id (:activation/id recovery)
                           :lease-ids (set (:lease-ids recovery))
                           :status :live})))

          :recovery/completed
          (let [id (:recovery/id event)]
            (-> state
                (assoc-in [:recoveries id :status] :completed)
                (assoc-in [:recoveries id :result] (:result event))
                (assoc-in [:borrowers (borrower-id :recovery id) :status] :released)))

          :recovery/step-recorded
          (let [id (:recovery/id event)
                token-id (:token/id event)]
            (cond-> (-> state
                        (assoc-in [:recoveries id :status]
                                  (if (= :succeeded (:status event))
                                    :in-progress :failed))
                        (assoc-in [:recoveries id :step-attempts token-id]
                                  (:attempt event)))
              (= :succeeded (:status event))
              (assoc-in [:recoveries id :step-results token-id] (:result event))

              (= :succeeded (:status event))
              (update-in [:recoveries id :work/remaining]
                         #(max 1 (dec (long (or % 1)))))

              (not= :succeeded (:status event))
              (assoc-in [:recoveries id :step-errors token-id] (:error event))))

          :process/registered
          (let [process (:process event)
                id (:process/id process)
                bid (borrower-id :process id)]
            (-> state
                (assoc-in [:processes id] (update process :in-flight #(or % #{})))
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :process
                           :generation/id (:generation/id process)
                           :activation/id (:activation/id process)
                           :lease-ids (set (:lease-ids process))
                           :root-ids (set (:root-ids process))
                           :parent (:parent process)
                           :status :live})))

          :process/status-changed
          (let [id (:process/id event)
                to (:to event)]
            (cond-> (-> state
                        (assoc-in [:processes id :status] to)
                        (assoc-in [:processes id :reason] (:reason event)))
              (:external-ref event)
              (assoc-in [:processes id :external-ref] (:external-ref event))

              (contains? #{:stopped :orphaned} to)
              (assoc-in [:borrowers (borrower-id :process id) :status] :released)))

          :process/task-begun
          (update-in state [:processes (:process/id event) :in-flight]
                     (fnil conj #{}) (:task/id event))

          :process/task-completed
          (-> state
              (update-in [:processes (:process/id event) :in-flight]
                         disj (:task/id event))
              (update :audit conj {:audit/type :process/task-result
                                   :process/id (:process/id event)
                                   :task/id (:task/id event)
                                   :result (:result event)}))

          :process/task-cancelled
          (-> state
              (update-in [:processes (:process/id event) :in-flight]
                         disj (:task/id event))
              (update :audit conj {:audit/type :process/task-cancelled
                                   :process/id (:process/id event)
                                   :task/id (:task/id event)
                                   :reason (:reason event)}))

          :broker/route-published
          (let [broker-id (:broker/id event)
                route (:route event)
                bid (borrower-id :broker-route broker-id)]
            (-> state
                (assoc-in [:broker-routes broker-id] route)
                (assoc-in [:borrowers bid]
                          {:borrower/id bid :borrower/type :broker-route
                           :broker/id broker-id
                           :generation/id (:generation/id route)
                           :activation/id (:activation/id route)
                           :lease-ids (set (:lease-ids route))
                           :root-ids #{(:root/id route)} :status :live})))

          :broker/request-begun
          (let [request-id (:request/id event)
                bid (borrower-id :broker-request request-id)]
            (assoc-in state [:borrowers bid]
                      {:borrower/id bid :borrower/type :broker-request
                       :broker/id (:broker/id event)
                       :generation/id (:generation/id event)
                       :activation/id (:activation/id event)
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
          (assoc-in state [:outbox (get-in event [:outbox :outbox/id])] (:outbox event))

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
              :command (let [unknown? (= :dispatched
                                          (get-in state [:commands id :status]))
                             manual? (or unknown?
                                         (= :manual-reconciliation policy))]
                         (cond-> (-> state
                                     (assoc-in [:commands id :status]
                                               (if manual?
                                                 :manual-reconciliation terminal))
                                     (assoc-in [:commands id :timeout]
                                               (select-keys event
                                                            [:now :deadline :reason])))
                           (not manual?)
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
              :generation-release
              (-> state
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
                              (get-in state [:generations id :activation-ids]))))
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
                         (cond-> (-> state
                                     (assoc-in [:processes id :status]
                                               (if physical?
                                                 :orphaned terminal))
                                     (assoc-in [:processes id :timeout]
                                               (select-keys event
                                                            [:now :deadline :reason])))
                           (not physical?)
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
      (for [[id item] (:outbox state)
            :when (not (contains? outbox-statuses (:status item)))]
        {:invariant :outbox/unknown-status :outbox/id id :status (:status item)})
      (for [[id program] (:programs state)
            :when (or (not= id (:program/id program))
                      (not= id (canonical/content-id :program
                                                     (dissoc program :program/id))))]
        {:invariant :program/content-identity :program/id id})
      (for [[id build] (:builds state)
            :when (or (not= id (:build/id build))
                      (not= id (canonical/content-id :build
                                                     (dissoc build :build/id)))
                      (nil? (get-in state [:programs (:program/id build)])))]
        {:invariant :build/content-identity :build/id id})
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
            :when (if (= :lease/release (:intent/kind intent))
                    (or (not= id (:intent/id intent))
                        (nil? (get-in state [:leases (:lease/id intent)]))
                        (nil? (get-in intent [:payload :recovery-token])))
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
                       (not= :lease/release (:intent/kind intent))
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
      (for [[id workflow] (:generation-releases state)
            [lease-id obligation] (:obligations workflow)
            :let [intent (get-in state [:intents (:intent/id obligation)])
                  lease (get-in state [:leases lease-id])]
            :when (and (= :physical (:mode obligation))
                       (or (nil? intent)
                           (not= id (:generation-release/id intent))
                           (not= lease-id (:lease/id intent))
                           (not= (:recovery-token obligation)
                                 (get-in intent [:payload :recovery-token]))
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
                                                 :fence]))))]
        {:invariant :generation/release-intent-closure
         :generation/id id :lease/id lease-id :intent/id (:intent/id obligation)})
      (for [[broker-id route] (:broker-routes state)
            :let [borrower (get-in state
                                   [:borrowers
                                    (borrower-id :broker-route broker-id)])]
            :when (or (not= :live (:status borrower))
                      (not= (:generation/id route) (:generation/id borrower))
                      (not= (:activation/id route) (:activation/id borrower))
                      (not= (set (:lease-ids route))
                            (set (:lease-ids borrower))))]
        {:invariant :broker/route-borrower :broker/id broker-id})
      (for [[id item] (:outbox state)
            :let [borrower (get-in state [:borrowers (borrower-id :outbox-commit id)])]
            :when (or (and (contains? #{:committing :manual-reconciliation}
                                      (:status item))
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
