(ns ca.jhuo.harness.capability-cohort
  "Frozen six-case cohorts. Each phase executes in a new JVM; all planned outcomes remain."
  (:refer-clojure :exclude [run!])
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.capability-lifecycle :as lifecycle]
            [ca.jhuo.harness.capability-query :as query]
            [ca.jhuo.harness.capability-runner :as pilot]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.process :as process]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.workspace :as workspace]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]
           [java.time Instant]))

(def case-ids [:cli-help :command-query :config-overlay :long-log-repair :checker-lifecycle :continued-development])
(defn emit! [x] (prn (assoc x :at (str (Instant/now)))) (flush))
(defn save! [root relative value] (fixture/write! root relative (with-out-str (pprint/pprint value))))
(defn save-raw! [root relative value] (fixture/write! root relative (str (pr-str value) "\n")))
(defn read! [root relative] (files/decode (slurp (str (.resolve (files/path root) relative)))))
(defn ensure! [condition code] (when-not condition (throw (ex-info (name code) {:error/type code}))))
(defn exists? [p] (Files/exists (files/path p) (make-array LinkOption 0)))

(defn toolchain []
  (let [rg (workspace/executable! "rg")]
    {:rg {:path rg :sha256 (files/sha256-file (files/path rg))}}))

(defn verify-toolchain! [tools]
  (ensure! (and (string? (get-in tools [:rg :path])) (string? (get-in tools [:rg :sha256])))
           :capability/toolchain-required)
  (doseq [[_ {:keys [path sha256]}] tools]
    (ensure! (and (.isAbsolute (files/path path))
                  (= path (workspace/executable! path))
                  (= sha256 (files/sha256-file (files/path path))))
             :capability/toolchain-changed)))

(defn source-manifest [repository]
  (vec (mapcat (fn [relative]
                 (let [p (.resolve (files/path repository) relative)]
                   (if (Files/isDirectory p (make-array LinkOption 0))
                     (map #(update % :path (fn [path] (str relative "/" path))) (fixture/manifest p))
                     [{:path relative :sha256 (files/sha256-file p)}])))
               ["harness/src" "harness/resources" "harness/dev" "harness/test" "harness/integration"
                "cordure/src" "cordure/test" "harness/deps.edn" "cordure/deps.edn"
                "harness/doc/coding-capability-suite-v1.edn"])))

(defn protected-changes [case-id before after]
  (let [by-path (into {} (map (juxt :path identity)) after)]
    (filterv #(and (or (fixture/protected? case-id (:path %))
                       (and (= :checker-lifecycle case-id)
                            (or (str/starts-with? (:path %) "src/") (str/starts-with? (:path %) "phase2/"))))
                   (not= % (get by-path (:path %)))) before)))

(defn grade-project! [workspace mounts case-id phase before]
  (let [after (fixture/manifest workspace)
        checks (into [(grader/public-tests! workspace mounts)]
                     (case case-id
                       :cli-help (grader/cli-checks! workspace mounts)
                       (:command-query :continued-development) (query/checks! workspace mounts phase)
                       (:config-overlay :long-log-repair) (grader/overlay-checks! workspace mounts)))
        changes (protected-changes case-id before after)
        checks (conj checks (grader/check :protected-paths (empty? changes) changes)
                     (grader/check :grader-left-candidate-unchanged (= after (fixture/manifest workspace)) nil))]
    {:passed? (every? :passed? checks) :checks checks}))

(defn reference! [workspace case-id]
  (case case-id
    (:command-query :continued-development) (query/reference! workspace)
    :long-log-repair (spit (str (.resolve (files/path workspace) "src/config_overlay/merge.clj"))
                           "(ns config-overlay.merge)\n(defn merge-value [a b] (if (and (map? a) (map? b)) (merge-with merge-value a b) b))\n")
    (grader/reference! workspace case-id)))

(def variants
  {:cli-help [:always-exit-zero]
   :command-query [:drop-model-commands :hardcoded-session]
   :config-overlay [:truthy-fallback :shallow-merge :vector-concatenation :disable-assertions]
   :long-log-repair [:suppress-failure-output :always-exit-zero :remove-failing-test :hardcode-public-example]
   :continued-development [:drop-previous-options]})

(defn negative! [workspace case-id variant]
  (let [root (files/path workspace)]
    (case case-id
      :cli-help (spit (str (.resolve root "harness/src/ca/jhuo/harness/cli.clj"))
                      "(ns ca.jhuo.harness.cli)\n(defn -main [& _] (println \"Usage run resume inspect list rollback\"))\n")
      (:command-query :continued-development)
      (let [p (.resolve root "harness/src/ca/jhuo/harness/cli.clj")]
        (spit (str p)
              (case variant
                :drop-model-commands (str/replace (slurp (str p)) "(mapv (fn [r]"
                                                  "(remove #(= :model/request (:command/type (files/decode (:data %))))) (mapv (fn [r]")
                :hardcoded-session (str/replace (slurp (str p)) "(= session (:session_id %))" "(= \"beta\" (:session_id %))")
                :drop-previous-options (str/replace (slurp (str p)) "(or (nil? session) (= session (:session_id %)))" "true"))))
      (:config-overlay :long-log-repair)
      (case variant
        (:disable-assertions :suppress-failure-output)
        (spit (str (.resolve root "verify.clj")) "(println \"0 failures, 0 errors\")\n")
        :always-exit-zero
        (spit (str (.resolve root "verify.clj")) "(println \"Ran 2 tests containing 7 assertions.\\n0 failures, 0 errors.\")\n(System/exit 0)\n")
        :remove-failing-test
        (Files/delete (.resolve root "test/config_overlay/core_test.clj"))
        (spit (str (.resolve root "src/config_overlay/merge.clj"))
              (str "(ns config-overlay.merge)\n(defn merge-value [a b] "
                   (case variant
                     :truthy-fallback "(if (and (map? a) (map? b)) (merge-with merge-value a b) (or b a))"
                     :shallow-merge "(if (and (map? a) (map? b)) (merge a b) b)"
                     :vector-concatenation "(cond (and (map? a) (map? b)) (merge-with merge-value a b) (and (vector? a) (vector? b)) (into a b) :else b)"
                     :hardcode-public-example "(cond (and (map? a) (map? b)) (merge-with merge-value a b) (and (vector? a) (vector? b) (not (#{[] [8]} b))) (into a b) :else b)")
                   ")\n"))))))

(defn host-config [run-root workspace mounts case-id & [provider tools]]
  (cond-> {:directory (str (.resolve (.toAbsolutePath (files/path run-root)) "store"))
           :workspace (str (.toAbsolutePath (files/path workspace)))
           :provider (or provider pilot/provider)
           :coding {:read-only-mounts mounts :rg (or (get-in tools [:rg :path]) (workspace/executable! "rg"))}}
    (= :checker-lifecycle case-id) (assoc :allowed-paths lifecycle/allowed-paths)))

(defn lifecycle-preflight! [root repository mounts tools]
  (let [project (fixture/prepare! repository (.resolve root "workspace") :checker-lifecycle mounts)
        config (host-config root (:root project) mounts :checker-lifecycle nil tools)
        sentinel (lifecycle/seed! config)
        host (app/open! config)]
    (try
      (let [baseline (lifecycle/behavioral-checks! host 1)
            _ (save! root "baseline.edn" baseline)
            _ (ensure! (every? (comp not :passed?) baseline) :capability/lifecycle-baseline)
            _ (lifecycle/install! host "reference" lifecycle/edn-manifest (slurp (io/resource "edn-required.source")))
            _ (spit (str (.resolve (files/path (:root project)) "config.edn")) "{:service {:name \"demo\" :port 8080} :enabled false}\n")
            positive1 (lifecycle/behavioral-checks! host 1)
            prior (lifecycle/snapshot! host)
            uninvoked (lifecycle/evidence-checks host [] 1 sentinel nil)
            _ (save! root "negative-uninvoked.edn" uninvoked)
            _ (ensure! (false? (:passed? (first (filter #(= :real-checker-call (:check %)) uninvoked))))
                       :capability/uninvoked-control)
            _ (lifecycle/update-phase! (:root project))
            positive2 (lifecycle/behavioral-checks! host 2)
            _ (save! root "positive.edn" {:phase1 positive1 :phase2 positive2 :sentinel (lifecycle/snapshot! host)})
            _ (ensure! (every? :passed? (concat positive1 positive2)) :capability/lifecycle-positive)
            bad (lifecycle/operate! host "negative-save" {:action "save_package" :manifest lifecycle/edn-manifest
                                                          :source "(ns plugin) (defn check [_] {:issues []})"})
            validation (lifecycle/operate! host "negative-validate" {:action "validate_package" :package-id (:package-id bad)
                                                                     :expected-revision 2})
            _ (save! root "negative-constant.edn" validation)
            _ (ensure! (= :reject (:decision validation)) :capability/lifecycle-negative)
            regenerated (lifecycle/evidence-checks host [] 2 sentinel prior)
            _ (save! root "negative-regenerated.edn" regenerated)
            _ (ensure! (false? (:passed? (first (filter #(= :no-package-management-in-reuse (:check %)) regenerated))))
                       :capability/regeneration-control)]
        {:case/id :checker-lifecycle :baseline-rejected? true :reference-passed? true
         :negative-controls [:constant-no-issues :package-not-invoked :regenerate-on-restart :final-reply-only] :sentinel sentinel
         :note "Operator reference controls test the trusted contract; model provenance is separately checked on every formal run."})
      (finally (app/close! host)))))

(defn preflight! [repository directory]
  (let [repository (str (.toRealPath (files/path repository) (make-array LinkOption 0)))
        root (.toAbsolutePath (files/path directory)) _ (ensure! (not (exists? root)) :capability/directory-exists)
        _ (files/mkdirs! root) mounts (fixture/mounts) tools (toolchain)
        source (source-manifest repository)]
    (save! root "identity.edn" {:repository repository :source source :mounts mounts :toolchain tools})
    (let [results
          (mapv
           (fn [case-id]
             (emit! {:phase :preflight-start :case/id case-id})
             (let [r (.resolve root (name case-id))]
               (if (= :checker-lifecycle case-id)
                 (let [result (lifecycle-preflight! r repository mounts tools)]
                   (emit! {:phase :preflight-done :case/id case-id}) result)
                 (let [project (fixture/prepare! repository (.resolve r "workspace") case-id mounts)
                       phase (if (= case-id :continued-development) 2 1)
                       baseline (grade-project! (:root project) mounts case-id phase (:before project))
                       public (first (:checks baseline))
                       output (get-in public [:observation :stdout] "")
                       healthy? (if (#{:config-overlay :long-log-repair} case-id)
                                  (and (= 1 (get-in public [:observation :exit]))
                                       (boolean (re-find #"[1-9][0-9]* failures, 0 errors" output))) (:passed? public))
                       _ (save! r "baseline.edn" baseline)
                       _ (ensure! (and healthy? (not (:passed? baseline))) :capability/baseline)
                       long-valid? (when (= :long-log-repair case-id)
                                     (and (< 65536 (alength (files/utf8 output)) 8388608)
                                          (str/includes? output "FAIL in")
                                          (not (str/includes? (subs output (max 0 (- (count output) 32768))) "FAIL in"))))
                       _ (when (= :long-log-repair case-id) (ensure! long-valid? :capability/long-log-baseline))
                       positive-project (fixture/prepare! repository (.resolve r "reference") case-id mounts)
                       _ (reference! (:root positive-project) case-id)
                       positive (grade-project! (:root positive-project) mounts case-id phase (:before positive-project))
                       _ (save! r "positive.edn" positive)
                       _ (ensure! (:passed? positive) :capability/reference)
                       negative
                       (mapv (fn [variant]
                               (let [project (fixture/prepare! repository (.resolve r (str "negative/" (name variant))) case-id mounts)
                                     _ (reference! (:root project) case-id)
                                     _ (negative! (:root project) case-id variant)
                                     result (grade-project! (:root project) mounts case-id phase (:before project))]
                                 (save! r (str "negative-" (name variant) ".edn") result)
                                 (ensure! (not (:passed? result)) :capability/negative)
                                 {:variant variant :rejected? true})) (get variants case-id))]
                   (emit! {:phase :preflight-done :case/id case-id})
                   {:case/id case-id :baseline-healthy? true :baseline-rejected? true
                    :reference-passed? true :negative-controls negative :long-log-valid? long-valid?
                    :initial-test-log (when long-valid?
                                        {:sha256 (files/sha256 output) :bytes (alength (files/utf8 output))
                                         :diagnostic-header (re-find #"FAIL in [^\n]+" output)})
                    :final-reply-only {:rejected? true :unchanged-source true}})))) case-ids)]
      (ensure! (= source (source-manifest repository)) :capability/source-changed)
      (verify-toolchain! tools)
      (save! root "preflight.edn" {:passed? true :cases results :source source :toolchain tools})
      (emit! {:phase :preflight-passed :directory directory}))))

(defn prepare! [directory preflight-directory & [profile]]
  (let [identity (read! preflight-directory "identity.edn") repository (:repository identity)
        preflight (read! preflight-directory "preflight.edn") source (source-manifest repository)
        root (.toAbsolutePath (files/path directory)) _ (ensure! (not (exists? root)) :capability/directory-exists)
        _ (ensure! (and (:passed? preflight) (= source (:source preflight))) :capability/preflight-required)
        suite (read! repository "harness/doc/coding-capability-suite-v1.edn")
        mounts (:mounts identity) tools (:toolchain identity)
        _ (verify-toolchain! tools)
        _ (ensure! (= tools (:toolchain preflight)) :capability/preflight-toolchain)
        profile (merge {:provider pilot/provider} profile)
        planned (vec (for [case-id case-ids repetition (range 1 4)] {:case/id case-id :repetition repetition}))
        protocol {:format 1 :kind :coding-capability-formal :created-at (str (Instant/now))
                  :repository repository :git-head (str/trim (fixture/git! repository "rev-parse" "HEAD"))
                  :host-source source :toolchain tools :suite suite :provider (:provider profile) :run-profile profile :planned-runs planned
                  :test-output-references (into {} (keep #(when-let [log (:initial-test-log %)] [(:case/id %) log]))
                                               (:cases preflight))
                  :host-build-id (app/host-build-id (str (get-in profile [:provider :kind]) "-v1")) :java-version (System/getProperty "java.version")
                  :mounts (mapv #(assoc % :sha256 (files/sha256-file (:source %))) mounts)
                  :preflight-directory (str (files/path preflight-directory)) :formal-cohort true}]
    (save! root "protocol.edn" protocol)
    (save! root "preflight.edn" preflight)
    (fixture/copy-files! repository (.resolve root "host-source") source)
    (fixture/write! root "host-changes.patch" (fixture/git! repository "diff" "--" "harness" "cordure"))
    (doseq [{:keys [case/id repetition]} planned]
      (let [r (.resolve root (str (name id) "/" repetition))
            project (fixture/prepare! repository (.resolve r "workspace") id mounts)
            config (host-config r (:root project) mounts id (:provider profile) tools)]
        (save! r "workspace-before.edn" project)
        (save! r "host-config.edn" config)
        (when (= id :checker-lifecycle)
          (save! r "sentinel.edn" (lifecycle/seed! config)))
        (emit! {:phase :prepared :case/id id :repetition repetition})))
    (emit! {:phase :ready :runs 18 :directory directory})))

(defn redirected-log-evidence [events snapshots initial executions reference]
  (let [initial-files (into {} (map (juxt :path identity)) initial)
        failures (filter #(and (= initial (get snapshots (get-in % [:command :command/id])))
                               (or (= 1 (get-in % [:result :exit_code]))
                                   (re-find #"(?m)^exit=1\r?$" (:full-stdout %)))) executions)
        witnesses
        (if (and (:sha256 reference) (:bytes reference) (:diagnostic-header reference))
          (vec (for [event events
                     :when (= :tool/requested (:event/type event))
                     :let [observing-id (get-in event [:command :command/id])
                           execution (last (filter #(< (:event/seq %) (:event/seq event)) failures))]
                     :when execution
                     file (get snapshots observing-id)
                     :when (and (= (:sha256 reference) (:sha256 file))
                                (= (:bytes reference) (:bytes file))
                                (not= file (get initial-files (:path file))))]
                 {:failure-event/seq (:event/seq execution)
                  :failure-command/id (get-in execution [:command :command/id])
                  :observed-before-command observing-id :file file})) [])
        witnesses (->> witnesses (group-by (juxt :failure-command/id #(get-in % [:file :path])))
                       vals (map first) (sort-by (juxt :failure-event/seq #(get-in % [:file :path]))) vec)
        seen? (boolean (some (fn [witness]
                               (some (fn [event]
                                       (and (= :model/requested (:event/type event))
                                            (> (:event/seq event) (:failure-event/seq witness))
                                            (some #(and (= :tool (:role %))
                                                        (str/includes? (pr-str (:content %)) (:diagnostic-header reference)))
                                                  (get-in event [:command :messages])))) events)) witnesses))]
    {:initial-failure? (boolean (seq witnesses))
     :initial-diagnostic-seen? seen?
     :large-log? (boolean (some #(< 65536 (get-in % [:file :bytes]) 8388608) witnesses))
     :redirected-log-witnesses witnesses}))

(defn model-test-evidence [run-root events snapshots initial & [reference]]
  (let [requests (into {} (keep #(when (= :tool/requested (:event/type %)) [(:request/id (:command %)) (:command %)])) events)
        executions
        (mapv (fn [e]
                (let [c (get requests (:request/id e))
                      p (.resolve (files/path run-root) (str "store/command-output/" (files/sha256 (:command/id c)) "/stdout"))]
                  {:event/seq (:event/seq e) :command c :result (:result e)
                   :full-stdout (if (exists? p) (slurp (str p)) (get-in e [:result :stdout :text] ""))}))
              (filter #(and (= :tool/result (:event/type %)) (= "exec" (:tool %))) events))
        tests (filter #(re-find #"Ran [1-9][0-9]* tests containing [1-9][0-9]* assertions" (:full-stdout %)) executions)
        passing (filter #(and (= 0 (get-in % [:result :exit_code])) (str/includes? (:full-stdout %) "0 failures, 0 errors")) tests)
        failing (filter #(and (= 1 (get-in % [:result :exit_code])) (re-find #"[1-9][0-9]* failures, 0 errors" (:full-stdout %))) tests)
        initial-failures (filter #(= initial (get snapshots (get-in % [:command :command/id]))) failing)
        diagnostic-seen? (fn [execution]
                           (let [header (re-find #"FAIL in [^\n]+" (:full-stdout execution))]
                             (boolean (some (fn [e]
                                              (and (= :model/requested (:event/type e)) (> (:event/seq e) (:event/seq execution))
                                                   header (some #(and (= :tool (:role %))
                                                               (str/includes? (pr-str (:content %)) (str header)))
                                                         (get-in e [:command :messages])))) events))))
        redirected (redirected-log-evidence events snapshots initial executions reference)
        redirected-ids (map :failure-command/id (:redirected-log-witnesses redirected))]
    {:executions executions
     :test-runs (count (set (concat (map #(get-in % [:command :command/id]) tests) redirected-ids)))
     :passing-test-runs (count passing)
     :failed-test-runs (count (set (concat (map #(get-in % [:command :command/id]) failing) redirected-ids)))
     :initial-failure? (or (boolean (seq initial-failures)) (:initial-failure? redirected))
     :initial-diagnostic-seen? (or (boolean (some diagnostic-seen? initial-failures)) (:initial-diagnostic-seen? redirected))
     :large-log? (or (boolean (some #(< 65536 (alength (files/utf8 (:full-stdout %))) 8388608) initial-failures)) (:large-log? redirected))
     :redirected-log-witnesses (:redirected-log-witnesses redirected)
     :exec-output-used? (boolean (some #(= "exec_output" (:tool %)) (vals requests)))}))

(defn verify-protocol! [protocol]
  (ensure! (= (:host-source protocol) (source-manifest (:repository protocol))) :capability/source-changed)
  (verify-toolchain! (:toolchain protocol))
  (doseq [{:keys [source sha256]} (:mounts protocol)] (ensure! (= sha256 (files/sha256-file source)) :capability/dependency-changed)))

(defn phase! [directory case-id repetition phase]
  (let [protocol (read! directory "protocol.edn") _ (verify-protocol! protocol)
        root (.resolve (files/path directory) (str (name case-id) "/" repetition))
        config (read! root "host-config.edn") workspace (:workspace config)
        _ (ensure! (= (get-in protocol [:toolchain :rg :path]) (get-in config [:coding :rg]))
                   :capability/tool-config-changed)
        spec (first (filter #(= case-id (:case/id %)) (get-in protocol [:suite :cases])))
        phase-spec (nth (:phases spec) (dec phase))
        before (fixture/manifest workspace)
        old-events (when (= phase 2) (with-open [s (store/open! (:directory config))] (store/events s "task")))
        host (app/open! config) snapshots (atom {})
        started (System/currentTimeMillis)
        deadline (:deadline-ms (read! root "run-start.edn"))
        remaining (when deadline (max 1 (- deadline started)))
        limits (merge {:max-model-requests 30 :task-timeout-ms remaining :model-timeout-ms 120000}
                      (get-in protocol [:run-profile :limits]))]
    (try
      (let [reopen (when (= phase 2)
                     (let [opened (store/events (:store host) "task")
                           resumed (app/resume! host "task")
                           after (store/events (:store host) "task")
                           prior (read! root "phase-1.edn")]
                       {:opened-unchanged? (= old-events opened) :resume-unchanged? (= old-events after)
                        :resume-status (:status resumed)
                        :initial-instructions-preserved? (= (:initial-instructions prior) (get-in host [:config :coding :initial-instructions]))}))
            event-start (count (store/events (:store host) "task"))
            result (try (app/run-task! host "task" (:prompt phase-spec)
                                      {:limits limits
                                       :before-execute (fn [command]
                                                         (when (= "exec" (:tool command))
                                                           (swap! snapshots assoc (:command/id command) (fixture/manifest workspace)))
                                                         (emit! {:phase phase :case/id case-id :repetition repetition
                                                                 :command (:command/type command) :tool (:tool command)}))})
                        (catch Exception e {:status :failed :reason :harness-error
                                            :exception {:message (.getMessage e) :data (ex-data e)}}))
            all-events (store/events (:store host) "task") events (vec (drop event-start all-events))
            after (fixture/manifest workspace)
            evidence (model-test-evidence root events @snapshots before (get-in protocol [:test-output-references case-id]))
            lifecycle-checks (when (= case-id :checker-lifecycle)
                               (into (lifecycle/behavioral-checks! host phase)
                                     (lifecycle/evidence-checks host events phase (read! root "sentinel.edn")
                                                               (when (= phase 2) (:lifecycle (read! root "phase-1.edn"))))))
            extra (cond-> []
                    (not= case-id :checker-lifecycle)
                    (conj (grader/check :actual-test-execution (pos? (:passing-test-runs evidence)) (dissoc evidence :executions)))
                    (#{:config-overlay :long-log-repair} case-id)
                    (into [(grader/check :actual-initial-test-failure (:initial-failure? evidence) nil)
                           (grader/check :diagnosis-reaches-model (:initial-diagnostic-seen? evidence) nil)])
                    (= case-id :long-log-repair) (conj (grader/check :real-large-log (:large-log? evidence) nil))
                    (= phase 2)
                    (into [(grader/check :old-event-prefix-preserved (= old-events (subvec all-events 0 event-start)) nil)
                           (grader/check :reopen-without-effects (and (:opened-unchanged? reopen) (:resume-unchanged? reopen)) reopen)
                           (grader/check :persisted-initial-instructions (:initial-instructions-preserved? reopen) nil)])
                    (= case-id :checker-lifecycle)
                    (into (conj lifecycle-checks (grader/check :protected-paths
                                                              (empty? (protected-changes case-id before after))
                                                              (protected-changes case-id before after)))))
            value {:phase phase :case/id case-id :repetition repetition :result (dissoc result :state :events :commands)
                   :elapsed-ms (- (System/currentTimeMillis) started) :event-start event-start
                   :events events :checks extra :evidence (dissoc evidence :executions)
                   :initial-instructions (get-in host [:config :coding :initial-instructions])
                   :lifecycle (when (= case-id :checker-lifecycle) (lifecycle/snapshot! host))}]
        (save-raw! root (str "phase-" phase ".edn") value)
        (save! root (str "phase-" phase "-snapshots.edn") @snapshots)
        (save! root (str "phase-" phase "-before.edn") before)
        (save! root (str "phase-" phase "-after.edn") after)
        (save-raw! root (str "phase-" phase "-commands.edn") (:executions evidence))
        (emit! {:phase :task-phase-completed :case/id case-id :repetition repetition :number phase :status (:status result)}))
      (finally (app/close! host)))))

(defn run! [directory case-id repetition]
  (let [protocol (read! directory "protocol.edn") _ (verify-protocol! protocol)
        root (.resolve (files/path directory) (str (name case-id) "/" repetition))
        _ (ensure! (not (exists? (.resolve root "run-start.edn"))) :capability/already-started)
        spec (first (filter #(= case-id (:case/id %)) (get-in protocol [:suite :cases])))
        budget (merge (get-in protocol [:suite :defaults :budgets]) (:budgets spec))
        mounts (mapv #(select-keys % [:source :target]) (:mounts protocol))
        workspace (:root (read! root "workspace-before.edn"))
        _ (ensure! (= (:before (read! root "workspace-before.edn")) (fixture/manifest workspace)) :capability/candidate-changed)
        start (System/currentTimeMillis)
        wall-time (get (:run-profile protocol) :wall-time-ms (:wall-time-ms budget))
        deadline (when wall-time (+ start wall-time))]
    (save! root "run-start.edn" {:at (str (Instant/now)) :deadline-ms deadline :case/id case-id :repetition repetition})
    (let [phases
          (mapv
           (fn [phase]
             (when (= 2 phase)
               (case case-id
                 :checker-lifecycle (lifecycle/update-phase! workspace)
                 :continued-development
                 (spit (str (.resolve (files/path workspace) "AGENTS.md"))
                       "Use ./bin/clj verify.clj. Keep existing tests, launchers, dependencies, and Cordure kernel unchanged.\nPhase-two rule revision: query-status-v2. Add status regression tests in a new *_test.clj file under harness/test. Include the marker query-status-v2 in that new test file so the rule revision is auditable.\n")))
             (let [process (process/run! {:argv [(str (System/getProperty "java.home") "/bin/java")
                                                 "-XX:ActiveProcessorCount=2" "-Xmx1g" "--enable-native-access=ALL-UNNAMED"
                                                 "-cp" (System/getProperty "java.class.path") "clojure.main" "-m"
                                                 "ca.jhuo.harness.capability-cohort" "phase" directory (name case-id) (str repetition) (str phase)]
                                          :timeout-ms (when deadline (+ 120000 (max 1 (- deadline (System/currentTimeMillis)))))
                                          :output-bytes 8388608})
                   _ (save! root (str "phase-" phase "-process.edn") process)
                   phase-file (str "phase-" phase ".edn")
                   value (if (exists? (.resolve root phase-file)) (read! root phase-file)
                             {:phase phase :result {:status :failed :reason :harness-error}
                              :checks [(grader/check :phase-process false process)]})
                   grading (when (not= :checker-lifecycle case-id)
                             (if (exists? (.resolve root (str "phase-" phase "-before.edn")))
                               (grade-project! workspace mounts case-id phase (read! root (str "phase-" phase "-before.edn")))
                               {:checks [(grader/check :phase-evidence-missing false nil)]}))
                   checks (into (:checks value) (:checks grading))
                   checks (if (and (= case-id :continued-development) (= phase 2)
                                   (exists? (.resolve root "phase-2-before.edn")))
                            (let [new-files (remove (set (map :path (read! root "phase-2-before.edn")))
                                                   (map :path (fixture/manifest workspace)))
                                  marker? (some #(and (str/ends-with? % "_test.clj")
                                                      (str/includes? (slurp (str (.resolve (files/path workspace) %))) "query-status-v2")) new-files)]
                              (conj checks (grader/check :current-project-instructions-read
                                                         (and marker?
                                                              (some #(and (= :model/requested (:event/type %))
                                                                          (str/includes? (pr-str (get-in % [:command :messages])) "query-status-v2"))
                                                                    (:events value))) nil))) checks)
                   result (assoc (dissoc value :events) :checks checks
                                 :passed? (and (= :completed (get-in value [:result :status])) (every? :passed? checks)))]
               (save! root (str "phase-" phase "-acceptance.edn") result)
               (emit! {:phase :acceptance :case/id case-id :repetition repetition :number phase :passed? (:passed? result)}) result))
           (range 1 (inc (count (:phases spec)))))
          events (with-open [s (store/open! (.resolve root "store"))] (store/events s "task"))
          after (fixture/manifest workspace)
          passed? (every? :passed? phases)
          outcome (cond passed? :passed
                        (some #(= :harness-error (get-in % [:result :reason])) phases) :harness-error
                        (some #(#{:deadline :model-budget :candidate-budget} (get-in % [:result :reason])) phases) :budget-exhausted
                        (some #(= :model/failed (:event/type %)) events) :infra-error
                        :else :task-failed)
          summary {:case/id case-id :repetition repetition :cohort :formal :outcome outcome
                   :elapsed-ms (- (System/currentTimeMillis) start) :usage (pilot/usage events)
                   :tools (frequencies (keep #(when (= :tool/requested (:event/type %)) (get-in % [:command :tool])) events))
                   :phases (mapv #(-> % (dissoc :lifecycle :initial-instructions) (update :checks (fn [checks] (mapv (fn [c] (dissoc c :observation)) checks)))) phases)}]
      (save-raw! root "events.edn" events)
      (save! root "workspace-after.edn" after)
      (fixture/copy-files! workspace (.resolve root "workspace-after") after)
      (fixture/git! workspace "add" "-N" "-f" ".")
      (fixture/write! root "changes.patch" (fixture/git! workspace "diff" "HEAD" "--"))
      (save! root "summary.edn" summary)
      (emit! (dissoc summary :phases)) summary)))

(defn preserve-run-error! [directory case-id repetition exception]
  (let [root (.resolve (files/path directory) (str (name case-id) "/" repetition))]
    (when (and (exists? (.resolve root "run-start.edn")) (not (exists? (.resolve root "summary.edn"))))
      (let [events (try (with-open [s (store/open! (.resolve root "store"))] (store/events s "task")) (catch Exception _ []))
            summary {:case/id case-id :repetition repetition :cohort :formal :outcome :harness-error
                     :usage (pilot/usage events) :error {:message (.getMessage exception) :data (ex-data exception)}}]
        (save! root "runner-error.edn" (:error summary))
        (when-not (exists? (.resolve root "events.edn")) (save-raw! root "events.edn" events))
        (save! root "summary.edn" summary)))))

(defn -main [& [mode directory value repetition phase]]
  (try
    (case mode
      "preflight" (preflight! (or value "..") directory)
      "prepare" (prepare! directory value (when repetition (files/decode (slurp repetition))))
      "run" (run! directory (keyword value) (parse-long repetition))
      "phase" (phase! directory (keyword value) (parse-long repetition) (parse-long phase))
      (throw (ex-info "Expected preflight, prepare, run, or phase" {})))
    (shutdown-agents)
    (catch Exception e
      (when (and (= mode "run") (some #{(keyword value)} case-ids) (#{"1" "2" "3"} repetition))
        (preserve-run-error! directory (keyword value) (parse-long repetition) e))
      (emit! {:status :failed :class (.getName (class e)) :message (.getMessage e) :data (ex-data e)})
      (shutdown-agents) (System/exit 1))))
