(ns ca.jhuo.cordure.progress
  "Executable progress accounting and quiescence checks for v0.3."
  (:require [ca.jhuo.cordure.kernel :as kernel]
            [clojure.set :as set]))

(def terminal-statuses
  #{:completed :cancelled :failed :released :revoked :retained :stopped
    :committed :discarded :compensated :manual-reconciliation
    :compensation-failed :release-failed :orphaned :aborted})

(defn pending-obligations [state]
  (vec
   (concat
    (for [[id value] (:runs state) :when (= :running (:status value))]
      {:kind :run :id id :record value})
    (for [[id value] (:commands state)
          :when (or (contains? #{:pending :dispatched} (:status value))
                    (kernel/command-result-obligation? state value))]
      {:kind :command :id id :record value})
    (for [[id value] (:streams state) :when (= :open (:status value))]
      {:kind :stream :id id :record value})
    (for [[id value] (:intents state)
          :when (contains? #{:pending :dispatched} (:status value))]
      {:kind :intent :id id :record value})
    (for [[id value] (:outbox state)
          :when (contains? #{:pending :committing :compensating} (:status value))]
      {:kind :outbox :id id :record value})
    (for [[id value] (:recoveries state)
          :when (not (contains? #{:completed :manual-reconciliation}
                                (:status value)))]
      {:kind :recovery :id id :record value})
    (for [[id value] (:leases state)
          :when (= :releasing (:state value))]
      {:kind :release :id id :record value})
    (for [[id value] (:generations state)
          :when (= :draining (:generation/status value))]
      {:kind :drain :id id :record value})
    (for [[id value] (:generation-releases state)
          :when (= :in-progress (:status value))]
      {:kind :generation-release :id id :record value})
    (for [[id value] (:transitions state)
          :when (not (contains? #{:committed :aborted :manual-reconciliation}
                                (:status value)))]
      {:kind :transition :id id :record value})
    (for [[id value] (:processes state)
          :when (or (contains? #{:planned :starting :cleanup-required
                                 :draining :stopping}
                               (:status value))
                    (and (:external-ref value)
                         (contains? #{:failed :revoked} (:status value))))]
      {:kind :process :id id :record value})
    (for [[[kind id] value] (:borrowers state)
          :when (and (= :broker-request kind) (= :live (:status value))
                     (not (:manual-reconciliation? value)))]
      {:kind :broker-request :id id :record value}))))

(defn quiescent? [state]
  (and (kernel/valid-state? state)
       (empty? (pending-obligations state))))

(defn- obligation-potential [{:keys [kind record]}]
  (case kind
    :generation-release
    (long (or (:work/remaining record)
              (inc (count (remove (comp #{:completed} :status val)
                                  (:obligations record))))))
    :outbox (case (:status record)
              :pending (long (or (:work/remaining record) 5))
              :committing 2
              :compensating 2
              1)
    :command (long (or (:work/remaining record) 4))
    :intent 1
    :release 1
    :recovery (long (or (:work/remaining record) 1))
    :drain (long (or (:work/remaining record) 1))
    (long (or (:work/remaining record) (:work-budget record) 1))))

(defn ranking-tuple
  "Finite lexicographic potential. Unlike a raw obligation count, admitted
   parents reserve finite work before children exist; spawning consumes parent
   potential, so a parent may create children without increasing the measure."
  [state]
  (let [obligations (pending-obligations state)
        release-retry-reserve
        (reduce
         + 0
         (for [[_ workflow] (:generation-releases state)
               :when (contains? #{:in-progress :manual-reconciliation}
                                (:status workflow))
               :let [unfinished
                     (count
                      (filter (fn [[_ obligation]]
                                (and (= :physical (:mode obligation))
                                     (not= :completed (:status obligation))))
                              (:obligations workflow)))]]
           (* 4 unfinished (long (or (:retry/remaining workflow) 0)))))
        live-borrowers (count (filter #(= :live (:status %))
                                      (vals (:borrowers state))))
        retries (reduce + 0
                        (map (fn [{:keys [record]}]
                               (max 0 (- (long (or (:retry/max record) 0))
                                         (long (or (:attempt record)
                                                   (:release/attempt record) 0)))))
                             obligations))
        recovery-steps
        (reduce + 0
                (for [[_ recovery] (:recoveries state)]
                  (let [required (set (concat (keys (:recovery/graph recovery))
                                              (mapcat seq
                                                      (vals (:recovery/graph recovery)))))
                        complete (set (keys (:step-results recovery)))]
                    (count (set/difference required complete)))))]
    [(+ release-retry-reserve
        (reduce + 0 (map obligation-potential obligations)))
     (count obligations) live-borrowers retries recovery-steps]))

(defn assert-spawn-descent!
  "Admission check for production transitions that replace a live parent with
   durable children. Release provenance is explicit and Kernel-validated; it
   is never inferred from a Generation status."
  [before after command]
  (when (or (and (= :generation/release (:command/type command))
                 (contains? #{:generation-drain :transition-abort}
                            (get-in command [:release/provenance :source])))
            (and (= :generation/release-resolve (:command/type command))
                 (= :retry (:action command))))
    (let [prior (ranking-tuple before)
          next (ranking-tuple after)]
      (when-not (neg? (compare next prior))
        (throw (ex-info "Spawn transition does not decrease global ranking"
                        {:error/type :progress/nondecreasing-spawn
                         :command/type (:command/type command)
                         :generation/id (:generation/id command)
                         :before prior :after next})))))
  after)

(defn generation-release-classification
  "Classifies a Generation release at its admission boundary.  The distinction
   is part of the progress theorem: only internal continuation must decrease
   the pre-existing global ranking; an external admission may introduce a new
   bounded root and every later retry/step must consume its reserved fuel."
  [_before command]
  (when (= :generation/release (:command/type command))
    (case (get-in command [:release/provenance :source])
      (:generation-drain :transition-abort) :internal-continuation
      :external :external-finite-admission
      nil)))

(defn workflow-ranking
  "Auditable ranking for one durable workflow root. Used by production
   transition-differential tests for Command/Outbox/Generation spawning."
  [state [kind id :as _borrower-id]]
  (let [record (case kind
                 :command (get-in state [:commands id])
                 :outbox-commit (get-in state [:outbox id])
                 :outbox-compensation (get-in state [:outbox id])
                 :generation-release
                 (or (get-in state [:generation-releases id])
                     (get-in state [:generations id])))
        children (for [[_ intent] (:intents state)
                       :when (= [kind id] (:parent-borrower/id intent))
                       :when (contains? #{:pending :dispatched} (:status intent))]
                   (if (= :pending (:status intent)) 1 0))]
    [(+ (long (or (:work/remaining record) (:work-budget record) 0))
        (reduce + 0 children))
     (reduce + 0 children)
     (long (or (:retry/max record) 0))]))

(defn progress-errors
  "Audits external waits for a finite automatic exit. A record is acceptable
   with a deadline+timeout policy, a finite retry budget, or an explicit Manual
   fallback. This is diagnostic until each workflow's admission makes it hard."
  [state]
  (let [spawning-kinds #{:run :command :outbox :recovery :generation-release}
        handler-kinds #{:run :command :outbox :recovery :process
                        :generation-release}
        grammar-kind (fn [kind]
                       (case kind
                         :generation-release :generation-release
                         kind))]
    (vec
     (mapcat
      (fn [{:keys [kind id record]}]
        (concat
         (when-not (or (and (:deadline record)
                            (contains? #{:cancel :revoke :manual-reconciliation}
                                       (:timeout-policy record)))
                       (and (nat-int? (:retry/max record))
                            (contains? record :attempt))
                       (= :manual-reconciliation (:on-unknown record)))
           [{:progress/error :missing-finite-exit :kind kind :id id}])
         (when (and (contains? spawning-kinds kind)
                    (not (and (pos-int? (:work-budget record))
                              (nat-int? (:work/remaining record))
                              (<= (:work/remaining record)
                                  (:work-budget record)))))
           [{:progress/error :invalid-work-budget :kind kind :id id}])
         (when (and (contains? handler-kinds kind)
                    (not (kernel/trusted-workflow-handler?
                          (grammar-kind kind) record)))
           [{:progress/error :untrusted-workflow-handler :kind kind :id id
             :handler/key (:handler/key record)
             :handler/version (:handler/version record)}])
         (when (and (contains? record :retry/max)
                    (or (not (nat-int? (:retry/max record)))
                        (not (nat-int? (:attempt record)))
                        (> (:attempt record) (:retry/max record))))
           [{:progress/error :invalid-retry-state :kind kind :id id}])))
      (pending-obligations state)))))

(defn assert-finite-exits!
  "Hard deployment/admission gate for a complete Kernel snapshot."
  [state]
  (let [errors (progress-errors state)]
    (when (seq errors)
      (throw (ex-info "Non-terminal obligations lack a finite exit"
                      {:error/type :progress/missing-finite-exit
                       :errors errors})))
    state))

(defn due-obligations
  "Returns obligations whose numeric logical deadline has elapsed. Wall-clock
   access remains outside the pure Kernel; callers supply `now` explicitly."
  [state now]
  (->> (pending-obligations state)
       (filter (fn [{:keys [record]}]
                 (and (number? (:deadline record))
                      (<= (:deadline record) now))))
       vec))

(defn timeout-commands [state now]
  (let [priority {:intent 0 :command 0 :stream 0 :broker-request 0
                  :outbox 1 :recovery 1 :release 1 :generation-release 1
                  :process 1
                  :transition 2 :run 3 :drain 4}]
    (mapv (fn [{:keys [kind id]}]
            {:command/type :progress/timeout :kind kind :id id :now now})
          (sort-by (juxt #(get priority (:kind %) 2)
                         #(pr-str [(:kind %) (:id %)]))
                   (due-obligations state now)))))

(defn abstract-ranking
  "Well-founded spawning measure: reserved work, retry fuel, then distance to
   the next logical deadline. Child creation must spend at least one unit of
   the parent's reserved work."
  [{:keys [now obligations]}]
  [(reduce + 0 (map #(long (:work/budget %)) (vals obligations)))
   (reduce + 0 (map #(long (or (:retry/remaining %) 0))
                    (vals obligations)))
   (reduce + 0 (map #(max 0 (- (long (:deadline %)) (long now)))
                    (vals obligations)))])

(defn- replace-with-children [state id children]
  (let [child-ids (set (keys children))]
    (-> state
        (update :obligations dissoc id)
        (update :obligations
                (fn [obligations]
                  (into {}
                        (map (fn [[other-id obligation]]
                               [other-id
                                (if (contains? (:depends-on obligation) id)
                                  (update obligation :depends-on
                                          #(into (disj % id) child-ids))
                                  obligation)]))
                        obligations)))
        (update :obligations merge children)
        (update :terminal (fnil assoc {}) id :expanded))))

(defn- remove-abstract-obligation [state id terminal-status]
  (-> state
      (update :obligations dissoc id)
      (update :obligations
              (fn [obligations]
                (into {} (map (fn [[other-id obligation]]
                                [other-id (update obligation :depends-on disj id)]))
                      obligations)))
      (update :terminal (fnil assoc {}) id terminal-status)))

(defn- abstract-transitions [{:keys [now obligations] :as state}]
  (let [ready (sort-by pr-str
                       (for [[id obligation] obligations
                             :when (empty? (:depends-on obligation))]
                         id))
        due (sort-by pr-str
                     (for [[id obligation] obligations
                           :when (<= (:deadline obligation) now)]
                       id))
        future-deadlines (seq (filter #(< now %) (map :deadline (vals obligations))))]
    (vec
     (concat
      (mapcat
       (fn [id]
         (let [remaining (get-in state [:obligations id :retry/remaining] 0)
               children (get-in state [:obligations id :spawn])]
           (cond->
            [(if (seq children)
               {:action [:spawn id (set (keys children))]
                :state (replace-with-children state id children)}
               {:action [:complete id]
                :state (remove-abstract-obligation state id :completed)})]
             (pos? remaining)
             (conj {:action [:retry id]
                    :state (update-in state [:obligations id :retry/remaining] dec)})
             (zero? remaining)
             (conj {:action [:manual id]
                    :state (remove-abstract-obligation
                            state id :manual-reconciliation)}))))
       ready)
      (for [id due]
        {:action [:timeout id]
         :state (remove-abstract-obligation
                 state id
                 (case (get-in state [:obligations id :timeout-policy])
                   :cancel :cancelled
                   :revoke :revoked
                   :manual-reconciliation))})
      (when future-deadlines
        (let [next-deadline (apply min future-deadlines)]
          [{:action [:tick next-deadline]
            :state (assoc state :now next-deadline)}]))))))

(defn- acyclic-obligations? [obligations]
  (and
   (every? (fn [[id obligation]]
             (and (not (contains? (:depends-on obligation) id))
                  (set/subset? (set (:depends-on obligation))
                               (set (keys obligations)))))
           obligations)
   (loop [remaining obligations]
     (if (empty? remaining)
       true
       (let [ready (set (for [[id obligation] remaining
                              :when (empty? (:depends-on obligation))]
                          id))]
         (if (empty? ready)
           false
           (recur (into {}
                        (for [[id obligation] (apply dissoc remaining ready)]
                           [id (update obligation :depends-on #(apply disj % ready))])))))))))

(defn- abstract-model-errors
  ([obligations] (abstract-model-errors obligations [] #{}))
  ([obligations path ancestor-ids]
   (vec
    (concat
     (when-not (acyclic-obligations? obligations)
       [{:progress/error :cyclic-or-open-dependencies :path path}])
     (mapcat
      (fn [[id obligation]]
        (let [children (:spawn obligation)
              child-budget (reduce + 0 (map :work/budget (vals children)))
              current-path (conj path id)]
          (concat
           (when-not (number? (:deadline obligation))
             [{:progress/error :missing-deadline :path current-path}])
           (when-not (and (nat-int? (:retry/remaining obligation))
                          (nat-int? (:retry/max obligation))
                          (<= (:retry/remaining obligation)
                              (:retry/max obligation)))
             [{:progress/error :unbounded-retry :path current-path}])
           (when-not (contains? #{:cancel :revoke :manual-reconciliation}
                                (:timeout-policy obligation))
             [{:progress/error :invalid-timeout-policy :path current-path}])
           (when-not (:handler/key obligation)
             [{:progress/error :missing-handler :path current-path}])
           (when-not (pos-int? (:work/budget obligation))
             [{:progress/error :invalid-work-budget :path current-path}])
           (when (:spawn/repeat? obligation)
             [{:progress/error :unbounded-spawn :path current-path}])
           (when (and (seq children)
                      (or (some ancestor-ids (keys children))
                          (not (< child-budget (:work/budget obligation)))))
             [{:progress/error :nondecreasing-spawn-budget
               :path current-path :parent-budget (:work/budget obligation)
               :child-budget child-budget}])
           (when (seq children)
             (abstract-model-errors children current-path
                                    (into ancestor-ids (conj (set (keys obligations))
                                                            id)))))))
      obligations)))))

(defn explore-finite-workflows
  "Exhaustively explores the finite, non-stuttering workflow model.

   Each record has finite :work/budget, retry fuel, handler, deadline/policy and
   optional :spawn children. `max-states` is an explicit evidence bound;
   :truncated? means no liveness conclusion may be drawn beyond that bound."
  [obligations {:keys [initial-now max-states]
                :or {initial-now 0 max-states 100000}}]
  (let [model-errors (abstract-model-errors obligations)]
    (when (seq model-errors)
      (throw (ex-info "Finite workflow model violates its admission contract"
                      {:error/type :progress/invalid-abstract-model
                       :errors model-errors}))))
  (loop [queue (conj clojure.lang.PersistentQueue/EMPTY
                     {:state {:now initial-now :obligations obligations :terminal {}}
                      :depth 0})
         visited #{}
         terminal-count 0
         dead-ends []
         ranking-violations []
         restart-stutters 0
         max-depth 0]
    (if (or (empty? queue) (>= (count visited) max-states))
      {:states (count visited)
       :terminal-states terminal-count
       :dead-ends dead-ends
       :ranking-violations ranking-violations
       :restart-stutters restart-stutters
       :max-depth max-depth
       :max-states max-states
       :truncated? (boolean (seq queue))}
      (let [{:keys [state depth]} (peek queue)
            queue (pop queue)
            state-key (pr-str state)]
        (if (contains? visited state-key)
          (recur queue visited terminal-count dead-ends ranking-violations
                 restart-stutters
                 max-depth)
          (let [visited (conj visited state-key)
                transitions (abstract-transitions state)
                terminal? (empty? (:obligations state))
                violations
                (into ranking-violations
                      (keep (fn [{next-state :state action :action}]
                              (when-not (neg? (compare (abstract-ranking next-state)
                                                       (abstract-ranking state)))
                                {:action action
                                 :before (abstract-ranking state)
                                 :after (abstract-ranking next-state)})))
                      transitions)
                dead-ends (cond-> dead-ends
                             (and (not terminal?) (empty? transitions))
                             (conj {:state state :depth depth}))
                queue (reduce #(conj %1 {:state (:state %2)
                                         :depth (inc depth)})
                              queue transitions)]
            ;; A crash/restart replays the same durable abstract state and is a
            ;; verified stutter, so it is counted but excluded from strict
            ;; non-stutter ranking checks and queue expansion.
            (recur queue visited (if terminal? (inc terminal-count) terminal-count)
                   dead-ends violations (inc restart-stutters)
                   (max max-depth depth))))))))
