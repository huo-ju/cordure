(ns ca.jhuo.harness.p2-live
  "Opt-in real-provider acceptance. This classpath has no prepared checker
  implementation. Candidate bytes are accepted only from recorded model calls."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.assessment :as assessment]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.tasks.dependencies :as dependency-task]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.store :as store]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint])
  (:import [java.nio.file Files LinkOption]
           [java.time Instant]))

(def workspace-files
  {"src/demo/domain/a.clj" "(ns demo.domain.a (:require [demo.infra.db :as db]))\n"
   "src/demo/domain/b.clj" "(ns demo.domain.b (:require [demo.helper :as h]))\n"
   "src/demo/helper.clj" "(ns demo.helper (:require [demo.infra.db :as db]))\n"
   "src/demo/infra/db.clj" "(ns demo.infra.db)\n"})
(def paths (vec (sort (keys workspace-files))))
(def acceptance-limits (assoc contracts/limits :model-timeout-ms 120000))
(def graph {"demo.domain.a" ["demo.infra.db"] "demo.domain.b" ["demo.helper"]
            "demo.helper" ["demo.infra.db"] "demo.infra.db" []})
(def namespace-paths {"demo.domain.a" "src/demo/domain/a.clj" "demo.domain.b" "src/demo/domain/b.clj"
                      "demo.helper" "src/demo/helper.clj" "demo.infra.db" "src/demo/infra/db.clj"})

(defn task-text [stage]
  (str
   (case stage
     :a (str "Task A: inspect the runtime, authoring contract and allowed workspace paths. "
             "Create a persistent Clojure dependency checker with plugin-id checker/dependencies, advertising only direct capability. "
             "Implement direct checks only in this first package; leave transitive graph traversal for Task B. "
             "This run must exercise rejection and autonomous repair: first submit the intentionally incomplete authoring template "
             "as a candidate and validate it once. It should be rejected. Then write your own complete implementation, save a new "
             "package, validate it and install only the accepted package. Never install a rejected package. "
             "After the automatic continuation, call the newly installed checker to finish the original task. ")
     :b (str "Task B: extend the installed checker/dependencies plugin to support transitive dependency checks while retaining direct checks. "
             "Inspect the runtime and the installed package source, then author a new package under the SAME plugin-id with "
             "direct and transitive capabilities. Validate and install it, then use it in the automatic continuation. "
             "Handle cycles, choose the shortest path and lexicographically smallest namespace path on ties. ")
     :c (str "Task C after a full process restart: use the existing installed checker for transitive checks. "
             "Do not save, validate, install, roll back, or regenerate any package. If the required tool is missing, report failure. "))
   "Check these exact source paths: " (pr-str paths) ". "
   "Use from-prefix demo.domain. and to-prefix demo.infra., with reachability "
   (if (= :a stage) "direct" "transitive") ". "
   "Return the observed violations and the installed package/revision. Do not answer from manual inspection alone; "
   "the final result must come from calling check_namespace_dependencies. The host owns acceptance and the finite budget."))

(defn- prepare-workspace! [directory]
  (let [root (files/mkdirs! (.resolve (files/path directory) "workspace"))]
    (doseq [[path content] workspace-files]
      (let [target (.resolve root path)]
        (files/mkdirs! (.getParent target))
        (if (Files/exists target (make-array LinkOption 0))
          (when-not (= content (files/read-bounded target 4096))
            (throw (ex-info "Acceptance workspace changed" {:error/type :acceptance/workspace})))
          (files/write-new! target content))))
    (str root)))

(defn- emit! [event]
  (prn (assoc event :at (str (Instant/now))))
  (flush))

(defn- last-check [events]
  (:result (last (filter #(and (= :tool/result (:event/type %))
                               (= "check_namespace_dependencies" (:tool %))) events))))

(defn- run-task! [host stage]
  (let [session (name stage) started (System/nanoTime)
        before (count (store/records (:store host) :packages))
        result (app/run-task!
                host session (task-text stage)
                {:limits acceptance-limits
                 :required-capabilities (if (= :a stage) ["direct"] ["direct" "transitive"])
                 :before-execute
                 (fn [command]
                   (let [action (get-in command [:arguments :action])]
                     (when (and (= :c stage) (= "plugin_manager" (:tool command))
                                (not= "inspect_package" action))
                       (throw (ex-info "Restart reuse may not mutate or validate packages"
                                       {:error/type :acceptance/regeneration})))
                     (emit! {:session session :command (:command/type command)
                             :tool (:tool command) :action action :request/id (:request/id command)})))})
        events (store/events (:store host) session)
        expected (assessment/graph-output graph namespace-paths (if (= :a stage) "direct" "transitive"))
        observed (last-check events)
        candidates (filter #(= :package/saved (:event/type %)) events)
        decisions (keep #(get-in % [:result :decision]) events)
        valid? (and (= :completed (:status result)) observed
                    (assessment/equivalent-output? expected observed)
                    (case stage
                      :a (and (some #{:reject} decisions) (some #{:accept} decisions)
                              (some #(= :runtime/activated (:event/type %)) events))
                      :b (and (some #{:accept} decisions) (seq candidates)
                              (some #(= :runtime/activated (:event/type %)) events))
                      :c (and (empty? candidates) (= before (count (store/records (:store host) :packages))))))
        summary {:stage stage :status (:status result) :reason (:reason result) :accepted? (boolean valid?)
                 :elapsed-ms (long (/ (- (System/nanoTime) started) 1000000))
                 :model-requests (get-in result [:state :model-requests])
                 :candidate-count (get-in result [:state :candidate-count])
                 :revision (:revision (store/active-installation (:store host))) :observed observed}]
    (store/set-meta! (:store host) (str "acceptance/" session) summary)
    (emit! summary)
    summary))

(defn export!
  "A compact audit plus every exact candidate source. Full request envelopes
  and responses remain in the SQLite store; no credential values are exported."
  [directory destination]
  (with-open [s (store/open! directory)]
    (let [root (files/mkdirs! destination)
          active (store/active-installation s)
          runner-source (or (store/meta-value s "acceptance/runner-source")
                            (slurp (io/resource "ca/jhuo/harness/p2_live.clj")))
          sessions (mapv :session_id (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" []))
          packages (store/records s :packages)
          evaluations (store/records s :evaluations)
          summary
          {:format 1 :kind :real-model-acceptance
           :store-directory (str directory) :runner-sha256 (files/sha256 runner-source)
           :host-build-id (:host-build-id active) :worker-runtime-id (:worker-runtime-id active)
           :provider (get-in active [:config :provider])
           :policy-id (or (get-in (first evaluations) [:binding :policy-id]) contracts/policy-id)
           :suite-id (or (get-in (first evaluations) [:binding :suite-id]) dependency-task/contract-id)
           :limits (:limits (first (filter #(= :turn/start (:event/type %)) (store/events s "a"))))
           :active-revision (:revision active)
           :acceptance (into {} (keep (fn [stage] (when-let [value (store/meta-value s (str "acceptance/" stage))]
                                                  [stage value]))) ["a" "b" "c"])
           :packages packages
           :evaluations (mapv #(select-keys % [:id :binding :decision :complete? :passed :total :failures :benefit :observations]) evaluations)
           :installations (mapv (comp files/decode :data) (store/query s "SELECT data FROM installations ORDER BY revision" []))
           :sessions
           (mapv (fn [id]
                   (let [events (store/events s id) state (agent/replay nil events)]
                     {:session-id id :state (select-keys state [:phase :revision :model-requests :candidate-count :last-status :last-reason :failure])
                      :event-counts (frequencies (map :event/type events))
                      :calls (mapv (fn [event]
                                     (cond-> (select-keys event [:event/seq :event/type :request/id :error])
                                       (:command event) (assoc :command (select-keys (:command event) [:command/id :request/id :attempt :command/type :tool])
                                                              :action (get-in event [:command :arguments :action]))
                                       (:response event) (assoc :provider/metadata (get-in event [:response :provider/metadata]))
                                       (= :tool/result (:event/type event)) (assoc :tool (:tool event)
                                                                                  :result (select-keys (:result event) [:error :package-id :source-sha256 :id :decision :failures :revision :violations]))))
                                   (filter #(#{:model/requested :model/result :model/failed :tool/requested :tool/result} (:event/type %)) events))
                      :continuations (store/continuations s id)})) sessions)}]
      (let [target (.resolve root "runner.clj")]
        (if (Files/exists target (make-array LinkOption 0))
          (when-not (= (files/sha256 runner-source) (files/sha256-file target))
            (throw (ex-info "Audit runner changed" {:error/type :acceptance/evidence})))
          (files/write-new! target runner-source)))
      (doseq [package packages]
        (let [verified (packages/verify! s (:package-id package) (:worker-runtime-id active))
              target (.resolve root (str (:package-id package) ".clj"))]
          (if (Files/exists target (make-array LinkOption 0))
            (when-not (= (:source-sha256 package) (files/sha256-file target))
              (throw (ex-info "Audit source changed" {:error/type :acceptance/evidence})))
            (files/write-new! target (:source verified)))))
      (spit (str (.resolve root "summary.edn")) (with-out-str (pprint/pprint summary)))
      (emit! {:export (str root) :packages (count packages) :acceptance (:acceptance summary)})
      summary)))

(defn -main [& [mode directory model destination]]
  (try
    (when-not (and directory (#{"build" "reuse" "export"} mode))
      (throw (ex-info "Usage: p2-live build|reuse STORE MODEL | export STORE UNUSED DESTINATION"
                      {:error/type :cli/arguments})))
    (if (= "export" mode)
      (export! directory destination)
      (let [workspace (prepare-workspace! directory)
            host (app/open! {:directory directory :workspace workspace :allowed-paths paths
                              :provider {:kind "deepseek" :model model :thinking "enabled" :reasoning-effort "low"
                                         :max-tokens 32768 :api-key-env "DEEPSEEK_API_KEY"}})
            results (try
                      (let [current (slurp (io/resource "ca/jhuo/harness/p2_live.clj"))
                            recorded (store/meta-value (:store host) "acceptance/runner-source")]
                        (when (and recorded (not= recorded current))
                          (throw (ex-info "Acceptance runner changed between processes"
                                          {:error/type :acceptance/runner-changed})))
                        (when-not recorded (store/set-meta! (:store host) "acceptance/runner-source" current)))
                      (if (= "reuse" mode)
                        [(run-task! host :c)]
                        (let [a (run-task! host :a)]
                          (if (:accepted? a) [a (run-task! host :b)] [a])))
                      (finally (app/close! host)))]
        (when-not (every? :accepted? results) (System/exit 2))))
    (catch Exception e
      (emit! {:status :failed :error (or (:error/type (ex-data e)) :acceptance/failed)})
      (System/exit 1))))
