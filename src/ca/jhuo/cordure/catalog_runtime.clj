(ns ca.jhuo.cordure.catalog-runtime
  "Immutable Catalog interpretation shared by build, local SCI, Candidate Worker,
   and recovery. Host functions remain in trusted Vars named by stable keys."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.module-runtime :as module-runtime]))

(def artifact-version 1)
(def module-artifact-version 2)

(def adapter-contract-version 1)

(def ^:private adapter-contract-keys
  #{:adapter-contract/version :adapter :operation :recovery/type
    :handler :handler/version})

(defn assert-adapter-contracts!
  "Validates the exact data grammar used by Build and Receipt admission. The
   map key is redundant on purpose: it prevents a Catalog entry from being
   reindexed under a different Adapter/operation/recovery subject."
  [contracts]
  (when-not (map? contracts)
    (throw (ex-info "Catalog adapter contracts must be a strict map"
                    {:error/type :catalog/adapter-contracts})))
  (doseq [[contract-key contract] contracts]
    (when-not (and (vector? contract-key) (= 3 (count contract-key))
                   (= adapter-contract-keys (set (keys contract)))
                   (= adapter-contract-version
                      (:adapter-contract/version contract))
                   (= contract-key [(:adapter contract) (:operation contract)
                                    (:recovery/type contract)])
                   (keyword? (:adapter contract))
                   (keyword? (:operation contract))
                   (keyword? (:recovery/type contract))
                   (keyword? (:handler contract))
                   (pos-int? (:handler/version contract)))
      (throw (ex-info "Catalog adapter contract is outside its exact versioned grammar"
                      {:error/type :catalog/adapter-contract
                       :contract/key contract-key}))))
  contracts)

(declare assert-runtime-artifact!)

(def ^:private artifact-v1-keys
  #{:catalog-runtime/version :catalog-runtime/id :catalog/id
    :compiler/version :canonicalizer/version :symbols :candidate-policies
    :adapter-contracts :recovery-handlers})

(def ^:private artifact-v2-keys
  (conj artifact-v1-keys :module-specs))

(defn- module-spec-inventory [catalog]
  (when (contains? catalog :module-specs)
    (let [specs (:module-specs catalog)]
      (when-not (and (vector? specs) (seq specs))
        (throw (ex-info "Catalog ModuleSpecs must be a non-empty strict vector"
                        {:error/type :catalog/module-specs})))
      (doseq [spec specs] (module-runtime/assert-module-spec! spec))
      (let [inventory (into (sorted-map)
                            (map (juxt :module/spec-id identity)) specs)]
        (when-not (= (count specs) (count inventory))
          (throw (ex-info "Catalog repeats a ModuleSpec identity"
                          {:error/type :catalog/module-spec-duplicate})))
        inventory))))

(defn adapter-contract
  [artifact adapter operation recovery-type]
  (assert-runtime-artifact! artifact)
  (or (get (:adapter-contracts artifact)
           [adapter operation recovery-type])
      (throw (ex-info "Catalog Runtime lacks the exact Adapter recovery contract"
                      {:error/type :catalog/adapter-contract-missing
                       :adapter adapter :operation operation
                       :recovery/type recovery-type}))))

(defn runtime-artifact
  [catalog]
  (let [_ (assert-adapter-contracts! (:adapter-contracts catalog))
        module-specs (module-spec-inventory catalog)
        catalog-id (canonical/content-id :catalog
                                         (dissoc catalog :catalog/id))
        _ (when (and (contains? catalog :catalog/id)
                     (not= catalog-id (:catalog/id catalog)))
            (throw (ex-info "Declared Catalog id does not match canonical content"
                            {:error/type :catalog/id-mismatch
                             :expected catalog-id
                             :actual (:catalog/id catalog)})))
        symbols
        (into (sorted-map)
              (keep (fn [[alias definition]]
                      (let [definition (if (map? definition)
                                         definition {:symbol definition})
                            symbol (:symbol definition)]
                        (when (symbol? symbol)
                          (let [runtime-key (or (:runtime/key definition)
                                                (:registry/key definition))
                                version (or (:version definition)
                                            (:runtime/version definition))]
                            (when-not (and (symbol? runtime-key)
                                           (qualified-symbol? runtime-key))
                              (throw (ex-info
                                      "Catalog symbol lacks a qualified runtime registry key"
                                      {:error/type :catalog/runtime-key-missing
                                       :alias alias :symbol symbol})))
                            (when-not (pos-int? version)
                              (throw (ex-info
                                      "Catalog runtime symbol lacks a positive version"
                                      {:error/type :catalog/runtime-version
                                       :alias alias :symbol symbol
                                       :version version})))
                            [symbol {:alias alias :symbol symbol
                                     :runtime/key runtime-key
                                     :runtime/version version
                                     :contract (:contract definition)}])))))
              (:symbols catalog))
        semantic (cond->
                  {:catalog-runtime/version (if module-specs
                                              module-artifact-version
                                              artifact-version)
                  :catalog/id catalog-id
                  :compiler/version (:compiler/version catalog)
                  :canonicalizer/version canonical/canonicalizer-version
                  :symbols symbols
                  :candidate-policies (:candidate-policies catalog)
                  :adapter-contracts (:adapter-contracts catalog)
                  :recovery-handlers (:recovery-handlers catalog)}
                   module-specs (assoc :module-specs module-specs))]
    (canonical/assert-edn! semantic :catalog-runtime-artifact)
    (canonical/with-content-id :catalog-runtime :catalog-runtime/id semantic)))

(defn assert-runtime-artifact!
  [artifact]
  (canonical/assert-edn! artifact :catalog-runtime-artifact)
  (canonical/assert-content-id! :catalog-runtime :catalog-runtime/id artifact)
  (let [version (:catalog-runtime/version artifact)
        expected-keys (case version
                        1 artifact-v1-keys
                        2 artifact-v2-keys
                        nil)]
    (when-not expected-keys
      (throw (ex-info "Unsupported Catalog Runtime Artifact version"
                      {:error/type :catalog/runtime-artifact-version
                       :expected #{artifact-version module-artifact-version}
                       :actual version})))
    (when-not (= expected-keys (set (keys artifact)))
      (throw (ex-info "Catalog Runtime Artifact has an inexact envelope"
                      {:error/type :catalog/runtime-artifact-grammar
                       :version version})))
    (when (= module-artifact-version version)
      (when-not (and (map? (:module-specs artifact))
                     (seq (:module-specs artifact)))
        (throw (ex-info "Module Artifact lacks its ModuleSpec inventory"
                        {:error/type :catalog/module-specs})))
      (doseq [[spec-id spec] (:module-specs artifact)]
        (module-runtime/assert-module-spec! spec)
        (when-not (= spec-id (:module/spec-id spec))
          (throw (ex-info "ModuleSpec was reindexed under another identity"
                          {:error/type :catalog/module-spec-reindexed})))))
    (when (and (= artifact-version version)
               (contains? artifact :module-specs))
      (throw (ex-info "Artifact v1 cannot carry Kernel modules"
                      {:error/type :catalog/module-specs-in-v1}))))
  (when-not (= canonical/canonicalizer-version
               (:canonicalizer/version artifact))
    (throw (ex-info "Catalog Runtime canonicalizer version mismatch"
                    {:error/type :catalog/canonicalizer-version
                     :expected canonical/canonicalizer-version
                     :actual (:canonicalizer/version artifact)})))
  (assert-adapter-contracts! (:adapter-contracts artifact))
  artifact)

(defn resolve-runtime-namespaces
  "Resolves only the trusted Vars named by a verified artifact and checks the
   implementation version recorded in Var metadata."
  [artifact]
  (assert-runtime-artifact! artifact)
  (reduce-kv
   (fn [namespaces runtime-symbol descriptor]
     (let [runtime-key (:runtime/key descriptor)
           implementation
           (try
             (requiring-resolve runtime-key)
             (catch Exception error
               (throw (ex-info "Catalog runtime implementation is unavailable"
                               {:error/type :catalog/runtime-implementation-missing
                                :symbol runtime-symbol :runtime/key runtime-key}
                               error))))
           declared-version (:runtime/version descriptor)
           actual-version (:cordure/runtime-version (meta implementation))]
       (when-not (and implementation (ifn? @implementation))
         (throw (ex-info "Catalog runtime implementation is not callable"
                         {:error/type :catalog/runtime-implementation-invalid
                          :symbol runtime-symbol :runtime/key runtime-key})))
       (when-not (= declared-version actual-version)
         (throw (ex-info "Catalog runtime implementation version mismatch"
                         {:error/type :catalog/runtime-implementation-version
                          :symbol runtime-symbol :runtime/key runtime-key
                          :expected declared-version :actual actual-version})))
       (assoc-in namespaces [(clojure.core/symbol
                              (namespace runtime-symbol))
                             (clojure.core/symbol
                              (name runtime-symbol))]
                 @implementation)))
   {} (:symbols artifact)))

(defn assert-build-runtime!
  [build]
  (let [catalog (:catalog build)
        artifact (:catalog-runtime build)
        expected-catalog-id
        (canonical/content-id :catalog (dissoc catalog :catalog/id))
        expected-artifact (runtime-artifact catalog)]
    (canonical/assert-edn! catalog :catalog-preimage)
    (when-not (= expected-catalog-id (:catalog/id catalog))
      (throw (ex-info "Build Catalog preimage does not match its identity"
                      {:error/type :catalog/build-preimage-mismatch
                       :expected expected-catalog-id
                       :actual (:catalog/id catalog)})))
    (assert-runtime-artifact! artifact)
    (when-not (= expected-artifact artifact)
      (throw (ex-info "Runtime Artifact is not derived from the Build Catalog preimage"
                      {:error/type :catalog/runtime-artifact-forged
                       :expected (:catalog-runtime/id expected-artifact)
                       :actual (:catalog-runtime/id artifact)})))
    (when-not (= (:catalog/id build) (:catalog/id artifact))
      (throw (ex-info "Build and Catalog Runtime identities differ"
                      {:error/type :catalog/runtime-catalog-mismatch
                       :build/catalog (:catalog/id build)
                       :runtime/catalog (:catalog/id artifact)})))
    (when-not (= (:compiler/version build) (:compiler/version artifact))
      (throw (ex-info "Build and Catalog Runtime compiler versions differ"
                      {:error/type :catalog/runtime-compiler-mismatch
                       :build/compiler (:compiler/version build)
                       :runtime/compiler (:compiler/version artifact)})))
    build))

(defn verify-build-runtime!
  "Post-admission host verification. The complete Catalog preimage is checked
   deterministically before already-loaded Vars are resolved; no mutable
   caller-settable attestation or namespace loading participates in trust."
  [build]
  (assert-build-runtime! build)
  (doseq [[runtime-symbol descriptor] (get-in build [:catalog-runtime :symbols])]
    (let [runtime-key (:runtime/key descriptor)
          implementation (when-let [runtime-ns
                                    (find-ns (symbol (namespace runtime-key)))]
                           (ns-resolve runtime-ns
                                       (symbol (name runtime-key))))
          declared-version (:runtime/version descriptor)
          actual-version (:cordure/runtime-version (meta implementation))]
      (when-not implementation
        (throw (ex-info "Catalog runtime implementation was not loaded by the trusted build phase"
                        {:error/type :catalog/runtime-implementation-untrusted
                         :symbol runtime-symbol :runtime/key runtime-key})))
      (when-not (and (ifn? @implementation)
                     (= declared-version actual-version))
        (throw (ex-info "Loaded Catalog implementation does not match its descriptor"
                        {:error/type :catalog/runtime-implementation-version
                         :symbol runtime-symbol :runtime/key runtime-key
                         :expected declared-version :actual actual-version})))))
  build)
