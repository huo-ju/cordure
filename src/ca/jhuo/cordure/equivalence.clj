(ns ca.jhuo.cordure.equivalence
  "Pure v0.3 canonical-build and observable projections."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.fold :as fold]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.provider :as provider]))

(def equivalence-contract-id :cordure/equivalence-v0.3)

(defn canonical-build
  "Builds the from-scratch logical oracle without runtime caches, old
   Generation pointers, Adapter handles or I/O. durable-inputs may contain
   :fold-contracts, :contributions, :roots, :state and :desired-boundary."
  [final-program durable-inputs catalog-id]
  (canonical/assert-content-id! :program :program/id final-program)
  (when-not (= catalog-id (:catalog/id final-program))
    (throw (ex-info "Canonical build Catalog differs from Program"
                    {:error/type :equivalence/catalog-mismatch})))
  (let [definitions (:definitions final-program)
        bindings (provider/compile-bindings definitions (:wiring final-program))
        folded (when-let [contracts (:fold-contracts durable-inputs)]
                 (fold/full-refold contracts (:contributions durable-inputs)))]
    {:contract/id equivalence-contract-id
     :program/id (:program/id final-program)
     :catalog/id catalog-id
     :components (set (keys definitions))
     :bindings bindings
     :contributions (vec (:contributions durable-inputs))
     :canonical-roots (or (:target-roots folded) (:roots durable-inputs) {})
     :state (:state durable-inputs)
     :desired-boundary (:desired-boundary durable-inputs)}))

(defn kernel-observable [state]
  (let [manual (fn [table]
                 (into (sorted-map)
                       (filter (fn [[_ record]]
                                 (or (= :manual-reconciliation (:status record))
                                     (= :manual-reconciliation
                                        (:generation/status record)))))
                       table))
        candidate? #(= :candidate (:domain %))]
   {:contract/id equivalence-contract-id
   :active-generation (:active-generation state) :fence (:fence state)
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
   :effects {:intent-keys (into (sorted-set) (keys (:intents state)))
             :receipt-keys (into (sorted-set) (keys (:receipts state)))
             :outbox-keys (into (sorted-set) (keys (:outbox state)))}
   :manual {:generations (manual (:generations state))
            :commands (manual (:commands state))
            :intents (manual (:intents state))
            :recoveries (manual (:recoveries state))
            :outbox (manual (:outbox state))}
   :candidate {:generations
               (into (sorted-map)
                     (filter (fn [[_ generation]]
                               (= :candidate (:generation/status generation))))
                     (:generations state))
               :grants (into (sorted-map) (filter (comp candidate? val))
                             (:grants state))
               :intents (into (sorted-map) (filter (comp candidate? val))
                              (:intents state))}
   :borrowers (into {} (filter (fn [[_ borrower]]
                                 (= :live (:status borrower))))
                    (:borrowers state))}))

(defn k-equivalent? [left right]
  (= (canonical/canonical-value (kernel-observable left))
     (canonical/canonical-value (kernel-observable right))))

(defn spec-observe [canonical-state]
  (select-keys canonical-state
               [:contract/id :program/id :catalog/id :components :bindings
                :canonical-roots :state :desired-boundary]))

(defn kernel-spec-observe
  "Projects a real Kernel State into the portion produced by canonical-build.
   It derives Program/Build/Generation identities from closed Kernel relations;
   callers cannot supply a pre-fabricated dynamic observable."
  [state]
  (let [generation (get-in state [:generations (:active-generation state)])
        program (get-in state [:programs (:program/id generation)])]
    {:contract/id equivalence-contract-id
     :program/id (:program/id generation)
     :catalog/id (:catalog/id generation)
     :components (set (keys (:definitions program)))
     :bindings (:binding-snapshot generation)
     :canonical-roots (or (:canonical-roots generation) {})
     :state (:spec/state state)
     :desired-boundary (:spec/desired-boundary state)}))

(defn p-equivalent?
  "Compares canonical-build only with a real, valid, quiescent Kernel State.
   Passing two caller-fabricated observables is rejected by structural closure
   checks rather than accepted as evidence."
  [kernel-state canonical-state]
  (when-not (and (map? (:programs kernel-state))
                 (map? (:builds kernel-state))
                 (contains? kernel-state :journal/offset)
                 (progress/quiescent? kernel-state))
    (throw (ex-info "P-equivalence requires a valid quiescent Kernel State"
                    {:error/type :equivalence/kernel-state-required})))
  (when-not (= equivalence-contract-id (:contract/id canonical-state))
    (throw (ex-info "Canonical observable uses a different contract"
                    {:error/type :equivalence/contract-mismatch})))
  (= (canonical/canonical-value (kernel-spec-observe kernel-state))
     (canonical/canonical-value (spec-observe canonical-state))))
