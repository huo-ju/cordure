(ns ca.jhuo.harness.capability-runner
  "Run the two predefined pilot cases. Formal six-case cohorts are deliberately
  rejected until their fixtures and graders exist. Never select successful reruns."
  (:require [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.capability-fixtures :as fixture]
            [ca.jhuo.harness.capability-grader :as grader]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.store :as store]
            [clojure.pprint :as pprint]
            [clojure.string :as str])
  (:import [java.nio.file Files LinkOption]
           [java.time Instant]))

(def pilot-cases [:cli-help :config-overlay])
(def provider {:kind "deepseek" :model "deepseek-flash" :base-url "https://api.deepseek.com"
               :thinking "enabled" :reasoning-effort "low" :max-tokens 32768
               :api-key-env "DEEPSEEK_API_KEY"})

(defn- emit! [x] (prn (assoc x :at (str (Instant/now)))) (flush))
(defn- save! [root relative value]
  (fixture/write! root relative (with-out-str (pprint/pprint value))))
(defn- read! [root relative] (files/decode (slurp (str (.resolve (files/path root) relative)))))
(defn- assert! [condition code]
  (when-not condition (throw (ex-info (name code) {:error/type code}))))

(defn source-manifest [repository]
  (vec (mapcat
        (fn [relative]
          (map #(update % :path (fn [p] (str relative "/" p)))
               (fixture/manifest (.resolve (files/path repository) relative))))
        ["harness/src" "harness/resources" "harness/dev" "cordure/src"])))

(defn- negative! [root case-id variant]
  (case case-id
    :cli-help
    (spit (str (.resolve (files/path root) "harness/src/ca/jhuo/harness/cli.clj"))
          "(ns ca.jhuo.harness.cli)\n(defn -main [& _] (println \"Usage run resume inspect list rollback\"))\n")
    :config-overlay
    (let [merge-file (str (.resolve (files/path root) "src/config_overlay/merge.clj"))]
      (spit merge-file
            (case variant
              :truthy-fallback "(ns config-overlay.merge)\n(defn merge-value [a b] (if (and (map? a) (map? b)) (merge-with merge-value a b) (or b a)))\n"
              :shallow-merge "(ns config-overlay.merge)\n(defn merge-value [a b] (if (and (map? a) (map? b)) (merge a b) b))\n"
              :vector-concatenation "(ns config-overlay.merge)\n(defn merge-value [a b] (cond (and (map? a) (map? b)) (merge-with merge-value a b) (and (vector? a) (vector? b)) (into a b) :else b))\n"
              :disable-assertions "(ns config-overlay.merge)\n(defn merge-value [a b] (if (and (map? a) (map? b)) (merge-with merge-value a b) (or b a)))\n"))
      (when (= variant :disable-assertions)
        (spit (str (.resolve (files/path root) "verify.clj")) "(println \"0 failures, 0 errors\")\n")))))

(defn prepare! [repository directory]
  (let [repository (str (.toRealPath (files/path repository) (make-array LinkOption 0)))
        directory (files/path directory)
        _ (assert! (not (Files/exists directory (make-array LinkOption 0))) :capability/directory-exists)
        root (files/mkdirs! directory)
        suite (files/decode (slurp (str (.resolve (files/path repository) "harness/doc/coding-capability-suite-v1.edn"))))
        mounts (fixture/mounts)
        protocol {:format 1 :kind :coding-capability-pilot :created-at (str (Instant/now))
                  :repository repository :git-head (str/trim (fixture/git! repository "rev-parse" "HEAD"))
                  :host-source (source-manifest repository) :host-build-id (app/host-build-id "deepseek-v1")
                  :runner-source-sha256 (files/sha256-file (.resolve (files/path repository) "harness/dev/ca/jhuo/harness/capability_runner.clj"))
                  :suite suite :suite-sha256 (files/sha256-file (.resolve (files/path repository) "harness/doc/coding-capability-suite-v1.edn"))
                  :provider provider :java-version (System/getProperty "java.version")
                  :mounts (mapv #(assoc % :sha256 (files/sha256-file (:source %))) mounts)
                  :planned-runs (mapv #(hash-map :case/id % :repetition 1 :status :not-run) pilot-cases)
                  :formal-cohort false}]
    (save! root "protocol.edn" protocol)
    (fixture/write! root "host-changes.patch" (fixture/git! repository "diff" "--" "harness/src" "cordure/src"))
    (fixture/copy-files! repository (.resolve root "host-source") (:host-source protocol))
    (let [controls
          (mapv
           (fn [case-id]
             (emit! {:phase :prepare :case/id case-id})
             (let [case-root (.resolve root (name case-id))
                   candidate (fixture/prepare! repository (.resolve case-root "workspace") case-id mounts)
                   baseline (grader/grade! (:root candidate) mounts case-id)
                   public (first (:checks baseline))
                   healthy? (case case-id
                              :cli-help (:passed? public)
                              :config-overlay (and (= 1 (get-in public [:observation :exit]))
                                                   (str/includes? (get-in public [:observation :stdout]) "0 errors")
                                                   (boolean (re-find #"[1-9][0-9]* failures" (get-in public [:observation :stdout])))))
                   _ (save! case-root "workspace-before.edn" candidate)
                   _ (save! case-root "baseline-acceptance.edn" baseline)
                   _ (assert! (and healthy? (not (:passed? baseline))) :capability/invalid-baseline)
                   isolation (grader/sandbox! (:root candidate) mounts
                                               ["/bin/sh" "-c"
                                                "test -z \"$DEEPSEEK_API_KEY\" && ! touch .grade-write-probe && test ! -e .grade-write-probe"])
                   _ (save! case-root "grader-isolation.edn" isolation)
                   _ (assert! (= 0 (:exit isolation)) :capability/grader-isolation)
                   reference (fixture/prepare! repository (.resolve case-root "controls/reference") case-id mounts)
                   _ (grader/reference! (:root reference) case-id)
                   positive (grader/grade! (:root reference) mounts case-id)
                   _ (save! case-root "positive-control.edn" positive)
                   _ (assert! (:passed? positive) :capability/invalid-reference)
                   variants (if (= case-id :cli-help) [:always-exit-zero]
                                [:truthy-fallback :shallow-merge :vector-concatenation :disable-assertions])
                   negative
                   (mapv (fn [variant]
                           (let [project (fixture/prepare! repository (.resolve case-root (str "controls/" (name variant))) case-id mounts)
                                 _ (grader/reference! (:root project) case-id)
                                 _ (negative! (:root project) case-id variant)
                                 result (grader/grade! (:root project) mounts case-id)]
                             (save! case-root (str "negative-" (name variant) ".edn") result)
                             (assert! (not (:passed? result)) :capability/invalid-negative-control)
                             {:variant variant :rejected? true})) variants)]
               (emit! {:phase :preflight-complete :case/id case-id :positive? true :negative-controls (count negative)})
               {:case/id case-id :baseline-healthy? healthy? :baseline-rejected? true
                :reference-passed? true :negative-controls negative
                :final-reply-only {:rejected? true :same-source-as-baseline true}})) pilot-cases)]
      (save! root "preflight.edn" {:passed? true :cases controls})
      (emit! {:phase :ready :directory (str root) :real-model-calls 0}))))

(defn usage [events]
  (let [requests (filter #(= :model/requested (:event/type %)) events)
        metadata (keep #(or (get-in % [:response :provider/metadata])
                            (get-in % [:error :details :provider/metadata])) events)
        known (filter #(map? (:usage %)) metadata)
        fields {:known-prompt-tokens [:prompt_tokens] :known-completion-tokens [:completion_tokens]
                :known-reasoning-tokens [:completion_tokens_details :reasoning_tokens]
                :known-total-tokens [:total_tokens] :known-cache-hit-tokens [:prompt_cache_hit_tokens]}
        values (into {} (map (fn [[k path]] [k (keep #(get-in % (into [:usage] path)) known)])) fields)]
    (merge {:requests (count requests) :responses-with-usage (count known)
     :requests-with-unknown-usage (- (count requests) (count known))
     :provider-models (vec (sort (set (keep :model metadata))))
     :requests-with-unknown-token-fields (into {} (map (fn [[k xs]] [k (- (count requests) (count xs))])) values)}
           (into {} (map (fn [[k xs]] [k (when (seq xs) (reduce + xs))])) values))))

(defn event-checks [case-id events command-snapshots initial-files]
  (let [requests (into {} (keep #(when (= :tool/requested (:event/type %)) [(:request/id (:command %)) (:command %)])) events)
        executions (mapv (fn [e] {:event/seq (:event/seq e) :command (get requests (:request/id e)) :result (:result e)})
                         (filter #(and (= :tool/result (:event/type %)) (= "exec" (:tool %))) events))
        tests (filter #(re-find #"Ran [1-9][0-9]* tests containing [1-9][0-9]* assertions"
                                (get-in % [:result :stdout :text] "")) executions)
        passing (filter #(and (= 0 (get-in % [:result :exit_code]))
                              (str/includes? (get-in % [:result :stdout :text] "") "0 failures, 0 errors")) tests)
        failing (filter #(and (= 1 (get-in % [:result :exit_code]))
                              (re-find #"[1-9][0-9]* failures, 0 errors" (get-in % [:result :stdout :text] ""))) tests)
        preexisting-failure? (boolean
                              (some #(and (= ["./bin/clj" "verify.clj"] (get-in % [:command :arguments :argv]))
                                          (= initial-files (get command-snapshots (get-in % [:command :command/id])))) failing))
        feedback? (every? (fn [execution]
                           (some (fn [e]
                                   (and (= :model/requested (:event/type e))
                                        (> (:event/seq e) (:event/seq execution))
                                        (some #(and (= :tool (:role %)) (= (:content %) (:result execution)))
                                              (get-in e [:command :messages])))) events)) failing)]
    {:checks (cond-> [(grader/check :actual-test-execution (seq passing) (mapv #(select-keys % [:event/seq :result]) tests))]
               (= case-id :config-overlay)
               (conj (grader/check :actual-initial-test-failure preexisting-failure? (mapv :event/seq failing))
                     (grader/check :failure-reaches-next-model-request feedback? nil)))
     :executions executions :test-runs (count tests) :failed-test-runs (count failing)
     :passing-test-runs (count passing) :preexisting-defect-reproduced? preexisting-failure?}))

(defn run-one! [directory case-id]
  (assert! (some #{case-id} pilot-cases) :capability/unsupported-case)
  (let [root (files/path directory) protocol (read! root "protocol.edn")
        repository (:repository protocol)
        _ (assert! (:passed? (read! root "preflight.edn")) :capability/preflight-required)
        _ (assert! (= (:host-source protocol) (source-manifest repository)) :capability/source-changed)
        _ (assert! (= (:suite-sha256 protocol) (files/sha256-file (.resolve (files/path repository) "harness/doc/coding-capability-suite-v1.edn"))) :capability/suite-changed)
        _ (doseq [{:keys [source sha256]} (:mounts protocol)] (assert! (= sha256 (files/sha256-file source)) :capability/dependency-changed))
        _ (assert! (seq (System/getenv (get-in protocol [:provider :api-key-env]))) :model/missing-credential)
        case-root (.resolve root (name case-id))
        before (read! case-root "workspace-before.edn") workspace (:root before)
        _ (assert! (= (:before before) (fixture/manifest workspace)) :capability/candidate-changed)
        case-spec (first (filter #(= case-id (:case/id %)) (get-in protocol [:suite :cases])))
        budget (get-in protocol [:suite :defaults :budgets])
        mounts (mapv #(select-keys % [:source :target]) (:mounts protocol))
        _ (save! case-root "run-start.edn" {:at (str (Instant/now)) :case/id case-id :prompt (get-in case-spec [:phases 0 :prompt])})
        command-snapshots (atom {})
        host (app/open! {:directory (str (.resolve case-root "store")) :workspace workspace
                         :provider (:provider protocol) :coding {:read-only-mounts mounts}})
        started (System/nanoTime)
        result (try
                 (app/run-task! host (name case-id) (get-in case-spec [:phases 0 :prompt])
                                {:limits {:max-model-requests (:model-requests budget)
                                          :task-timeout-ms (:wall-time-ms budget)
                                          :model-timeout-ms (get-in protocol [:suite :model :request-timeout-ms])}
                                 :before-execute (fn [command]
                                                   (when (= "exec" (:tool command))
                                                     (swap! command-snapshots assoc (:command/id command) (fixture/manifest workspace)))
                                                   (emit! {:case/id case-id :command (:command/type command)
                                                           :tool (:tool command) :request/id (:request/id command)}))})
                 (catch Exception e {:status :failed :reason :harness-error
                                     :exception {:class (.getName (class e)) :message (.getMessage e) :data (ex-data e)}})
                 (finally (app/close! host)))
        elapsed (long (/ (- (System/nanoTime) started) 1000000))
        events (with-open [s (store/open! (.resolve case-root "store"))] (store/events s (name case-id)))
        _ (save! case-root "events.edn" events)
        _ (save! case-root "command-snapshots.edn" @command-snapshots)
        _ (save! case-root "task-result.edn" (dissoc result :state :events))
        after (fixture/manifest workspace)
        _ (save! case-root "workspace-after.edn" after)
        _ (fixture/copy-files! workspace (.resolve case-root "workspace-after") after)
        _ (fixture/git! workspace "add" "-N" "-f" ".")
        _ (fixture/write! case-root "changes.patch" (fixture/git! workspace "diff" "HEAD" "--"))
        by-path (into {} (map (juxt :path identity)) after)
        protected-changes (filterv #(and (fixture/protected? case-id (:path %)) (not= % (get by-path (:path %)))) (:before before))
        grading (try (grader/grade! workspace mounts case-id)
                     (catch Exception e {:passed? false :error/type :capability/grader-error
                                         :checks [(grader/check :grader-error false {:message (.getMessage e) :data (ex-data e)})]}))
        evidence (event-checks case-id events @command-snapshots (:before before))
        checks (into (:checks grading)
                     (concat (:checks evidence)
                             [(grader/check :protected-paths (empty? protected-changes) protected-changes)
                              (grader/check :grader-left-candidate-unchanged (= after (fixture/manifest workspace)) nil)]))
        passed? (and (= :completed (:status result)) (every? :passed? checks))
        outcome (cond passed? :passed
                      (#{:deadline :model-budget} (:reason result)) :budget-exhausted
                      (or (= :harness-error (:reason result)) (:error/type grading)) :harness-error
                      (some #(= :model/failed (:event/type %)) events) :infra-error
                      :else :task-failed)
        summary {:case/id case-id :repetition 1 :cohort :pilot :outcome outcome :agent-status (:status result)
                 :agent-reason (:reason result) :elapsed-ms elapsed :usage (usage events)
                 :checks (mapv #(dissoc % :observation) checks)
                 :tools (frequencies (keep #(when (= :tool/requested (:event/type %)) (get-in % [:command :tool])) events))
                 :test-evidence (select-keys evidence [:test-runs :failed-test-runs :passing-test-runs :preexisting-defect-reproduced?])
                 :changed-files (let [old (into {} (map (juxt :path identity)) (:before before))]
                                  (vec (sort (filter #(not= (get old %) (get by-path %))
                                                     (set (concat (keys old) (keys by-path)))))))
                 :reply (:reply result)}]
    (save! case-root "commands.edn" (:executions evidence))
    (save! case-root "acceptance.edn" {:passed? passed? :checks checks})
    (save! case-root "summary.edn" summary)
    (emit! (dissoc summary :reply :checks))
    summary))

(defn -main [& [mode directory value]]
  (try
    (case mode
      "prepare" (prepare! (or value "..") directory)
      "run" (run-one! directory (keyword value))
      (throw (ex-info "Usage: capability-runner prepare DIRECTORY [REPOSITORY] | run DIRECTORY cli-help|config-overlay" {})))
    (shutdown-agents)
    (catch Exception e
      (when (and (= mode "run") directory (some #{(keyword value)} pilot-cases))
        (let [root (.resolve (files/path directory) value)]
          (when-not (Files/exists (.resolve root "runner-error.edn") (make-array LinkOption 0))
            (save! root "runner-error.edn" {:case/id (keyword value) :outcome :harness-error
                                           :at (str (Instant/now)) :message (.getMessage e) :data (ex-data e)}))))
      (emit! {:status :failed :class (.getName (class e)) :message (.getMessage e) :data (ex-data e)})
      (shutdown-agents)
      (System/exit 1))))
