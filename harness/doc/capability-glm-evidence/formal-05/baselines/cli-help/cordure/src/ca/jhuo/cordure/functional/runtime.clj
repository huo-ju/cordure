(ns ca.jhuo.cordure.functional.runtime
  "Prepare and run immutable RuntimeBundle values.

  A RuntimeBundle pins a Generation, registries, Contributions, and Root in one
  ordinary map. It contains functions and is therefore not an EDN snapshot."
  (:require [ca.jhuo.cordure.functional.compiler :as compiler]
            [ca.jhuo.cordure.functional.evaluator :as evaluator]
            [ca.jhuo.cordure.functional.refold :as refold]))

(def ^:private required-option-keys
  [:program :handler-registry :target-specs :fold-registry :contributions])

(def ^:private required-bundle-keys
  [:generation :handler-registry :target-specs :fold-registry
   :contributions :root])

(defn- invalid! [path reason]
  (throw (ex-info "Invalid RuntimeBundle input"
                  {:error/type :runtime/invalid
                   :path path
                   :reason reason})))

(defn- validate-options! [options]
  (when-not (map? options)
    (invalid! [] :expected-map))
  (doseq [required-key required-option-keys]
    (when-not (contains? options required-key)
      (invalid! [required-key] :missing-key)))
  (when-not (map? (:handler-registry options))
    (invalid! [:handler-registry] :expected-map))
  (when-not (map? (:fold-registry options))
    (invalid! [:fold-registry] :expected-map))
  options)

(defn prepare-runtime
  "Compile and fully preflight one immutable RuntimeBundle.

  Every component handler is resolved without invocation. Refold remains the
  single source of target, fold, Contribution, and Root semantics."
  [options]
  (let [{:keys [program handler-registry target-specs fold-registry contributions]}
        (validate-options! options)
        generation (compiler/compile-program program)
        _ (evaluator/preflight-handler-registry generation handler-registry)
        root (refold/refold target-specs fold-registry contributions)]
    {:generation generation
     :handler-registry handler-registry
     :target-specs target-specs
     :fold-registry fold-registry
     :contributions contributions
     :root root}))

(defn- validate-bundle! [bundle]
  (when-not (map? bundle)
    (invalid! [] :bundle-expected-map))
  (doseq [required-key required-bundle-keys]
    (when-not (contains? bundle required-key)
      (invalid! [required-key] :bundle-missing-key)))
  (when-not (map? (:handler-registry bundle))
    (invalid! [:handler-registry] :expected-map))
  (when-not (map? (:fold-registry bundle))
    (invalid! [:fold-registry] :expected-map))
  (evaluator/preflight-handler-registry (:generation bundle)
                                        (:handler-registry bundle))
  (refold/preflight-refold (:target-specs bundle)
                           (:fold-registry bundle)
                           (:contributions bundle))
  (when-not (and (map? (:root bundle))
                 (= (set (keys (:target-specs bundle)))
                    (set (keys (:root bundle)))))
    (invalid! [:root] :target-key-set-mismatch))
  bundle)

(defn run-runtime
  "Run an entry with the Generation and handler registry pinned in bundle."
  [bundle entry input]
  (let [bundle (validate-bundle! bundle)]
    (evaluator/run (:generation bundle)
                   (:handler-registry bundle)
                   entry
                   input)))
