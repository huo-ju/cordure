(ns ca.jhuo.cordure.checkpoint-schema
  "Pure checkpoint State grammar for the current schema 5."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.module-runtime :as module-runtime])
  (:import (java.math BigInteger)))

(def current-schema-version 5)
(def readable-schema-versions #{current-schema-version})

(def checkpoint-envelope-keys
  #{:checkpoint/id :checkpoint/hash :kernel/root :state/root :journal/offset
    :created-at :schema/version :state})

(def schema-5-root-keys
  #{:kernel/root :journal/offset :catalog-trust-root :trusted-catalogs
    :programs :builds :generations :generation-releases :activations
    :transitions :intents :receipts :trusted-receipt-ids
    :consumed-acquisition-receipts :effect-receipt-owners :recovery-tokens
    :recoveries :leases :processes :process-task-history :borrowers :runs
    :commands :streams :outbox :grants :broker-routes
    :broker-revision-heads :broker-revision-history :checkpoint-anchors
    :active-generation :fence :errors :audit :refinement/desired
    :request-tombstones :event-tombstones :kernel/modules})

(def module-store-keys #{:records :active-ids :history-root})

(def empty-module-history-root
  (str "module-history:sha256:" (apply str (repeat 64 "0"))))

(def ^:private module-history-modulus
  (.shiftLeft BigInteger/ONE 256))

(defn- content-id-number [content-id]
  (BigInteger. (subs content-id (inc (.lastIndexOf content-id ":"))) 16))

(defn- module-history-record-number [instance-id record]
  (content-id-number
   (canonical/content-id :module-history-record [instance-id record])))

(defn add-module-history-record
  "Adds one immutable retired ModuleRecord to the order-independent history
   accumulator. Checkpoint admission recomputes the same accumulator in full."
  [history-root instance-id record]
  (let [prior (content-id-number history-root)
        added (module-history-record-number instance-id record)
        total (.mod (.add prior added) module-history-modulus)]
    (str "module-history:sha256:" (format "%064x" total))))

(defn module-history-root [records]
  (reduce (fn [root [instance-id record]]
            (if (= :retired (:module/status record))
              (add-module-history-record root instance-id record)
              root))
          empty-module-history-root
          records))

(defrecord RuntimeContext
  [module-host module-specs platform-capabilities])

(defn empty-runtime-context []
  (->RuntimeContext nil {} #{}))

(defn runtime-context
  ([module-host module-specs]
   (runtime-context module-host module-specs #{}))
  ([module-host module-specs platform-capabilities]
   (when-not (and (vector? module-specs)
                  (set? platform-capabilities)
                  (every? keyword? platform-capabilities))
     (throw (ex-info "Module Runtime Context has an invalid exact inventory"
                     {:error/type :module/runtime-context})))
   (let [entries
         (mapv (fn [spec]
                 (module-runtime/assert-module-spec! spec)
                 (let [ref (select-keys spec module-runtime/module-ref-keys)]
                   (when-not (= spec
                                (module-runtime/resolve-module-spec module-host ref))
                     (throw (ex-info "Host resolved another ModuleSpec value"
                                     {:error/type :module/spec-mismatch
                                      :module/ref ref})))
                   [[(:module/id ref) (:module/version ref)
                     (:module/spec-id ref)] spec]))
               module-specs)
         inventory (into {} entries)]
     (when-not (= (count entries) (count inventory))
       (throw (ex-info "Runtime Context repeats a ModuleSpec identity"
                       {:error/type :module/runtime-context-duplicate})))
     (->RuntimeContext module-host inventory platform-capabilities))))

(defn assert-runtime-context! [context]
  (when-not (instance? RuntimeContext context)
    (throw (ex-info "A validated runtime-only Module Context is required"
                    {:error/type :module/runtime-required})))
  (when-not (= #{:module-host :module-specs :platform-capabilities}
               (set (keys context)))
    (throw (ex-info "Module Runtime Context is not exact"
                    {:error/type :module/runtime-context
                     :actual/keys (set (keys context))})))
  context)

(defn assert-module-transfer-record!
  "Validates one manifest against both its source and target records."
  [context modules instance-id]
  (when context (assert-runtime-context! context))
  (let [record (get modules instance-id)
        manifest (:module/transfer-manifest record)]
    (when manifest
      (module-runtime/assert-transfer-manifest! manifest)
      (let [successor-id (:target/module-instance-id manifest)
            successor (get modules successor-id)]
        (when-not (and successor
                       (= :retired (:module/status record))
                       (= (:module/id record) (:module/id successor))
                       (< (:module/version record)
                          (:module/version successor)))
          (throw (ex-info "Module authority transfer is not closed"
                          {:error/type :module/transfer-invalid
                           :module/instance-id instance-id
                           :module/successor-id successor-id})))
        (when-let [host (:module-host context)]
          (let [source-spec
                (module-runtime/resolve-module-spec
                 host (module-runtime/module-ref record))
                target-spec
                (module-runtime/resolve-module-spec
                 host (module-runtime/module-ref successor))
                contracts
                (fn [spec]
                  (into
                   (sorted-map)
                   (keep
                    (fn [control]
                      (when-let [command-schema
                                 (get (:control-schemas spec) control)]
                        [control
                         {:command-schema command-schema
                          :reply-schema
                          (get (:control-reply-schemas spec) control)}])))
                   module-runtime/live-authority-control-types))
                source-contracts (contracts source-spec)
                target-contracts (contracts target-spec)]
            (when-not
             (= source-contracts
                (select-keys target-contracts (keys source-contracts)))
              (throw
               (ex-info "Module authority transfer contract is not reproducible"
                        {:error/type :module/transfer-contract-invalid
                         :module/instance-id instance-id
                         :source/contracts source-contracts
                         :target/contracts target-contracts}))))))))
  modules)

(defn assert-context-for-artifacts! [context artifacts]
  (assert-runtime-context! context)
  (let [expected-specs (into {}
                             (mapcat :module-specs)
                             artifacts)]
    (when (and (seq expected-specs) (nil? (:module-host context)))
      (throw (ex-info "Module-bearing Catalog requires an installed Host"
                      {:error/type :module/runtime-required})))
    (when-not (= expected-specs
                 (into {} (map (fn [[_ spec]] [(:module/spec-id spec) spec]))
                       (:module-specs context)))
      (throw (ex-info "Runtime Context differs from authenticated ModuleSpecs"
                      {:error/type :module/runtime-context-mismatch}))))
  context)

(defn- assert-schema-version! [version]
  ;; Reject the version before traversing attacker-controlled State.
  (when-not (and (contains? #{java.lang.Integer java.lang.Long}
                            (class version))
                 (= current-schema-version version))
    (throw (ex-info "Checkpoint schema is not supported by this runtime"
                    {:error/type :checkpoint/schema-unsupported
                     :expected readable-schema-versions
                     :actual version})))
  version)

(defn- expected-root-keys [version]
  (assert-schema-version! version)
  schema-5-root-keys)

(defn state-schema-version [state]
  (let [actual (when (map? state) (set (keys state)))]
    (if (= schema-5-root-keys actual)
      current-schema-version
      (throw (ex-info "State does not match any readable exact root grammar"
                      {:error/type :checkpoint/state-grammar
                       :actual/keys actual})))))

(defn- state-root-unchecked [state]
  ;; Retired ModuleRecords are immutable and authenticated by the durable
  ;; history accumulator, which checkpoint admission recomputes in full. A hot
  ;; command therefore hashes only active/manual records instead of all Module
  ;; history.
  (let [{:keys [records active-ids]} (:kernel/modules state)
        root-state (-> state
                       (dissoc :kernel/root)
                       (assoc-in [:kernel/modules :records]
                                 (select-keys records active-ids)))]
    (canonical/content-id :kernel root-state)))

(defn- assert-state-grammar! [context version state require-runtime?]
  (let [expected (expected-root-keys version)]
    (canonical/assert-strict-edn! state :checkpoint-state)
    (when-not (and (map? state) (= expected (set (keys state))))
      (throw (ex-info "Checkpoint State is outside its exact schema grammar"
                      {:error/type :checkpoint/state-grammar
                       :schema/version version
                       :expected/keys expected
                       :actual/keys (when (map? state) (set (keys state)))})))
    (when (= current-schema-version version)
      (let [module-store (:kernel/modules state)
            modules (:records module-store)
            active-ids (:active-ids module-store)
            history-root (:history-root module-store)]
        (when-not (and (map? module-store)
                       (= module-store-keys (set (keys module-store)))
                       (map? modules))
          (throw (ex-info "Versioned Module store must be an exact envelope"
                          {:error/type :checkpoint/state-grammar})))
        (when-not (and (set? active-ids) (every? some? active-ids))
          (throw (ex-info "Active Module identity index must be an exact set"
                          {:error/type :module/active-index})))
        (when (seq modules)
          (when require-runtime?
            (assert-runtime-context! context))
          (doseq [[instance-id record] modules]
            (when-not (= instance-id (:module/instance-id record))
              (throw (ex-info "Module map key differs from ModuleRecord identity"
                              {:error/type :module/record-key
                               :module/instance-id instance-id})))
            (module-runtime/assert-module-record! record)
            (when require-runtime?
              (when (nil? (:module-host context))
                (throw (ex-info "Module-bearing State requires an installed Host"
                                {:error/type :module/runtime-required})))
              (module-runtime/assert-installed-record!
               (:module-host context) record)))
          (doseq [[instance-id record] modules
                  :when (:module/transfer-manifest record)]
            (assert-module-transfer-record! context modules instance-id)))
        (let [expected-history-root (module-history-root modules)]
          (when-not (= history-root expected-history-root)
            (throw (ex-info "Module history accumulator differs from records"
                            {:error/type :module/history-root
                             :expected expected-history-root
                             :actual history-root}))))
        (let [derived-active
              (into #{} (keep (fn [[instance-id record]]
                                (when (contains?
                                       #{:active :manual-reconciliation}
                                       (:module/status record))
                                  instance-id))) modules)]
          (when-not (= derived-active active-ids)
            (throw (ex-info "Active Module identity index differs from records"
                            {:error/type :module/active-index
                             :expected derived-active
                             :actual active-ids}))))
        (doseq [[borrower-id borrower] (:borrowers state)
                :when (and (= :module (:borrower/type borrower))
                           (not (contains? modules (second borrower-id))))]
          (throw (ex-info "Module Borrower has no ModuleRecord"
                          {:error/type :module/borrower-orphan
                           :borrower/id borrower-id})))))
    state))

(defn assert-state-for-schema! [context version state]
  (assert-state-grammar! context version state true)
  (let [offset (:journal/offset state)
        root (:kernel/root state)
        valid-root?
        (and (nat-int? offset)
             (if (zero? offset)
               (= root (state-root-unchecked state))
               (canonical/content-id? :kernel-transition root)))]
    (when-not valid-root?
      (throw (ex-info "Checkpoint State root is invalid for its schema"
                      {:error/type :checkpoint/state-root
                       :schema/version version
                       :journal/offset offset}))))
  state)

(defn assert-state-structure!
  "Validates the complete current State grammar without treating a runtime
   cache as proof. Unlike checkpoint admission, this does not require the
   rolling :kernel/root to have been materialized for the current State."
  [context state]
  (let [version (state-schema-version state)]
    (assert-state-grammar! context version state true)))

(defn state-root-for-schema [version state]
  ;; This is the State content root, not the Journal transition-chain head
  ;; carried in State's :kernel/root slot.  It must never trust that slot as a
  ;; cache: callers use this function specifically to observe State content.
  (assert-state-grammar! nil version state false)
  (state-root-unchecked state))

(defn ^:no-doc admitted-state-root-for-schema
  "Internal fast path for a State whose complete grammar was admitted by the
   caller immediately before this calculation."
  [version state]
  (let [expected (expected-root-keys version)]
    (when-not (and (map? state) (= expected (set (keys state))))
      (throw (ex-info "State is outside its exact root grammar"
                      {:error/type :checkpoint/state-grammar
                       :schema/version version}))))
  (state-root-unchecked state))

(defn advance-state-root
  "Advances the authenticated rolling root from one durable Journal batch.
   This is O(batch), independent of the accumulated State history."
  [prior-root batch-id next-offset]
  (canonical/content-id
   :kernel-transition
   {:previous/kernel-root prior-root
    :batch/id batch-id
    :journal/offset next-offset}))

(defn decide-anchor-for-replay
  "Reproduces a current-schema checkpoint anchor during replay."
  [runtime-context state command]
  (assert-runtime-context! runtime-context)
  (let [anchor (:checkpoint command)
        anchor-version (:schema/version anchor)
        state-version (state-schema-version state)
        _ (assert-schema-version! anchor-version)
        replay-state (assert-state-for-schema! runtime-context state-version state)
        trust (:catalog-trust-root replay-state)
        authoritative {:kernel/root (:kernel/root replay-state)
                       :journal/offset (:journal/offset replay-state)
                       :schema/version anchor-version
                       :bootstrap/authority-id (:bootstrap/authority-id trust)
                       :catalog-trust-root/id (:catalog-trust-root/id trust)}]
    (canonical/assert-strict-edn! anchor :checkpoint-anchor)
    (when-not (and (:checkpoint/id anchor)
                   (nat-int? (:journal/offset anchor))
                   (string? (:checkpoint/hash anchor))
                   (= authoritative
                      (select-keys anchor (keys authoritative))))
      (throw (ex-info "Checkpoint anchor does not describe its versioned State"
                      {:error/type :checkpoint/anchor-mismatch
                       :checkpoint anchor})))
    (when (get-in replay-state [:checkpoint-anchors (:checkpoint/id anchor)])
      (throw (ex-info "Checkpoint id is already anchored"
                      {:error/type :checkpoint/duplicate
                       :checkpoint/id (:checkpoint/id anchor)})))
    {:events [(assoc anchor :event/type :checkpoint/anchored)]
     :reply {:checkpoint/id (:checkpoint/id anchor)
             :checkpoint/hash (:checkpoint/hash anchor)
             :status :anchored}}))
