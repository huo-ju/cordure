(ns ca.jhuo.cordure.checkpoint-schema
  "Pure checkpoint State grammar for the current schema 5."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def current-schema-version 5)
(def readable-schema-versions #{current-schema-version})

(def checkpoint-envelope-keys
  #{:checkpoint/id :checkpoint/hash :kernel/root :journal/offset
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

(defrecord RuntimeContext
  [module-host module-specs platform-capabilities module-active-index])

(defn- fresh-module-active-index []
  (atom {:entries [] :full-scan-count 0}))

(def ^:private module-active-index-capacity 16)

(declare validated-active-module-instance-ids)

(defn empty-runtime-context []
  (->RuntimeContext nil {} #{} (fresh-module-active-index)))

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
     (->RuntimeContext module-host inventory platform-capabilities
                       (fresh-module-active-index)))))

(defn assert-runtime-context! [context]
  (when-not (instance? RuntimeContext context)
    (throw (ex-info "A validated runtime-only Module Context is required"
                    {:error/type :module/runtime-required})))
  context)

(defn- cache-module-index-entry!
  [context modules instance-ids records-validated?]
  (assert-runtime-context! context)
  (when-not (and (map? modules) (every? some? instance-ids)
                 (boolean? records-validated?))
    (throw (ex-info "Module active index input is invalid"
                    {:error/type :module/active-index})))
  (let [index (:module-active-index context)
        active-ids (vec (sort-by pr-str (set instance-ids)))]
    (locking index
      (let [prior @index
            existing (some #(when (identical? modules (:modules %)) %)
                           (:entries prior))
            entry {:modules modules
                   :active-instance-ids active-ids
                   :records-validated?
                   (or records-validated?
                       (true? (:records-validated? existing)))}
            entries (->> (concat
                          (remove #(identical? modules (:modules %))
                                  (:entries prior))
                          [entry])
                         (take-last module-active-index-capacity)
                         vec)]
        (reset! index {:entries entries
                       :full-scan-count (:full-scan-count prior 0)}))))
  context)

(defn cache-active-module-instance-ids!
  "Caches an untrusted active-ID hint. Structural validation status is never
   accepted from a caller."
  [context modules instance-ids]
  (cache-module-index-entry! context modules instance-ids false))

(defn active-module-instance-ids
  "Returns the active Module IDs without traversing historical records after
   the runtime cache has been seeded. A cache miss performs one auditable cold
   scan and records it for the performance gate."
  [context modules]
  (assert-runtime-context! context)
  (let [index (:module-active-index context)]
    (locking index
      (let [cached @index]
        (if-let [entry (some #(when (identical? modules (:modules %)) %)
                             (:entries cached))]
          (:active-instance-ids entry)
          (let [active (->> modules
                            (keep (fn [[instance-id record]]
                                    (when (= :active (:module/status record))
                                      instance-id)))
                            (sort-by pr-str)
                            vec)
                entries (->> (concat
                              (:entries cached)
                              [{:modules modules
                                :active-instance-ids active}])
                             (take-last module-active-index-capacity)
                             vec)]
            (reset! index {:entries entries
                           :full-scan-count
                           (inc (:full-scan-count cached 0))})
            active))))))

(defn validated-active-module-instance-ids
  "Returns active IDs only after every durable ModuleRecord envelope and map
   key has been validated. Normal immutable event evolution promotes this
   proof without rescanning historical records; arbitrary or forged maps take
   the cold full-scan path."
  [context modules]
  (assert-runtime-context! context)
  (let [index (:module-active-index context)]
    (locking index
      (let [cached @index
            entry (some #(when (identical? modules (:modules %)) %)
                        (:entries cached))]
        (if (true? (:records-validated? entry))
          (:active-instance-ids entry)
          (let [active
                (reduce-kv
                 (fn [ids instance-id record]
                   (when-not (= instance-id (:module/instance-id record))
                     (throw
                      (ex-info
                       "Module map key differs from ModuleRecord identity"
                       {:error/type :module/record-key
                        :module/instance-id instance-id})))
                   (module-runtime/assert-module-record! record)
                   (cond-> ids
                     (= :active (:module/status record))
                     (conj instance-id)))
                 [] modules)
                active (vec (sort-by pr-str active))
                entries
                (->> (concat
                      (remove #(identical? modules (:modules %))
                              (:entries cached))
                      [{:modules modules :active-instance-ids active
                        :records-validated? true}])
                     (take-last module-active-index-capacity)
                     vec)]
            (reset! index
                    {:entries entries
                     :full-scan-count
                     (inc (:full-scan-count cached 0))})
            active))))))

(defn module-active-index-stats
  "Read-only diagnostics used to prove that hot command admission does not
   rescan historical Module records."
  [context]
  (assert-runtime-context! context)
  (let [{:keys [entries full-scan-count]}
        @(:module-active-index context)]
    {:active-instance-ids (:active-instance-ids (peek entries))
     :records-validated? (:records-validated? (peek entries))
     :full-scan-count full-scan-count}))

(defn isolated-module-index-context
  "Forks only the runtime cache for speculative event preflight. Host identity,
   authenticated specs, and capability policy remain exactly unchanged."
  [context]
  (assert-runtime-context! context)
  (assoc context :module-active-index (fresh-module-active-index)))

(defn assert-module-transfer-record!
  "Validates one manifest against both its source and target records. This is
   the cross-record proof required before a Module map can be cache-promoted."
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
                       (= instance-id (:source/module-instance-id manifest))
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
             (and (= source-contracts (:control-contracts manifest))
                  (= source-contracts
                     (select-keys target-contracts (keys source-contracts)))
                  (contains? (:control-schemas target-spec)
                             :module/obligation-timeout))
              (throw
               (ex-info "Module authority transfer contract is not reproducible"
                        {:error/type :module/transfer-contract-invalid
                         :module/instance-id instance-id
                         :manifest/contracts (:control-contracts manifest)
                         :source/contracts source-contracts
                         :target/contracts target-contracts}))))))))
  modules)

(defn assert-context-for-artifacts! [context artifacts]
  (assert-runtime-context! context)
  (let [expected-specs (into {}
                             (mapcat #(or (seq (:module-specs %)) []))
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
  (canonical/content-id :kernel (dissoc state :kernel/root)))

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
      (let [modules (:kernel/modules state)]
        (when-not (map? modules)
          (throw (ex-info "Versioned Module container must be a canonical map"
                          {:error/type :checkpoint/state-grammar})))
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
            (assert-module-transfer-record! context modules instance-id))
          (when require-runtime?
            (validated-active-module-instance-ids context modules)))))
    state))

(defn assert-state-for-schema! [context version state]
  (assert-state-grammar! context version state true)
  (let [root (:kernel/root state)]
    (when-not (or (nil? root)
                  (and (string? root) (= root (state-root-unchecked state))))
      (throw (ex-info "Checkpoint State root is invalid for its schema"
                      {:error/type :checkpoint/state-root
                       :schema/version version}))))
  state)

(defn state-root-for-schema [version state]
  (assert-state-grammar! nil version state false)
  (state-root-unchecked state))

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
