(ns cordure.equivalent-effects-model
  "Small, I/O-free Paper/Cordure models over a shared orchestration alphabet.

   This namespace is a falsification oracle, never a production dependency."
  (:require [ca.jhuo.cordure.refinement :as refinement]
            [cordure.reference-paper-model :as paper]))

(def common-event-types
  #{:component/add :component/remove :provider/replace
    :provider/add :provider/remove :provider/change :provider/fail
    :load/succeed :load/fail :run/begin :run/complete :crash :restart})

(defn- ensure-event! [event]
  (when-not (contains? common-event-types (:op event))
    (throw (ex-info "Unknown common orchestration event"
                    {:error/type :model/unknown-event :event event})))
  event)

(defn paper-state []
  {:model/type :paper
   :context (paper/empty-context)
   :runs {}
   :failed-loads #{}
   :crashed? false})

(defn- assert-unambiguous-providers! [components]
  (let [providers (reduce-kv
                   (fn [result id component]
                     (reduce #(update %1 %2 (fnil conj #{}) id)
                             result (keys (:provides component))))
                   {} components)]
    (when-let [[interface ids]
               (some (fn [[interface ids]]
                       (when (> (count ids) 1) [interface ids]))
                     providers)]
      (throw (ex-info "Common single-provider model rejects ambiguity"
                      {:error/type :model/ambiguous-provider
                       :interface interface :providers ids})))
    components))

(defn- add-paper-component [context component]
  (assert-unambiguous-providers!
   (assoc (:components context) (:component/id component) component))
  (-> context (paper/add-component component) paper/quiesce))

(defn- change-paper-provider [context old-id replacement]
  (add-paper-component (paper/remove-component context old-id) replacement))

(defn- begin-paper-run [state event]
  (let [id (:run/id event)]
    (when (get-in state [:runs id])
      (throw (ex-info "Run already exists" {:error/type :model/duplicate-run
                                             :run/id id})))
    (assoc-in state [:runs id]
              {:run/id id
               :status :running
               :bindings (get-in state [:context :bindings])})))

(defn paper-step [state raw-event]
  (let [{:keys [op component replacement] :as event} (ensure-event! raw-event)
        component-id (or (:component/id event) (:component/id component))
        run-id (:run/id event)]
    (case op
      :component/add
      (update state :context add-paper-component component)

      :component/remove
      (update state :context paper/remove-component component-id)

      :provider/replace
      (update state :context change-paper-provider component-id replacement)

      :provider/add
      (update state :context add-paper-component component)

      :provider/remove
      (update state :context paper/remove-component component-id)

      :provider/fail
      (update state :context paper/remove-component component-id)

      :provider/change
      (update state :context change-paper-provider component-id replacement)

      :load/succeed
      (-> state
          (update :failed-loads disj (:component/id component))
          (update :context add-paper-component component))

      :load/fail
      (update state :failed-loads conj (:component/id component))

      :run/begin (begin-paper-run state event)
      :run/complete (assoc-in state [:runs run-id :status] :completed)
      :crash (assoc state :crashed? true)
      :restart (assoc state :crashed? false))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- abstract-cordure-state []
  {:model/type :cordure
   :definitions {}
   :active-generation nil
   :generations {}
   :runs {}
   :failed-loads #{}
   :crashed? false
   :next-generation 0})

(defn- active-provider [components interface]
  (some (fn [[id component]]
          (when (contains? (:provides component) interface)
            [id (get-in component [:provides interface])]))
        (sort-by (comp pr-str key) components)))

(defn- build-components [definitions]
  (loop [active {} remaining definitions committed {}]
    (if-let [[id component bindings]
             (some (fn [[id component]]
                     (let [bindings
                           (into {}
                                 (map (fn [interface]
                                        [interface
                                         (active-provider active interface)]))
                                 (:requires component))]
                       (when (every? some? (vals bindings))
                         [id component bindings])))
                   (sort-by (comp pr-str key) remaining))]
      (recur (assoc active id component)
             (dissoc remaining id)
             (assoc committed id bindings))
      {:components active :committed committed})))

(defn- generation-observable [{:keys [components committed]}]
  {:components (into (sorted-set) (keys components))
   :bindings
   (into (sorted-map)
         (mapcat (fn [[provider-id component]]
                   (map (fn [interface] [interface provider-id])
                        (keys (:provides component)))))
         components)
   :committed
   (into (sorted-map)
         (map (fn [[id bindings]]
                [id (into (sorted-map)
                          (map (fn [[interface [provider _]]]
                                 [interface provider]))
                          bindings)]))
         committed)})

(declare collect-generations)

(defn- publish-generation [state definitions]
  (assert-unambiguous-providers! definitions)
  (let [generation-number (inc (:next-generation state))
        generation-id [:generation generation-number]
        built (build-components definitions)
        generation (assoc built :generation/id generation-id
                          :status :active)
        previous (:active-generation state)]
    (-> state
        (assoc :definitions definitions
               :active-generation generation-id
               :next-generation generation-number)
        (assoc-in [:generations generation-id] generation)
        (cond-> previous
          (assoc-in [:generations previous :status] :retained))
        collect-generations)))

(defn- referenced-generations [state]
  (into #{} (keep (fn [[_ run]]
                    (when (= :running (:status run)) (:generation/id run))))
        (:runs state)))

(defn- collect-generations [state]
  (let [retained (conj (referenced-generations state) (:active-generation state))]
    (update state :generations select-keys (disj retained nil))))

#_{:clj-kondo/ignore [:unused-private-var]}
(defn- abstract-cordure-step [state raw-event]
  (let [{:keys [op component replacement] :as event} (ensure-event! raw-event)
        component-id (or (:component/id event) (:component/id component))
        run-id (:run/id event)]
    (case op
      :component/add
      (publish-generation state (assoc (:definitions state) component-id component))

      :component/remove
      (publish-generation state (dissoc (:definitions state) component-id))

      :provider/replace
      (publish-generation state (-> (:definitions state)
                                    (dissoc component-id)
                                    (assoc (:component/id replacement) replacement)))

      :provider/add
      (publish-generation state (assoc (:definitions state) component-id component))

      :provider/remove
      (publish-generation state (dissoc (:definitions state) component-id))

      :provider/fail
      (publish-generation state (dissoc (:definitions state) component-id))

      :provider/change
      (publish-generation state (-> (:definitions state)
                                    (dissoc component-id)
                                    (assoc (:component/id replacement) replacement)))

      :load/succeed
      (-> state
          (update :failed-loads disj (:component/id component))
          (publish-generation (assoc (:definitions state)
                                     (:component/id component) component)))

      :load/fail
      (update state :failed-loads conj (:component/id component))

      :run/begin
      (let [generation-id (:active-generation state)]
        (when-not generation-id
          (throw (ex-info "No active Generation" {:error/type :model/no-generation})))
        (when (get-in state [:runs run-id])
          (throw (ex-info "Run already exists" {:error/type :model/duplicate-run
                                                 :run/id run-id})))
        (assoc-in state [:runs run-id]
                  {:run/id run-id :status :running :generation/id generation-id
                   :bindings (generation-observable
                              (get-in state [:generations generation-id]))}))

      :run/complete
      (-> state
          (assoc-in [:runs run-id :status] :completed)
          collect-generations)

      :crash (assoc state :crashed? true)
      :restart (assoc state :crashed? false))))

;; The earlier pure Cordure sketch is retained above as historical model
;; vocabulary, but the executable oracle below deliberately replaces its public
;; constructors/stepper with the real production Coordinator/Kernel harness.
(defn- production-cordure-snapshot [harness]
  (let [kernel (refinement/kernel-state harness)]
    {:model/type :cordure
     :harness harness
     :crashed? @(:crashed? harness)
     :active-generation (:active-generation kernel)
     :generations (:generations kernel)
     :runs (:runs kernel)
     :commands (:commands kernel)
     :intents (:intents kernel)
     :receipts (:receipts kernel)
     :leases (:leases kernel)
     :borrowers (:borrowers kernel)}))

(defn cordure-state []
  (production-cordure-snapshot (refinement/production-harness)))

(defn cordure-step [state raw-event]
  (ensure-event! raw-event)
  (let [harness (:harness state)]
    (refinement/apply-shared-event! harness raw-event)
    (production-cordure-snapshot harness)))

(defn quiescent? [state]
  (and (not (:crashed? state))
       (not-any? #(= :running (:status %)) (vals (:runs state)))))

(defn common-observable [state]
  (case (:model/type state)
    :paper (paper/observable (:context state))
    :cordure (refinement/common-observable (:harness state))))

(defn run-trace [initial step events]
  (reduce step initial events))

(defn compare-trace [events]
  (try
    (let [paper-final (run-trace (paper-state) paper-step events)
          cordure-final (run-trace (cordure-state) cordure-step events)]
      (cond
        (not (and (quiescent? paper-final) (quiescent? cordure-final)))
        {:status :non-quiescent :events events}

        (= (common-observable paper-final) (common-observable cordure-final))
        {:status :equivalent :events events
         :observable (common-observable cordure-final)}

        :else
        {:status :difference :events events
         :paper (common-observable paper-final)
         :cordure (common-observable cordure-final)}))
    (catch Exception error
      {:status :invalid :events events
       :error/type (or (:error/type (ex-data error)) :model/error)
       :message (.getMessage error)})))

(defn forward-simulation-witness
  "Builds a step-by-step witness over the shared observable projection.

   A shared orchestration event may be an observable stutter on either model,
   but after the event both projections must agree. Invalid shared inputs are
   classified rather than hidden."
  [events]
  (try
    (loop [paper (paper-state)
           cordure (cordure-state)
           remaining events
           steps []]
      (if-let [event (first remaining)]
        (let [paper-before (common-observable paper)
              cordure-before (common-observable cordure)
              next-paper (paper-step paper event)
              next-cordure (cordure-step cordure event)
              paper-after (common-observable next-paper)
              cordure-after (common-observable next-cordure)
              match? (= paper-after cordure-after)
              witness {:event event
                       :paper/stutter? (= paper-before paper-after)
                       :cordure/stutter? (= cordure-before cordure-after)
                       :paper paper-after :cordure cordure-after
                       :relation (if match? :match :difference)}]
          (if match?
            (recur next-paper next-cordure (next remaining)
                   (conj steps witness))
            {:status :difference :steps (conj steps witness)}))
        {:status :simulated :steps steps
         :paper paper :cordure cordure}))
    (catch Exception error
      {:status :invalid :steps []
       :error/type (or (:error/type (ex-data error)) :model/error)
       :message (.getMessage error)})))

(defn bounded-traces
  "Enumerates traces up to max-depth. The caller supplies a finite event alphabet."
  [alphabet max-depth]
  (letfn [(walk [prefix depth]
            (lazy-seq
             (cons prefix
                   (when (< depth max-depth)
                     (mapcat #(walk (conj prefix %) (inc depth)) alphabet)))))]
    (walk [] 0)))

(defn explore
  "Returns a classified bounded exploration summary and all semantic differences."
  [alphabet max-depth]
  (let [results (map compare-trace (bounded-traces alphabet max-depth))]
    {:counts (frequencies (map :status results))
     :differences (vec (filter #(= :difference (:status %)) results))
     :invalid (vec (filter #(= :invalid (:status %)) results))}))
