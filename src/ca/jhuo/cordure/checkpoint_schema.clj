(ns ca.jhuo.cordure.checkpoint-schema
  "Pure, versioned checkpoint State grammar and the approved schema 3 -> 4
   in-memory migration. This namespace does not read or write a Journal."
  (:require [ca.jhuo.cordure.canonical :as canonical]))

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

(defrecord RuntimeContext [module-host module-specs])

(defn empty-runtime-context []
  (->RuntimeContext nil {}))

(defn runtime-context [module-host module-specs]
  (when-not (and (map? module-specs)
                 (every? vector? (keys module-specs)))
    (throw (ex-info "Module Runtime Context has an invalid exact inventory"
                    {:error/type :module/runtime-context})))
  (->RuntimeContext module-host module-specs))

(defn assert-runtime-context! [context]
  (when-not (instance? RuntimeContext context)
    (throw (ex-info "A validated runtime-only Module Context is required"
                    {:error/type :module/runtime-required})))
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

(defn- state-root-unchecked [state]
  (canonical/content-id :kernel (dissoc state :kernel/root)))

(defn- assert-state-grammar! [context version state]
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
          (assert-runtime-context! context)
          (throw (ex-info "Non-empty module persistence begins in KS22"
                          {:error/type :module/persistence-not-enabled})))))
    state))

(defn assert-state-for-schema! [context version state]
  (assert-state-grammar! context version state)
  (let [root (:kernel/root state)]
    (when-not (or (nil? root)
                  (and (string? root) (= root (state-root-unchecked state))))
      (throw (ex-info "Checkpoint State root is invalid for its schema"
                      {:error/type :checkpoint/state-root
                       :schema/version version}))))
  state)

(defn state-root-for-schema [version state]
  (assert-state-grammar! nil version state)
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
        (assert-state-for-schema! (empty-runtime-context) 4 state)
        (when (seq (:kernel/modules state))
          (throw (ex-info "A legacy anchor cannot follow non-empty module State"
                          {:error/type
                           :checkpoint/legacy-anchor-after-modules})))
        (let [projected (dissoc state :kernel/modules)
              projected (assoc projected :kernel/root nil)]
          (assoc projected :kernel/root
                 (state-root-for-schema legacy-schema-version projected))))))
