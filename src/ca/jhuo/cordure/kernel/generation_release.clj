(ns ca.jhuo.cordure.kernel.generation-release
  "Generation release admission and completion policy."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.kernel.generation :as generation]
            [ca.jhuo.cordure.kernel.recovery :as kernel-recovery]
            [ca.jhuo.cordure.kernel.resource :as resource]
            [ca.jhuo.cordure.kernel.shared
             :refer [borrower-id event fail require-entity result workflow-fields]]
            [clojure.set :as set]))
(def max-attempts 3)
(defn drain-budget [lease-count]
  (+ 1 (* lease-count (+ 3 (* 4 (dec max-attempts))))))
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
(defn- release-obligation-completion
  "The sole projection relating durable obligation status to resource state."
  [state obligation]
  (let [obligation-complete? (= :completed (:status obligation))
        resource-complete?
        (or (not= :physical (:mode obligation))
            (contains? #{:release-succeeded :released}
                       (get-in state [:leases (:lease/id obligation) :state])))]
    {:complete? (and obligation-complete? resource-complete?)
     :consistent? (= obligation-complete? resource-complete?)}))
(defn- release-obligation-complete? [state obligation]
  (:complete? (release-obligation-completion state obligation)))
(defn- unfinished-release-obligations [state workflow]
  (into {}
        (filter (fn [[_ obligation]]
                  (and (= :physical (:mode obligation))
                       (not (release-obligation-complete? state obligation)))))
        (:obligations workflow)))
(defn decide [state command]
  (case (:command/type command)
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
                     (<= retry-max max-attempts))
        (fail "Generation release total attempt limit is outside the trusted bound"
              {:error/type :generation/release-retry-limit
               :retry/max retry-max
               :maximum max-attempts}))
      (when-not (contains? #{:draining :retained :failed :revoked}
                           (:generation/status generation))
        (fail "Generation state does not allow release"
              {:error/type :generation/illegal-state}))
      (when-not (resource/releasable? state id)
        (fail "Generation is protected from release"
              {:error/type :generation/not-releasable
               :borrowers (resource/borrowers-of state id)}))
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
                                     (kernel-recovery/pin-token state supplied))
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
          unfinished (unfinished-release-obligations state workflow)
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
          unfinished (set (keys (unfinished-release-obligations state workflow)))]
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
    (fail "Unknown Generation release command"
          {:error/type :kernel.generation-release/unknown-command
           :command/type (:command/type command)})))
(defn evolve [state event]
  (case (:event/type event)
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
                    (generation/set-lifecycle id :release-planned)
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
                               :root-ids (generation/root-ids
                                          (get-in state [:generations id]))
                               :status :live}))]
            (cond-> planned
              (= :transition-abort (:source provenance))
              (assoc-in [:transitions (:transition/id provenance)
                         :work/remaining] 0)))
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
                             (generation/set-lifecycle id status)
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
                finished (generation/terminalize-authority finished id)]
            finished)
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
                blocked (-> (generation/terminalize-authority blocked id)
                            (generation/set-lifecycle id :manual-reconciliation)
                            (assoc-in [:generation-releases id :status]
                                      :manual-reconciliation)
                            (assoc-in [:generation-releases id :reason]
                                      (:reason event))
                            (assoc-in [:generation-releases id :failed-lease/id]
                                      failed-lease))]
            blocked)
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
                                (generation/set-lifecycle id :release-planned)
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
            retry-state)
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
    (fail "Unknown Generation release event"
          {:error/type :kernel.generation-release/unknown-event
           :event/type (:event/type event)})))
(defn invariant-errors [state]
  (vec
   (concat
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
                         max-attempts)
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
            :let [mode (:mode obligation)
                  lease-state (get-in state [:leases lease-id :state])
                  completion (release-obligation-completion state obligation)]
            :when (or (not= lease-id (:lease/id obligation))
                      (not (contains? #{:physical :shared :virtual} mode))
                      (not (:consistent? completion)))]
        {:invariant :generation/release-obligation-state
         :generation/id id :lease/id lease-id :mode mode
         :obligation/status (:status obligation) :lease/state lease-state})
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
)))
