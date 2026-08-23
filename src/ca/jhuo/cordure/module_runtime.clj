(ns ca.jhuo.cordure.module-runtime
  "Strict, inert ModuleSpec and local-only host experiment. No function, Var,
   registry or handler result is durable, and this namespace has no Kernel
   State mutation API. Handlers are trusted in-process code: the validators
   constrain their returned data, but do not sandbox I/O or other side effects."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [clojure.set :as set]))

(def module-spec-schema 1)

(def module-spec-keys
  #{:module-spec/schema :module/spec-id :module/id :module/version
    :state-schema :initial-state :command-schemas :reply-schemas
    :event-schemas :subscriptions :capabilities :handlers :migrations})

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
  (exact-map! spec module-spec-keys :module/spec-grammar)
  (when-not (and (= module-spec-schema (:module-spec/schema spec))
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
  (assert-schema-map! (:event-schemas spec) :events)
  (when-not (= (set (keys (:command-schemas spec)))
               (set (keys (:reply-schemas spec))))
    (reject! "Every Module command requires an exact reply schema"
             {:error/type :module/reply-schema-closure}))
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

(defrecord HostRegistry [handlers schemas])
(defrecord InertHost [registry specs])

(declare assert-schema! assert-local-state!)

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

(defn inert-host
  "Binds an immutable registry to an exact, already-validated ModuleSpec set."
  [registry specs]
  (when-not (and (instance? HostRegistry registry) (vector? specs))
    (reject! "Inert Host requires a HostRegistry and strict spec vector"
             {:error/type :module/host-grammar}))
  (doseq [spec specs]
    (assert-module-spec! spec)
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

(defn- handler [registry descriptor]
  (or (get (:handlers registry)
           [(:registry/key descriptor) (:registry/version descriptor)])
      (reject! "Host registry lacks the exact handler version"
               {:error/type :module/handler-missing
                :registry/key (:registry/key descriptor)
                :registry/version (:registry/version descriptor)})))

(defn- assert-schema! [registry schema-id value subject]
  (let [validator (or (get (:schemas registry) schema-id)
                      (reject! "Host registry lacks an exact schema validator"
                               {:error/type :module/schema-missing
                                :schema/id schema-id :subject subject}))]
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

(defn invoke-decision
  "Low-level KS20 contract probe over an explicitly supplied registry and spec.
   It does not prove that a durable caller resolved an installed exact version;
   KS21/KS22 ingress must obtain that pair through InertHost first."
  [registry spec local-state authority-view command]
  (assert-module-spec! spec)
  (assert-local-state! local-state)
  (assert-schema! registry (:state-schema spec) local-state :local-state)
  (canonical/assert-strict-edn! authority-view :module-authority-view)
  (canonical/assert-strict-edn! command :module-command)
  (exact-map! command module-command-keys :module/command-grammar)
  (let [command-type (:module/command-type command)
        command-schema (get (:command-schemas spec) command-type)]
    (when-not command-schema
      (reject! "Module command is outside the closed alphabet"
               {:error/type :module/command-unknown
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
      (assert-schema! registry (get (:reply-schemas spec) command-type)
                      (:reply decision) :reply)
      decision)))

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
