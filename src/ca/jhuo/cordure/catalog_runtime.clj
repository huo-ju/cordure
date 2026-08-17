(ns ca.jhuo.cordure.catalog-runtime
  "Immutable Catalog interpretation shared by build, local SCI, Candidate Worker,
   and recovery. Host functions remain in trusted Vars named by stable keys."
  (:require [ca.jhuo.cordure.canonical :as canonical]))

(def artifact-version 1)

(defn runtime-artifact
  [catalog]
  (let [catalog-id (or (:catalog/id catalog)
                       (canonical/content-id :catalog
                                             (dissoc catalog :catalog/id)))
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
        semantic {:catalog-runtime/version artifact-version
                  :catalog/id catalog-id
                  :compiler/version (:compiler/version catalog)
                  :canonicalizer/version canonical/canonicalizer-version
                  :symbols symbols
                  :candidate-policies (:candidate-policies catalog)
                  :adapter-contracts (:adapter-contracts catalog)
                  :recovery-handlers (:recovery-handlers catalog)}]
    (canonical/assert-edn! semantic :catalog-runtime-artifact)
    (canonical/with-content-id :catalog-runtime :catalog-runtime/id semantic)))

(defn assert-runtime-artifact!
  [artifact]
  (canonical/assert-edn! artifact :catalog-runtime-artifact)
  (canonical/assert-content-id! :catalog-runtime :catalog-runtime/id artifact)
  (when-not (= artifact-version (:catalog-runtime/version artifact))
    (throw (ex-info "Unsupported Catalog Runtime Artifact version"
                    {:error/type :catalog/runtime-artifact-version
                     :expected artifact-version
                     :actual (:catalog-runtime/version artifact)})))
  (when-not (= canonical/canonicalizer-version
               (:canonicalizer/version artifact))
    (throw (ex-info "Catalog Runtime canonicalizer version mismatch"
                    {:error/type :catalog/canonicalizer-version
                     :expected canonical/canonicalizer-version
                     :actual (:canonicalizer/version artifact)})))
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
  (let [artifact (:catalog-runtime build)]
    (assert-runtime-artifact! artifact)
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
    ;; Resolve eagerly so publication cannot defer a missing implementation to
    ;; the first business invocation.
    (resolve-runtime-namespaces artifact)
    build))
