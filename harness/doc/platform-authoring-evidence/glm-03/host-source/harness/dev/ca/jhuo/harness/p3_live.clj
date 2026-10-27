(ns ca.jhuo.harness.p3-live
  "Real repository tasks. The model chooses reuse, creation or upgrade; this
  runner checks recorded tool evidence against independent expectations."
  (:require [ca.jhuo.harness.agent :as agent]
            [ca.jhuo.harness.app :as app]
            [ca.jhuo.harness.assessment :as assessment]
            [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.manager :as manager]
            [ca.jhuo.harness.p2-audit :as audit]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.store :as store]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.set :as set])
  (:import [java.nio.file Files LinkOption]
           [java.time Instant]))

(def config-paths ["cordure/deps.edn" "harness/deps.edn"])
(def source-paths
  (mapv #(str "harness/src/ca/jhuo/harness/" % ".clj") ["seed" "runtime" "tasks" "composition"]))
(def allowed-paths (vec (sort (concat config-paths source-paths))))
(def limits (assoc contracts/limits :model-timeout-ms 120000))
(def provider-options {:kind "deepseek" :thinking "enabled" :reasoning-effort "low"
                       :max-tokens 32768 :api-key-env "DEEPSEEK_API_KEY"})
(def from-namespace "ca.jhuo.harness.seed")
(def to-namespace "ca.jhuo.harness.schema")
(defn config-rules [typed?]
  (mapv (fn [[key type]] {:path [key] :type (if typed? type "any")})
        [["paths" "vector"] ["deps" "map"] ["aliases" "map"]]))

(defn task-text [stage]
  (let [config (str "检查 " (pr-str config-paths) " 两份配置。")
        dependencies (str "检查这一组仓库源码 " (pr-str source-paths) "。"
                          "起点命名空间前缀为 " from-namespace "，目标命名空间前缀为 " to-namespace "。")]
    (str
     (case stage
       :config-required (str config "本轮只核对顶层 :paths、:deps、:aliases 三个必需键是否存在，暂不检查值类型。")
       :dependencies-direct (str dependencies "本轮只查直接 require 边，列出发现的依赖，暂不追踪间接关系。")
       :config-types (str config "现在进一步确认 :paths 是 vector，:deps 和 :aliases 是 map；仍须检查这三个键存在。")
       :dependencies-transitive (str dependencies "现在追踪传递依赖，列出最短路径；等长时按命名空间字典序选择。")
       :reuse (str config "再次确认 :paths 是 vector、:deps 和 :aliases 是 map。"
                   dependencies "再次检查传递依赖及最短路径。"))
     "请用可重复运行的检查工具完成任务，报告实际工具结果。只补充本次需要的能力，保留已具备的能力。")))

(defn- emit! [value] (prn (assoc value :at (str (Instant/now)))) (flush))

(defn- tool-packages [host]
  (into {} (keep (fn [[tool value]] (when (:package-id value) [tool (:package-id value)])))
        (get-in (manager/capture! host) [:runtime :root :harness/tools])))

(defn- observations [events tool]
  (let [requests (into {} (keep (fn [event]
                                 (when (= :tool/requested (:event/type event))
                                   [(get-in event [:command :request/id]) (:command event)]))) events)]
    (mapv (fn [event] {:arguments (:arguments (get requests (:request/id event))) :result (:result event)})
          (filter #(and (= :tool/result (:event/type %)) (= tool (:tool %))) events))))

(defn- expected-dependencies [transitive?]
  {:violations (if transitive?
                 [{:file (first source-paths) :namespace from-namespace :dependency to-namespace
                   :via [from-namespace "ca.jhuo.harness.runtime" to-namespace]}]
                 [])})

(defn- verify-config [events typed?]
  (let [calls (observations events "check_edn_config")
        matches (filter (fn [{:keys [arguments result]}]
                          (and (seq (:paths arguments))
                               (set/subset? (set (:paths arguments)) (set config-paths))
                               (= (set (config-rules typed?)) (set (:rules arguments)))
                               (assessment/equivalent-output? {:issues []} result))) calls)]
    {:accepted? (= (set config-paths) (set (mapcat #(get-in % [:arguments :paths]) matches)))
     :calls calls}))

(defn- verify-dependencies [events transitive?]
  (let [calls (observations events "check_namespace_dependencies")
        expected-rule {:from-prefix from-namespace :to-prefix to-namespace
                       :reachability (if transitive? "transitive" "direct")}
        matches (filter (fn [{:keys [arguments result]}]
                          (and (= (set source-paths) (set (:paths arguments)))
                               (= expected-rule (:rule arguments))
                               (assessment/equivalent-output? (expected-dependencies transitive?) result))) calls)]
    {:accepted? (boolean (seq matches)) :calls calls}))

(defn- verify-task [events stage]
  (case stage
    :config-required {"check_edn_config" (verify-config events false)}
    :dependencies-direct {"check_namespace_dependencies" (verify-dependencies events false)}
    :config-types {"check_edn_config" (verify-config events true)}
    :dependencies-transitive {"check_namespace_dependencies" (verify-dependencies events true)}
    :reuse {"check_edn_config" (verify-config events true)
            "check_namespace_dependencies" (verify-dependencies events true)}))

(defn- required-capabilities [stage]
  (case stage
    :config-required {"check_edn_config" ["required-keys"]}
    :dependencies-direct {"check_namespace_dependencies" ["direct"]}
    :config-types {"check_edn_config" ["required-keys" "value-types"]}
    :dependencies-transitive {"check_namespace_dependencies" ["direct" "transitive"]}
    :reuse {"check_edn_config" ["required-keys" "value-types"]
            "check_namespace_dependencies" ["direct" "transitive"]}))

(defn- run-task! [host stage]
  (let [session (name stage) before (tool-packages host) revision (:revision (manager/capture! host))
        package-count (count (store/records (:store host) :packages))
        started (System/nanoTime)
        result (try (app/run-task!
                host session (task-text stage)
                {:limits limits
                 :required-capabilities (required-capabilities stage)
                 :before-execute
                 (fn [command]
                   (let [action (get-in command [:arguments :action])]
                     (when (and (= :reuse stage) (= "plugin_manager" (:tool command))
                                (not= "inspect_package" action))
                       (throw (ex-info "Restart reuse attempted package changes"
                                       {:error/type :acceptance/regeneration})))
                     (emit! {:stage stage :command (:command/type command) :tool (:tool command)
                             :action action :request/id (:request/id command)})))})
                    (catch Exception e
                      {:status :failed :reason (or (:error/type (ex-data e)) :acceptance/failed)
                       :state (app/session-state host session)}))
        events (store/events (:store host) session)
        after (tool-packages host)
        checks (verify-task events stage)
        relevant (set (keys checks))
        unrelated-unchanged? (= (apply dissoc before relevant) (apply dissoc after relevant))
        reuse? (and (= before after) (= revision (:revision (manager/capture! host)))
                    (= package-count (count (store/records (:store host) :packages))))
        valid? (and (= :completed (:status result)) (every? :accepted? (vals checks))
                    unrelated-unchanged? (or (not= :reuse stage) reuse?))
        summary {:stage stage :status (:status result) :reason (:reason result) :accepted? (boolean valid?)
                 :elapsed-ms (long (/ (- (System/nanoTime) started) 1000000))
                 :model-requests (get-in result [:state :model-requests])
                 :candidate-count (get-in result [:state :candidate-count])
                 :revision (:revision (manager/capture! host)) :observations checks
                 :before before :after after :unrelated-packages-unchanged? unrelated-unchanged?
                 :chosen-action (cond (some #(and (nil? (get before %)) (get after %)) relevant) :created
                                      (some #(not= (get before %) (get after %)) relevant) :upgraded
                                      (and reuse? (every? :accepted? (vals checks))) :reused
                                      (pos? (get-in result [:state :candidate-count] 0)) :candidate-rejected
                                      :else :no-successful-tool-call)}]
    (store/set-meta! (:store host) (str "p3/task/" session) summary)
    (emit! (dissoc summary :observations :before :after))
    summary))

(defn- workspace-identity [workspace]
  (mapv (fn [{:keys [path content]}] {:path path :sha256 (files/sha256 content)})
        (files/snapshot workspace allowed-paths (:worker-input-bytes limits) [".clj" ".edn"])))

(def stages [:config-required :dependencies-direct :config-types :dependencies-transitive :reuse])

(defn export! [directory destination]
  (with-open [s (store/open! directory)]
    (let [root (files/mkdirs! destination)
          active (store/active-installation s)
          runner (store/meta-value s "p3/runner-source")
          sessions (mapv :session_id (store/query s "SELECT DISTINCT session_id FROM events ORDER BY session_id" []))
          packages (store/records s :packages)
          summary
          {:format 1 :kind :p3-real-repository-tasks :store-directory (str directory)
           :host-build-id (:host-build-id active) :worker-runtime-id (:worker-runtime-id active)
           :runner-sha256 (files/sha256 runner) :provider (get-in active [:config :provider])
           :limits (:limits (first (filter #(= :turn/start (:event/type %)) (mapcat #(store/events s %) sessions))))
           :workspace (store/meta-value s "p3/workspace")
           :tasks (into (sorted-map) (keep (fn [stage]
                                           (when-let [value (store/meta-value s (str "p3/task/" (name stage)))]
                                             [(name stage) value]))) stages)
           :packages packages :evaluations (store/records s :evaluations)
           :installations (mapv (comp files/decode :data) (store/query s "SELECT data FROM installations ORDER BY revision" []))
           :sessions
           (mapv (fn [session]
                   (let [events (store/events s session)]
                     {:session session :state (select-keys (agent/replay nil events)
                                                           [:phase :revision :model-requests :candidate-count :last-status :last-reason])
                      :events (mapv (fn [event]
                                      (cond-> (select-keys event [:event/type :request/id :error :activation])
                                        (:command event) (assoc :command (select-keys (:command event)
                                                                                     [:command/id :request/id :tool :command/type])
                                                               :action (get-in event [:command :arguments :action]))
                                        (:response event) (assoc :provider/metadata (get-in event [:response :provider/metadata]))
                                        (= :tool/result (:event/type event)) (assoc :tool (:tool event)
                                                                                   :result (select-keys (:result event)
                                                                                                        [:error :package-id :id :decision :failures :revision :issues :violations]))))
                                    (filter #(#{:model/requested :model/result :model/failed :tool/requested :tool/result} (:event/type %)) events))
                      :continuations (store/continuations s session)})) sessions)}]
      (doseq [[name content] (into [["runner.clj" runner]]
                                  (map (fn [p] [(str (:package-id p) ".clj")
                                                (:source (packages/verify! s (:package-id p) (:worker-runtime-id p)))])) packages)]
        (let [target (.resolve root name)]
          (if (Files/exists target (make-array LinkOption 0))
            (when-not (= (files/sha256 content) (files/sha256-file target))
              (throw (ex-info "Exported artifact differs" {:error/type :acceptance/evidence})))
            (files/write-new! target content))))
      (spit (str (.resolve root "summary.edn")) (with-out-str (pprint/pprint summary)))
      (emit! {:export (str root) :packages (count packages) :tasks (count (:tasks summary))})))
  (audit/audit! directory (.resolve (files/path destination) "audit.edn")))

(defn -main [& [mode directory workspace model-or-destination]]
  (try
    (when-not (and directory workspace (#{"build" "reuse" "export"} mode))
      (throw (ex-info "Usage: p3-live build|reuse STORE REPOSITORY MODEL | export STORE UNUSED DESTINATION" {:error/type :cli/arguments})))
    (if (= "export" mode)
      (export! directory model-or-destination)
      (let [host (app/open! {:directory directory :workspace workspace :allowed-paths allowed-paths
                              :provider (assoc provider-options :model model-or-destination)})
            results
            (try
              (let [s (:store host) runner (slurp (io/resource "ca/jhuo/harness/p3_live.clj"))
                    identity (workspace-identity workspace)
                    saved (store/meta-value s "p3/runner-source")]
                (when (and saved (or (not= runner saved) (not= identity (store/meta-value s "p3/workspace"))))
                  (throw (ex-info "Runner or repository inputs changed" {:error/type :acceptance/inputs-changed})))
                (when-not saved
                  (store/set-meta! s "p3/runner-source" runner)
                  (store/set-meta! s "p3/workspace" identity)))
              (if (= "reuse" mode)
                [(run-task! host :reuse)]
                (loop [pending (butlast stages) results []]
                  (if-let [stage (first pending)]
                    (let [result (run-task! host stage)]
                      (if (:accepted? result)
                        (recur (rest pending) (conj results result))
                        (conj results result)))
                    results)))
              (finally (app/close! host)))]
        (when-not (every? :accepted? results) (System/exit 2))))
    (catch Exception e
      (emit! {:status :failed :error (or (:error/type (ex-data e)) :acceptance/failed)})
      (System/exit 1))))
