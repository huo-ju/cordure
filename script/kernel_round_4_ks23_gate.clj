(ns kernel-round-4-ks23-gate
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.ks23-module-test :as ks23-test]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.modules.deadline-quota :as deadline-quota]
            [ca.jhuo.cordure.modules.ks23 :as modules]
            [ca.jhuo.cordure.modules.scheduler :as scheduler]
            [ca.jhuo.cordure.validation :as validation]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :as test]))

(def historical-evidence-file "doc/evidence/kernel-round-4-ks23.edn")
(def remediation-evidence-file
  "doc/evidence/kernel-round-4-ks23-remediation.edn")
(def approval-file "doc/evidence/kernel-round-4-ks23-approval.edn")
(def ks19-file "doc/evidence/kernel-round-4-ks19.edn")
(def ks22-file "doc/evidence/kernel-round-4-ks22.edn")

(def module-source-files
  #{"src/ca/jhuo/cordure/modules/scheduler.clj"
    "src/ca/jhuo/cordure/modules/deadline_quota.clj"
    "src/ca/jhuo/cordure/modules/ks23.clj"})

(def central-semantic-files
  #{"src/ca/jhuo/cordure/checkpoint_schema.clj"
    "src/ca/jhuo/cordure/coordinator.clj"
    "src/ca/jhuo/cordure/dispatcher.clj"
    "src/ca/jhuo/cordure/equivalence.clj"
    "src/ca/jhuo/cordure/journal.clj"
    "src/ca/jhuo/cordure/kernel.clj"
    "src/ca/jhuo/cordure/kernel/event_types.clj"
    "src/ca/jhuo/cordure/module_runtime.clj"
    "src/ca/jhuo/cordure/module_seam.clj"
    "src/ca/jhuo/cordure/progress.clj"})

(def central-token-files
  ["src/ca/jhuo/cordure/kernel.clj"
   "src/ca/jhuo/cordure/coordinator.clj"
   "src/ca/jhuo/cordure/journal.clj"
   "src/ca/jhuo/cordure/progress.clj"])

(def oracle-test-matrix
  {:functional
   '[scheduler-effect-fired-cancel-late-and-duplicate-oracle
     deadline-quota-is-a-distinct-finite-module-without-an-adapter]
   :mock-effect-durable-before-effect
   '[module-intents-have-distinct-stable-effect-identities
     scheduler-effect-crash-windows-reconcile-without-duplication]
   :trusted-signal-ingress
   '[scheduler-cannot-forge-host-controls-authority-or-another-module
     scheduler-live-upgrade-transfers-old-callback-authority
     current-empty-obligation-upgrade-persists-transfer-immediately
     live-upgrade-rejects-a-target-without-source-signal-contract]
   :cancel-fired-ordering
   '[scheduler-effect-fired-cancel-late-and-duplicate-oracle
     scheduler-cancel-before-fired-produces-one-late-result]
   :receipt-before-publication-restart
   '[scheduler-effect-crash-windows-reconcile-without-duplication]
   :memory-journal-replay
   '[scheduler-effect-fired-cancel-late-and-duplicate-oracle
     scheduler-v1-v2-upgrade-and-coexistence-replay-exactly]
   :file-journal-replay
   '[scheduler-file-journal-and-fresh-jvm-observable-are-exact]
   :timeout-progress
   '[scheduler-owner-revoke-and-timeout-have-finite-explicit-exits
     production-progress-context-timeouts-exactly-one-local-obligation
     pending-obligation-requires-declared-timeout-control]
   :owner-drain-revoke
   '[scheduler-owner-revoke-and-timeout-have-finite-explicit-exits
     scheduler-owner-drain-has-an-explicit-child-intent-manual-path]
   :state-v1-v2-migration
   '[scheduler-v1-v2-upgrade-and-coexistence-replay-exactly
     scheduler-live-upgrade-transfers-old-callback-authority
     scheduler-checkpoint-old-v1-state-new-v2-suffix-and-compaction]
   :host-bundle-validation
   '[scheduler-version-handler-event-and-payload-mutations-fail-before-write]
   :active-index-no-history-scan
   '[touched-instance-routing-does-not-scan-historical-instances]
   :module-record-and-manual-observation
   '[terminal-record-grammar-and-module-manual-status-are-observable
     p-equivalence-observes-independent-module-state
     p-equivalence-oracle-expresses-authority-transfer]})

(defn- fail! [message data]
  (throw (ex-info message data)))

(defn- shell! [& args]
  (let [{:keys [exit out err] :as result} (apply shell/sh args)]
    (when-not (zero? exit)
      (fail! "KS23 Gate subprocess failed"
             {:command args :exit exit :stdout out :stderr err}))
    result))

(defn- implementation-commit []
  (str/trim
   (:out (shell! "git" "rev-list" "-1"
                 "--grep=^Implement KS23 Scheduler discrimination modules$"
                 "HEAD"))))

(defn- validation-source []
  (let [commit (str/trim (:out (shell! "git" "rev-parse" "HEAD")))
        changes (-> (:out (shell! "git" "status" "--porcelain=v1"
                                  "--untracked-files=all"))
                    str/split-lines
                    (->> (remove str/blank?) vec))
        source-files
        (-> (:out (shell! "git" "ls-files" "-co" "--exclude-standard"
                          "--" "src" "test" "script" "deps.edn"
                          "build.clj"))
            str/split-lines
            (->> (remove str/blank?)
                 (filter #(.isFile (io/file %)))
                 sort vec))
        source-manifest
        (mapv (fn [file] [file (canonical/sha256 (slurp file))]) source-files)]
    {:commit commit :tree/status (if (empty? changes) :clean :dirty)
     :working-tree/changes changes
     :source-manifest/files (count source-files)
     :source-manifest/sha256 (canonical/sha256 source-manifest)}))

(defn- parse-numstat [baseline implementation]
  (into {}
        (map (fn [line]
               (let [[adds deletes file] (str/split line #"\t")]
                 [file {:insertions (parse-long adds)
                        :deletions (parse-long deletes)}])))
        (remove str/blank?
                (str/split-lines
                 (:out (shell! "git" "diff" "--numstat"
                               (str baseline ".." implementation)
                               "--" "src" "test"))))))

(defn- diff-audit [baseline implementation]
  (let [range (str baseline ".." implementation)
        changed-source
        (-> (:out (shell! "git" "diff" "--name-only" range "--" "src"))
            str/split-lines set)
        changed-source (disj changed-source "")
        central-changed (set/intersection changed-source central-semantic-files)
        other-source (set/difference changed-source module-source-files)
        ;; Historical evidence is a closed commit-range statement. Current
        ;; tracked and untracked remediation files belong only to the live
        ;; validation-source/current-diff audit below.
        untracked-source []]
    (shell! "git" "diff" "--check" range)
    (shell! "git" "diff" "--check")
    (when-not (= module-source-files changed-source)
      (fail! "KS23 changed source outside the three injected Module files"
             {:changed changed-source :expected module-source-files}))
    (when (or (seq central-changed) (seq other-source) (seq untracked-source))
      (fail! "KS23 changed a generic or central source surface"
             {:central central-changed :other other-source
              :untracked untracked-source}))
    {:status :passed
     :changed-source/files changed-source
     :core-semantic/files-changed central-changed
     :generic-seam/files-changed #{}
     :module/files-changed changed-source
     :numstat (parse-numstat baseline implementation)
     :untracked-source untracked-source}))

(defn- current-diff-audit [baseline]
  (let [changed-source
        (-> (:out (shell! "git" "diff" "--name-only" baseline "--" "src"))
            str/split-lines set (disj ""))
        untracked-source
        (-> (:out (shell! "git" "ls-files" "--others"
                          "--exclude-standard" "--" "src"))
            str/split-lines (->> (remove str/blank?) set))
        changed-source (set/union changed-source untracked-source)
        central-changed (set/intersection changed-source central-semantic-files)
        module-changed (set/intersection changed-source module-source-files)]
    (shell! "git" "diff" "--check")
    {:status :reported
     :baseline/commit baseline
     :changed-source/files changed-source
     :core-semantic/files-changed central-changed
     :generic-seam/files-changed
     (set/difference changed-source module-source-files)
     :module/files-changed module-changed
     :untracked-source untracked-source}))

(defn- central-token-audit []
  (let [matches
        (vec
         (mapcat
          (fn [file]
            (for [[index line] (map-indexed vector
                                            (str/split-lines (slurp file)))
                  :when (re-find #"(?i)scheduler|timer|deadline-quota" line)]
              {:file file :line (inc index) :text line}))
          central-token-files))]
    (when (seq matches)
      (fail! "A KS23 domain token entered Core/Coordinator/Journal/Progress"
             {:matches matches}))
    {:status :passed :matches matches :files central-token-files}))

(defn- direct-core-write-audit []
  (let [pattern
        #":kernel/modules|:generations|:activations|:intents|:receipts|:leases|:borrowers|:grants|:outbox|:commands|:runs"
        matches
        (vec
         (mapcat
          (fn [file]
            (for [[index line] (map-indexed vector
                                            (str/split-lines (slurp file)))
                  :when (re-find pattern line)]
              {:file file :line (inc index) :text line}))
          module-source-files))]
    {:status (if (empty? matches) :passed :failed)
     :matches matches :files module-source-files}))

(defn- test-var-result [test-symbol]
  (let [test-var (or (ns-resolve 'ca.jhuo.cordure.ks23-module-test test-symbol)
                     (fail! "KS23 oracle names a missing test"
                            {:test test-symbol}))
        counters (ref test/*initial-report-counters*)]
    (binding [test/*report-counters* counters]
      (test/test-var test-var))
    (assoc @counters :test/symbol test-symbol)))

(defn- passed-test? [result]
  (and (zero? (:fail result)) (zero? (:error result))))

(defn- test-result []
  (let [mapped-tests (set (mapcat val oracle-test-matrix))
        by-test (into (sorted-map)
                      (map (fn [test-symbol]
                             [test-symbol (test-var-result test-symbol)]))
                      (sort mapped-tests))
        totals (reduce (fn [acc result]
                         (merge-with + acc
                                     (select-keys result
                                                  [:test :pass :fail :error])))
                       {:test 0 :pass 0 :fail 0 :error 0}
                       (vals by-test))
        oracle-results
        (into (sorted-map)
              (map (fn [[oracle tests]]
                     [oracle (if (every? #(passed-test? (get by-test %)) tests)
                               :passed :failed)]))
              oracle-test-matrix)
        result {:tests (:test totals) :assertions (:pass totals)
                :failures (:fail totals) :errors (:error totals)
                :by-test by-test :oracle/results oracle-results}]
    (when-not (and (zero? (:fail totals)) (zero? (:error totals)))
      (fail! "KS23 targeted matrix failed" {:result result}))
    result))

(defn- oracle-group-status [oracle-results oracles]
  (if (every? #(= :passed (get oracle-results %)) oracles)
    :passed :failed))

(defn- jar-semantic-sha256 [file]
  (with-open [jar (java.util.jar.JarFile. file)]
    (canonical/sha256
     (->> (enumeration-seq (.entries jar))
          (remove #(.isDirectory ^java.util.jar.JarEntry %))
          (remove #(str/ends-with? (.getName ^java.util.jar.JarEntry %)
                                   "pom.properties"))
          (map (fn [entry]
                 (with-open [input (.getInputStream jar entry)]
                   [(.getName ^java.util.jar.JarEntry entry)
                    (canonical/sha256-bytes (.readAllBytes input))])))
          (sort-by first) vec))))

(defn- build-ci-result []
  (let [{:keys [out]} (shell! "clojure" "-T:build" "ci")
        [_ tests assertions]
        (re-find #"Ran ([0-9]+) tests containing ([0-9]+) assertions\." out)
        jars (->> (file-seq (io/file "target"))
                  (filter #(.isFile %))
                  (filter #(str/ends-with? (.getName %) ".jar")) vec)]
    (when-not (and tests assertions (= 1 (count jars)))
      (fail! "KS23 build output or JAR inventory is incomplete"
             {:test-summary [tests assertions] :jars (mapv str jars)}))
    {:full-ci {:tests (parse-long tests) :assertions (parse-long assertions)
               :failures 0 :errors 0}
     :jar {:status :passed :path (str (first jars))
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

(defn- semantic-validation [report]
  (dissoc report :performance))

(let [approval (edn/read-string (slurp approval-file))
      evidence-mode (or (System/getenv "KS23_EVIDENCE_MODE") "verify")
      _ (when-not (contains? #{"verify" "derive"} evidence-mode)
          (fail! "KS23 evidence mode must be verify or derive"
                 {:mode evidence-mode}))
      ks19 (edn/read-string (slurp ks19-file))
      ks22 (edn/read-string (slurp ks22-file))
      historical-ks23 (edn/read-string (slurp historical-evidence-file))
      baseline (:execution-baseline/commit approval)
      implementation (implementation-commit)
      validation-source (validation-source)
      historical-diff (diff-audit baseline implementation)
      diff (current-diff-audit baseline)
      token-audit (central-token-audit)
      direct-write-audit (direct-core-write-audit)
      targeted (test-result)
      oracle-results (:oracle/results targeted)
      performance-runtime (ks23-test/performance-report)
      lint (lint-result)
      soak (semantic-validation (validation/run-cutover-soak! 100))
      chaos (semantic-validation
             (validation/run-equivalent-effects-chaos!
              100 {:seed 20260826}))
      build (build-ci-result)
      scheduler-commands (set (keys (:command-schemas scheduler/spec-v2)))
      scheduler-events (set (keys (:event-schemas scheduler/spec-v2)))
      quota-commands (set (keys (:command-schemas deadline-quota/spec-v1)))
      quota-events (set (keys (:event-schemas deadline-quota/spec-v1)))
      installed-spec-ids
      (mapv (fn [spec]
              (:module/spec-id
               (module-runtime/resolve-module-spec
                modules/host
                (select-keys spec module-runtime/module-ref-keys))))
            modules/specs)
      ks19-oracle-passed
      (set (for [[key value] (:oracle ks19) :when (= :passed value)] key))
      required-oracle
      #{:functional :mock-effect-durable-before-effect
        :trusted-signal-ingress :cancel-fired-ordering
        :receipt-before-publication-restart :memory-journal-replay
        :file-journal-replay :timeout-progress :owner-drain-revoke
        :state-v1-v2-migration}
      module-passed-oracle
      (set (for [[oracle status] oracle-results
                 :when (and (contains? required-oracle oracle)
                            (= :passed status))]
             oracle))
      supplemental-passed-oracle
      (set (for [[oracle status] oracle-results
                 :when (and (not (contains? required-oracle oracle))
                            (= :passed status))]
             oracle))
      root-keys (set (keys (kernel/initial-state)))
      expected-root-count (get-in ks22 [:schema :state/slots])
      current-command-alphabet
      (get-in ks22 [:inventory :current-production
                    :application-publicly-reachable/alphabet])
      current-event-count
      (get-in ks22 [:inventory :current-production :outer-events/count])
      hard-gates
      {:domain-token-matches-in-central-files
       (count (:matches token-audit))
       :root-core-key-delta (- (count root-keys) expected-root-count)
       :durable-active-module-index
       (if (and (zero? (- (count root-keys) expected-root-count))
                (= #{:records :active-ids :history-root}
                   (set (keys (:kernel/modules (kernel/initial-state))))))
         :passed :failed)
       :outer-command-alphabet-delta
       (count (set/union
               (set/difference kernel/command-types current-command-alphabet)
               (set/difference current-command-alphabet kernel/command-types)))
       :outer-event-alphabet-delta (- (count kernel/event-types)
                                      current-event-count)
       :direct-cross-module-or-core-writes
       (count (:matches direct-write-audit))
       :registration :catalog-descriptor-plus-injected-bundle
       :registration/status
       (if (= (mapv :module/spec-id modules/specs) installed-spec-ids)
         :passed :failed)
       :replay
       (oracle-group-status
        oracle-results #{:memory-journal-replay :file-journal-replay
                         :state-v1-v2-migration :host-bundle-validation})
       :effect
       (oracle-group-status
        oracle-results #{:mock-effect-durable-before-effect
                         :receipt-before-publication-restart
                         :cancel-fired-ordering})
       :progress
       (oracle-group-status oracle-results
                            #{:timeout-progress :owner-drain-revoke})
       :authority-transfer
       (oracle-group-status oracle-results #{:trusted-signal-ingress})
       :record-and-manual-observation
       (oracle-group-status
        oracle-results #{:module-record-and-manual-observation})
       :performance-shape
       (if (and (= 2 (:executable-invariant-calls performance-runtime))
                (zero? (:historical-records-scanned-per-hot-command
                        performance-runtime))
                (zero? (:global-borrower-table-scans-per-hot-command
                        performance-runtime))
                (zero? (:retired-module-record-traversals-per-hot-command
                        performance-runtime))
                (pos-int? (:module-record-validations performance-runtime))
                (<= (:module-record-validations performance-runtime) 5))
         :passed :failed)}
      same-oracle? (= required-oracle module-passed-oracle)
      hard-gates-passed?
      (and (zero? (:domain-token-matches-in-central-files hard-gates))
           (= :passed (:durable-active-module-index hard-gates))
           (zero? (:outer-command-alphabet-delta hard-gates))
           (zero? (:outer-event-alphabet-delta hard-gates))
           (zero? (:direct-cross-module-or-core-writes hard-gates))
           (= :passed (:registration/status hard-gates))
           (= :passed (:replay hard-gates))
           (= :passed (:effect hard-gates))
           (= :passed (:progress hard-gates))
           (= :passed (:authority-transfer hard-gates))
           (= :passed (:record-and-manual-observation hard-gates))
           (= :passed (:performance-shape hard-gates))
           same-oracle?)
      validation-passed?
      (and (zero? (:errors lint)) (zero? (:warnings lint))
           (true? (:valid-state? soak)) (true? (:quiescent? soak))
           (true? (:valid-state? chaos)) (true? (:quiescent? chaos)))
      all-passed? (and hard-gates-passed? validation-passed?)
      semantic
      {:evidence/type :kernel-round-4-ks23-remediation
       :historical/evidence-id (:evidence/id historical-ks23)
       :approval/id (:approval/id approval)
       :baseline/commit baseline
       :historical-implementation/commit implementation
       :validation/source-manifest-sha256
       (:source-manifest/sha256 validation-source)
       :validation/source-file-count
       (:source-manifest/files validation-source)
       :stage :KS23
       :status (if all-passed? :complete :failed)
       :production-rollout :not-approved
       :schema {:checkpoint/read checkpoint-schema/readable-schema-versions
                :checkpoint/write kernel/checkpoint-schema-version
                :state/slots (count root-keys)
                :journal/format journal/journal-format-version}
       :inventory
       {:core/root-keys root-keys
        :core/root-key-delta (:root-core-key-delta hard-gates)
        :outer-application-command/count (count kernel/command-types)
        :outer-application-command/alphabet kernel/command-types
        :outer-event/count (count kernel/event-types)
        :scheduler
        {:versions #{1 2}
         :commands scheduler-commands :events scheduler-events
         :subscriptions (:subscriptions scheduler/spec-v1)
         :capabilities (:capabilities scheduler/spec-v1)}
        :deadline-quota
        {:versions #{1}
         :commands quota-commands :events quota-events
         :subscriptions (:subscriptions deadline-quota/spec-v1)
         :capabilities (:capabilities deadline-quota/spec-v1)}}
       :registration
       {:catalog-descriptors (mapv :module/spec-id modules/specs)
        :host-resolved-specs installed-spec-ids
        :implementation-bundle
        'ca.jhuo.cordure.modules.ks23
        :central-source-allowlist-change? false}
       :closed-world-comparison
       {:source/evidence-id (:evidence/id ks19)
        :closed-world/central-semantic-files
        (get-in ks19 [:change-surface :actual/central-semantic-file-count])
        :module/central-semantic-files 0
        :closed-world/state-key-delta 1
        :module/state-key-delta 0
        :required-oracle required-oracle
        :closed-world/passed-oracle ks19-oracle-passed
        :module/passed-oracle module-passed-oracle
        :module/supplemental-passed-oracle supplemental-passed-oracle
        :module/oracle-results oracle-results
        :same-oracle? same-oracle?}
       :hard-gates hard-gates
       :change-surface diff
       :historical-implementation-change-surface historical-diff
       :central-token-audit token-audit
       :direct-core-write-audit direct-write-audit
       :validation
       {:targeted targeted
        :functional
        #{:schedule :durable-intent :adapter-registration :receipt
          :waiting :fired :cancel :both-orderings :duplicate :late-result}
        :crash-windows
        #{:before-effect :after-effect-before-receipt
          :receipt-appended-before-state-publication}
        :authority
        #{:public-control-forgery :receipt-forgery :fence-forgery
          :borrower-root-forgery :cross-module-command
          :owner-drain-manual :owner-revoke-cleanup}
        :version-and-schema
        #{:v1-v2-migration :v1-v2-coexistence :missing-v1-decider
          :missing-v1-evolver :unknown-version :unknown-event
          :payload-schema-drift}
        :replay
        #{:memory-journal :file-journal :fresh-jvm :schema-5-checkpoint
          :v1-checkpoint-v2-suffix :compaction}
        :second-module
        #{:reserve :release :expire :capacity :finite-obligation
          :lifecycle-manual :no-adapter}
        :performance
        {:historical-instances 32 :active-instances 1
         :measurement :coordinator-submit-command
         :samples-per-shape 21 :iterations-per-sample 1
         :expected-determinism-probe-calls 2
         :actual-executable-invariant-calls
         (:executable-invariant-calls performance-runtime)
         :historical-records-scanned-per-hot-command
         (:historical-records-scanned-per-hot-command performance-runtime)
         :global-borrower-table-scans-per-hot-command
         (:global-borrower-table-scans-per-hot-command performance-runtime)
         :retired-module-record-traversals-per-hot-command
         (:retired-module-record-traversals-per-hot-command
          performance-runtime)
         :module-record-validations
         (:module-record-validations performance-runtime)
         :raw-timing :gate-output-only-excluded-from-content-id}
        :soak soak :chaos chaos
        :full-ci (:full-ci build) :jar (:jar build)
        :clj-kondo lint}
       :architecture-decision
       {:class (if all-passed? :A/full-pass :C/failed)
        :basis (cond-> #{}
                 hard-gates-passed? (conj :all-ks23-hard-gates-passed)
                 same-oracle? (conj :same-scheduler-oracle-passed)
                 (and (= :passed (:replay hard-gates))
                      (= :passed (:effect hard-gates))
                      (= :passed (:progress hard-gates)))
                 (conj :security-replay-effect-progress-no-regression))
        :hypothesis-update
        {:H0 :confidence-lowered
         :H1 :confidence-raised
         :H2 :confidence-raised-but-not-proven-until-real-migration
         :H3 :unchanged}
         :KS24 (if all-passed?
                 :eligible-awaiting-separate-approval
                 :not-eligible)}
       :limitations
       #{:mock-timer-adapter-only
         :trusted-in-process-module-code
         :local-fresh-jvm-only
         :microbenchmark-not-production-capacity-result
         :target-environment-long-chaos-not-run
         :production-rollout-not-approved
         :ks24-not-approved
         :consult-expert-skill-unavailable}
       :next-stage {:KS24 :not-approved-not-executed}}
      report (canonical/with-content-id :kernel-round-4-ks23-remediation
                                        :evidence/id semantic)]
  (canonical/assert-content-id! :kernel-round-4-ks23-approval :approval/id
                                approval)
  (canonical/assert-content-id! :kernel-round-4-ks19 :evidence/id ks19)
  (canonical/assert-content-id! :kernel-round-4-ks22 :evidence/id ks22)
  (canonical/assert-content-id! :kernel-round-4-ks23 :evidence/id
                                historical-ks23)
  (when (str/blank? implementation)
    (fail! "KS23 implementation commit is not derivable" {}))
  ;; A failed Gate is still evidence. Emit the content-addressed report before
  ;; enforcing approval constraints so derive mode can archive the exact
  ;; counterevidence while retaining a non-zero exit status.
  (prn {:evidence report
        :runtime/performance performance-runtime
        :runtime/validation-source validation-source
        :evidence/mode evidence-mode})
  (when (= "derive" evidence-mode)
    (io/make-parents remediation-evidence-file)
    (spit remediation-evidence-file (str (pr-str report) "\n")))
  (when-not (= required-oracle (set/intersection required-oracle
                                                  ks19-oracle-passed))
    (fail! "KS19 closed-world Scheduler did not establish the required oracle"
           {:required required-oracle :actual ks19-oracle-passed}))
  (when-not same-oracle?
    (fail! "KS23 Module tests did not establish the required oracle"
           {:required required-oracle :results oracle-results
            :passed module-passed-oracle}))
  (when-not (and (zero? (:root-core-key-delta hard-gates))
                 (= :passed (:durable-active-module-index hard-gates)))
    (fail! "Current schema lacks the exact single-slot Module store"
           {:expected/module-store #{:records :active-ids :history-root}
            :baseline/count expected-root-count
            :actual/keys root-keys}))
  (when-not (= current-command-alphabet kernel/command-types)
    (fail! "KS23 changed the public outer Command alphabet" {}))
  (when-not (= current-event-count (count kernel/event-types))
    (fail! "KS23 changed the outer Event alphabet" {}))
  (when-not (and (= #{:scheduler/schedule :scheduler/cancel}
                    scheduler-commands)
                 (= #{:deadline-quota/reserve :deadline-quota/release
                      :deadline-quota/expire}
                    quota-commands))
    (fail! "KS23 Module command alphabets drifted"
           {:scheduler scheduler-commands :deadline-quota quota-commands}))
  (when-not (= (mapv :module/spec-id modules/specs) installed-spec-ids)
    (fail! "KS23 injected Host did not resolve the exact installed specs"
           {:descriptors (mapv :module/spec-id modules/specs)
            :resolved installed-spec-ids}))
  (when-not (= :passed (:performance-shape hard-gates))
    (fail! "KS23 performance hard gate failed"
           {:performance performance-runtime :hard-gates hard-gates}))
  (when-not (and (zero? (:errors lint)) (zero? (:warnings lint)))
    (fail! "KS23 lint is not clean" {:lint lint}))
  (when-not (and (true? (:valid-state? soak)) (true? (:quiescent? soak))
                 (true? (:valid-state? chaos)) (true? (:quiescent? chaos)))
    (fail! "KS23 soak or chaos did not converge" {:soak soak :chaos chaos}))
  (when (and (= "verify" evidence-mode)
             (.isFile (io/file remediation-evidence-file)))
    (let [checked-in (edn/read-string (slurp remediation-evidence-file))]
      (canonical/assert-content-id! :kernel-round-4-ks23-remediation
                                    :evidence/id checked-in)
      (when-not (= report checked-in)
        (fail! "Checked-in KS23 remediation evidence differs from derived Gate result"
               {:expected (:evidence/id report)
                :actual (:evidence/id checked-in)}))))
  (when (and (= "verify" evidence-mode)
             (not (.isFile (io/file remediation-evidence-file))))
    (fail! "Checked-in KS23 remediation evidence is missing"
           {:expected/file remediation-evidence-file
            :derived/evidence-id (:evidence/id report)})))

(shutdown-agents)
