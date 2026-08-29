(ns ca.jhuo.cordure.validation
  "Reproducible soak and performance acceptance runners for the v0.3 gates."
  (:require [ca.jhuo.cordure.canonical :as canonical]
            [ca.jhuo.cordure.checkpoint-schema :as checkpoint-schema]
            [ca.jhuo.cordure.coordinator :as coordinator]
            [ca.jhuo.cordure.journal :as journal]
            [ca.jhuo.cordure.kernel :as kernel]
            [ca.jhuo.cordure.lifecycle :as lifecycle]
            [ca.jhuo.cordure.program :as program]
            [ca.jhuo.cordure.progress :as progress]
            [ca.jhuo.cordure.provider :as provider]
            [ca.jhuo.cordure.root :as root]
            [clojure.edn :as edn]))

(def ^:private validation-bootstrap-secret
  "cordure-validation-bootstrap-authority-v0.3")

(def ^:private release-generation-continuation!
  (ns-resolve 'ca.jhuo.cordure.lifecycle
              'release-generation-continuation!))

(def soak-catalog
  (let [semantic {:node-types #{:resource :process}
                  :compiler/version "soak-v1" :adapter-contracts {}
                  :module-specs []}]
    (assoc semantic :catalog/id (canonical/content-id :catalog semantic))))

(def soak-program
  {:definitions
   {:provider {:kind :resource :provides {:service :interface/service-v1}}
    :consumer {:kind :process :requires {:service :interface/service-v1}}}
   :wiring {:consumer/service :provider}
   :resources {} :policies {}})

(defn- fixture []
  (let [normalized (program/normalize-program soak-catalog soak-program)
        build (program/build-artifact soak-catalog
                                      (program/validate-ir soak-catalog normalized)
                                      :jvm)
        journal-store (journal/memory-journal)
        runtime (coordinator/trusted-coordinator journal-store [soak-catalog]
                                                 validation-bootstrap-secret)
        root-store (root/memory-root-store)
        blob-store (root/memory-blob-store)]
    (coordinator/submit-command! runtime
                                 {:command/type :program/register
                                  :program normalized}
                                 "soak-program")
    (coordinator/submit-command! runtime
                                 {:command/type :build/register :build build}
                                 "soak-build")
    (coordinator/submit-command!
     runtime {:command/type :lease/acquire
              :lease {:lease/id :soak/shared :lease/type :provider
                      :adapter :mock :owner-generations #{} :fence 0}}
     "soak-lease")
    (provider/record-readiness!
     runtime (provider/readiness-receipt
              :soak/shared :soak/provider-v1 {:health :passing})
     "soak-provider-readiness")
    {:runtime runtime :journal journal-store :build build
     :root-store root-store :blob-store blob-store}))

(defn- live-counts [state root-store blob-store]
  {:generations (count (remove #(= :released (:generation/status %))
                               (vals (:generations state))))
   :retained-generations
   (count (filter #(= :retained (:generation/status %))
                  (vals (:generations state))))
   :borrowers (count (filter #(= :live (:status %)) (vals (:borrowers state))))
   :processes (count (remove #(contains? #{:stopped :orphaned
                                          :manual-reconciliation}
                                         (:status %))
                             (vals (:processes state))))
   :pending-intents (count (kernel/pending-intent-ids state))
   :outbox (count (filter #(contains? #{:pending :committing :compensating}
                                      (:status %))
                          (vals (:outbox state))))
   :manual (count (concat
                   (filter #(= :manual-reconciliation (:status %))
                           (vals (:intents state)))
                   (filter #(= :manual-reconciliation (:status %))
                           (vals (:outbox state)))
                   (filter #(= :manual-reconciliation (:status %))
                           (vals (:processes state)))))
   :roots (count (root/all-roots root-store))
   :blobs (count (root/all-blob-ids blob-store))
   :obligations (count (progress/pending-obligations
                        state (checkpoint-schema/empty-runtime-context)))})

(defn- allocate-validation-root! [root-store blob-store iteration]
  (let [blob-id (root/put-blob! blob-store
                                (str "validation-artifact:" iteration))
        value (root/make-root :validation/generation :validation/v1
                              {:iteration iteration :artifact/blob-id blob-id})]
    (root/put-root! root-store value)
    (:root/id value)))

(defn- collect-validation-storage! [state root-store blob-store]
  (let [retained-root-ids (set (keys (kernel/root-pin-counts state)))]
    (root/gc-memory-roots! root-store retained-root-ids)
    (root/gc-memory-blobs!
     blob-store (root/referenced-blob-ids (root/all-roots root-store)))))

(defn- maxima [left right]
  (merge-with max left right))

(defn run-cutover-soak!
  "Runs `iterations` deterministic replacement cycles through the public
   Coordinator. Returns semantic evidence separately from machine-dependent
   timing. Optional :max-ms-per-iteration turns a deployment baseline into a
   hard acceptance gate."
  ([iterations] (run-cutover-soak! iterations {}))
  ([iterations {:keys [max-ms-per-iteration]}]
   (when-not (pos-int? iterations)
     (throw (ex-info "Soak iterations must be positive"
                     {:error/type :validation/iterations})))
   (let [{:keys [runtime journal build root-store blob-store]} (fixture)
         counts #(live-counts % root-store blob-store)
         started (System/nanoTime)
         max-live
         (loop [iteration 0 previous nil maxima-so-far
                (counts (coordinator/read-kernel-state runtime))]
           (if (= iteration iterations)
             maxima-so-far
             (let [run-id (keyword (str "soak-run-" iteration))
                   generation-id (keyword (str "soak-generation-" iteration))
                   activation-id (keyword (str "soak-activation-" iteration))
                   fact-root (allocate-validation-root!
                              root-store blob-store iteration)]
               (when previous
                 (coordinator/submit-command!
                  runtime {:command/type :run/begin :run/id run-id}
                  (str "soak-run:" iteration)))
               (coordinator/submit-command!
                runtime {:command/type :generation/stage
                         :generation {:generation/id generation-id
                                      :build/id (:build/id build)
                                      :activation-ids #{activation-id}
                                      :lease-ids #{:soak/shared}
                                      :fact-root fact-root}
                         :activations [{:activation/id activation-id
                                        :generation/id generation-id}]}
                (str "soak-stage:" iteration))
               (coordinator/submit-command!
                runtime {:command/type :generation/ready
                         :generation/id generation-id}
                (str "soak-ready:" iteration))
               (coordinator/submit-command!
               runtime {:command/type :generation/activate
                         :generation/id generation-id}
                (str "soak-activate:" iteration))
               (let [peak (maxima maxima-so-far
                                  (counts (coordinator/read-kernel-state runtime)))]
                 (when previous
                   (coordinator/submit-command!
                    runtime {:command/type :run/complete :run/id run-id
                             :result :drained}
                    (str "soak-complete:" iteration))
                   (release-generation-continuation!
                    runtime nil previous (str "soak-release:" iteration)
                    {:source :generation-drain :generation/id previous})
                   (collect-validation-storage!
                    (coordinator/read-kernel-state runtime)
                    root-store blob-store))
                 (recur (inc iteration) generation-id
                        (maxima peak
                                (counts
                                 (coordinator/read-kernel-state runtime))))))))
         elapsed-ms (/ (double (- (System/nanoTime) started)) 1000000.0)
         state (coordinator/read-kernel-state runtime)
         semantic {:validation/type :cutover-soak-v1
                   :iterations iterations
                   :kernel/root (:kernel/root state)
                   :journal/offset (journal/last-offset journal)
                   :max-live max-live
                   :final-live (counts state)
                   :valid-state? (kernel/valid-state?
                                  state (checkpoint-schema/empty-runtime-context))
                   :quiescent? (progress/quiescent?
                                state (checkpoint-schema/empty-runtime-context))}
         report (assoc semantic
                       :validation/report-id (canonical/content-id
                                              :validation-report semantic)
                       :performance {:elapsed-ms elapsed-ms
                                     :ms-per-iteration (/ elapsed-ms iterations)})]
     (when (and max-ms-per-iteration
                (> (get-in report [:performance :ms-per-iteration])
                   max-ms-per-iteration))
       (throw (ex-info "Soak performance baseline exceeded"
                       {:error/type :validation/performance
                        :report report :limit max-ms-per-iteration})))
     report)))

(defn run-equivalent-effects-chaos!
  "Runs a deterministic long-form schedule through public Coordinator APIs.

   The schedule includes candidate build failure, atomic cutover, old-run drain,
   rollback, logical timeout and Coordinator reconstruction. It deliberately
   keeps external Adapter chaos in the separately restartable crash matrices.
   Semantic counters are content-addressed; wall-clock timing is excluded from
   the report identity."
  ([iterations] (run-equivalent-effects-chaos! iterations {}))
  ([iterations {:keys [seed max-ms-per-iteration]
                :or {seed 0}}]
   (when-not (pos-int? iterations)
     (throw (ex-info "Chaos iterations must be positive"
                     {:error/type :validation/iterations})))
   (let [{:keys [runtime journal build root-store blob-store]} (fixture)
         counts #(live-counts % root-store blob-store)
         started (System/nanoTime)
         outcome
         (loop [iteration 0
                runtime runtime
                active nil
                maxima-so-far (counts (coordinator/read-kernel-state runtime))
                counters {:candidate-failures 0 :cutovers 0 :rollbacks 0
                          :logical-timeouts 0 :coordinator-restarts 0
                          :worker-crashes 0 :provider-failures 0}]
           (if (= iteration iterations)
             {:runtime runtime :max-live maxima-so-far :counters counters}
             (let [slot (+ iteration (long seed))
                   generation-id (keyword (str "chaos-generation-" iteration))
                   activation-id (keyword (str "chaos-activation-" iteration))
                   candidate-fails? (and active (zero? (mod slot 7)))
                   rollback? (and active (zero? (mod slot 5)))
                   old-run-id (keyword (str "chaos-old-run-" iteration))
                   candidate-run-id (keyword (str "chaos-candidate-run-" iteration))
                   candidate-outbox-id (keyword
                                        (str "chaos-candidate-outbox-" iteration))
                   fact-root (allocate-validation-root!
                              root-store blob-store [seed iteration])
                   iteration-peak (atom maxima-so-far)]
               (coordinator/submit-command!
                runtime {:command/type :generation/stage
                         :generation {:generation/id generation-id
                                      :build/id (:build/id build)
                                      :activation-ids #{activation-id}
                                      :lease-ids #{:soak/shared}
                                      :fact-root fact-root}
                         :activations [{:activation/id activation-id
                                        :generation/id generation-id}]}
                (str "chaos-stage:" iteration))
               (if candidate-fails?
                 (do
                   (coordinator/submit-command!
                    runtime {:command/type :run/begin :run/id candidate-run-id
                             :generation/id generation-id :domain :candidate
                             :deadline (+ 500 iteration)
                             :timeout-policy :cancel}
                    (str "chaos-candidate-run:" iteration))
                   (coordinator/submit-command!
                    runtime {:command/type :outbox/stage
                             :outbox {:outbox/id candidate-outbox-id
                                      :run/id candidate-run-id
                                      :type :candidate/evaluation
                                      :payload {:iteration iteration}
                                      :idempotency-key
                                      (str "chaos-candidate:" iteration)}}
                    (str "chaos-candidate-outbox:" iteration))
                   (swap! iteration-peak maxima
                          (counts (coordinator/read-kernel-state runtime)))
                   (coordinator/submit-command!
                    runtime {:command/type :outbox/discard
                             :outbox/id candidate-outbox-id
                             :reason :candidate-sink-consumed}
                    (str "chaos-candidate-discard:" iteration))
                   (coordinator/submit-command!
                    runtime {:command/type :run/complete
                             :run/id candidate-run-id
                             :result :sealed-evaluation-complete}
                    (str "chaos-candidate-complete:" iteration))
                   (coordinator/submit-command!
                    runtime {:command/type :generation/fail
                             :generation/id generation-id
                             :reason :sealed-evaluation-failed}
                    (str "chaos-fail:" iteration))
                   (lifecycle/release-generation!
                    runtime generation-id (str "chaos-release-failed:" iteration))
                   (collect-validation-storage!
                    (coordinator/read-kernel-state runtime)
                    root-store blob-store)
                   (let [restart? (zero? (mod slot 11))
                         next-runtime (if restart?
                                        (coordinator/trusted-coordinator
                                         journal [soak-catalog]
                                         validation-bootstrap-secret)
                                        runtime)]
                     (recur (inc iteration) next-runtime active
                            (maxima @iteration-peak
                                    (counts
                                     (coordinator/read-kernel-state next-runtime)))
                            (cond-> (update counters :candidate-failures inc)
                              restart? (update :coordinator-restarts inc)))))
                 (do
                   (coordinator/submit-command!
                    runtime {:command/type :generation/ready
                             :generation/id generation-id}
                    (str "chaos-ready:" iteration))
                   (when active
                     (coordinator/submit-command!
                      runtime {:command/type :run/begin :run/id old-run-id
                               :deadline (+ 1000 iteration)
                               :timeout-policy :cancel}
                      (str "chaos-old-run:" iteration)))
                   (coordinator/submit-command!
                    runtime {:command/type :generation/activate
                             :generation/id generation-id}
                    (str "chaos-activate:" iteration))
                   (let [peak (maxima @iteration-peak
                                      (counts
                                       (coordinator/read-kernel-state runtime)))]
                     (when active
                       (coordinator/submit-command!
                        runtime {:command/type :run/complete :run/id old-run-id
                                 :result :drained}
                        (str "chaos-complete-old:" iteration))
                       (coordinator/submit-command!
                        runtime {:command/type :generation/retain
                                 :generation/id active}
                        (str "chaos-retain-old:" iteration)))
                     (let [next-active
                           (if rollback?
                             (do
                               (coordinator/submit-command!
                                runtime {:command/type :generation/activate
                                         :generation/id active}
                                (str "chaos-rollback:" iteration))
                               (coordinator/submit-command!
                                runtime {:command/type :generation/retain
                                         :generation/id generation-id}
                                (str "chaos-retain-rolled-back:" iteration))
                               (lifecycle/release-generation!
                                runtime generation-id
                                (str "chaos-release-rolled-back:" iteration))
                               (collect-validation-storage!
                                (coordinator/read-kernel-state runtime)
                                root-store blob-store)
                               active)
                             (do
                               (when active
                                 (lifecycle/release-generation!
                                  runtime active
                                  (str "chaos-release-old:" iteration))
                                 (collect-validation-storage!
                                  (coordinator/read-kernel-state runtime)
                                  root-store blob-store))
                               generation-id))
                           timeout? (zero? (mod slot 3))
                           timeout-id (keyword (str "chaos-timeout-" iteration))
                           worker-crash? (zero? (mod slot 13))
                           provider-failure? (zero? (mod slot 17))
                           process-id (keyword (str "chaos-worker-" iteration))
                           next-activation (first
                                            (sort-by pr-str
                                                     (get-in
                                                      (coordinator/read-kernel-state
                                                       runtime)
                                                      [:generations next-active
                                                       :activation-ids])))
                           peak-after-effects (atom peak)]
                       (when timeout?
                         (coordinator/submit-command!
                          runtime {:command/type :run/begin :run/id timeout-id
                                   :deadline iteration :timeout-policy :cancel}
                          (str "chaos-timeout-run:" iteration))
                         (coordinator/submit-command!
                          runtime {:command/type :progress/timeout :kind :run
                                   :id timeout-id :now iteration}
                          (str "chaos-timeout-fire:" iteration)))
                       (when worker-crash?
                         (coordinator/submit-command!
                          runtime {:command/type :process/register
                                   :process {:process/id process-id
                                             :generation/id next-active
                                             :activation/id next-activation
                                             :process/type :candidate-worker
                                             :lease-ids #{} :root-ids #{}}}
                          (str "chaos-worker-register:" iteration))
                         (doseq [[status suffix]
                                 [[:starting "starting"] [:running "running"]]]
                           (coordinator/submit-command!
                            runtime {:command/type :process/change-status
                                     :process/id process-id :status status}
                            (str "chaos-worker-" suffix ":" iteration)))
                         (swap! peak-after-effects maxima
                                (counts (coordinator/read-kernel-state runtime)))
                         (coordinator/submit-command!
                          runtime {:command/type :process/change-status
                                   :process/id process-id :status :stopping
                                   :reason :simulated-worker-crash}
                          (str "chaos-worker-crash-stopping:" iteration))
                         (coordinator/submit-command!
                          runtime {:command/type :process/change-status
                                   :process/id process-id :status :stopped
                                   :reason :simulated-worker-crash}
                          (str "chaos-worker-crash-stopped:" iteration)))
                       (when provider-failure?
                         (coordinator/submit-command!
                          runtime {:command/type :lease/health
                                   :lease/id :soak/shared :to :failed
                                   :reason :simulated-provider-failure}
                          (str "chaos-provider-fail:" iteration))
                         (coordinator/submit-command!
                          runtime {:command/type :lease/health
                                   :lease/id :soak/shared :to :ready
                                   :reason :provider-recovered}
                          (str "chaos-provider-recover:" iteration)))
                       (let [restart? (zero? (mod slot 11))
                             next-runtime (if restart?
                                            (coordinator/trusted-coordinator
                                             journal [soak-catalog]
                                             validation-bootstrap-secret)
                                            runtime)]
                         (recur (inc iteration) next-runtime next-active
                                (maxima @peak-after-effects
                                        (counts
                                         (coordinator/read-kernel-state
                                          next-runtime)))
                                (cond-> (update counters :cutovers inc)
                                  rollback? (update :rollbacks inc)
                                  timeout? (update :logical-timeouts inc)
                                  worker-crash? (update :worker-crashes inc)
                                  provider-failure? (update :provider-failures inc)
                                  restart? (update :coordinator-restarts inc)))))))))))
         elapsed-ms (/ (double (- (System/nanoTime) started)) 1000000.0)
         runtime (:runtime outcome)
         state (coordinator/read-kernel-state runtime)
         non-released-generations
         (count (remove #(= :released (:generation/status %))
                        (vals (:generations state))))
         manual-count
         (+ (count (filter #(= :manual-reconciliation (:status %))
                           (vals (:intents state))))
            (count (filter #(= :manual-reconciliation (:status %))
                           (vals (:outbox state)))))
         semantic {:validation/type :equivalent-effects-chaos-v1
                   :seed seed :iterations iterations
                   :journal/offset (journal/last-offset journal)
                   :max-live (:max-live outcome)
                   :final-live (counts state)
                   :final-non-released-generations non-released-generations
                   :manual-count manual-count
                   :counters (:counters outcome)
                   :valid-state? (kernel/valid-state?
                                  state (checkpoint-schema/empty-runtime-context))
                   :quiescent? (progress/quiescent?
                                state (checkpoint-schema/empty-runtime-context))}
         report (assoc semantic
                       :validation/report-id
                       (canonical/content-id :validation-report semantic)
                       :performance {:elapsed-ms elapsed-ms
                                     :ms-per-iteration (/ elapsed-ms iterations)})]
     (when-not (and (:valid-state? report) (:quiescent? report)
                    (= 1 non-released-generations)
                    (zero? manual-count)
                    (zero? (get-in report [:final-live :borrowers]))
                    (zero? (get-in report [:final-live :pending-intents])))
       (throw (ex-info "Chaos validation did not converge cleanly"
                       {:error/type :validation/non-quiescent :report report})))
     (when (and max-ms-per-iteration
                (> (get-in report [:performance :ms-per-iteration])
                   max-ms-per-iteration))
       (throw (ex-info "Chaos performance baseline exceeded"
                       {:error/type :validation/performance
                        :report report :limit max-ms-per-iteration})))
     report)))

(def required-adapter-kinds
  #{:workspace :process :database :network-emission})

(def required-reconciliation-branches
  #{:applied :not-executed :unknown-queryable :unknown-unqueryable})

(def required-candidate-probes
  #{:infinite-loop :memory-limit :fork-process :host-interop
    :path-traversal :network-egress :forged-grant :secret-non-disclosure})

(defn deployment-evidence-errors
  "Validates externally produced L3 evidence without inferring missing facts.

   This schema is intentionally strict: launcher attestation alone is not a
   probe result, and local mock matrices cannot stand in for a target Adapter."
  [evidence]
  (let [minimum-iterations (get-in evidence
                                   [:acceptance/thresholds
                                    :minimum-chaos-iterations]
                                   1000)
        adapters (:adapters evidence)
        candidate (:candidate-boundary evidence)
        chaos (:long-chaos evidence)]
    (vec
     (concat
      (when-not (= :single (:coordinator/mode evidence))
        [{:evidence/error :coordinator-mode
          :expected :single :actual (:coordinator/mode evidence)}])
      (when-not (and (true? (get-in evidence [:journal :fsync?]))
                     (string? (get-in evidence [:journal :failure-model])))
        [{:evidence/error :journal-contract}])
      (when-not (and (true? (get-in evidence [:root-store :durable?]))
                     (string? (get-in evidence [:root-store :failure-model])))
        [{:evidence/error :root-store-contract}])
      (when-not (canonical/content-id? :catalog (:catalog/id evidence))
        [{:evidence/error :catalog-identity :actual (:catalog/id evidence)}])
      (when-not (= canonical/canonicalizer-version
                   (:canonicalizer/version evidence))
        [{:evidence/error :canonicalizer-version
          :expected canonical/canonicalizer-version
          :actual (:canonicalizer/version evidence)}])
      (for [kind required-adapter-kinds
            :let [entry (get adapters kind)]
            :when (or (nil? (:contract/id entry))
                      (not= required-reconciliation-branches
                            (set (:reconciliation/branches entry)))
                      (not (true? (:fresh-jvm-crash-matrix/passed? entry))))]
        {:evidence/error :adapter-evidence :adapter/kind kind
         :required-branches required-reconciliation-branches})
      (when-not (= #{:cpu :filesystem :network :process-count}
                   (set (:launcher/enforced candidate)))
        [{:evidence/error :candidate-os-boundary
          :required #{:cpu :filesystem :network :process-count}
          :actual (set (:launcher/enforced candidate))}])
      (for [probe required-candidate-probes
            :when (not= :passed (get-in candidate [:probes probe :status]))]
        {:evidence/error :candidate-probe :probe probe
         :actual (get-in candidate [:probes probe])})
      (when-not (and (>= (long (or (:iterations chaos) 0))
                         (long minimum-iterations))
                     (true? (:valid-state? chaos))
                     (true? (:quiescent? chaos))
                     (zero? (long (or (:unexplained-leaks chaos) -1)))
                     (zero? (long (or (:pending-obligations chaos) -1))))
        [{:evidence/error :long-chaos
          :minimum-iterations minimum-iterations}])
      (when-not (and (number? (get-in evidence [:performance :limit-ms-per-iteration]))
                     (number? (get-in evidence [:performance :observed-ms-per-iteration]))
                     (<= (get-in evidence [:performance :observed-ms-per-iteration])
                         (get-in evidence [:performance :limit-ms-per-iteration])))
        [{:evidence/error :performance-baseline}])))))

(defn assert-deployment-evidence!
  "Returns content-addressed acceptance evidence or throws with every blocker."
  [evidence]
  (let [errors (deployment-evidence-errors evidence)]
    (when (seq errors)
      (throw (ex-info "Deployment evidence does not satisfy the v0.3 L3 gate"
                      {:error/type :validation/deployment-evidence
                       :errors errors})))
    (let [semantic {:validation/type :deployment-evidence-v1
                    :evidence evidence}]
      (assoc semantic :validation/report-id
             (canonical/content-id :validation-report semantic)))))

(defn -main [& [mode argument seed]]
  (case mode
    "soak" (prn (run-cutover-soak! (Long/parseLong argument)))
    "chaos" (prn (run-equivalent-effects-chaos!
                   (Long/parseLong argument)
                   {:seed (Long/parseLong (or seed "0"))}))
    "evidence"
    (try
      (prn (assert-deployment-evidence! (edn/read-string (slurp argument))))
      (catch clojure.lang.ExceptionInfo error
        (binding [*out* *err*]
          (prn {:status :failed
                :error/type (:error/type (ex-data error))
                :errors (:errors (ex-data error))}))
        (System/exit 2)))
    (throw (ex-info "Usage: validation (soak N | chaos N [seed] | evidence FILE)"
                    {:error/type :validation/usage :mode mode}))))
