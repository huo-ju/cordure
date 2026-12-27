(ns ca.jhuo.harness.manager
  "Persistent package management and the application's publication boundary."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.composition :as composition]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.effect-http :as effect-http]
            [ca.jhuo.harness.effect-runner :as effect-runner]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.evaluator :as evaluator]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.inspection :as inspection]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.worker :as worker]
            [clojure.set :as set]
            [clojure.string :as str]))

(declare plugin prepare-installation publish! uninstall!)

(def action-required contracts/management-action-required)

(defn- fail! [code & [data]]
  (throw (ex-info "Package management failed" (merge {:error/type code} data))))

(defn- fault! [manager stage]
  (when-let [f (:fault manager)] (f stage)))

(defn- installation-value [manager revision parent packages]
  (let [value {:format 1 :revision revision :parent-revision parent
               :host-build-id (:host-build-id manager) :worker-runtime-id (get-in manager [:worker :id])
               :packages packages :config (:config manager)}]
    (assoc value :bundle-id (str "bundle-" (files/digest value)))))

(defn- base! [manager expected-revision]
  (let [base (store/active-installation (:store manager))]
    (when-not (= expected-revision (:revision base))
      (fail! :activation/stale-base {:expected expected-revision :actual (:revision base)}))
    base))

(defn candidate [manager base package-id]
  (let [package (packages/verify! (:store manager) package-id (get-in manager [:worker :id]))
        plugin-id (get-in package [:manifest :plugin-id])
        item {:plugin-id plugin-id :package-id package-id}
        existing (:packages base)
        previous (first (filter #(= plugin-id (:plugin-id %)) existing))
        _ (when (and previous
                     (not= (select-keys (:manifest package) [:format :kind :tool-name])
                           (select-keys (:manifest (packages/verify! (:store manager) (:package-id previous)
                                                                     (get-in manager [:worker :id])))
                                        [:format :kind :tool-name])))
            (fail! :package/task-change))
        packages (if (some #(= plugin-id (:plugin-id %)) existing)
                   (mapv #(if (= plugin-id (:plugin-id %)) item %) existing)
                   (conj existing item))]
    (installation-value manager (inc (:revision base)) (:revision base) packages)))

(defn workspace-files
  ([manager paths] (workspace-files manager paths (vec (distinct (mapcat :suffixes (vals (get-in manager [:task-registry :contracts])))))))
  ([manager paths suffixes]
  (when-not (and (vector? paths) (every? string? paths)
                 (= (count paths) (count (distinct paths)))
                 (set/subset? (set paths) (set (get-in manager [:config :allowed-paths]))))
    (fail! :workspace/path-not-allowed))
  (files/snapshot (get-in manager [:config :workspace]) paths
                  (:worker-input-bytes contracts/limits) suffixes)))

(defn- package-plugin [manager {:keys [plugin-id package-id]}]
  (let [package (packages/verify! (:store manager) package-id (get-in manager [:worker :id]))
        manifest (:manifest package)
        contract (tasks/resolve! (:task-registry manager) manifest)
        schemas (tasks/schemas (:task-registry manager) contract (:capabilities manifest))
        adapter-id (keyword "package" package-id)
        prepare-id (keyword "snapshot" package-id)
        effect? (= "effect-tool" (:kind contract))]
    (when-not (= plugin-id (:plugin-id manifest)) (fail! :installation/package-owner))
    {:plugin/id plugin-id :program seed/empty-program :handlers {}
     :contributions
     {:tool {:target :harness/tools
             :value {:key (:tool-name manifest)
                     :value (cond-> {:description (:description manifest)
                             :input-schema (:tool-input schemas)
                             :output-schema (or (:tool-output schemas) (:worker-output schemas))
                             :plugin-id plugin-id :contract-id (:id contract) :capabilities (:capabilities manifest)
                             :kind (:kind contract) :validation-level (:validation-level contract)
                             :package-id package-id :adapter adapter-id :prepare-adapter prepare-id
                             :managed? true}
                              effect? (assoc :effects (:effects contract) :recovery :reconcile
                                             :recover-adapter adapter-id))}}}
     :adapters
     {prepare-id
      (fn [{:keys [command]}]
        (let [args (:arguments command)]
          (if (#{"pure-tool" "effect-tool"} (:kind contract)) args
              (assoc (dissoc args :paths) :files (workspace-files manager (:paths args) (:suffixes contract))))))
      adapter-id
      (fn [{:keys [command context]}]
        (if effect?
          (effect-runner/invoke! {:store (:store manager) :worker (:worker manager)
                                  :config (get-in manager [:config :effects]) :fault (:fault manager)}
                                 package-id contract command context)
          (:value (worker/invoke! (:worker manager) (:store manager) package-id (:tool/input command) context))))}}))

(defn- trusted-catalog [manager]
  (let [plugins (cond-> [(:model-plugin manager) (plugin manager)]
                  (:platform manager) (conj (platform/plugin (:platform manager)))
                  (get-in manager [:config :instructions])
                  (conj {:plugin/id :seed/host-instructions :program seed/empty-program :handlers {} :adapters {}
                         :contributions {:instructions {:target :harness/prompt-sections
                                                        :value (get-in manager [:config :instructions])}}})
                  (get-in manager [:config :effects :http]) (conj (effect-http/plugin (get-in manager [:config :effects :http])))
                  (get-in manager [:config :context]) (conj (context/plugin (get-in manager [:config :context]))))]
    (seed/catalog (concat plugins (coding/plugins (:coding manager)) (:host-plugins manager)))))

(defn prepare-installation [manager installation]
  (when-not (and (= 1 (:format installation))
                 (= (:host-build-id manager) (:host-build-id installation))
                 (= (get-in manager [:worker :id]) (:worker-runtime-id installation))
                 (= (:config manager) (:config installation)))
    (fail! :installation/incompatible))
  (let [catalog (reduce composition/install-plugin (trusted-catalog manager)
                        (map #(package-plugin manager %) (:packages installation)))
        bundle (runtime/prepare-harness seed/host catalog)]
    (doseq [descriptor (vals (get-in bundle [:runtime :root :harness/tools]))
            :when (= "effect-tool" (:kind descriptor))]
      (effects/authorize! (get-in manager [:config :effects]) bundle (:effects descriptor)))
    (assoc bundle :bundle-id (:bundle-id installation) :revision (:revision installation)
           :installation installation)))

(defn bundle-for [manager revision]
  (or (get @(:bundles manager) revision)
      (let [installation (or (store/installation (:store manager) revision)
                             (fail! :installation/missing))
            bundle (prepare-installation manager installation)]
        (swap! (:bundles manager) assoc revision bundle)
        bundle)))

(defn capture! [{:keys [publication-lock] :as manager}]
  (locking publication-lock
    (when-not @(:healthy manager) (fail! :activation/rebuild-required))
    @(:active manager)))

(defn inspect
  ([manager bundle section] (inspection/inspect manager bundle section))
  ([manager bundle section tool-name] (inspection/inspect manager bundle section tool-name))
  ([manager bundle section tool-name options] (inspection/inspect manager bundle section tool-name options)))

(defn- evaluation-binding [manager base installation package-id mode]
  (let [package (packages/verify! (:store manager) package-id (get-in manager [:worker :id]))
        contract (tasks/resolve! (:task-registry manager) (:manifest package))]
    {:package-id package-id :candidate installation :base-revision (:revision base)
   :host-build-id (:host-build-id manager) :worker-runtime-id (get-in manager [:worker :id])
     :policy-id (:policy-id contract) :contract-id (:id contract) :suite-id (:suite-id contract)
     :validation-level (:validation-level contract) :mode mode}))

(defn validate-package! [manager command context package-id expected-revision mode]
  (driver/check-context! context)
  (let [base (base! manager expected-revision)
        installation (candidate manager base package-id)
        package (packages/verify! (:store manager) package-id (get-in manager [:worker :id]))
        previous-package-id (:package-id (first (filter #(= (:plugin-id %) (get-in package [:manifest :plugin-id]))
                                                        (:packages base))))
        preflight (try {:bundle (prepare-installation manager installation)}
                       (catch Exception e {:error (or (:error/type (ex-data e)) :installation/preflight)}))
        record (evaluator/evaluate! {:store (:store manager) :worker (:worker manager)
                                     :binding (evaluation-binding manager base installation package-id mode)
                                     :previous-package-id previous-package-id :preflight-error (:error preflight)
                                     :effect-tools (get-in preflight [:bundle :runtime :root :harness/tools])}
                                    command context)]
    (select-keys record [:id :decision :complete? :passed :total :failures :benefit
                         :validation-level :independent-task-validation])))

(defn- save-package! [manager command context manifest source]
  (driver/check-context! context)
  (tasks/resolve! (:task-registry manager) manifest)
  (let [s (:store manager) state (:state context)
        package-id (str "pkg-" (files/sha256 (:command/id command)))]
    (when (and (not (store/record s :packages package-id))
               (when-let [limit (get-in state [:limits :max-candidates])]
                 (>= (:candidate-count state) limit)))
      (fail! :package/budget))
    (let [package (packages/save! s (get-in manager [:worker :id]) (:command/id command) manifest source)]
      (store/append-event! s (:session/id state)
                           {:event/id (str (:command/id command) "/package")
                            :event/type :package/saved :package-id package-id :task/id (:task/id state)})
      (select-keys package [:package-id :manifest :source-sha256]))))

(def action-properties
  {:action {:type "string" :enum ["check_source" "save_package" "validate_package" "install_package" "inspect_package" "uninstall" "rollback"]}
   :entry {:type "string" :enum ["plugin/check" "plugin/invoke" "plugin/step"]}
   :manifest contracts/manifest-schema :source {:type "string" :maxLength (:source-bytes contracts/limits)}
   :package-id contracts/text-schema :evaluation-id contracts/text-schema
   :plugin-id contracts/text-schema
   :expected-revision {:type "integer" :minimum 0} :target-revision {:type "integer" :minimum 0}})

(defn manage! [manager {:keys [command context]}]
  (let [arguments (:arguments command)
        action (:action arguments)
        required (or (get action-required action) (fail! :management/action))]
    (schema/validate! (contracts/object-schema action-properties required) arguments)
    (case action
      "check_source" (do (driver/check-context! context)
                         (worker/check-source! (:worker manager) (:store manager) (:source arguments)
                                               (:entry arguments) (assoc context :request/id (:request/id command))))
      "save_package" (save-package! manager command context (:manifest arguments) (:source arguments))
      "validate_package" (validate-package! manager command context (:package-id arguments)
                                             (:expected-revision arguments) :install)
      "install_package" (publish! manager command context (:package-id arguments)
                                   (:evaluation-id arguments) (:expected-revision arguments) :install)
      "uninstall" (uninstall! manager command context (:plugin-id arguments) (:expected-revision arguments))
      "inspect_package"
      (let [package (packages/verify! (:store manager) (:package-id arguments) (get-in manager [:worker :id]))]
        (assoc (dissoc package :directory) :evaluations
               (mapv (fn [evaluation]
                       (-> (select-keys evaluation [:id :decision :passed :total :failures
                                                   :validation-level :independent-task-validation])
                           (assoc :binding (select-keys (:binding evaluation)
                                                        [:package-id :base-revision :host-build-id :worker-runtime-id
                                                         :policy-id :contract-id :suite-id :validation-level :mode]))))
                     (filter #(= (:package-id arguments) (get-in % [:binding :package-id]))
                             (store/records (:store manager) :evaluations)))))
      "rollback"
      (let [base (base! manager (:expected-revision arguments))
            plugin-id (or (:plugin-id arguments)
                           (when (= 1 (count (:packages base))) (:plugin-id (first (:packages base)))))
            _ (when-not plugin-id (fail! :rollback/plugin-required))
            _ (when-not (some #(= plugin-id (:plugin-id %)) (:packages base)) (fail! :rollback/plugin-missing))
            target (or (store/installation (:store manager) (:target-revision arguments))
                       (fail! :installation/missing))
            package-id (:package-id (first (filter #(= plugin-id (:plugin-id %)) (:packages target))))
            _ (when-not package-id (fail! :rollback/target))
            validation (validate-package! manager command context package-id (:expected-revision arguments) :rollback)]
        (when-not (= :accept (:decision validation)) (fail! :rollback/rejected {:evaluation-id (:id validation)}))
        (publish! manager command context package-id (:id validation) (:expected-revision arguments) :rollback)))))

(defn plugin [manager]
  (let [inspect-schema (contracts/object-schema
                        {:section {:type "string" :enum ["runtime" "authoring" "workspace"]}
                         :tool-name contracts/text-schema
                         :tool-names {:type "array" :minItems 1 :maxItems 32 :items contracts/text-schema}
                         :kind {:type "string" :enum ["pure-checker" "pure-tool" "effect-tool"]}
                         :detail {:type "string" :enum ["summary" "full"]}} [:section])
        read-schema (contracts/object-schema {:paths {:type "array" :items contracts/text-schema :maxItems 256}} [:paths])
        descriptors
        {"runtime_inspect" {:description "Browse runtime tools or authoring kinds. Select kind for one authoring contract; tool-name/tool-names return exact tool schemas. Default catalogs are concise; detail=full returns everything. Never executes plugin code."
                            :input-schema inspect-schema :adapter :seed/inspect :managed? true}
         "plugin_manager" {:description "Check source loading in the isolated worker with check_source (entry, source), then save, validate and install persistent packages with expected revision. Also inspect, revalidate and roll back, or uninstall a plugin by plugin-id and expected-revision. Uninstall changes future turns; historical packages and pinned turns remain intact. A source check alone is not installation approval."
                           :input-schema (contracts/object-schema action-properties [:action])
                           :adapter :seed/manage :managed? true}
         "workspace_read" {:description "Read explicit allowlisted source/configuration files as immutable contents."
                           :input-schema read-schema :adapter :seed/read :prepare-adapter :seed/read-input
                           :managed? true}}]
    {:plugin/id :seed/management :program seed/empty-program :handlers {}
     :contributions (into {} (map (fn [[k v]] [(keyword k) {:target :harness/tools :value {:key k :value v}}])) descriptors)
     :adapters {:seed/inspect (fn [{:keys [command context]}]
                               (inspect manager (:bundle context) (get-in command [:arguments :section])
                                        (get-in command [:arguments :tool-name])
                                        (select-keys (:arguments command) [:kind :detail :tool-names])))
                :seed/manage #(manage! manager %)
                :seed/read-input (fn [{:keys [command]}] {:files (workspace-files manager (get-in command [:arguments :paths]))})
                :seed/read (fn [{:keys [command]}] (:tool/input command))}}))

(defn- check-capabilities! [manager context installation candidate-capabilities]
  (let [required (get-in context [:state :required-capabilities])
        available (into {} (map (fn [{:keys [package-id]}]
                                  (let [m (:manifest (packages/verify! (:store manager) package-id (get-in manager [:worker :id])))]
                                    [(:tool-name m) (set (:capabilities m))]))) (:packages installation))
        satisfied? (if (map? required)
                     (every? (fn [[tool caps]] (and (contains? available tool)
                                                   (set/subset? (set caps) (get available tool)))) required)
                     (set/subset? (set required) (set candidate-capabilities)))]
    (when-not satisfied? (fail! :activation/task-capabilities))))

(defn- activate-installation!
  "Commit the version, command result and unique continuation together."
  [{:keys [publication-lock] :as manager} command context installation change expected-revision]
  (let [s (:store manager)
        bundle (prepare-installation manager installation)
        state (:state context)
        continuation-id (str (:command/id command) "/continuation")
        receipt (merge change {:revision (:revision installation) :bundle-id (:bundle-id installation)
                               :continuation-id continuation-id})
        value (assoc receipt :application "applied")
        result (protocol/->ActivationResult value receipt)
        result-event (protocol/result-event command result)
        continuation {:id continuation-id :session-id (:session/id state) :task-id (:task/id state)
                      :mode (:mode state)
                      :previous-turn (:turn/id state) :target-revision (:revision installation)
                      :target-turn (str "turn-" (files/sha256 continuation-id))
                      :bundle-id (:bundle-id installation) :status :pending
                      :deadline-ms (:deadline-ms state) :limits (:limits state)
                      :required-capabilities (:required-capabilities state)
                      :model (:model state) :receipt receipt}]
    (fault! manager :after-prepare)
    (locking publication-lock
      (when-not @(:healthy manager) (fail! :activation/rebuild-required))
      (driver/check-context! context)
      (base! manager expected-revision)
      (fault! manager :before-commit)
      (store/transaction!
       s
       (fn [s]
         (store/insert-installation! s installation)
         (store/settle-command! s (:session/id state) result-event)
         (store/append-event! s (:session/id state)
                              {:event/id (str (:command/id command) "/activated") :event/type :runtime/activated
                               :installation (select-keys installation [:revision :bundle-id :evaluation-id])})
         (store/put-continuation! s continuation)
         (store/append-event! s (:session/id state)
                              {:event/id (str continuation-id "/scheduled") :event/type :continuation/scheduled
                               :continuation/id continuation-id :target-revision (:revision installation)})))
      (try
        (fault! manager :after-commit)
        (swap! (:bundles manager) assoc (:revision installation) bundle)
        (reset! (:active manager) bundle)
        (catch Throwable e (reset! (:healthy manager) false) (throw e))))
    result))

(defn publish!
  "Validate and prepare outside the publication lock; activate atomically."
  [manager command context package-id evaluation-id expected-revision mode]
  (driver/check-context! context)
  (let [s (:store manager)
        base (base! manager expected-revision)
        candidate (candidate manager base package-id)
        evaluation (or (store/record s :evaluations evaluation-id) (fail! :activation/evaluation-missing))
        binding (evaluation-binding manager base candidate package-id mode)
        package (packages/verify! s package-id (get-in manager [:worker :id]))]
    (check-capabilities! manager context candidate (get-in package [:manifest :capabilities]))
    (when-not (and (= :accept (:decision evaluation)) (:complete? evaluation)
                  (= binding (:binding evaluation)))
      (fail! :activation/evaluation-mismatch))
    (activate-installation! manager command context (assoc candidate :evaluation-id evaluation-id :reason mode)
                            {:package-id package-id} expected-revision)))

(defn uninstall!
  "Remove a managed plugin from future turns, retaining historical installations
  and packages for pinned turns and continuations. No external effects are undone."
  [manager command context plugin-id expected-revision]
  (driver/check-context! context)
  (let [base (base! manager expected-revision)
        removed (or (first (filter #(= plugin-id (:plugin-id %)) (:packages base)))
                    (fail! :uninstall/plugin-missing))
        installation (assoc (installation-value manager (inc (:revision base)) (:revision base)
                                                (filterv #(not= plugin-id (:plugin-id %)) (:packages base)))
                            :reason :uninstall)]
    ;; Legacy unscoped requirements describe a candidate's capabilities. Removal
    ;; provides none; use tool-scoped requirements to retain particular tools.
    (check-capabilities! manager context installation nil)
    (activate-installation! manager command context installation
                            {:plugin-id plugin-id :removed-package-id (:package-id removed)} expected-revision)))

(defn claim-continuation!
  "Claim and create the target turn plus its input in one transaction.
  Never replace its target revision with the globally latest installation."
  [{:keys [publication-lock] :as manager} session-id state]
  (locking publication-lock
    (when-not @(:healthy manager) (fail! :activation/rebuild-required))
    (when-not (= :idle (:phase state)) (fail! :continuation/turn-active))
    (when-let [continuation (first (filter #(= :pending (:status %))
                                           (store/continuations (:store manager) session-id)))]
      (let [bundle (bundle-for manager (:target-revision continuation))
            start {:event/id (str (:target-turn continuation) "/start") :event/type :turn/start
                   :session/id session-id :task/id (:task-id continuation) :turn/id (:target-turn continuation)
                   :mode (or (:mode continuation) :agent)
                   :bundle-id (:bundle-id continuation) :revision (:target-revision continuation)
                   :model (:model continuation) :deadline-ms (:deadline-ms continuation)
                   :required-capabilities (:required-capabilities continuation) :limits (:limits continuation)}
            input {:event/id (str (:target-turn continuation) "/input") :event/type :continuation/input
                   :content (str "Plugin change applied at revision " (:target-revision continuation)
                                 ". Continue the original task using this revision's available tools. "
                                 "The task budget and deadline have not reset.")}]
        (store/transaction!
         (:store manager)
         (fn [s]
           (let [current (store/continuation s (:id continuation))]
             (when-not (= :pending (:status current)) (fail! :continuation/already-claimed))
             (store/put-continuation! s (assoc current :status :claimed))
             (store/append-event! s session-id
                                  {:event/id (str (:id continuation) "/claimed") :event/type :continuation/claimed
                                   :continuation/id (:id continuation)})
             (store/append-event! s session-id start)
             (store/append-event! s session-id input))))
        bundle))))

(defn complete-continuation! [manager session-id state]
  (doseq [c (store/continuations (:store manager) session-id)
          :when (and (= :claimed (:status c)) (= (:target-turn c) (:turn/id state))
                     (= :idle (:phase state)))]
    (store/transaction!
     (:store manager)
     (fn [s]
       (store/put-continuation! s (assoc c :status :completed))
       (store/append-event! s session-id
                            {:event/id (str (:id c) "/completed") :event/type :continuation/completed
                             :continuation/id (:id c)})))))

(defn restore!
  "Rebuild the committed installation. Failure leaves capture disabled."
  [{:keys [publication-lock] :as manager}]
  (locking publication-lock
    (reset! (:healthy manager) false)
    (let [installation (store/active-installation (:store manager))
          bundle (prepare-installation manager installation)]
      (reset! (:bundles manager) {(:revision installation) bundle})
      (reset! (:active manager) bundle)
      (reset! (:healthy manager) true)
      bundle)))

(defn- trusted-plugin-identities [plugins]
  (when-not (vector? plugins)
    (fail! :host/plugin-identity {:reason :expected-vector}))
  (mapv (fn [index plugin]
          (let [{:keys [build-id fragment]} (when (map? plugin) plugin)
                plugin-id (:plugin/id fragment)]
            (when-not (and (map? plugin) (= #{:build-id :fragment} (set (keys plugin)))
                           (string? build-id) (not (str/blank? build-id))
                           (map? fragment) (or (keyword? plugin-id) (string? plugin-id)))
              (fail! :host/plugin-identity {:index index}))
            {:plugin/id plugin-id :build-id build-id}))
        (range) plugins))

(defn create!
  [{:keys [store worker config host-build-id model-plugin host-plugins fault service-types child-api]
    :or {host-plugins []}}]
  (let [plugin-identities (trusted-plugin-identities host-plugins)
        config (cond-> (dissoc config :host-plugins)
                 (seq plugin-identities) (assoc :host-plugins plugin-identities))
        saved (store/active-installation store)
        _ (when (and saved (not= (select-keys saved [:config :host-build-id :worker-runtime-id])
                                {:config config :host-build-id host-build-id :worker-runtime-id (:id worker)}))
            (fail! :installation/incompatible))
        coding-runtime (coding/open! store config)
        platform-runtime (platform/open! store (:platform config) config coding-runtime service-types child-api)
        manager {:store store :worker worker :config config :host-build-id host-build-id
                 :model-plugin model-plugin :host-plugins (mapv :fragment host-plugins)
                 :fault fault :coding coding-runtime :platform platform-runtime
                 :active (atom nil) :healthy (atom false) :bundles (atom {})
                 :publication-lock (Object.) :session-locks (java.util.concurrent.ConcurrentHashMap.)
                 :cancellations (java.util.concurrent.ConcurrentHashMap.)}]
    (try
      ;; Package reconstruction, authoring inspection, and the worker all use
      ;; the pinned contracts from the trusted catalog, before adding packages.
      (let [task-registry (tasks/registry (runtime/prepare-harness seed/host (trusted-catalog manager)))
            manager (assoc manager :task-registry task-registry :worker (assoc worker :task-registry task-registry))]
        (when-not saved
          (let [installation (installation-value manager 0 nil [])]
            (prepare-installation manager installation)
            (store/insert-installation! store installation)))
        (restore! manager)
        manager)
      (catch Throwable e (platform/close! platform-runtime) (throw e)))))
