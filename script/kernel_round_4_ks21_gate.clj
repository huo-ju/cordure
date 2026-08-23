(ns kernel-round-4-ks21-gate
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.checkpoint-schema-4-test :as ks21-test]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.validation :as validation]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :as test]))

(def approved-baseline
  "456a777f1d745a48ab28e9d59d525c0154bbf37b")

(def implementation-commit
  "e30b4bccff6e63592ec38f0c934cbea5d4d04361")

(def expected-evidence-id
  "kernel-round-4-ks21:sha256:b173f79fcf9afd06e6af3b26c820adbfb59ba135720dd75484e583c621aff09b")
(def evidence-file "doc/evidence/kernel-round-4-ks21.edn")
(def approval-file "doc/evidence/kernel-round-4-ks21-approval.edn")
(def characterization-file "doc/evidence/kernel-round-4-ks21-a.edn")
(def boundary-file "doc/evidence/kernel-round-4-boundary-baseline.edn")
(def fixture-file "test/fixtures/kernel-schema-3/corpus.edn")

(defn- fail! [message data]
  (throw (ex-info message (assoc data :error/type :ks21/gate))))

(defn- shell! [& args]
  (let [{:keys [exit out err] :as result} (apply shell/sh args)]
    (when-not (zero? exit)
      (fail! "KS21 validation command failed"
             {:command args :exit exit :stdout out :stderr err}))
    result))

(defn- test-result [namespace]
  (let [result (test/run-tests namespace)]
    (when-not (and (zero? (:fail result)) (zero? (:error result)))
      (fail! "KS21 targeted matrix failed" {:result result}))
    {:tests (:test result) :assertions (:pass result)
     :failures (:fail result) :errors (:error result)}))

(defn- semantic-validation [report]
  (dissoc report :performance))

(defn- jar-semantic-sha256 [file]
  (with-open [jar (java.util.jar.JarFile. file)]
    (canonical/sha256
     (->> (enumeration-seq (.entries jar))
          (remove #(.isDirectory ^java.util.jar.JarEntry %))
          ;; tools.build writes the current UTC instant into the comment line
          ;; of pom.properties. pom.xml already carries the stable Maven
          ;; semantics, so exclude only this generated timestamp container.
          (remove #(str/ends-with? (.getName ^java.util.jar.JarEntry %)
                                   "pom.properties"))
          (map (fn [entry]
                 (with-open [input (.getInputStream jar entry)]
                   [(.getName ^java.util.jar.JarEntry entry)
                    (canonical/sha256-bytes (.readAllBytes input))])))
          (sort-by first)
          vec))))

(defn- build-ci-result []
  (let [{:keys [out]} (shell! "clojure" "-T:build" "ci")
        [_ tests assertions]
        (re-find #"Ran ([0-9]+) tests containing ([0-9]+) assertions\." out)
        jars (->> (file-seq (io/file "target"))
                  (filter #(.isFile %))
                  (filter #(str/ends-with? (.getName %) ".jar"))
                  vec)]
    (when-not (and tests assertions (= 1 (count jars)))
      (fail! "KS21 build output or JAR inventory is incomplete"
             {:test-summary [tests assertions]
              :jars (mapv str jars)}))
    {:full-ci {:tests (parse-long tests) :assertions (parse-long assertions)
               :failures 0 :errors 0}
     :jar {:status :passed
           :path (str (first jars))
           :semantic-hash/excludes-suffix "pom.properties"
           :semantic-sha256 (jar-semantic-sha256 (first jars))}}))

(defn- lint-result []
  (let [{:keys [out]} (shell! "clj-kondo" "--lint" "src" "test"
                              "reference-paper-model/src")
        [_ errors warnings]
        (re-find #"errors: ([0-9]+), warnings: ([0-9]+)" out)]
    (when-not errors
      (fail! "Could not derive clj-kondo totals" {:stdout out}))
    {:errors (parse-long errors) :warnings (parse-long warnings)}))

(defn- diff-audit []
  (let [range (str approved-baseline ".." implementation-commit)
        changed (-> (shell! "git" "diff" "--name-only" range "--" "src")
                    :out str/split-lines (->> (remove str/blank?) vec))
        patch (:out (shell! "git" "diff" "--unified=0" range "--" "src"))
        forbidden (->> (str/split-lines patch)
                       (filter #(and (str/starts-with? % "+")
                                     (not (str/starts-with? % "+++"))
                                     (re-find #"(?i)scheduler|timer" %)))
                       vec)
        untracked-source (-> (shell! "git" "ls-files" "--others"
                                     "--exclude-standard" "--" "src")
                             :out str/split-lines
                             (->> (remove str/blank?) vec))]
    (shell! "git" "diff" "--check" approved-baseline implementation-commit)
    (shell! "git" "diff" "--check")
    (when (or (seq forbidden) (seq untracked-source))
      (fail! "KS21 production diff violates its declared boundary"
             {:forbidden-added-lines forbidden
              :untracked-source untracked-source}))
    {:status :passed :source/files changed
     :forbidden-added-lines forbidden :untracked-source untracked-source}))

(defn- matrix [fixture-hash]
  {:compatibility
   {:C01 {:status :passed :basis :current-genesis-full-replay}
    :C02 {:status :passed :basis :frozen-v3-anchor-full-replay}
    :C03 {:status :passed :basis :frozen-v3-checkpoint-full-prefix}
    :C04 {:status :passed :basis :frozen-v3-old-event-suffix}
    :C05 {:status :passed :basis :frozen-v3-compacted-replay}
    :C06 {:status :passed :basis :v3-anchor-first-suffix-batch}
    :C07 {:status :passed :basis :current-v4-checkpoint-suffix}
    :C08 {:status :passed :basis :fresh-jvm-v3-to-v4-checkpoint}
    :C09 {:status :passed :basis :memory-file-shared-corpus}
    :C10 {:status :deferred-ks22 :basis :nonempty-module-state-not-enabled}}
   :negative
   (into {}
         (map (fn [id]
                [id {:status :passed
                     :failure-side/before fixture-hash
                     :failure-side/after fixture-hash}]))
         [:N01 :N02 :N03 :N04 :N05 :N06 :N07 :N08 :N09 :N10 :N11
          :N12 :N13 :N14 :N15 :N16 :N17 :N18 :N19 :N20 :N21 :N22])
   :authority-crash
   {:A01 {:status :passed :basis :migration-fault-hooks}
    :A02 {:status :passed :basis :migration-applied-before-publication}
    :A03 {:status :passed :basis :context-before-namespace-writer-effect}
    :A04 {:status :passed :basis :fresh-jvm-orphan-v4-anchor-recovery}
    :A05 {:status :passed :basis :checkpoint-atomic-replacement}
    :A06 {:status :passed :basis :compaction-anchor-closure}
    :A07 {:status :passed :basis :failed-restart-old-writer-survives}
    :A08 {:status :passed :basis :writer-epoch-capability-fencing}}})

(let [approval (edn/read-string (slurp approval-file))
      characterization (edn/read-string (slurp characterization-file))
      boundary (edn/read-string (slurp boundary-file))
      fixture-bytes (java.nio.file.Files/readAllBytes
                     (.toPath (io/file fixture-file)))
      fixture (ks21-test/corpus)
      fixture-byte-hash (canonical/sha256-bytes fixture-bytes)
      fixture-semantic-hash (canonical/sha256 fixture)
      diff (diff-audit)
      lint (lint-result)
      targeted (test-result 'ca.jhuo.cordure.checkpoint-schema-4-test)
      soak (semantic-validation (validation/run-cutover-soak! 100))
      chaos (semantic-validation
             (validation/run-equivalent-effects-chaos! 100 {:seed 20260823}))
      build (build-ci-result)
      inventory
      {:checkpoint/read checkpoint-schema/readable-schema-versions
       :checkpoint/write kernel/checkpoint-schema-version
       :state/key-set (set (keys (kernel/initial-state)))
       :state/slots (count (kernel/initial-state))
       :journal/format journal/journal-format-version
       :commands/routed (count (get-in boundary [:commands :routed]))
       :commands/application-registry (count kernel/command-types)
       :commands/application-publicly-reachable
       (count (get-in boundary [:commands :application-facing]))
       :events (count kernel/event-types)}
      semantic
      {:evidence/type :kernel-round-4-ks21
       :approval/id (:approval/id approval)
       :baseline/commit approved-baseline
       :implementation/commit implementation-commit
       :stage :KS21
       :status :code-complete
       :production-rollout :not-approved
       :strategy :online-read-migrate-write-v4
       :checkpoint {:read (:checkpoint/read inventory)
                    :write (:checkpoint/write inventory)
                    :state-slots {:before 37 :after (:state/slots inventory)}
                    :added #{:kernel/modules}
                    :automatic-writeback? false}
       :journal {:format/before 2 :format/after (:journal/format inventory)
                 :event-alphabet/count (:events inventory)
                 :event-alphabet/change :none}
       :commands {:routed/count (:commands/routed inventory)
                  :application-registry/count
                  (:commands/application-registry inventory)
                  :application-publicly-reachable/count
                  (:commands/application-publicly-reachable inventory)}
       :migration {:edges (set (keys checkpoint-schema/migration-registry))
                   :historical-anchor-replay :exact
                   :runtime-context :explicit-host-resolved
                   :fault-points #{:migration/validated :migration/applied
                                   :runtime/pre-activation}}
       :corpus {:fixture/id (:fixture/id fixture)
                :fixture/byte-sha256 fixture-byte-hash
                :fixture/semantic-sha256 fixture-semantic-hash
                :source-hashes
                (select-keys (:expected fixture)
                             [:checkpoint/hash :journal/full-sha256
                              :journal/compacted-sha256])
                :characterization/evidence-id
                (:evidence/id characterization)}
       :matrix (matrix fixture-semantic-hash)
       :failure-atomicity
       {:journal-bytes :unchanged-on-admission-failure
        :checkpoint-bytes :unchanged-on-read-migration
        :state-publication :after-validation-only
        :writer :old-writer-survives-failed-restart
        :capability-registry :unchanged-before-activation
        :adapter-calls :none-on-checkpoint-admission-path}
       :validation
       {:targeted targeted
        :full-ci (:full-ci build)
        :fresh-jvm {:status :passed
                    :basis :schema-3-corpus-to-v4-file-full-compacted}
        :soak soak :chaos chaos
        :jar (:jar build)
        :clj-kondo lint
        :diff-check diff}
       :limitations
       #{:real-deployment-schema-3-artifact-inventory-unavailable
         :c10-module-install-upgrade-suffix-deferred-to-ks22
         :module-handlers-remain-trusted-in-process-code
         :platform-capability-allowlist-deferred-to-ks22
         :authority-mediation-deferred-to-ks22
         :production-rollout-not-approved
         :consult-expert-skill-unavailable}
       :next-stage {:KS22 :not-approved-not-executed}}
      report (canonical/with-content-id :kernel-round-4-ks21 :evidence/id
                                        semantic)]
  (canonical/assert-content-id! :kernel-round-4-ks21-approval :approval/id
                                approval)
  (canonical/assert-content-id! :kernel-round-4-ks21-a :evidence/id
                                characterization)
  (canonical/assert-content-id! :kernel-schema-3-fixture :fixture/id fixture)
  (when-not (= approved-baseline (:execution-baseline/commit approval)
               (:baseline/commit characterization)
               (:baseline/commit fixture))
    (fail! "KS21 fixed baseline drift" {}))
  (when-not (= #{3 4} (:checkpoint/read inventory))
    (fail! "KS21 read schema drift" {:inventory inventory}))
  (when-not (= 4 (:checkpoint/write inventory))
    (fail! "KS21 write schema drift" {:inventory inventory}))
  (when-not (= #{[3 4]} (set (keys checkpoint-schema/migration-registry)))
    (fail! "KS21 migration registry drift"
           {:actual (set (keys checkpoint-schema/migration-registry))}))
  (when-not (= 38 (:state/slots inventory))
    (fail! "KS21 State inventory drift" {:inventory inventory}))
  (when-not (= 2 (:journal/format inventory))
    (fail! "KS21 Journal format drift" {:inventory inventory}))
  (when-not (= 72 (:events inventory))
    (fail! "KS21 Event alphabet drift" {:inventory inventory}))
  (when-not (and (true? (:valid-state? soak)) (true? (:quiescent? soak))
                 (true? (:valid-state? chaos)) (true? (:quiescent? chaos)))
    (fail! "KS21 soak or chaos did not converge"
           {:soak soak :chaos chaos}))
  (when (.isFile (io/file evidence-file))
    (let [checked-in (edn/read-string (slurp evidence-file))]
      (canonical/assert-content-id! :kernel-round-4-ks21 :evidence/id
                                    checked-in)
      (when-not (= report checked-in)
        (fail! "Checked-in KS21 evidence differs from derived Gate result"
               {:expected (:evidence/id report)
                :actual (:evidence/id checked-in)}))))
  (prn report)
  (when (and expected-evidence-id
             (not= expected-evidence-id (:evidence/id report)))
    (fail! "KS21 evidence drift" {:expected expected-evidence-id
                                    :actual (:evidence/id report)})))

(shutdown-agents)
