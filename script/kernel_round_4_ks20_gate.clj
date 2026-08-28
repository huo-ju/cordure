(ns kernel-round-4-ks20-gate
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.catalog-runtime :as catalog-runtime]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.module-runtime-test :as fixtures]
            [ca.jhuo.cordure.program :as program]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as test]))

(def expected-evidence-id
  "kernel-round-4-ks20:sha256:a71b716b8234408109c13efc05c5c51215a83df27aa33932767302e9bd828b60")

(def evidence-file "doc/evidence/kernel-round-4-ks20.edn")

(defn- empty-module-build [catalog]
  (let [form {:definitions {} :wiring {} :resources {} :policies {}}
        normalized (program/normalize-program catalog form)]
    (program/build-artifact catalog
                            (program/validate-ir catalog normalized)
                            :sci)))

(defn- test-namespace [file]
  (binding [*read-eval* false]
    (with-open [reader (java.io.PushbackReader. (io/reader file))]
      (let [form (read {:eof nil} reader)]
        (when (and (seq? form) (= 'ns (first form)))
          (second form))))))

(defn- full-test-namespaces []
  (->> (file-seq (io/file "test"))
       (filter #(.isFile %))
       (filter #(str/ends-with? (.getName %) "_test.clj"))
       (keep test-namespace)
       (filter #(str/ends-with? (str %) "-test"))
       sort
       vec))

(defn- run-full-ci []
  (let [namespaces (full-test-namespaces)]
    (doseq [namespace namespaces]
      (require namespace))
    (apply test/run-tests namespaces)))

(let [current-artifact (catalog-runtime/runtime-artifact fixtures/empty-module-catalog)
      empty-module-build (empty-module-build fixtures/empty-module-catalog)
      result (test/run-tests 'ca.jhuo.cordure.module-runtime-test)
      full-result (run-full-ci)
      semantic
      {:evidence/type :kernel-round-4-ks20
       :baseline/commit "ff5ba1dcc3d4a67b2a7675f1c2883597a0ef2899"
       :stage :KS20
       :status :complete
       :persistent-kernel-state/change :none
       :journal-format/change :none
       :catalog-runtime
       {:version (:catalog-runtime/version current-artifact)
        :id (:catalog-runtime/id current-artifact)
        :module-specs (:module-specs current-artifact)
        :empty-module-build/id (:build/id empty-module-build)}
       :contract
       {:module-spec/schema module-runtime/current-module-spec-schema
        :double-identity? true
        :immutable-host-registry? true
        :namespace-loading-from-descriptor? false
        :local-state-output-confinement? true
        :determinism/probe :output-repeatability-only
        :handler/trust :trusted-in-process-code
        :handler-side-effects/proven-absent? false
        :capability/check :module-spec-declaration-only
        :platform-capability-allowlist? false
        :host-resolution-required-by-low-level-api? false
        :fixtures #{:echo :quota}}
       :follow-up/requirements
       #{:host-resolved-installed-exact-spec-version-only
         :missing-runtime-spec-version-fails-before-persistence
         :handler-remains-trusted-in-process-code
         :platform-capability-allowlist-at-ks22
         :authority-mediation-at-ks22
         :trusted-ingress-is-first-class-seam
         :progress-is-first-class-seam}
       :mutation-matrix
       #{:unknown-module :unknown-spec :unknown-version :unknown-operation
         :missing-handler :handler-version-mismatch :extra-key :non-edn
         :registry-metadata :registry-duplicate
         :payload-schema-drift :undeclared-capability :forged-core-event
         :complete-state-return :non-deterministic-output}
       :validation
       {:contract-gate {:tests (:test result) :assertions (:pass result)
                        :failures (:fail result) :errors (:error result)}
        :full-ci {:tests (:test full-result) :assertions (:pass full-result)
                  :failures (:fail full-result) :errors (:error full-result)}}}
      report (canonical/with-content-id :kernel-round-4-ks20 :evidence/id
                                        semantic)]
  (when-not (and (zero? (:fail result)) (zero? (:error result)))
    (binding [*out* *err*]
      (prn {:error "KS20 fixture or mutation Gate failed" :result result}))
    (System/exit 2))
  (when-not (and (zero? (:fail full-result)) (zero? (:error full-result)))
    (binding [*out* *err*]
      (prn {:error "KS20 full CI failed" :result full-result}))
    (System/exit 2))
  (when (.isFile (io/file evidence-file))
    (let [checked-in (edn/read-string (slurp evidence-file))]
      (canonical/assert-content-id! :kernel-round-4-ks20
                                    :evidence/id checked-in)
      (when-not (= report checked-in)
        (binding [*out* *err*]
          (prn {:error "Checked-in KS20 evidence differs from the Gate"
                :expected (:evidence/id report)
                :actual (:evidence/id checked-in)}))
        (System/exit 2))))
  (prn report)
  (when (and expected-evidence-id
             (not= expected-evidence-id (:evidence/id report)))
    (binding [*out* *err*]
      (prn {:error "KS20 evidence drift" :expected expected-evidence-id
            :actual (:evidence/id report)}))
    (System/exit 2)))

(shutdown-agents)
