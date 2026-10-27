(ns ca.jhuo.harness.manager
  "Persistent package management and the application's publication boundary."
  (:require [ca.jhuo.harness.contracts :as contracts]
            [ca.jhuo.harness.coding :as coding]
            [ca.jhuo.harness.context :as context]
            [ca.jhuo.harness.driver :as driver]
            [ca.jhuo.harness.effect-http :as effect-http]
            [ca.jhuo.harness.effect-runner :as effect-runner]
            [ca.jhuo.harness.effect-tool :as effect-tool]
            [ca.jhuo.harness.effects :as effects]
            [ca.jhuo.harness.evaluator :as evaluator]
            [ca.jhuo.harness.files :as files]
            [ca.jhuo.harness.packages :as packages]
            [ca.jhuo.harness.platform :as platform]
            [ca.jhuo.harness.protocol :as protocol]
            [ca.jhuo.harness.pure-tool :as pure-tool]
            [ca.jhuo.harness.runtime :as runtime]
            [ca.jhuo.harness.schema :as schema]
            [ca.jhuo.harness.seed :as seed]
            [ca.jhuo.harness.store :as store]
            [ca.jhuo.harness.tasks :as tasks]
            [ca.jhuo.harness.worker :as worker]
            [clojure.set :as set]))

(declare plugin prepare-installation publish!)

(def action-required
  {"check_source" [:action :entry :source]
   "save_package" [:action :manifest :source]
   "validate_package" [:action :package-id :expected-revision]
   "install_package" [:action :package-id :evaluation-id :expected-revision]
   "inspect_package" [:action :package-id]
   "rollback" [:action :target-revision :expected-revision]})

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

(defn prepare-installation [manager installation]
  (when-not (and (= 1 (:format installation))
                 (= (:host-build-id manager) (:host-build-id installation))
                 (= (get-in manager [:worker :id]) (:worker-runtime-id installation))
                 (= (:config manager) (:config installation)))
    (fail! :installation/incompatible))
  (let [plugins (cond-> [(:model-plugin manager) (plugin manager)]
                  (:platform manager) (conj (platform/plugin (:platform manager)))
                  (get-in manager [:config :instructions])
                  (conj {:plugin/id :seed/host-instructions :program seed/empty-program :handlers {} :adapters {}
                         :contributions {:instructions {:target :harness/prompt-sections
                                                        :value (get-in manager [:config :instructions])}}})
                  (get-in manager [:config :effects :http]) (conj (effect-http/plugin (get-in manager [:config :effects :http])))
                  (get-in manager [:config :context]) (conj (context/plugin (get-in manager [:config :context]))))
        base (seed/catalog (into (into plugins
                                     (coding/plugins (:coding manager)))
                                (map #(package-plugin manager %) (:packages installation))))
        bundle (runtime/prepare-harness seed/host base)]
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

(defn- pure-interfaces [bundle]
  (mapv
   (fn [id]
     (let [program (get-in bundle [:catalog :plugins id :program])]
       {:plugin-id id
        :entries (vec (sort-by pr-str (:entries program)))
        :components (mapv (fn [[id component]]
                            {:id id :handler (:handler component)
                             :requires (or (:requires component) {})
                             :provides (vec (sort-by pr-str (:provides component)))})
                          (sort-by (comp pr-str key) (:components program)))}))
   (get-in bundle [:catalog :order])))

(def ^:private tool-summary-keys
  [:description :package-id :plugin-id :contract-id :capabilities :kind :validation-level :effects])

(defn- inspect-tools [bundle names full?]
  (let [tools (get-in bundle [:runtime :root :harness/tools])]
    (when (and names (some #(not (contains? tools %)) names))
      (fail! :inspect/tool {:problems [{:path ["tool-names"] :code :unknown-tool}]}))
    (into (sorted-map)
          (map (fn [[name descriptor]]
                 [name (select-keys descriptor (cond-> tool-summary-keys
                                                full? (into [:input-schema :output-schema])))]))
          (if names (select-keys tools names) tools))))

(defn inspect
  ([manager bundle section] (inspect manager bundle section nil))
  ([manager bundle section tool-name] (inspect manager bundle section tool-name {}))
  ([manager bundle section tool-name {:keys [kind detail tool-names]}]
   (let [full? (= "full" detail)
         names (or tool-names (when tool-name [tool-name]))
         grants (dissoc (effects/public-grants (get-in manager [:config :effects]) bundle) :tools)]
     (case section
       "authoring"
       (let [registry (:task-registry manager)
             selected (get-in registry [:contracts tool-name])
             installed-kind (get-in bundle [:runtime :root :harness/tools tool-name :kind])
             known-kind (or (when selected "pure-checker") installed-kind)
             selected-kind (or kind known-kind (when tool-name "pure-tool"))
             _ (when (and kind (or selected installed-kind)
                          (not= kind known-kind))
                 (fail! :inspect/kind))
             guide (case selected-kind
                     "effect-tool" (assoc effect-tool/authoring :grants grants)
                     "pure-tool" pure-tool/authoring
                     "pure-checker" (if selected
                                      (assoc (tasks/public-contract registry selected)
                                             :kind "pure-checker" :entry "plugin/check")
                                      {:kind "pure-checker" :entry "plugin/check"
                                       :manifest-schema contracts/checker-manifest-schema
                                       :lookup "Choose a trusted tool-name from tasks for its exact contract."})
                     nil)
             result
             {:kinds ["pure-checker" "pure-tool" "effect-tool"]
              :lookup "Use kind to retrieve one complete authoring contract. Add tool-names for exact host input/output schemas. Use detail=full for the entire catalog."
              :management-actions (into (sorted-map) (map (fn [[action required]] [action {:required (mapv name required)}])) action-required)
              :source-check "check_source accepts entry and source; it checks loading in the isolated worker without calling the entry or granting installation eligibility."
              :rollback-scope "Specify plugin-id when more than one plugin is installed. Only that plugin is replaced from target-revision; all others remain current."
              :tasks (mapv #(select-keys % [:id :tool-name :capabilities :required-capabilities])
                           (sort-by :tool-name (vals (:contracts registry))))}]
         (cond-> result
           guide (assoc :contract (cond-> guide tool-name (assoc :tool-name tool-name)))
           tool-names (assoc :tools (inspect-tools bundle tool-names true))
           full? (assoc :manifest-schema contracts/manifest-schema
                        :pure-tool pure-tool/authoring
                        :effect-tool (assoc effect-tool/authoring :grants grants)
                        :tools (inspect-tools bundle nil true))))
       "workspace" (cond-> {:allowed-paths (get-in manager [:config :allowed-paths])}
                     (:coding manager) (assoc :coding {:root (get-in manager [:config :workspace])
                                                      :tools (vec (sort (keys coding/tool-contracts)))}))
       "runtime"
       {:captured (select-keys bundle [:revision :bundle-id])
        :active (select-keys (store/active-installation (:store manager)) [:revision :bundle-id])
        :context (get-in manager [:config :context])
        :extensions ["pure-checker" "pure-tool" "effect-tool"]
        :interfaces (cond->> (pure-interfaces bundle) (not full?) (mapv #(dissoc % :components)))
        :effects grants
        :platform (when (:platform manager) (platform/info (:platform manager)))
        :lookup "The default is a tool directory. Use tool-name or tool-names for complete schemas; detail=full includes all schemas."
        :tools (inspect-tools bundle names (or full? (some? names)))}
       (fail! :inspect/section)))))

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
  {:action {:type "string" :enum ["check_source" "save_package" "validate_package" "install_package" "inspect_package" "rollback"]}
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
         "plugin_manager" {:description "Check source loading in the isolated worker with check_source (entry, source), then save, validate and install persistent packages with expected revision. Also inspect packages or revalidate and roll back. A source check alone is not installation approval."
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

(defn publish!
  "Prepare outside the lock, then commit the version, command result and unique
  continuation together. New-turn capture shares this publication lock."
  [{:keys [publication-lock] :as manager} command context package-id evaluation-id expected-revision mode]
  (driver/check-context! context)
  (let [s (:store manager)
        base (base! manager expected-revision)
        candidate (candidate manager base package-id)
        evaluation (or (store/record s :evaluations evaluation-id) (fail! :activation/evaluation-missing))
        binding (evaluation-binding manager base candidate package-id mode)
        package (packages/verify! s package-id (get-in manager [:worker :id]))
        required (get-in context [:state :required-capabilities])
        available (into {} (map (fn [{:keys [package-id]}]
                                  (let [m (:manifest (packages/verify! s package-id (get-in manager [:worker :id])))]
                                    [(:tool-name m) (set (:capabilities m))]))) (:packages candidate))
        satisfied? (if (map? required)
                     (every? (fn [[tool caps]] (set/subset? (set caps) (get available tool #{}))) required)
                     (set/subset? (set required) (set (get-in package [:manifest :capabilities]))))
        _ (when-not satisfied?
            (fail! :activation/task-capabilities))
        _ (when-not (and (= :accept (:decision evaluation)) (:complete? evaluation)
                          (= binding (:binding evaluation)))
            (fail! :activation/evaluation-mismatch))
        installation (assoc candidate :evaluation-id evaluation-id :reason mode)
        bundle (prepare-installation manager installation)
        state (:state context)
        continuation-id (str (:command/id command) "/continuation")
        receipt {:revision (:revision installation) :bundle-id (:bundle-id installation)
                 :package-id package-id :continuation-id continuation-id}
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
                   :content (str "Package installation applied at revision " (:target-revision continuation)
                                 ". Continue the original task using the newly available tools. "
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

(defn create!
  [{:keys [store worker config host-build-id model-plugin fault service-types child-api]}]
  (let [task-registry (seed/task-registry)
        worker (assoc worker :task-registry task-registry)
        saved (store/active-installation store)
        _ (when (and saved (not= (select-keys saved [:config :host-build-id :worker-runtime-id])
                                {:config config :host-build-id host-build-id :worker-runtime-id (:id worker)}))
            (fail! :installation/incompatible))
        coding-runtime (coding/open! store config)
        platform-runtime (platform/open! store (:platform config) config coding-runtime service-types child-api)
        manager {:store store :worker worker :task-registry task-registry :config config :host-build-id host-build-id
                 :model-plugin model-plugin :fault fault :coding coding-runtime :platform platform-runtime
                 :active (atom nil) :healthy (atom false) :bundles (atom {})
                 :publication-lock (Object.) :session-locks (java.util.concurrent.ConcurrentHashMap.)
                 :cancellations (java.util.concurrent.ConcurrentHashMap.)}]
    (try
      (when-not saved
        (let [installation (installation-value manager 0 nil [])]
          (prepare-installation manager installation)
          (store/insert-installation! store installation)))
      (restore! manager)
      manager
      (catch Throwable e (platform/close! platform-runtime) (throw e)))))
