(ns ca.jhuo.cordure.module-runtime
  "Strict, inert ModuleSpec and local-only host experiment. No function, Var,
   registry or handler result is durable, and this namespace has no Kernel
   State mutation API. Handlers are trusted in-process code: the validators
   constrain their returned data, but do not sandbox I/O or other side effects."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.kernel.event-types :as kernel-event-types]
            [clojure.set :as set]))

(def current-module-spec-schema 3)

(def module-spec-keys
  #{:module-spec/schema :module/spec-id :module/id :module/version
    :state-schema :initial-state :command-schemas :reply-schemas
    :control-schemas :control-reply-schemas
    :event-schemas :subscriptions :capabilities :handlers :migrations})

(def host-control-command-types
  #{:module/trusted-signal
    :module/receipt-delivery
    :module/lifecycle-notification
    :module/obligation-timeout})

(def handler-kinds
  #{:decide :evolve :invariants :obligations :observable})

(def handler-descriptor-keys
  #{:registry/key :registry/version})

(def module-command-keys
  #{:module/command-type :module/payload})

(def module-event-keys
  #{:module/event-type :module/payload})

(def module-decision-keys
  #{:module/events :kernel/requests :reply})

(def kernel-request-keys
  #{:request/type :correlation/key :payload})

(def instance-preimage-keys
  #{:module/spec-id :catalog/id :catalog-runtime/id :generation/id
    :activation/id :module/instance-key})

(def module-ref-keys
  #{:module/id :module/version :module/spec-id})

(def module-record-keys
  #{:module/instance-id :module/spec-id :module/id :module/version
    :catalog/id :catalog-runtime/id :generation/id :activation/id
    :module/instance-key :grant/id :fence :module/status :module/state})

(def module-record-transfer-key :module/transfer-manifest)

(def transfer-manifest-keys
  #{:transfer/version :source/module-instance-id :target/module-instance-id
    :obligation-ids :control-contracts})

(def control-contract-keys #{:command-schema :reply-schema})

(def live-authority-control-types
  #{:module/trusted-signal :module/receipt-delivery})

(def module-statuses #{:active :manual-reconciliation :retired})

(def ^:private forbidden-local-state-keys
  #{:kernel/root :journal/offset :catalog-trust-root :trusted-catalogs
    :generations :activations :intents :receipts :leases :borrowers
    :request-tombstones :event-tombstones})

(defn- reject! [message data]
  (throw (ex-info message data)))

(defn- exact-map! [value keys error-type]
  (when-not (and (map? value) (= keys (set (clojure.core/keys value))))
    (reject! "Value is outside its exact Module grammar"
             {:error/type error-type :expected/keys keys
              :actual/keys (when (map? value)
                             (set (clojure.core/keys value)))}))
  value)

(defn- assert-schema-map! [schemas subject]
  (when-not (and (map? schemas)
                 (every? keyword? (keys schemas))
                 (every? keyword? (vals schemas)))
    (reject! "Module schema inventory must map keyword operations to keyword schemas"
             {:error/type :module/schema-inventory :subject subject}))
  schemas)

(defn- assert-handler-descriptor! [descriptor subject]
  (exact-map! descriptor handler-descriptor-keys
              :module/handler-descriptor)
  (when-not (and (qualified-symbol? (:registry/key descriptor))
                 (pos-int? (:registry/version descriptor)))
    (reject! "Module handler descriptor is not exactly versioned"
             {:error/type :module/handler-descriptor :subject subject}))
  descriptor)

(defn module-spec-id [spec]
  (canonical/content-id :module-spec (dissoc spec :module/spec-id)))

(defn assert-module-spec!
  [spec]
  (canonical/assert-strict-edn! spec :module-spec)
  (let [schema (:module-spec/schema spec)]
    (when-not (= current-module-spec-schema schema)
      (reject! "ModuleSpec schema is unsupported"
               {:error/type :module/spec-schema-unsupported
                :module-spec/schema schema}))
    (exact-map! spec module-spec-keys :module/spec-grammar))
  (when-not (and (= current-module-spec-schema (:module-spec/schema spec))
                 (keyword? (:module/id spec))
                 (pos-int? (:module/version spec))
                 (keyword? (:state-schema spec))
                 (map? (:initial-state spec))
                 (set? (:subscriptions spec))
                 (every? keyword? (:subscriptions spec))
                 (set? (:capabilities spec))
                 (every? keyword? (:capabilities spec))
                 (= handler-kinds (set (keys (:handlers spec))))
                 (= (:module/spec-id spec) (module-spec-id spec)))
    (reject! "ModuleSpec identity or scalar grammar is invalid"
             {:error/type :module/spec-invalid
              :module/id (:module/id spec)
              :module/version (:module/version spec)}))
  (assert-schema-map! (:command-schemas spec) :commands)
  (assert-schema-map! (:reply-schemas spec) :replies)
  (assert-schema-map! (:control-schemas spec) :controls)
  (assert-schema-map! (:control-reply-schemas spec) :control-replies)
  (assert-schema-map! (:event-schemas spec) :events)
  (when-not (set/subset? (:subscriptions spec)
                         kernel-event-types/lifecycle-subscription-types)
    (reject! "Module lifecycle subscription is outside the Core allowlist"
             {:error/type :module/subscription-unknown
              :subscriptions (:subscriptions spec)
              :allowed kernel-event-types/lifecycle-subscription-types}))
  (when-not (= (set (keys (:command-schemas spec)))
               (set (keys (:reply-schemas spec))))
    (reject! "Every Module command requires an exact reply schema"
             {:error/type :module/reply-schema-closure}))
  (when-not (= (set (keys (:control-schemas spec)))
               (set (keys (:control-reply-schemas spec))))
    (reject! "Every Host control requires an exact reply schema"
             {:error/type :module/control-reply-schema-closure}))
  (when-not (and (set/subset? (set (keys (:control-schemas spec)))
                              host-control-command-types)
                 (empty? (set/intersection
                          (set (keys (:command-schemas spec)))
                          host-control-command-types)))
    (reject! "Public commands and Host controls require disjoint alphabets"
             {:error/type :module/command-control-alphabet}))
  (when-not (contains? (:control-schemas spec) :module/obligation-timeout)
    (reject! "ModuleSpec requires an executable finite-exit control"
             {:error/type :module/obligation-timeout-contract
              :module/id (:module/id spec)
              :module/version (:module/version spec)}))
  (doseq [[kind descriptor] (:handlers spec)]
    (assert-handler-descriptor! descriptor kind))
  (when-not (and (map? (:migrations spec))
                 (every?
                  (fn [[[from to] descriptor]]
                    (and (pos-int? from) (pos-int? to) (= to (inc from))
                         (try
                           (assert-handler-descriptor! descriptor [from to])
                           true
                           (catch clojure.lang.ExceptionInfo _ false))))
                  (:migrations spec)))
    (reject! "Module migrations must be adjacent and exactly versioned"
             {:error/type :module/migration-grammar}))
  spec)

(defn with-module-spec-id [spec]
  (assert-module-spec!
   (assoc spec :module/spec-id (module-spec-id spec))))

(defn module-instance-id [preimage]
  (canonical/assert-strict-edn! preimage :module-instance-preimage)
  (exact-map! preimage instance-preimage-keys
              :module/instance-preimage)
  (when-not (and (canonical/content-id? :module-spec
                                        (:module/spec-id preimage))
                 (every? some? (vals preimage)))
    (reject! "Module instance identity is not fully pinned"
             {:error/type :module/instance-preimage}))
  (canonical/content-id :module-instance preimage))

(declare assert-schema! assert-local-state! handler)

(defn module-ref
  "Returns the exact installed identity carried by a ModuleRecord."
  [record]
  (select-keys record module-ref-keys))

(defn assert-transfer-manifest!
  "Checks the durable, Core-validated authority transfer envelope. Handler
   behavior is not inferred here: admission constructs this value only after
   checking control-schema continuity and obligation preservation."
  [manifest]
  (canonical/assert-strict-edn! manifest :module-transfer-manifest)
  (exact-map! manifest transfer-manifest-keys
              :module/transfer-manifest-grammar)
  (let [contracts (:control-contracts manifest)]
    (when-not
     (and (= 1 (:transfer/version manifest))
          (canonical/content-id? :module-instance
                                 (:source/module-instance-id manifest))
          (canonical/content-id? :module-instance
                                 (:target/module-instance-id manifest))
          (vector? (:obligation-ids manifest))
          (= (count (:obligation-ids manifest))
             (count (set (:obligation-ids manifest))))
          (every? some? (:obligation-ids manifest))
          (map? contracts)
          (set/subset? (set (keys contracts)) live-authority-control-types)
          (every?
           (fn [[control contract]]
             (and (contains? live-authority-control-types control)
                  (map? contract)
                  (= control-contract-keys (set (keys contract)))
                  (keyword? (:command-schema contract))
                  (keyword? (:reply-schema contract))))
           contracts))
      (reject! "Module transfer manifest is invalid"
               {:error/type :module/transfer-manifest-invalid})))
  manifest)

(defn assert-module-record!
  "Checks the durable, domain-neutral ModuleRecord envelope. Handler-specific
   state validation is deliberately separate and requires an installed Host."
  [record]
  (canonical/assert-strict-edn! record :module-record)
  (let [actual-keys (set (keys record))
        transfer? (contains? record module-record-transfer-key)]
    (when-not (= (cond-> module-record-keys transfer?
                   (conj module-record-transfer-key))
                 actual-keys)
      (reject! "Value is outside its exact Module grammar"
               {:error/type :module/record-grammar
                :expected/keys (cond-> module-record-keys transfer?
                                 (conj module-record-transfer-key))
                :actual/keys actual-keys})))
  (let [preimage (select-keys record instance-preimage-keys)
        transfer-present? (contains? record module-record-transfer-key)
        transfer (:module/transfer-manifest record)]
    (when transfer
      (assert-transfer-manifest! transfer))
    (when-not (and (keyword? (:module/id record))
                   (pos-int? (:module/version record))
                   (canonical/content-id? :module-spec
                                           (:module/spec-id record))
                   (canonical/content-id? :module-instance
                                           (:module/instance-id record))
                   (= (:module/instance-id record)
                      (module-instance-id preimage))
                   (contains? module-statuses (:module/status record))
                   (nat-int? (:fence record))
                   (some? (:grant/id record))
                   (or (not transfer-present?)
                       (and (= :retired (:module/status record))
                            (some? transfer)
                            (= (:module/instance-id record)
                               (:source/module-instance-id transfer)))))
      (reject! "ModuleRecord identity or scalar grammar is invalid"
               {:error/type :module/record-invalid
                :module/instance-id (:module/instance-id record)})))
  (assert-local-state! (:module/state record))
  record)

(defrecord HostRegistry [handlers schemas])
(defrecord InertHost [registry specs])

(defn- assert-handler-var! [handler-var]
  (let [metadata (meta handler-var)
        registry-key (:cordure/registry-key metadata)
        version (:cordure/registry-version metadata)]
    (when-not (and (var? handler-var) (ifn? @handler-var)
                   (qualified-symbol? registry-key) (pos-int? version))
      (reject! "Host handler Var lacks callable, versioned registry metadata"
               {:error/type :module/registry-handler-metadata
                :var (some-> handler-var meta :name)}))
    [[registry-key version] @handler-var]))

(defn- assert-schema-var! [[schema-id schema-var]]
  (when-not (and (keyword? schema-id) (var? schema-var) (ifn? @schema-var)
                 (= schema-id (:cordure/schema-id (meta schema-var))))
    (reject! "Schema Var is not pinned to its schema identity"
             {:error/type :module/registry-schema-metadata
              :schema/id schema-id}))
  [schema-id @schema-var])

(defn host-registry
  "Constructs an immutable host-only registry. Inputs are Vars so metadata can
   close key/version identity without loading namespaces from durable data."
  [{:keys [handlers schemas] :as bundle}]
  (when-not (= #{:handlers :schemas} (set (keys bundle)))
    (reject! "Host registry bundle has extra or missing fields"
             {:error/type :module/registry-grammar}))
  (when-not (and (vector? handlers) (map? schemas))
    (reject! "Host registry inventories have invalid host shapes"
             {:error/type :module/registry-grammar}))
  (let [handler-entries (mapv assert-handler-var! handlers)
        handler-map (into {} handler-entries)
        schema-map (into {} (map assert-schema-var! schemas))]
    (when-not (= (count handler-entries) (count handler-map))
      (reject! "Host registry repeats a handler key/version"
               {:error/type :module/registry-duplicate}))
    (->HostRegistry handler-map schema-map)))

(defn- require-schema!
  [registry schema-id subject]
  (or (get (:schemas registry) schema-id)
      (reject! "Host registry lacks an exact schema validator"
               {:error/type :module/schema-missing
                :schema/id schema-id :subject subject})))

(defn- assert-spec-bundle!
  "Resolves every handler, migration, and schema descriptor without executing
   business handlers. This is safe to call both while constructing a Host and
   immediately before an install write."
  [registry spec]
  (doseq [[kind descriptor] (:handlers spec)]
    (handler registry descriptor)
    (when-not (contains? handler-kinds kind)
      (reject! "ModuleSpec contains an unknown handler kind"
               {:error/type :module/handler-kind :kind kind})))
  (doseq [[edge descriptor] (:migrations spec)]
    (handler registry descriptor)
    (when-not (and (vector? edge) (= 2 (count edge)))
      (reject! "Module migration edge is invalid"
               {:error/type :module/migration-grammar :edge edge})))
  (doseq [[subject schema-id]
          (concat [[:state (:state-schema spec)]]
                  (map (fn [[operation id]] [[:command operation] id])
                       (:command-schemas spec))
                  (map (fn [[operation id]] [[:reply operation] id])
                       (:reply-schemas spec))
                  (map (fn [[operation id]] [[:control operation] id])
                       (:control-schemas spec))
                  (map (fn [[operation id]] [[:control-reply operation] id])
                       (:control-reply-schemas spec))
                  (map (fn [[event-type id]] [[:event event-type] id])
                       (:event-schemas spec)))]
    (require-schema! registry schema-id subject))
  spec)

(defn inert-host
  "Binds an immutable registry to an exact, already-validated ModuleSpec set."
  [registry specs]
  (when-not (and (instance? HostRegistry registry) (vector? specs))
    (reject! "Inert Host requires a HostRegistry and strict spec vector"
             {:error/type :module/host-grammar}))
  (doseq [spec specs]
    (assert-module-spec! spec)
    (assert-spec-bundle! registry spec)
    (assert-local-state! (:initial-state spec))
    (assert-schema! registry (:state-schema spec) (:initial-state spec)
                    :initial-state))
  (let [entries (mapv (fn [spec]
                        [[(:module/id spec) (:module/version spec)
                          (:module/spec-id spec)]
                         spec])
                      specs)
        inventory (into {} entries)]
    (when-not (= (count entries) (count inventory))
      (reject! "Inert Host repeats a Module identity"
               {:error/type :module/host-duplicate}))
    (->InertHost registry inventory)))

(defn resolve-module-spec [host module-ref]
  (canonical/assert-strict-edn! module-ref :module-ref)
  (exact-map! module-ref module-ref-keys :module/ref-grammar)
  (or (get (:specs host) [(:module/id module-ref)
                          (:module/version module-ref)
                          (:module/spec-id module-ref)])
      (reject! "Inert Host lacks the exact Module id/spec/version"
               {:error/type :module/spec-missing
                :module/ref module-ref})))

(defn assert-installed-record!
  "Resolves a ModuleRecord's exact id/spec/version through InertHost and then
   validates its local state against that installed schema."
  [host record]
  (assert-module-record! record)
  (let [spec (resolve-module-spec host (module-ref record))]
    (assert-spec-bundle! (:registry host) spec)
    (assert-schema! (:registry host) (:state-schema spec)
                    (:module/state record) :module-record-state))
  record)

(defn- handler [registry descriptor]
  (or (get (:handlers registry)
           [(:registry/key descriptor) (:registry/version descriptor)])
      (reject! "Host registry lacks the exact handler version"
               {:error/type :module/handler-missing
                :registry/key (:registry/key descriptor)
                :registry/version (:registry/version descriptor)})))

(defn- assert-schema! [registry schema-id value subject]
  (let [validator (require-schema! registry schema-id subject)]
    (when-not (true? (validator value))
      (reject! "Module value fails its declared schema"
               {:error/type :module/schema-invalid
                :schema/id schema-id :subject subject})))
  value)

(defn- deterministic-call [implementation args subject]
  ;; This probe establishes output repeatability for two adjacent calls only.
  ;; It is not a purity, I/O isolation, or side-effect-freedom proof.
  (let [first-result (apply implementation args)
        second-result (apply implementation args)]
    (when-not (= first-result second-result)
      (reject! "Module handler is observably non-deterministic"
               {:error/type :module/non-deterministic :subject subject}))
    first-result))

(defn- assert-local-state! [state]
  (canonical/assert-strict-edn! state :module-local-state)
  (when (and (map? state)
             (seq (set/intersection forbidden-local-state-keys
                                    (set (keys state)))))
    (reject! "Module handler returned a complete or core-owned State"
             {:error/type :module/core-state-returned
              :forbidden/keys
              (set/intersection forbidden-local-state-keys
                                (set (keys state)))}))
  state)

(defn- assert-module-event! [registry spec event]
  (canonical/assert-strict-edn! event :module-event)
  (exact-map! event module-event-keys :module/event-grammar)
  (let [event-type (:module/event-type event)
        schema-id (get (:event-schemas spec) event-type)]
    (when-not schema-id
      (reject! "Module event is outside the closed alphabet"
               {:error/type :module/event-unknown
                :module/event-type event-type}))
    (assert-schema! registry schema-id (:module/payload event) :event))
  event)

(defn- assert-kernel-request! [spec request]
  (exact-map! request kernel-request-keys :module/kernel-request-grammar)
  ;; KS20 checks only that the ModuleSpec declared the request type. A platform
  ;; allowlist and authority mediation belong to the KS22 host-to-core seam.
  (when-not (contains? (:capabilities spec) (:request/type request))
    (reject! "Module requested an undeclared Kernel capability"
             {:error/type :module/capability-undeclared
              :request/type (:request/type request)}))
  (canonical/assert-strict-edn! request :module-kernel-request)
  request)

(defn- invoke-decision-with-alphabet
  [registry spec local-state authority-view command schema-key reply-schema-key]
  (assert-module-spec! spec)
  (assert-local-state! local-state)
  (assert-schema! registry (:state-schema spec) local-state :local-state)
  (canonical/assert-strict-edn! authority-view :module-authority-view)
  (canonical/assert-strict-edn! command :module-command)
  (exact-map! command module-command-keys :module/command-grammar)
  (let [command-type (:module/command-type command)
        command-schema (get (schema-key spec) command-type)]
    (when-not command-schema
      (reject! "Module operation is outside its closed alphabet"
               {:error/type (if (= schema-key :command-schemas)
                              :module/command-unknown
                              :module/control-command-unknown)
                :module/command-type command-type}))
    (assert-schema! registry command-schema (:module/payload command) :command)
    (let [decision (deterministic-call
                    (handler registry (get-in spec [:handlers :decide]))
                    [local-state authority-view command] :decide)]
      (canonical/assert-strict-edn! decision :module-decision)
      (exact-map! decision module-decision-keys :module/decision-grammar)
      (when-not (and (vector? (:module/events decision))
                     (vector? (:kernel/requests decision)))
        (reject! "ModuleDecision collections must be strict vectors"
                 {:error/type :module/decision-grammar}))
      (doseq [event (:module/events decision)]
        (assert-module-event! registry spec event))
      (doseq [request (:kernel/requests decision)]
        (assert-kernel-request! spec request))
      (assert-schema! registry (get (reply-schema-key spec) command-type)
                      (:reply decision) :reply)
      decision)))

(defn invoke-decision
  "Low-level KS20 contract probe over an explicitly supplied registry and spec.
   It does not prove that a durable caller resolved an installed exact version;
   KS21/KS22 ingress must obtain that pair through InertHost first."
  [registry spec local-state authority-view command]
  (when (contains? host-control-command-types (:module/command-type command))
    (reject! "Host control operation is forbidden at the public Module boundary"
             {:error/type :module/control-command-forbidden
              :module/command-type (:module/command-type command)}))
  (invoke-decision-with-alphabet registry spec local-state authority-view command
                                 :command-schemas :reply-schemas))

(defn- invoke-control-decision
  [registry spec local-state authority-view command]
  (let [command-type (:module/command-type command)]
    (when-not (contains? host-control-command-types command-type)
      (reject! "Operation is not reserved for Host control"
               {:error/type :module/control-command-unknown
                :module/command-type command-type}))
    (invoke-decision-with-alphabet registry spec local-state authority-view
                                   command :control-schemas
                                   :control-reply-schemas)))

(defn evolve-local
  [registry spec local-state event]
  (assert-module-spec! spec)
  (assert-local-state! local-state)
  (assert-schema! registry (:state-schema spec) local-state :local-state)
  (assert-module-event! registry spec event)
  (let [next-state (-> (deterministic-call
                        (handler registry (get-in spec [:handlers :evolve]))
                        [local-state event] :evolve)
                       assert-local-state!)]
    (assert-schema! registry (:state-schema spec) next-state :local-state)
    next-state))

(defn invoke-projection
  [registry spec kind local-state authority-view]
  (when-not (contains? #{:invariants :obligations :observable} kind)
    (reject! "Unknown Module projection"
             {:error/type :module/projection-kind :kind kind}))
  (assert-module-spec! spec)
  (assert-local-state! local-state)
  (assert-schema! registry (:state-schema spec) local-state :local-state)
  (canonical/assert-strict-edn! authority-view :module-authority-view)
  (let [result (deterministic-call
                (handler registry (get-in spec [:handlers kind]))
                [local-state authority-view] kind)]
    (canonical/assert-strict-edn! result :module-projection)
    result))

(defn decide-installed
  "Persistent-path entrypoint: resolves the exact installed spec internally."
  [host module-ref local-state authority-view command]
  (let [spec (resolve-module-spec host module-ref)]
    (invoke-decision (:registry host) spec local-state authority-view command)))

(defn decide-installed-control
  "Host-only entrypoint for the three reserved control operations. The exact
   installed spec is resolved before the private control alphabet is used."
  [host module-ref local-state authority-view command]
  (let [spec (resolve-module-spec host module-ref)]
    (invoke-control-decision (:registry host) spec local-state authority-view
                             command)))

(defn installed-initial-state
  "Returns validated initial local state only after exact Host resolution."
  [host module-ref]
  (let [spec (resolve-module-spec host module-ref)]
    (assert-spec-bundle! (:registry host) spec)
    (:initial-state spec)))

(defn installed-subscriptions
  "Returns the closed lifecycle subscription set after exact Host resolution."
  [host module-ref]
  (:subscriptions (resolve-module-spec host module-ref)))

(defn evolve-installed
  "Persistent-path entrypoint: evolves only under an exact installed spec."
  [host module-ref local-state event]
  (let [spec (resolve-module-spec host module-ref)]
    (evolve-local (:registry host) spec local-state event)))

(defn project-installed
  "Persistent-path entrypoint for invariant, obligation and observable views."
  [host module-ref kind local-state authority-view]
  (let [spec (resolve-module-spec host module-ref)]
    (invoke-projection (:registry host) spec kind local-state authority-view)))

(defn migrate-installed
  "Runs one adjacent migration pinned by exact source and target Host specs."
  [host from-ref to-ref local-state]
  (let [from-spec (resolve-module-spec host from-ref)
        to-spec (resolve-module-spec host to-ref)
        from-version (:module/version from-spec)
        to-version (:module/version to-spec)]
    (when-not (and (= (:module/id from-spec) (:module/id to-spec))
                   (= to-version (inc from-version)))
      (reject! "Module migration must join adjacent versions of one module"
               {:error/type :module/migration-edge
                :from from-ref :to to-ref}))
    (assert-local-state! local-state)
    (assert-schema! (:registry host) (:state-schema from-spec)
                    local-state :migration-source)
    (let [descriptor (or (get (:migrations to-spec)
                              [from-version to-version])
                         (reject! "Installed target spec lacks migration edge"
                                  {:error/type :module/migration-missing
                                   :from from-version :to to-version}))
          next-state (-> (deterministic-call
                          (handler (:registry host) descriptor)
                          [local-state] :migration)
                         assert-local-state!)]
      (assert-schema! (:registry host) (:state-schema to-spec)
                      next-state :migration-target)
      next-state)))
