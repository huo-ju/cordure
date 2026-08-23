(ns ca.jhuo.cordure.checkpoint-schema
  "Pure, versioned checkpoint State grammar and the approved schema 3 -> 4
   in-memory migration. This namespace does not read or write a Journal."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def legacy-schema-version 3)
(def current-schema-version 4)
(def readable-schema-versions #{legacy-schema-version current-schema-version})

(def checkpoint-envelope-keys
  #{:checkpoint/id :checkpoint/hash :kernel/root :journal/offset
    :created-at :schema/version :state})

(def schema-3-root-keys
  #{:kernel/root :journal/offset :catalog-trust-root :trusted-catalogs
    :programs :builds :generations :generation-releases :activations
    :transitions :intents :receipts :trusted-receipt-ids
    :consumed-acquisition-receipts :effect-receipt-owners :recovery-tokens
    :recoveries :leases :processes :process-task-history :borrowers :runs
    :commands :streams :outbox :grants :broker-routes
    :broker-revision-heads :broker-revision-history :checkpoint-anchors
    :active-generation :fence :errors :audit :refinement/desired
    :request-tombstones :event-tombstones})

(def schema-4-root-keys (conj schema-3-root-keys :kernel/modules))

(defrecord RuntimeContext [module-host module-specs platform-capabilities])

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
  context)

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
                 (contains? readable-schema-versions version))
    (throw (ex-info "Checkpoint schema is not supported by this runtime"
                    {:error/type :checkpoint/schema-unsupported
                     :expected readable-schema-versions
                     :actual version})))
  version)

(defn- expected-root-keys [version]
  (case (assert-schema-version! version)
    3 schema-3-root-keys
    4 schema-4-root-keys))

(defn state-schema-version [state]
  (let [actual (when (map? state) (set (keys state)))]
    (cond
      (= schema-3-root-keys actual) legacy-schema-version
      (= schema-4-root-keys actual) current-schema-version
      :else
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
          (throw (ex-info "Schema 4 module container must be a canonical map"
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
               (:module-host context) record))))))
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

(defn- migrate-v3->v4 [context state]
  (assert-state-for-schema! context legacy-schema-version state)
  (let [migrated (assoc state :kernel/modules {} :kernel/root nil)]
    (assoc migrated :kernel/root
           (state-root-for-schema current-schema-version migrated))))

(def migration-registry {[legacy-schema-version current-schema-version]
                         migrate-v3->v4})

(defn migrate-state
  ([context from-version to-version state]
   (migrate-state context migration-registry from-version to-version state))
  ([context migrations from-version to-version state]
   (assert-schema-version! from-version)
   (assert-schema-version! to-version)
   (if (= from-version to-version)
     (assert-state-for-schema! context from-version state)
     (if-let [migration (get migrations [from-version to-version])]
       (let [migrated (migration context state)]
         (assert-state-for-schema! context to-version migrated))
       (throw (ex-info "Checkpoint State migration edge is missing"
                       {:error/type :checkpoint/migration-missing
                        :from from-version :to to-version}))))))

(defn project-state-for-schema [version state]
  (assert-schema-version! version)
  (case version
    4 (assert-state-for-schema! (empty-runtime-context) 4 state)
    3 (do
        (when (seq (:kernel/modules state))
          (throw (ex-info "A legacy anchor cannot follow non-empty module State"
                          {:error/type
                           :checkpoint/legacy-anchor-after-modules})))
        (assert-state-for-schema! (empty-runtime-context) 4 state)
        (let [projected (dissoc state :kernel/modules)
              projected (assoc projected :kernel/root nil)]
          (assoc projected :kernel/root
                 (state-root-for-schema legacy-schema-version projected))))))

(defn decide-anchor-for-replay
  "Reproduces a historical checkpoint anchor from a version-exact State
   projection. Only Coordinator replay supplies the runtime-only Context."
  [runtime-context state command]
  (assert-runtime-context! runtime-context)
  (let [anchor (:checkpoint command)
        anchor-version (:schema/version anchor)
        state-version (state-schema-version state)
        replay-state
        (cond
          (= anchor-version state-version)
          (assert-state-for-schema! runtime-context state-version state)

          (and (= legacy-schema-version anchor-version)
               (= current-schema-version state-version))
          (project-state-for-schema anchor-version state)

          :else
          (throw (ex-info "Checkpoint anchor schema cannot be replayed from this State"
                          {:error/type :checkpoint/anchor-state-schema
                           :anchor/schema anchor-version
                           :state/schema state-version})))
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
