(ns kernel-round-4-characterization
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.progress-spec :as progress-spec]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.set :as set]
            [clojure.string :as str]))

(def expected-evidence-id
  "kernel-round-4-boundary-baseline:sha256:88461f579826726b9f4a6e448c281ff4fa6014bd9e39aa3d5e6f92b837b7b2b2")

(def baseline-evidence-file
  "doc/evidence/kernel-simplification-round-3-final.edn")

(def evidence-file
  "doc/evidence/kernel-round-4-boundary-baseline.edn")

(def kernel-family-files
  ["src/ca/jhuo/cordure/kernel.clj"
   "src/ca/jhuo/cordure/kernel/broker.clj"
   "src/ca/jhuo/cordure/kernel/event_types.clj"
   "src/ca/jhuo/cordure/kernel/generation.clj"
   "src/ca/jhuo/cordure/kernel/generation_release.clj"
   "src/ca/jhuo/cordure/kernel/outbox.clj"
   "src/ca/jhuo/cordure/kernel/process_inspection.clj"
   "src/ca/jhuo/cordure/kernel/progress_timeout.clj"
   "src/ca/jhuo/cordure/kernel/recovery.clj"
   "src/ca/jhuo/cordure/kernel/resource.clj"
   "src/ca/jhuo/cordure/kernel/run_command.clj"
   "src/ca/jhuo/cordure/kernel/shared.clj"
   "src/ca/jhuo/cordure/progress_spec.clj"])

(defn fail! [message data]
  (throw (ex-info message (assoc data :error/type :round-4/characterization))))

(defn shell! [& args]
  (let [{:keys [exit out err]} (apply shell/sh args)]
    (when-not (zero? exit)
      (fail! "Characterization command failed"
             {:command (vec args) :exit exit :stderr err}))
    (str/trim out)))

(defn source-forms [file]
  (with-open [reader (clojure.lang.LineNumberingPushbackReader. (io/reader file))]
    (loop [forms []]
      (let [form (read {:eof ::eof} reader)]
        (if (= ::eof form) forms (recur (conj forms form)))))))

(def forms-by-file
  (into {} (map (juxt identity source-forms) kernel-family-files)))

(defn definition-form [forms name]
  (some #(when (and (seq? %)
                    (contains? '#{defn defn-} (first %))
                    (= name (second %)))
           %)
        forms))

(defn selector-case [form selector]
  (some #(when (and (seq? %) (= 'case (first %)) (= selector (second %))) %)
        (tree-seq coll? seq form)))

(defn case-branches [case-form]
  (when-not case-form
    (fail! "Expected routing case form is missing" {}))
  (let [clauses (drop 2 case-form)]
    (partition 2 (if (odd? (count clauses)) (butlast clauses) clauses))))

(defn selector-values [selector]
  (if (keyword? selector) [selector] (filter keyword? selector)))

(defn namespace-aliases [ns-form]
  (into {}
        (for [clause (drop 2 ns-form)
              :when (and (seq? clause) (= :require (first clause)))
              spec (rest clause)
              :when (vector? spec)
              :let [options (apply hash-map (rest spec))]
              :when (:as options)]
          [(:as options) (first spec)])))

(def namespace-files
  (into {}
        (for [[file forms] forms-by-file]
          [(second (first forms)) file])))

(def kernel-file "src/ca/jhuo/cordure/kernel.clj")
(def kernel-forms (get forms-by-file kernel-file))
(def kernel-aliases (namespace-aliases (first kernel-forms)))

(defn route-handler [branch operation]
  (some (fn [form]
          (when (and (seq? form) (symbol? (first form))
                     (= operation (name (first form))))
            (first form)))
        (tree-seq coll? seq branch)))

(defn handler-source [handler]
  (if-let [alias (some-> handler namespace symbol)]
    (or (get namespace-files (get kernel-aliases alias))
        (fail! "Routed handler namespace has no tracked source"
               {:handler handler :alias alias}))
    kernel-file))

(defn handler-form [handler branch]
  (if handler
    (let [file (handler-source handler)
          ;; Leaf namespaces are family-scoped and their public handler calls
          ;; private helpers. Analyze the whole leaf file so those transitive
          ;; reads/writes are not silently omitted. Kernel-local handlers stay
          ;; limited to their definition because kernel.clj spans many families.
          form (if (namespace handler)
                 (get forms-by-file file)
                 (definition-form (get forms-by-file file)
                                  (symbol (name handler))))]
      (or form
          (fail! "Routed handler definition is missing"
                 {:handler handler :source/file file})))
    branch))

(defn routed-entries [definition selector operation fallback-owner]
  (let [route (-> (definition-form kernel-forms definition)
                  (selector-case selector))]
    (vec
     (mapcat
      (fn [[route-selector branch]]
        (let [handler (route-handler branch operation)
              owner (or handler fallback-owner)
              source (if handler (handler-source handler) kernel-file)
              form (handler-form handler branch)]
          (for [item (selector-values route-selector)]
            {:item/id item :owner owner :source/file source :analysis/form form})))
      (case-branches route)))))

(def command-routes
  (routed-entries 'decide-base '(:command/type command) "decide" 'kernel/decide))

(def event-routes
  (routed-entries 'evolve-one '(:event/type event) "evolve" 'kernel/evolve-one))

(def state-owner-spec
  {:kernel/root [:derived-projection :kernel kernel-file]
   :journal/offset [:core-authority :journal kernel-file]
   :catalog-trust-root [:core-authority :catalog kernel-file]
   :trusted-catalogs [:core-authority :catalog kernel-file]
   :programs [:core-authority :catalog kernel-file]
   :builds [:core-authority :catalog kernel-file]
   :generations [:core-authority :generation kernel-file]
   :generation-releases [:core-authority :generation-release
                         "src/ca/jhuo/cordure/kernel/generation_release.clj"]
   :activations [:core-authority :generation kernel-file]
   :transitions [:core-authority :transition kernel-file]
   :intents [:core-authority :effect-authority kernel-file]
   :receipts [:core-authority :effect-authority kernel-file]
   :trusted-receipt-ids [:core-authority :effect-authority kernel-file]
   :consumed-acquisition-receipts [:core-authority :effect-authority kernel-file]
   :effect-receipt-owners [:core-authority :effect-authority kernel-file]
   :recovery-tokens [:core-authority :recovery
                     "src/ca/jhuo/cordure/kernel/recovery.clj"]
   :recoveries [:core-authority :recovery
                "src/ca/jhuo/cordure/kernel/recovery.clj"]
   :leases [:core-authority :lease kernel-file]
   :processes [:module-candidate :process
               "src/ca/jhuo/cordure/kernel/process_inspection.clj"]
   :process-task-history [:module-candidate :process
                          "src/ca/jhuo/cordure/kernel/process_inspection.clj"]
   :borrowers [:core-authority :borrower
               "src/ca/jhuo/cordure/kernel/resource.clj"]
   :runs [:module-candidate :run-command
          "src/ca/jhuo/cordure/kernel/run_command.clj"]
   :commands [:module-candidate :run-command
              "src/ca/jhuo/cordure/kernel/run_command.clj"]
   :streams [:module-candidate :run-command
             "src/ca/jhuo/cordure/kernel/run_command.clj"]
   :outbox [:module-candidate :outbox
            "src/ca/jhuo/cordure/kernel/outbox.clj"]
   :grants [:core-authority :effect-authority kernel-file]
   :broker-routes [:module-candidate :broker
                   "src/ca/jhuo/cordure/kernel/broker.clj"]
   :broker-revision-heads [:module-candidate :broker
                          "src/ca/jhuo/cordure/kernel/broker.clj"]
   :broker-revision-history [:module-candidate :broker
                             "src/ca/jhuo/cordure/kernel/broker.clj"]
   :checkpoint-anchors [:core-authority :checkpoint kernel-file]
   :active-generation [:core-authority :generation kernel-file]
   :fence [:core-authority :generation kernel-file]
   :errors [:compatibility :legacy-diagnostics kernel-file]
   :audit [:core-authority :audit kernel-file]
   :refinement/desired [:derived-projection :refinement kernel-file]
   :request-tombstones [:core-authority :journal kernel-file]
   :event-tombstones [:core-authority :journal kernel-file]})

(def state-ledger
  (vec
   (for [[slot [classification owner file]] (sort-by key state-owner-spec)]
     {:item/id slot :classification classification :owner owner
      :source/file file})))

(defn tracked-files []
  (set (str/split-lines (shell! "git" "ls-files"))))

(defn validate-ledger! [inventory ledger tracked]
  (let [ids (mapv :item/id ledger)
        frequencies (frequencies ids)
        duplicates (into (sorted-map)
                         (filter (fn [[_ count]] (> count 1)) frequencies))
        ledger-set (set ids)
        missing (set/difference inventory ledger-set)
        extra (set/difference ledger-set inventory)
        missing-owner (vec (filter #(nil? (:owner %)) ledger))
        untracked (->> ledger (map :source/file) set
                       (remove tracked) sort vec)]
    (when (or (seq duplicates) (seq missing) (seq extra)
              (seq missing-owner) (seq untracked))
      (fail! "Ownership ledger is not exact"
             {:duplicates duplicates :missing missing :extra extra
              :missing-owner missing-owner :untracked-sources untracked}))
    ledger))

(defn assert-derived-counts! [value]
  (let [forbidden (set (filter #(and (keyword? %)
                                     (contains? #{"declared/count" "manual/count"
                                                 "expected/count"}
                                                (str (when-let [ns (namespace %)]
                                                       (str ns "/"))
                                                     (name %))))
                               (tree-seq coll? seq value)))]
    (when (seq forbidden)
      (fail! "Hand-filled count field is forbidden" {:keys forbidden})))
  value)

(defn rejected? [f]
  (try (f) false (catch clojure.lang.ExceptionInfo _ true)))

(defn mutation-gate [inventory ledger tracked]
  (let [first-entry (first ledger)
        cases
        {:missing-owner
         (rejected? #(validate-ledger! inventory
                                      (assoc-in ledger [0 :owner] nil) tracked))
         :duplicate-owner
         (rejected? #(validate-ledger! inventory (conj ledger first-entry) tracked))
         :hand-filled-count
         (rejected? #(assert-derived-counts! {:declared/count (count ledger)}))
         :untracked-source
         (rejected? #(validate-ledger!
                      inventory
                      (assoc-in ledger [0 :source/file]
                                "src/ca/jhuo/cordure/untracked.clj")
                      tracked))}]
    (when-not (every? true? (vals cases))
      (fail! "Characterization mutation gate is ineffective" {:cases cases}))
    cases))

(def write-operations
  #{"assoc" "assoc-in" "update" "update-in" "dissoc"})

(defn write-slots [form state-slots]
  (set
   (mapcat
    (fn [node]
      (when (and (seq? node) (symbol? (first node))
                 (contains? write-operations (name (first node))))
        ;; Threaded forms omit the state argument; direct calls retain it.
        ;; Preserve key/value positions so a value such as `:audit` is not
        ;; misclassified as a root write merely because it names a State slot.
        (let [operation (name (first node))
              arguments (vec (rest node))
              threaded? (or (keyword? (first arguments))
                            (sequential? (first arguments)))
              keys-or-paths
              (case operation
                "assoc" (take-nth 2 (drop (if threaded? 0 1) arguments))
                "dissoc" (drop (if threaded? 0 1) arguments)
                "update" [(nth arguments (if threaded? 0 1) nil)]
                ("assoc-in" "update-in")
                [(nth arguments (if threaded? 0 1) nil)]
                [])]
          (filter state-slots
                  (map #(if (sequential? %) (first %) %) keys-or-paths)))))
    (tree-seq coll? seq form))))

(defn mentioned-slots [form state-slots]
  (set (filter state-slots (tree-seq coll? seq form))))

(defn public-route-entry [entry state-slots]
  (let [writes (write-slots (:analysis/form entry) state-slots)
        mentions (mentioned-slots (:analysis/form entry) state-slots)]
    (-> entry
        (dissoc :analysis/form)
        (update :owner str)
        ;; Mentions are a conservative read/dependency set. A path can be both
        ;; read and written, so writes are intentionally not subtracted.
        (assoc :state/reads mentions
               :state/writes writes))))

(defn invariant-ledger []
  (let [occurrences
        (reduce
         (fn [result file]
           (reduce #(update %1 %2 (fnil conj #{}) file)
                   result
                   (map (comp keyword second)
                        (re-seq #":invariant\s+:([^\s}\])]+)" (slurp file)))))
         (sorted-map) kernel-family-files)]
    (vec
     (for [[invariant files] occurrences
           :let [owner-file (or (first (remove #{kernel-file} (sort files)))
                                (first (sort files)))]]
       {:item/id invariant :owner owner-file :source/file owner-file
        :source/occurrences files}))))

(defn progress-ledger []
  (vec
   (for [[kind source location] progress-spec/kind-sources
         :let [slot (if (= :table source) location :borrowers)
               {:keys [owner source/file]}
               (first (filter #(= slot (:item/id %)) state-ledger))]]
     {:item/id kind :owner owner :source/file file
      :progress/source source :state/path [slot]})))

(def effect-capabilities
  {:generation #{:intent-authority :borrower-lifetime :lease-lifetime}
   :generation-release #{:intent-authority :lease-lifetime}
   :intent #{:effect-dispatch}
   :receipt #{:trusted-effect-ingress}
   :lease #{:physical-resource-lifetime}
   :recovery #{:effect-reconciliation}
   :inspection #{:inspection-effect}
   :process #{:process-effect}
   :outbox #{:outbox-effect}
   :command #{:application-effect}
   :broker #{:borrower-lifetime}})

(defn item-family [item]
  (keyword (or (namespace item) "unqualified")))

(defn family-contracts [commands events]
  (let [entries (concat (map #(assoc % :route/type :command) commands)
                        (map #(assoc % :route/type :event) events))]
    (into
     (sorted-map)
     (for [[family members] (group-by (comp item-family :item/id) entries)
           :let [command-members (filter #(= :command (:route/type %)) members)
                 event-members (filter #(= :event (:route/type %)) members)
                 reads (apply set/union #{} (map :state/reads members))
                 writes (apply set/union #{} (map :state/writes members))]]
       [family
        {:commands (set (map :item/id command-members))
         :events (set (map :item/id event-members))
         :state/reads reads
         :state/writes writes
         :effect/capabilities (get effect-capabilities family #{})
         :replay/dependencies
         (cond-> #{}
           (seq command-members) (conj :historical-command-decide)
           (seq event-members) (conj :historical-event-evolve))
         :migration/dependencies
         (cond-> #{:journal-format-2}
           (seq writes) (conj :checkpoint-schema-3))
         :source/files (set (map :source/file members))}]))))

(defn cross-domain-graph [families]
  (let [owners (into {} (map (juxt :item/id identity) state-ledger))]
    (vec
     (for [[family {:keys [state/writes]}] families
           [access slots] [[:read (get-in families [family :state/reads])]
                           [:write writes]]
           slot (sort slots)
           :let [{target-owner :owner classification :classification}
                 (get owners slot)]
           :when (not= family target-owner)]
       {:from/family family :access access :to/state-path [slot]
        :to/owner target-owner :to/classification classification
        :explanation
        (cond
          (= :read access) :closed-world-handler-depends-on-foreign-authority
          (= :core-authority classification)
          :closed-world-handler-mediates-core-authority
          :else :closed-world-handler-coordinates-another-domain)}))))

(def scheduler-change-surface
  [{:source/file "src/ca/jhuo/cordure/kernel.clj"
    :reason #{:root-state :command-routing :event-evolution :invariant}}
   {:source/file "src/ca/jhuo/cordure/kernel/event_types.clj"
    :reason #{:journal-event-alphabet}}
   {:source/file "src/ca/jhuo/cordure/progress_spec.clj"
    :reason #{:obligation-inventory}}
   {:source/file "src/ca/jhuo/cordure/equivalence.clj"
    :reason #{:observable-projection}}
   {:source/file "src/ca/jhuo/cordure/checkpoint.clj"
    :reason #{:persistent-root-schema :migration}}
   {:source/file "src/ca/jhuo/cordure/journal.clj"
    :reason #{:trusted-fired-ingress :replay-admission}}
   {:source/file "src/ca/jhuo/cordure/coordinator.clj"
    :reason #{:effect-crash-reconcile :trusted-ingress}}
   {:source/file "src/ca/jhuo/cordure/catalog_runtime.clj"
    :reason #{:adapter-version-pinning}}])

(try
  (let [tracked (tracked-files)
        untracked-source (shell! "git" "ls-files" "--others"
                                 "--exclude-standard" "--" "src")
        state-inventory (set (keys (kernel/initial-state)))
        routed-command-inventory (set (map :item/id command-routes))
        application-commands (set kernel/command-types)
        trusted-commands (set/difference routed-command-inventory
                                         application-commands)
        event-inventory (set kernel/event-types)
        invariant-entries (invariant-ledger)
        invariant-inventory (set (map :item/id invariant-entries))
        progress-entries (progress-ledger)
        progress-inventory (set (map first progress-spec/kind-sources))
        commands (mapv #(public-route-entry % state-inventory) command-routes)
        events (mapv #(public-route-entry % state-inventory) event-routes)
        command-owners (mapv #(select-keys % [:item/id :owner :source/file])
                             commands)
        event-owners (mapv #(select-keys % [:item/id :owner :source/file])
                           events)
        baseline (edn/read-string (slurp baseline-evidence-file))
        _ (canonical/assert-content-id! :kernel-simplification-round-3-final
                                        :evidence/id baseline)
        baseline-contracts (get-in baseline [:metrics :contracts])
        fresh-jvm-files (->> tracked
                             (filter #(str/starts-with?
                                       % "test/ca/jhuo/cordure/fresh_jvm_"))
                             sort vec)
        ledgers {:state state-ledger :commands command-owners
                 :events event-owners
                 :invariants invariant-entries :progress progress-entries}
        _ (when (seq untracked-source)
            (fail! "Untracked production source exists"
                   {:files (str/split-lines untracked-source)}))
        _ (validate-ledger! state-inventory state-ledger tracked)
        _ (validate-ledger! routed-command-inventory command-owners tracked)
        _ (validate-ledger! event-inventory event-owners tracked)
        _ (validate-ledger! invariant-inventory invariant-entries tracked)
        _ (validate-ledger! progress-inventory progress-entries tracked)
        _ (doseq [{:keys [source/file]} scheduler-change-surface]
            (when-not (contains? tracked file)
              (fail! "Scheduler change-surface source is not tracked"
                     {:source/file file})))
        _ (when-not (and (= journal/event-types event-inventory)
                         (empty? (set/intersection application-commands
                                                   trusted-commands))
                         (= routed-command-inventory
                            (set/union application-commands trusted-commands))
                         (= (:state-slots baseline-contracts)
                            (count state-inventory))
                         (= (:application-commands baseline-contracts)
                            (count application-commands))
                         (= (:trusted-commands baseline-contracts)
                            (count trusted-commands))
                         (= (:commands baseline-contracts)
                            (count routed-command-inventory))
                         (= (:events baseline-contracts)
                            (count event-inventory))
                         (= (:invariants baseline-contracts)
                            (count invariant-inventory)))
            (fail! "Runtime/source inventories drift from the signed round-3 baseline"
                   {:baseline baseline-contracts
                    :actual {:state-slots (count state-inventory)
                             :application-commands (count application-commands)
                             :trusted-commands (count trusted-commands)
                             :commands (count routed-command-inventory)
                             :events (count event-inventory)
                             :invariants (count invariant-inventory)}}))
        families (family-contracts commands events)
        cross-domain (cross-domain-graph families)
        semantic
        {:evidence/type :kernel-round-4-boundary-baseline
         :baseline/commit (shell! "git" "rev-parse" "HEAD")
         :production-semantics/change :none
         :inventory/counts
         (into (sorted-map)
               (map (fn [[kind ledger]] [kind (count ledger)]) ledgers))
         :commands {:application-facing application-commands
                    :trusted/internal trusted-commands
                    :routed routed-command-inventory}
         :analysis/method
         {:routing :top-level-case-forms
          :reads :conservative-runtime-slot-mentions-in-routed-handler-source
          :writes :literal-root-paths-in-assoc-update-forms
          :leaf-helper-closure :whole-family-namespace
          :limitation :static-over-approximation-requires-human-review}
         :ownership ledgers
         :family/contracts families
         :cross-domain {:edges cross-domain
                        :broker-authority-edges
                        (vec (filter #(= :broker (:from/family %)) cross-domain))
                        :process-authority-edges
                        (vec (filter #(= :process (:from/family %)) cross-domain))
                        :outbox-authority-edges
                        (vec (filter #(= :outbox (:from/family %)) cross-domain))}
         :closed-world-scheduler/change-surface scheduler-change-surface
         :frozen-baselines
         {:source/evidence-id (:evidence/id baseline)
          :source/commit (:implementation/commit baseline)
          :full-ci (get-in baseline [:validation :full-ci])
          :fresh-jvm {:status :covered-by-round-3-full-ci
                      :test/files fresh-jvm-files}
          :soak (get-in baseline [:validation :soak-100])
          :chaos [(get-in baseline [:validation :chaos-100-20260820])
                  (get-in baseline [:validation :chaos-100-20260821])]
          :performance {:status :not-measured-in-round-3
                        :policy :record-reference-without-inventing-thresholds}}
         :gate
         {:exact-ledgers? true
          :journal-event-inventory-equal? true
          :application-trusted-disjoint? true
          :all-cross-writes-explained?
          (every? (comp some? :explanation)
                  (filter #(= :write (:access %)) cross-domain))
          :mutation-cases (mutation-gate state-inventory state-ledger tracked)
          :hand-filled-counts? false
          :untracked-production-source? false}}
        report (canonical/with-content-id
                :kernel-round-4-boundary-baseline :evidence/id
                (assert-derived-counts! semantic))
        _ (when (.isFile (io/file evidence-file))
            (let [checked-in (edn/read-string (slurp evidence-file))]
              (canonical/assert-content-id!
               :kernel-round-4-boundary-baseline :evidence/id checked-in)
              (when-not (= report checked-in)
                (fail! "Checked-in round-4 evidence does not match the runner"
                       {:evidence/file evidence-file
                        :expected (:evidence/id report)
                        :actual (:evidence/id checked-in)}))))]
    (prn report)
    (when (and expected-evidence-id
               (not= expected-evidence-id (:evidence/id report)))
      (fail! "Kernel round-4 characterization drift"
             {:expected expected-evidence-id :actual (:evidence/id report)})))
  (catch clojure.lang.ExceptionInfo error
    (binding [*out* *err*]
      (prn (merge {:error (.getMessage error)
                   :cause/class (some-> error .getCause class str)
                   :cause/message (some-> error .getCause .getMessage)}
                  (ex-data error))))
    (System/exit 2)))

(shutdown-agents)
