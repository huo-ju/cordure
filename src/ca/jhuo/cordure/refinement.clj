(ns ca.jhuo.cordure.refinement
  "Production-Kernel refinement harness for the paper's shared orchestration
   alphabet. The Cordure side is driven only through Coordinator commands and
   is reconstructed from its Journal on restart."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.equivalence :as equivalence]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.program :as program]))

(def ^:private refinement-bootstrap-secret
  "cordure-refinement-bootstrap-authority-v0.3")

(def shared-event-types
  #{:component/add :component/remove :provider/replace
    :provider/add :provider/remove :provider/change :provider/fail
    :load/succeed :load/fail :run/begin :run/complete :crash :restart})

(defn refinement-catalog []
  (let [semantic {:node-types #{:value}
                  :compiler/version "refinement-v1"
                  :adapter-contracts {} :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(defn- active-provider [components interface]
  (some (fn [[id component]]
          (when (contains? (:provides component) interface)
            [id (get-in component [:provides interface])]))
        (sort-by (comp pr-str key) components)))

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
      (throw (ex-info "Shared refinement alphabet requires one provider"
                      {:error/type :refinement/ambiguous-provider
                       :interface interface :providers ids}))))
  components)

(defn- build-active-components [definitions]
  (assert-unambiguous-providers! definitions)
  (loop [active {} remaining definitions committed {}]
    (if-let [[id component bindings]
             (some (fn [[id component]]
                     (let [bindings (into {}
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

(defn- program-form [{:keys [components committed]}]
  {:definitions
   (into (sorted-map)
         (map (fn [[id component]]
                [id {:kind :value
                     :requires (into (sorted-map)
                                     (map (fn [interface]
                                             [interface
                                             (second (get-in committed
                                                             [id interface]))]))
                                     (:requires component))
                     :provides (:provides component)}]))
         components)
   :wiring
   (into (sorted-map)
         (mapcat (fn [[consumer bindings]]
                   (map (fn [[interface [provider-id _]]]
                          [(keyword (name consumer) (name interface)) provider-id])
                        bindings)))
         committed)
   :resources {} :scopes {} :policies {} :tests {}})

(defrecord ProductionRefinementHarness
  [journal-factory journal runtime catalog desired desired-sequence
   next-generation crashed?
   failed-loads])

(defn- latest-durable-desired [state]
  (if-let [record (:refinement/desired state)]
    (let [components (:desired/components record)
          expected (canonical/content-id :desired-components components)]
      (when-not (= expected (:desired/root-id record))
        (throw (ex-info "Durable refinement desired Root is corrupt"
                        {:error/type :refinement/desired-root-mismatch
                         :expected expected
                         :actual (:desired/root-id record)})))
      components)
    {}))

(defn production-harness
  ([]
   (let [log (journal/memory-journal)]
     (production-harness {:journal log :journal-factory (constantly log)})))
  ([{:keys [journal journal-factory catalog]}]
   (when-not journal
     (throw (ex-info "Refinement harness requires a Journal"
                     {:error/type :refinement/journal-required})))
   (let [runtime (coordinator/trusted-coordinator
                  journal [(or catalog (refinement-catalog))]
                  refinement-bootstrap-secret)
         state (coordinator/read-kernel-state runtime)]
     (->ProductionRefinementHarness
      (or journal-factory (constantly journal)) journal
      (atom runtime)
      (or catalog (refinement-catalog))
      (atom (latest-durable-desired state))
      (atom (long (or (get-in state [:refinement/desired :desired/sequence]) 0)))
      (atom (count (:generations state)))
      (atom false) (atom #{})))))

(defn kernel-state [harness]
  (coordinator/read-kernel-state @(:runtime harness)))

(defn- submit! [harness command request-key]
  (when @(:crashed? harness)
    (throw (ex-info "Refinement runtime is crashed"
                    {:error/type :refinement/crashed})))
  (coordinator/submit-command! @(:runtime harness) command request-key))

(defn- retain-unborrowed-generations! [harness]
  (doseq [[generation-id generation] (:generations (kernel-state harness))
          :when (= :draining (:generation/status generation))
          :when (empty? (kernel/borrowers-of (kernel-state harness)
                                             generation-id))]
    (submit! harness {:command/type :generation/retain
                      :generation/id generation-id}
             (str "refinement-retain:" generation-id))))

(defn- persist-desired! [harness]
  (let [components @(:desired harness)
        root-id (canonical/content-id :desired-components components)
        current (get-in (kernel-state harness) [:refinement/desired])
        sequence (swap! (:desired-sequence harness) inc)]
    (submit! harness
             {:command/type :audit/record
              :record {:audit/type :refinement/desired-state
                       :desired/sequence sequence
                       :desired/previous-root-id (:desired/root-id current)
                       :desired/root-id root-id
                       :desired/components components}}
             (str "refinement-desired:" sequence ":" root-id))))

(defn- publish-desired! [harness]
  (let [built (build-active-components @(:desired harness))
        form (program-form built)
        catalog (:catalog harness)
        normalized (program/normalize-program catalog form)
        current (get-in (kernel-state harness)
                        [:generations (:active-generation (kernel-state harness))])]
    (if (= (:program/id normalized) (:program/id current))
      {:status :stutter :program/id (:program/id normalized)}
      (let [ir (program/validate-ir catalog normalized)
            build (program/build-artifact catalog ir :sci)
            number (swap! (:next-generation harness) inc)
            generation-id (keyword (str "refinement-generation-" number))
            activation-id (keyword (str "refinement-activation-" number))]
        (when-not (get-in (kernel-state harness) [:programs (:program/id normalized)])
          (submit! harness {:command/type :program/register :program normalized}
                   (str "refinement-program:" (:program/id normalized))))
        (when-not (get-in (kernel-state harness) [:builds (:build/id build)])
          (submit! harness {:command/type :build/register :build build}
                   (str "refinement-build:" (:build/id build))))
        (submit! harness
                 {:command/type :generation/stage
                  :generation {:generation/id generation-id
                               :build/id (:build/id build)
                               :activation-ids #{activation-id}
                               :lease-ids #{}}
                  :activations [{:activation/id activation-id
                                 :generation/id generation-id}]}
                 (str "refinement-stage:" generation-id))
        (submit! harness {:command/type :generation/ready
                          :generation/id generation-id}
                 (str "refinement-ready:" generation-id))
        (submit! harness {:command/type :generation/activate
                          :generation/id generation-id}
                 (str "refinement-activate:" generation-id))
        (retain-unborrowed-generations! harness)
        {:status :published :generation/id generation-id
         :program normalized :build build :active built}))))

(defn- change-components! [harness event]
  (let [{:keys [op component replacement]} event
        component-id (or (:component/id event) (:component/id component))]
    (case op
      (:component/add :provider/add)
      (swap! (:desired harness) assoc component-id component)

      (:component/remove :provider/remove :provider/fail)
      (swap! (:desired harness) dissoc component-id)

      (:provider/replace :provider/change)
      (swap! (:desired harness)
             #(-> % (dissoc component-id)
                  (assoc (:component/id replacement) replacement)))

      :load/succeed
      (do (swap! (:failed-loads harness) disj (:component/id component))
          (swap! (:desired harness) assoc (:component/id component) component)))
    (persist-desired! harness)
    (publish-desired! harness)))

(defn apply-shared-event!
  "Maps one shared event to zero or more real public Kernel commands. Crash is
   a stutter over durable state; restart constructs a new Journal and
   Coordinator object via the configured factory."
  [harness event]
  (when-not (contains? shared-event-types (:op event))
    (throw (ex-info "Unknown shared refinement event"
                    {:error/type :refinement/unknown-event :event event})))
  (case (:op event)
    (:component/add :component/remove :provider/replace
     :provider/add :provider/remove :provider/change :provider/fail
     :load/succeed)
    (change-components! harness event)

    :load/fail
    (do (swap! (:failed-loads harness) conj (get-in event [:component :component/id]))
        {:status :failed-load})

    :run/begin
    (submit! harness {:command/type :run/begin :run/id (:run/id event)}
             (str "refinement-run-begin:" (:run/id event)))

    :run/complete
    (let [result (submit! harness {:command/type :run/complete
                                   :run/id (:run/id event)
                                   :result (:result event)}
                          (str "refinement-run-complete:" (:run/id event)))]
      (retain-unborrowed-generations! harness)
      result)

    :crash (do (reset! (:crashed? harness) true) {:status :crashed})

    :restart
    (let [reopened ((:journal-factory harness))]
      (reset! (:runtime harness)
              (coordinator/trusted-coordinator
               reopened [(:catalog harness)] refinement-bootstrap-secret))
      (let [state (kernel-state harness)]
        (reset! (:desired harness) (latest-durable-desired state))
        (reset! (:desired-sequence harness)
                (long (or (get-in state
                                  [:refinement/desired :desired/sequence]) 0)))
        (reset! (:next-generation harness) (count (:generations state))))
      (reset! (:crashed? harness) false)
      {:status :restarted
       :kernel/root (:kernel/root (kernel-state harness))})))

(defn common-observable
  "Paper-compatible observable derived from the actual active Generation's
   registered immutable Program and binding snapshot."
  [harness]
  (let [state (kernel-state harness)
        generation (get-in state [:generations (:active-generation state)])
        program (get-in state [:programs (:program/id generation)])
        components (set (keys (:definitions program)))
        committed
        (into (sorted-map)
              (map (fn [component-id]
                     [component-id
                      (into (sorted-map)
                            (keep (fn [[[consumer interface] binding]]
                                    (when (= consumer component-id)
                                      [interface (:provider binding)])))
                            (:binding-snapshot generation))]))
              components)
        bindings (into (sorted-map)
                       (mapcat (fn [[component-id definition]]
                                 (map (fn [interface]
                                        [interface component-id])
                                      (keys (:provides definition)))))
                       (:definitions program))]
    {:components (into (sorted-set) components)
     :bindings bindings
     :committed committed}))

(defn detailed-observable [harness]
  (equivalence/kernel-observable (kernel-state harness)))

(defn run-shared-trace! [harness events]
  (mapv #(apply-shared-event! harness %) events)
  harness)
