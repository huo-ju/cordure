(ns kernel-round-4-ks22-gate
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.kernel.event-types :as kernel-event-types]
            [ca.jhuo.cordure.module-runtime :as module-runtime]
            [ca.jhuo.cordure.module-seam-test :as fixture]
            [ca.jhuo.cordure.validation :as validation]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test :as test]))

(def evidence-file "doc/evidence/kernel-round-4-ks22.edn")
(def approval-file "doc/evidence/kernel-round-4-ks22-approval.edn")
(def ks19-file "doc/evidence/kernel-round-4-ks19.edn")
(def ks21-file "doc/evidence/kernel-round-4-ks21.edn")

(def central-semantic-files
  #{"src/ca/jhuo/cordure/checkpoint_schema.clj"
    "src/ca/jhuo/cordure/coordinator.clj"
    "src/ca/jhuo/cordure/dispatcher.clj"
    "src/ca/jhuo/cordure/equivalence.clj"
    "src/ca/jhuo/cordure/kernel.clj"
    "src/ca/jhuo/cordure/kernel/event_types.clj"
    "src/ca/jhuo/cordure/progress.clj"})

(def generic-host-files
  #{"src/ca/jhuo/cordure/module_runtime.clj"
    "src/ca/jhuo/cordure/module_seam.clj"})

(defn- fail! [message data]
  (throw (ex-info message (assoc data :error/type :ks22/gate))))

(defn- shell! [& args]
  (let [{:keys [exit out err] :as result} (apply shell/sh args)]
    (when-not (zero? exit)
      (fail! "KS22 validation command failed"
             {:command args :exit exit :stdout out :stderr err}))
    result))

(defn- source-forms [file]
  (binding [*read-eval* false]
    (with-open [reader (clojure.lang.LineNumberingPushbackReader.
                        (io/reader file))]
      (loop [forms []]
        (let [form (read {:eof ::eof} reader)]
          (if (= ::eof form) forms (recur (conj forms form))))))))

(defn- definition-form [forms definition]
  (some #(when (and (seq? %) (contains? '#{defn defn-} (first %))
                    (= definition (second %))) %)
        forms))

(defn- routed-command-types []
  (let [definition (definition-form
                    (source-forms "src/ca/jhuo/cordure/kernel.clj")
                    'decide-base)
        route (some #(when (and (seq? %) (= 'case (first %))
                                (= '(:command/type command) (second %))) %)
                    (tree-seq coll? seq definition))
        clauses (drop 2 route)
        branches (partition 2 (if (odd? (count clauses))
                                (butlast clauses) clauses))]
    (when-not route
      (fail! "Kernel command routing case is not derivable" {}))
    (set (mapcat (fn [[selector _]]
                   (if (keyword? selector) [selector]
                       (filter keyword? selector)))
                 branches))))

(defn- public-probe-command [command-type]
  (cond-> {:command/type command-type}
    (= :generation/release command-type)
    (assoc :release/provenance {:source :external})))

(defn- publicly-reachable-command-types []
  ;; Execute the public Coordinator ingress and replace only its private core
  ;; handoff with an observation point. The measured set is therefore not a
  ;; second spelling of the Kernel registry count.
  (let [reached (atom #{})
        core-var (ns-resolve 'ca.jhuo.cordure.coordinator
                             'submit-command-core!)]
    (when-not core-var
      (fail! "Coordinator core handoff is not independently probeable" {}))
    (with-redefs-fn
      {core-var (fn [_ command _]
                  (swap! reached conj (:command/type command))
                  :publicly-reached)}
      #(doseq [command-type kernel/command-types]
         (try
           (coordinator/submit-command!
            {:telemetry nil} (public-probe-command command-type)
            (str "ks22-public-reachability-" (name command-type)))
           (catch clojure.lang.ExceptionInfo _))))
    @reached))

(defn- implementation-commit []
  (str/trim
   (:out (shell! "git" "rev-list" "-1"
                 "--grep=^Quarantine terminal KS22 invariant projections$"
                 "HEAD"))))

(defn- test-result [namespace]
  (let [result (test/run-tests namespace)]
    (when-not (and (zero? (:fail result)) (zero? (:error result)))
      (fail! "KS22 targeted matrix failed" {:result result}))
    {:tests (:test result) :assertions (:pass result)
     :failures (:fail result) :errors (:error result)}))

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
          (sort-by first)
          vec))))

(defn- build-ci-result []
  (let [{:keys [out]} (shell! "clojure" "-T:build" "ci")
        [_ tests assertions]
        (re-find #"Ran ([0-9]+) tests containing ([0-9]+) assertions\." out)
        jars (->> (file-seq (io/file "target"))
                  (filter #(.isFile %))
                  (filter #(str/ends-with? (.getName %) ".jar")) vec)]
    (when-not (and tests assertions (= 1 (count jars)))
      (fail! "KS22 build output or JAR inventory is incomplete"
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

(defn- diff-audit [baseline implementation]
  (let [range (str baseline ".." implementation)
        changed (-> (shell! "git" "diff" "--name-only" range "--" "src")
                    :out str/split-lines (->> (remove str/blank?) set))
        numstat-lines (-> (shell! "git" "diff" "--numstat" range "--"
                                  "src" "test" "script" "doc")
                          :out str/split-lines)
        numstat (into {}
                      (map (fn [line]
                             (let [[adds deletes file] (str/split line #"\t")]
                               [file {:insertions (parse-long adds)
                                      :deletions (parse-long deletes)}])))
                      numstat-lines)
        patch (:out (shell! "git" "diff" "--unified=0" range "--" "src"))
        forbidden (->> (str/split-lines patch)
                       (filter #(and (str/starts-with? % "+")
                                     (not (str/starts-with? % "+++"))
                                     (re-find #"(?i)scheduler|timer|deadline-quota"
                                              %))) vec)
        untracked-source (-> (shell! "git" "ls-files" "--others"
                                     "--exclude-standard" "--" "src")
                             :out str/split-lines
                             (->> (remove str/blank?) vec))]
    (shell! "git" "diff" "--check" baseline implementation)
    (shell! "git" "diff" "--check")
    (when (or (seq forbidden) (seq untracked-source))
      (fail! "KS22 production diff violates its declared boundary"
             {:forbidden-added-lines forbidden
              :untracked-source untracked-source}))
    {:status :passed
     :source/files changed
     :central-semantic/files (set/intersection changed central-semantic-files)
     :generic-host/files (set/intersection changed generic-host-files)
     :other-source/files
     (set/difference changed central-semantic-files generic-host-files)
     :numstat numstat
     :forbidden-added-lines forbidden :untracked-source untracked-source}))

(defn- semantic-validation [report]
  (dissoc report :performance))

(let [approval (edn/read-string (slurp approval-file))
      ks19 (edn/read-string (slurp ks19-file))
      ks21 (edn/read-string (slurp ks21-file))
      baseline (:execution-baseline/commit approval)
      implementation (implementation-commit)
      diff (diff-audit baseline implementation)
      routed (routed-command-types)
      publicly-reachable (publicly-reachable-command-types)
      module-control-types
      (set (filter #(= "module" (namespace %)) kernel/command-types))
      module-outer-events
      (set (filter #(= "module" (namespace %)) kernel/event-types))
      module-local-commands (set (keys (:command-schemas fixture/spec-v2)))
      module-host-controls (set (keys (:control-schemas fixture/spec-v2)))
      module-local-events (set (keys (:event-schemas fixture/spec-v2)))
      targeted (test-result 'ca.jhuo.cordure.module-seam-test)
      lint (lint-result)
      soak (semantic-validation (validation/run-cutover-soak! 100))
      chaos (semantic-validation
             (validation/run-equivalent-effects-chaos! 100 {:seed 20260823}))
      build (build-ci-result)
      semantic
      {:evidence/type :kernel-round-4-ks22
       :approval/id (:approval/id approval)
       :baseline/commit baseline
       :implementation/commit implementation
       :stage :KS22 :status :code-complete
       :production-rollout :not-approved
       :schema {:checkpoint/read checkpoint-schema/readable-schema-versions
                :checkpoint/write kernel/checkpoint-schema-version
                :state/slots (count (kernel/initial-state))
                :journal/format journal/journal-format-version}
       :inventory
       {:historical-production
        {:source/evidence-id (:evidence/id ks21)
         :routed-commands (get-in ks21 [:commands :routed/count])
         :application-registry
         (get-in ks21 [:commands :application-registry/count])
         :events (get-in ks21 [:journal :event-alphabet/count])}
        :ks19-isolated-public-reachability
        (assoc (get-in ks19 [:inventory
                             :publicly-reachable-application-commands])
               :source/evidence-id (:evidence/id ks19))
        :current-production
        {:routed-commands/count (count routed)
         :routed-commands/alphabet routed
         :application-registry/count (count kernel/command-types)
         :application-publicly-reachable/count (count publicly-reachable)
         :application-publicly-reachable/alphabet publicly-reachable
         :application-publicly-reachable/basis
         :coordinator-public-ingress-to-private-core-handoff-probe
         :module-control/alphabet module-control-types
         :outer-events/count (count kernel/event-types)
         :module-outer-events/alphabet module-outer-events}
        :installed-fixture
        {:module/id (:module/id fixture/spec-v2)
         :module/version (:module/version fixture/spec-v2)
         :commands/alphabet module-local-commands
         :host-controls/alphabet module-host-controls
         :events/alphabet module-local-events}}
       :contract
       {:host-resolved-installed-exact-spec-version-only? true
        :low-level-registry-spec-api/persistent-path? false
        :handler/trust :trusted-in-process-code
        :handler-sandbox? false
        :determinism/probe :output-repeatability-only
        :platform-capability-allowlist :runtime-context-owned
        :mediated-request-types #{:kernel/intent-request
                                  :kernel/borrower-request}
        :receipt-correlation :kernel-derived-and-persisted
        :late-receipt-delivery :historical-exact-authority-projection
        :receipt-persistence-independent-of-notification? true
        :receipt-notification-preflight
        #{:decide :ordered-event-evolve :local-state-schema
          :module-invariants}
        :trusted-signal-ingress :dispatcher-capability-subject-bound
        :public-business-vs-host-control-alphabets :disjoint
        :upgrade-borrower-holdings :atomically-transferred
        :lifecycle
        {:delivery :explicit-module-events-one-bounded-pass
         :subscription-allowlist
         kernel-event-types/lifecycle-subscription-types
         :failure-isolation :ordered-complete-preflight
         :failure-state :manual-reconciliation-quarantine
         :borrower-on-failure :remains-live
         :invariant-admission
         {:active :executable-projection
          :manual-reconciliation :core-record-only
          :retired :core-record-only}}
        :progress {:invariants :aggregated
                   :obligations :deadline-and-manual-timeout-required
                   :revoked-authority-exit :executable-progress-timeout
                   :observable :host-projected
                   :contextless-nonempty-state :fail-closed}}
       :authority-counterexamples
       {:exact-host :missing-or-future-spec-version
        :platform-allowlist :spec-self-declaration-alone
        :intent-mediation :handler-direct-core-intent-write
        :borrower-mediation :handler-direct-borrower-write
        :receipt-correlation :application-forged-receipt-target
        :trusted-signal :application-forged-subject-or-fence
        :host-control :publicly-nested-reserved-command
        :retire-guard :pending-intent-or-local-obligation
        :progress-context :silent-module-obligation-omission}
       :change-surface diff
       :validation
       {:targeted targeted :full-ci (:full-ci build)
        :receipt-failure-isolation
        {:mutations #{:decide-throws :evolve-throws
                      :evolve-invalid-state-schema :invariant-fails}
         :journal :memory-journal
         :event-order [:receipt/recorded :module/notification-failed
                       :request/committed]
         :receipt-events 1 :notification-failure-events 1
         :duplicate-request :no-offset-advance}
        :lifecycle-failure-isolation
        {:mutations #{:decide-throws :unknown-module-event
                      :evolve-throws :evolve-invalid-state-schema
                      :candidate-suffix-invariant-fails
                      :quarantine-projection-returns-violation
                      :quarantine-projection-throws
                      :one-of-two-modules-fails}
         :base-event :generation/revoked
         :journal :memory-journal
         :generation-status :revoked
         :failure-state :manual-reconciliation
         :borrower-status :live
         :hidden-module-obligations 0
         :post-quarantine-core-command :persists
         :terminal-invariant-projections :not-executed
         :healthy-active-invariant-admission :enforced
         :replay :exact
         :duplicate-request :no-offset-advance}
        :fresh-replay {:status :passed
                       :basis :generic-install-command-signal-upgrade-retire}
        :soak soak :chaos chaos :jar (:jar build)
        :clj-kondo lint :diff-check (select-keys diff
                                                 [:status
                                                  :forbidden-added-lines
                                                  :untracked-source])}
       :limitations
       #{:module-handlers-remain-trusted-in-process-code
         :no-handler-io-or-side-effect-isolation
         :notification-preflight-relies-on-trusted-repeatable-handlers
         :single-generic-fixture-only
         :scheduler-and-second-module-deferred-to-ks23
         :performance-shape-not-yet-two-module-measured
         :production-rollout-not-approved
         :consult-expert-skill-unavailable}
       :next-stage {:KS23 :not-approved-not-executed}}
      report (canonical/with-content-id :kernel-round-4-ks22 :evidence/id
                                        semantic)]
  (canonical/assert-content-id! :kernel-round-4-ks22-approval :approval/id
                                approval)
  (canonical/assert-content-id! :kernel-round-4-ks19 :evidence/id ks19)
  (canonical/assert-content-id! :kernel-round-4-ks21 :evidence/id ks21)
  (when (str/blank? implementation)
    (fail! "KS22 implementation commit is not derivable" {}))
  (when-not (= #{3 4} checkpoint-schema/readable-schema-versions)
    (fail! "Checkpoint read schema drift" {}))
  (when-not (= 4 kernel/checkpoint-schema-version)
    (fail! "Checkpoint writer schema drift" {}))
  (when-not (= 2 journal/journal-format-version)
    (fail! "Journal format drift" {}))
  (when-not (= module-control-types
               #{:module/install :module/command :module/upgrade :module/retire})
    (fail! "Generic Module control alphabet drift"
           {:actual module-control-types}))
  (when-not (= module-outer-events
               #{:module/installed :module/emitted :module/upgraded
                 :module/retired :module/borrower-updated
                 :module/notification-failed})
    (fail! "Generic Module outer event alphabet drift"
           {:actual module-outer-events}))
  (when-not (and (set/subset? kernel/command-types routed)
                 (contains? routed :module/signal))
    (fail! "Routed and public command inventories disagree"
           {:routed routed :application kernel/command-types}))
  (when-not (= kernel/command-types publicly-reachable)
    (fail! "Coordinator public reachability differs from Application registry"
           {:registry kernel/command-types
            :publicly-reachable publicly-reachable}))
  (when-not (and (= module-runtime/host-control-command-types
                     module-host-controls)
                 (empty? (set/intersection module-local-commands
                                           module-host-controls)))
    (fail! "Installed fixture mixes public commands with Host controls"
           {:commands module-local-commands :controls module-host-controls}))
  (when-not (= #{:generation/activated :generation/draining
                 :generation/failed :generation/released
                 :generation/retained :generation/revoked}
               kernel-event-types/lifecycle-subscription-types)
    (fail! "Core lifecycle subscription allowlist drift"
           {:actual kernel-event-types/lifecycle-subscription-types}))
  (when-not (set/subset? kernel-event-types/lifecycle-subscription-types
                         kernel/event-types)
    (fail! "Lifecycle allowlist contains a non-Core event"
           {:allowlist kernel-event-types/lifecycle-subscription-types}))
  (when-not (and (zero? (:errors lint)) (zero? (:warnings lint)))
    (fail! "KS22 lint is not clean" {:lint lint}))
  (when-not (and (true? (:valid-state? soak)) (true? (:quiescent? soak))
                 (true? (:valid-state? chaos)) (true? (:quiescent? chaos)))
    (fail! "KS22 soak or chaos did not converge" {:soak soak :chaos chaos}))
  (when (.isFile (io/file evidence-file))
    (let [checked-in (edn/read-string (slurp evidence-file))]
      (canonical/assert-content-id! :kernel-round-4-ks22 :evidence/id
                                    checked-in)
      (when-not (= report checked-in)
        (fail! "Checked-in KS22 evidence differs from derived Gate result"
               {:expected (:evidence/id report)
                :actual (:evidence/id checked-in)}))))
  (prn report))

(shutdown-agents)
