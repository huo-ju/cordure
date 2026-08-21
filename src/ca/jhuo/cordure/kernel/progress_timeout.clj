(ns ca.jhuo.cordure.kernel.progress-timeout
  "Durable Progress liveness admission and timeout evolution coordinator."
  (:require [ca.jhuo.cordure.kernel.broker :as broker]
            [ca.jhuo.cordure.kernel.generation :as generation]
            [ca.jhuo.cordure.kernel.run-command :as run-command]
            [ca.jhuo.cordure.kernel.shared :as shared
             :refer [borrower-id event fail result]]
            [ca.jhuo.cordure.progress-spec :as progress-spec]))

(defn pending-intent-ids [state]
  (set (for [[id intent] (:intents state)
             :when (contains? #{:pending :dispatched} (:status intent))] id)))

(defn pending-obligation?
  "The liveness predicate shared by bulk discovery and timeout admission."
  ([state kind record]
   (pending-obligation? state kind record
                        (progress-spec/authority-view state)))
  ([state kind record authority-view]
   (case kind
     :run (= :running (:status record))
     :command (or (contains? #{:pending :dispatched} (:status record))
                  (run-command/result-obligation? state record authority-view))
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

(defn decide [state command]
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
               :status (if (and (= :process kind) (:external-ref record))
                         :manual-reconciliation
                         (shared/timeout-terminal-status policy))}))))

(defn evolve [state event]
  (let [kind (:kind event)
        id (:id event)
        policy (:timeout-policy event)
        terminal (shared/timeout-terminal-status policy)]
    (case kind
      :run (-> (shared/record-timeout state [:runs id] event)
               (assoc-in [:runs id :status] terminal)
               (assoc-in [:borrowers (borrower-id :run id) :status] :released))
      :command (run-command/evolve-command-timeout state event)
      :stream (-> (shared/record-timeout state [:streams id] event)
                  (assoc-in [:streams id :status] :closed)
                  (assoc-in [:borrowers (borrower-id :stream id) :status] :released))
      :intent (cond-> (-> (shared/record-timeout state [:intents id] event)
                          (assoc-in [:intents id :status] :manual-reconciliation))
                (= :lease/release (get-in state [:intents id :intent/kind]))
                (assoc-in [:leases (get-in state [:intents id :lease/id]) :state]
                          :orphaned))
      :outbox (let [external? (contains? #{:committing :compensating}
                                           (get-in state [:outbox id :status]))]
                (cond-> (-> (shared/record-timeout state [:outbox id] event)
                            (assoc-in [:outbox id :status]
                                      (if external? :manual-reconciliation terminal)))
                  (and (not external?)
                       (get-in state [:borrowers (borrower-id :outbox-commit id)]))
                  (assoc-in [:borrowers (borrower-id :outbox-commit id) :status]
                            :released)))
      :recovery (-> (shared/record-timeout state [:recoveries id] event)
                    (assoc-in [:recoveries id :status] :manual-reconciliation))
      :drain
      (let [generation-status (case policy
                                :cancel :retained
                                :revoke :revoked
                                :manual-reconciliation :manual-reconciliation)
            activation-status (if (= :cancel policy) :retained generation-status)
            terminalized
            (-> (shared/record-timeout
                 (generation/terminalize-authority state id) [:generations id] event)
                (assoc-in [:generations id :generation/status] generation-status)
                (as-> s
                    (reduce #(assoc-in %1 [:activations %2 :status]
                                       activation-status)
                            s (get-in state [:generations id :activation-ids]))))]
        (cond-> terminalized
          (= id (:active-generation state)) (assoc :active-generation nil)))
      :generation-release
      (let [workflow (get-in state [:generation-releases id])]
        (-> (shared/record-timeout
             (reduce-kv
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
             [:generation-releases id] event)
            (assoc-in [:generation-releases id :status] :manual-reconciliation)
            (assoc-in [:generations id :generation/status]
                      :manual-reconciliation)
            (as-> s
                (reduce #(assoc-in %1 [:activations %2 :status]
                                   :manual-reconciliation)
                        s (get-in state [:generations id :activation-ids])))))
      :release (let [intent-id (get-in state [:leases id :release-intent/id])]
                 (cond-> (-> (shared/record-timeout state [:leases id] event)
                             (assoc-in [:leases id :state] :orphaned))
                   intent-id
                   (assoc-in [:intents intent-id :status]
                             :manual-reconciliation)))
      :transition (-> (shared/record-timeout state [:transitions id] event)
                      (assoc-in [:transitions id :status] :manual-reconciliation))
      :process (let [physical? (some? (get-in state [:processes id :external-ref]))]
                 (-> (shared/record-timeout state [:processes id] event)
                     (assoc-in [:processes id :status]
                               (if physical? :manual-reconciliation terminal))
                     (assoc-in [:borrowers (borrower-id :process id) :status]
                               :released)))
      :broker-request (broker/evolve-request-timeout state event))))
